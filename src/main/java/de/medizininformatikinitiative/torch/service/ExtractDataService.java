package de.medizininformatikinitiative.torch.service;

import de.medizininformatikinitiative.torch.config.TorchProperties;
import de.medizininformatikinitiative.torch.consent.ConsentHandler;
import de.medizininformatikinitiative.torch.diagnostics.BatchDiagnostics;
import de.medizininformatikinitiative.torch.diagnostics.BatchProgressRegistry;
import de.medizininformatikinitiative.torch.diagnostics.ConsentAudit;
import de.medizininformatikinitiative.torch.diagnostics.PipelineStage;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.BatchExclusions;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.PatientExclusionEvent;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.PatientExclusionReason;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.PatientExclusionStage;
import de.medizininformatikinitiative.torch.diagnostics.redaction.RedactionIssues;
import de.medizininformatikinitiative.torch.exceptions.ConsentViolatedException;
import de.medizininformatikinitiative.torch.exceptions.MustHaveViolatedException;
import de.medizininformatikinitiative.torch.jobhandling.BatchState;
import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.failure.Issue;
import de.medizininformatikinitiative.torch.jobhandling.failure.Severity;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchSelection;
import de.medizininformatikinitiative.torch.jobhandling.result.CoreResult;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.management.CompartmentManager;
import de.medizininformatikinitiative.torch.management.ProcessedGroupFactory;
import de.medizininformatikinitiative.torch.model.consent.PatientBatchWithConsent;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttributeGroup;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import de.medizininformatikinitiative.torch.model.management.GroupsToProcess;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.management.PatientResourceBundle;
import de.medizininformatikinitiative.torch.model.management.ResourceBundle;
import de.medizininformatikinitiative.torch.model.management.ResourceGroup;
import de.medizininformatikinitiative.torch.util.ResultFileManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;

/**
 * Extraction pipeline for TORCH.
 *
 * <p>Provides batch processing via {@link #processBatch(BatchSelection)} and core processing
 * via {@link #processCore(Job, ExtractionResourceBundle)}.
 *
 * <p>Diagnostics are collected through {@link BatchExclusions} and the resource-inclusion counts
 * in {@link de.medizininformatikinitiative.torch.diagnostics.BatchDetails} on the happy path.
 * Unexpected failures are not swallowed and bubble up as {@link Mono#error} so callers can
 * route them through the job failure handling logic.
 *
 * <p>{@link ConsentViolatedException} is treated specially for batch processing: it is not
 * considered a hard error, but converted into a skipped {@link BatchResult}.
 *
 * <p>Results are persisted as NDJSON via {@link ResultFileManager}.
 */
@Service
public class ExtractDataService {

    private static final Logger logger = LoggerFactory.getLogger(ExtractDataService.class);

    private final ResultFileManager resultFileManager;
    private final ProcessedGroupFactory processedGroupFactory;
    private final DirectResourceLoader directResourceLoader;
    private final ReferenceResolver referenceResolver;
    private final BatchCopierRedacter batchCopierRedacter;
    private final CascadingDelete cascadingDelete;
    private final ConsentHandler consentHandler;
    private final PatientBatchToCoreBundleWriter batchToCoreWriter;
    private final DataStore dataStore;
    private final PostCascadeMustHaveChecker postCascadeMustHaveChecker;
    private final TorchProperties torchProperties;
    private final CompartmentManager compartmentManager;
    private final BatchProgressRegistry batchProgressRegistry;
    private final JobPersistenceService persistence;
    private final Optional<InclusionConsentChecker> inclusionConsentChecker;

    public ExtractDataService(ResultFileManager resultFileManager,
                              ProcessedGroupFactory processedGroupFactory,
                              DirectResourceLoader directResourceLoader,
                              ReferenceResolver referenceResolver,
                              BatchCopierRedacter batchCopierRedacter,
                              CascadingDelete cascadingDelete,
                              PatientBatchToCoreBundleWriter writer,
                              ConsentHandler consentHandler,
                              DataStore dataStore,
                              PostCascadeMustHaveChecker postCascadeMustHaveChecker,
                              TorchProperties torchProperties,
                              CompartmentManager compartmentManager,
                              BatchProgressRegistry batchProgressRegistry,
                              JobPersistenceService persistence,
                              Optional<InclusionConsentChecker> inclusionConsentChecker) {
        this.resultFileManager = requireNonNull(resultFileManager);
        this.processedGroupFactory = requireNonNull(processedGroupFactory);
        this.directResourceLoader = requireNonNull(directResourceLoader);
        this.referenceResolver = requireNonNull(referenceResolver);
        this.batchCopierRedacter = requireNonNull(batchCopierRedacter);
        this.cascadingDelete = requireNonNull(cascadingDelete);
        this.batchToCoreWriter = requireNonNull(writer);
        this.consentHandler = requireNonNull(consentHandler);
        this.dataStore = requireNonNull(dataStore);
        this.postCascadeMustHaveChecker = requireNonNull(postCascadeMustHaveChecker);
        this.torchProperties = requireNonNull(torchProperties);
        this.compartmentManager = requireNonNull(compartmentManager);
        this.batchProgressRegistry = requireNonNull(batchProgressRegistry);
        this.persistence = requireNonNull(persistence);
        this.inclusionConsentChecker = requireNonNull(inclusionConsentChecker);
    }

    private static void logMemory(UUID id) {
        Runtime runtime = Runtime.getRuntime();
        long max = runtime.maxMemory();
        long total = runtime.totalMemory();
        long free = runtime.freeMemory();
        long used = total - free;
        long available = max - used;
        logger.debug(
                "JVM Memory at batch {} start [max: {} MB, total: {} MB, used: {} MB, free: {} MB, available: {} MB]",
                id,
                max / (1024 * 1024),
                total / (1024 * 1024),
                used / (1024 * 1024),
                free / (1024 * 1024),
                available / (1024 * 1024));
    }

    /**
     * Processes a single batch of a job.
     *
     * <p>If consent resolution raises {@link ConsentViolatedException}, the batch is converted
     * into a skipped result with diagnostics and a warning issue. Any other error bubbles up.
     *
     * <p>If {@code torch.disableConsentCalculation} is set, consent resolution is skipped entirely
     * and every patient in the batch is treated as fully consented.
     *
     * <p>If {@code torch.inclusion-consent-check.enabled} is set and consent is resolved, patients whose inclusion
     * criteria are only met by unconsented resources are removed before loading (see {@link InclusionConsentChecker}),
     * using the job's inclusion criteria as translated at job creation.
     *
     * @param selection identifies the job and batch to process
     * @return mono emitting the resulting {@link BatchResult}, or an error
     */
    public Mono<BatchResult> processBatch(BatchSelection selection) {
        AnnotatedCrtdl crtdl = selection.job().parameters().crtdl();
        GroupsToProcess groupsToProcess = processedGroupFactory.create(crtdl);
        BatchState batchState = selection.batchState();
        PatientBatch batch = selection.batch();
        UUID jobId = selection.job().id();

        Mono<PatientBatchWithConsent> unconsented = Mono.just(PatientBatchWithConsent.fromBatch(batch));
        Mono<PatientBatchWithConsent> batchWithConsent;
        if (torchProperties.disableConsentCalculation()) {
            batchWithConsent = unconsented;
        } else {
            batchProgressRegistry.enter(batch.batchId(), PipelineStage.CONSENT_FETCH);
            batchWithConsent = executeAndMeasureAsync(PipelineStage.CONSENT_FETCH, batch.diagnostics(), () ->
                    crtdl.consentCodes()
                            .map(code -> consentHandler.fetchAndBuildConsentInfo(code, batch))
                            .orElse(unconsented)
                            .onErrorResume(ConsentViolatedException.class, ex -> {
                                logger.warn("Batch {} skipped: no consenting patients", batch.batchId());
                                return Mono.empty();
                            }));
        }

        return batchWithConsent
                .flatMap(consentedBatch -> filterUnconsentedInclusions(selection.job(), batch, consentedBatch)
                        .flatMap(includedBatch -> processBatchAfterConsent(includedBatch, jobId, groupsToProcess, batchState))
                        .switchIfEmpty(skippedBatch(jobId, batch, batchState,
                                "skipped because no patient has a consented resource for every inclusion criterion")))
                .switchIfEmpty(skippedBatch(jobId, batch, batchState, "skipped because of no consenting patients"))
                .doFinally(signal -> batchProgressRegistry.clear(batch.batchId()));
    }

    /**
     * Removes the patients whose inclusion criteria are only met by unconsented resources, if the inclusion consent
     * check is enabled, the CRTDL has consent codes and the client gave no patient ids, which bypass the cohort
     * selection.
     *
     * @param batch          the batch as selected, for its id and diagnostics
     * @param consentedBatch the batch with resolved consent windows
     * @return the remaining batch, or empty if no patient remains
     */
    private Mono<PatientBatchWithConsent> filterUnconsentedInclusions(Job job, PatientBatch batch,
                                                                      PatientBatchWithConsent consentedBatch) {
        UUID jobId = job.id();
        if (inclusionConsentChecker.isEmpty() || job.parameters().crtdl().consentCodes().isEmpty()
                || !job.parameters().paramBatch().isEmpty()) {
            return Mono.just(consentedBatch);
        }
        batchProgressRegistry.enter(batch.batchId(), PipelineStage.INCLUSION_CONSENT);
        long start = System.nanoTime();
        // measured on success, not on next, so that batches in which no patient remains are measured as well
        return Mono.fromCallable(() -> persistence.inclusionQueries(jobId))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(orGroups -> inclusionConsentChecker.get().filter(orGroups, consentedBatch))
                .doOnSuccess(remaining -> batch.diagnostics().batchDetails().nanosElapsed()
                        .put(PipelineStage.INCLUSION_CONSENT, System.nanoTime() - start));
    }

    /**
     * Writes the batch's consent audit and returns a skipped result with a warning.
     *
     * @param reason the end of the warning, after "Batch &lt;id&gt; "
     */
    private Mono<BatchResult> skippedBatch(UUID jobId, PatientBatch batch, BatchState batchState, String reason) {
        return Mono.defer(() -> writeConsentAudit(jobId.toString(), batch.batchId(), batch.diagnostics().consentAudit())
                .subscribeOn(Schedulers.boundedElastic())
                .then(Mono.fromSupplier(() -> new BatchResult(
                        jobId,
                        batch.batchId(),
                        batchState.skip(),
                        Optional.empty(),
                        Optional.of(batch.diagnostics()),
                        List.of(Issue.simple(Severity.WARNING, "Batch " + batchState.batchId() + " " + reason))))));
    }

    private <T> Mono<T> executeAndMeasureAsync(PipelineStage stage, BatchDiagnostics diagnostics, Supplier<Mono<T>> f) {
        long start = System.nanoTime();
        return f.get().doOnNext(batch -> {
            long elapsed = System.nanoTime() - start;
            diagnostics.batchDetails().nanosElapsed().put(stage, elapsed);
        });
    }

    private <T> T executeAndMeasure(PipelineStage stage, BatchDiagnostics diagnostics, Supplier<T> f) {
        long start = System.nanoTime();
        T batch = f.get();

        long elapsed = System.nanoTime() - start;
        diagnostics.batchDetails().nanosElapsed().put(stage, elapsed);

        return batch;
    }

    private void executeAndMeasure(PipelineStage stage, BatchDiagnostics diagnostics, Runnable f) {
        long start = System.nanoTime();
        f.run();
        long elapsed = System.nanoTime() - start;
        diagnostics.batchDetails().nanosElapsed().put(stage, elapsed);
    }

    private static void recordResourceInclusions(BatchDiagnostics diagnostics, Map<String, Integer> counts) {
        counts.forEach((groupId, count) -> diagnostics.batchDetails().resourceInclusions().merge(groupId, count, Integer::sum));
    }

    /**
     * Continues batch processing once consent has been resolved.
     *
     * @param batch           consent-filtered batch
     * @param jobId           owning job id
     * @param groupsToProcess processed group set derived from the CRTDL
     * @param batchState      state snapshot to update in the returned {@link BatchResult}
     * @return mono emitting a finished {@link BatchResult}, or error on failure
     */
    private Mono<BatchResult> processBatchAfterConsent(PatientBatchWithConsent batch,
                                                       UUID jobId,
                                                       GroupsToProcess groupsToProcess,
                                                       BatchState batchState) {
        UUID batchId = batch.id();
        logMemory(batchId);
        RedactionIssues redactionIssues = new RedactionIssues();

        batchProgressRegistry.enter(batchId, PipelineStage.DIRECT_LOAD);
        return executeAndMeasureAsync(PipelineStage.DIRECT_LOAD, batch.diagnostics(), () -> directResourceLoader
                .directLoadPatientCompartment(
                        groupsToProcess.directPatientCompartmentGroups(),
                        groupsToProcess.allGroups(),
                        batch
                ))
                .doOnNext(loadedBatch ->
                        logger.debug("Directly loaded patient compartment for batch {} with {} patients",
                                batchId, loadedBatch.patientIds().size()))
                .flatMap(patientBatch -> {
                    batchProgressRegistry.enter(batchId, PipelineStage.REFERENCE_RESOLVE);
                    return executeAndMeasureAsync(PipelineStage.REFERENCE_RESOLVE, patientBatch.diagnostics(), () ->
                            referenceResolver.resolvePatientBatch(patientBatch, groupsToProcess.allGroups()));
                })
                .doOnNext(patientBatch ->
                        logger.debug("Batch {} resolved references ({} patients)", batchId, patientBatch.patientIds().size()))
                .map(patientBatch -> {
                    batchProgressRegistry.enter(batchId, PipelineStage.CASCADING_DELETE);
                    return executeAndMeasure(PipelineStage.CASCADING_DELETE, patientBatch.diagnostics(), () ->
                            cascadingDelete.handlePatientBatch(patientBatch, groupsToProcess.allGroups()));
                })
                .doOnNext(patientBatch ->
                        logger.debug("Batch {} completed cascading delete ({} patients)", batchId, patientBatch.patientIds().size()))
                .map(patientBatch ->
                        filterPostCascadeMustHaveViolations(patientBatch, groupsToProcess.directPatientCompartmentGroups()))
                .doOnNext(loadedBatch ->
                        logger.debug("Batch {} completed must-have filtering ({} patients)", batchId, loadedBatch.patientIds().size()))
                .flatMap(patientBatch -> {
                    batchProgressRegistry.enter(batchId, PipelineStage.COPY_REDACT);
                    ExtractionResourceBundle coreBundle = new ExtractionResourceBundle();
                    boolean isEmpty = patientBatch.bundles().values().stream()
                            .map(ExtractionResourceBundle::of)
                            .allMatch(ExtractionResourceBundle::isEmpty);

                    return transformAndWriteBatch(jobId.toString(), patientBatch, isEmpty, groupsToProcess.allGroups(),
                            coreBundle, redactionIssues)
                            .doOnSuccess(__ -> logger.debug("Batch finished extraction {}", batchId))
                            .then(writeConsentAudit(jobId.toString(), batchId, batch.diagnostics().consentAudit()))
                            .subscribeOn(Schedulers.boundedElastic())
                            .then(Mono.fromSupplier(() -> new BatchResult(
                                    jobId,
                                    batchId,
                                    batchState.finishNow(isEmpty ? WorkUnitStatus.SKIPPED : WorkUnitStatus.FINISHED),
                                    Optional.of(coreBundle),
                                    Optional.of(batch.diagnostics().setFinalPatientCount(patientBatch.bundles().size())),
                                    redactionIssues.toIssues()
                            )));
                });
    }

    /**
     * Copies, redacts and writes the patients of a batch one after the other, so that only one patient's transformed
     * resources are held at a time. The loaded resources of a patient are released as soon as they are transformed.
     *
     * <p>Blocks while subscribed, so it has to be subscribed on a scheduler that allows blocking.
     *
     * @param jobID           owning job id (directory key)
     * @param batch           batch whose loaded resources are consumed
     * @param isEmpty         whether no patient has resources to extract, in which case no file is written
     * @param groupMap        attribute groups by id
     * @param coreBundle      collects the non-compartment resources of all patients and the batch's core bundle
     * @param redactionIssues collects required elements that redaction left absent or invalid
     * @return completion signal; emits error if writing fails, unless the job was deleted meanwhile
     */
    private Mono<Void> transformAndWriteBatch(String jobID, PatientBatchWithConsent batch, boolean isEmpty,
                                              Map<String, AnnotatedAttributeGroup> groupMap,
                                              ExtractionResourceBundle coreBundle, RedactionIssues redactionIssues) {
        return Mono.<Void>defer(() -> {
            AtomicLong transformNanos = new AtomicLong();
            // sorted in a separate stream, because a sorted stream transforms all patients on the first pull
            List<PatientResourceBundle> patients = batch.bundles().values().stream()
                    .sorted(Comparator.comparing(PatientResourceBundle::patientId))
                    .toList();
            Stream<ExtractionResourceBundle> transformed = patients.stream()
                    .map(patient -> {
                        long start = System.nanoTime();
                        ExtractionResourceBundle bundle = transformPatient(patient, batch.diagnostics(), groupMap, redactionIssues);
                        transformNanos.addAndGet(System.nanoTime() - start);
                        batchToCoreWriter.mergePatientBundle(coreBundle, bundle);
                        return bundle;
                    });
            try {
                if (isEmpty) {
                    transformed.forEach(__ -> logger.trace("Nothing to write for empty batch {}", batch.id()));
                } else {
                    resultFileManager.saveBatchToNDJSON(jobID, batch.id(), transformed);
                }
            } catch (IOException e) {
                return Mono.error(e);
            }
            batchToCoreWriter.mergeSourceCoreBundle(coreBundle, ExtractionResourceBundle.of(batch.coreBundle()));
            batch.diagnostics().batchDetails().nanosElapsed().put(PipelineStage.COPY_REDACT, transformNanos.get());
            return Mono.empty();
        }).onErrorResume(IOException.class, e -> dropIfJobDeleted(jobID, e, "result of batch " + batch.id()));
    }

    private ExtractionResourceBundle transformPatient(PatientResourceBundle patient, BatchDiagnostics diagnostics,
                                                      Map<String, AnnotatedAttributeGroup> groupMap,
                                                      RedactionIssues redactionIssues) {
        ExtractionResourceBundle transformed = batchCopierRedacter.transformBundle(ExtractionResourceBundle.of(patient),
                groupMap, diagnostics.batchExclusions(), patient.patientId(), redactionIssues);
        // the batch stays referenced until the pipeline completes, so dropping the patient would not free its resources
        patient.bundle().cache().clear();
        patient.bundle().classifications().clear();
        // Non-compartment resources are handed off to processCore() via the core bundle and counted there instead,
        // to avoid counting them twice.
        recordResourceInclusions(diagnostics, transformed.resourceInclusionCounts(compartmentManager::isInCompartment));
        return transformed;
    }

    /**
     * Processes the job's core (non-batch) resources and persists the resulting core bundle.
     *
     * @param job                   job to process
     * @param preComputedCoreBundle already available core bundle content to merge in
     * @return mono emitting the {@link CoreResult} (skipped if empty, finished otherwise),
     * or error on failure
     */
    public Mono<CoreResult> processCore(Job job, ExtractionResourceBundle preComputedCoreBundle) {
        AnnotatedCrtdl crtdl = job.parameters().crtdl();
        GroupsToProcess groupsToProcess = processedGroupFactory.create(crtdl);

        BatchDiagnostics diagnostics = BatchDiagnostics.empty();
        RedactionIssues redactionIssues = new RedactionIssues();

        return executeAndMeasureAsync(PipelineStage.DIRECT_LOAD, diagnostics, () ->
                directResourceLoader.processCoreAttributeGroups(
                        groupsToProcess.directNoPatientGroups(),
                        groupsToProcess.allGroups(),
                        new ResourceBundle(),
                        diagnostics.batchExclusions()
                ))
                .flatMap(cb -> executeAndMeasureAsync(PipelineStage.REFERENCE_RESOLVE, diagnostics, () ->
                        referenceResolver.resolveCoreBundle(cb, groupsToProcess.allGroups(), diagnostics.batchExclusions())))
                .flatMap(cb -> {
                    logger.debug("Running final cascading delete on core bundle");
                    Set<ResourceGroup> newlyInvalidatedGroups = executeAndMeasure(PipelineStage.CASCADING_DELETE, diagnostics,
                            () -> cascadingDelete.handleBundle(cb, groupsToProcess.allGroups()));
                    newlyInvalidatedGroups.forEach(group -> diagnostics.batchExclusions()
                            .addCascadingDeleteExclusionCore(group.groupId(), group.resourceId().toRelativeUrl()));
                    try {
                        postCascadeMustHaveChecker.validate(cb, groupsToProcess.directNoPatientGroups());
                        return Mono.just(cb);
                    } catch (MustHaveViolatedException e) {
                        return Mono.error(e);
                    }
                })
                .map(ExtractionResourceBundle::of)
                .flatMap(cb -> {
                    ExtractionResourceBundle merged = cb.merge(preComputedCoreBundle);

                    List<Map<String, Set<String>>> missingChunks =
                            dataStore.groupReferencesByTypeInChunks(merged.missingCacheEntries());

                    return Flux.fromIterable(missingChunks)
                            .map(DataStoreHelper::createBatchBundleForReferences)
                            .concatMap(dataStore::executeBundle)
                            .flatMapIterable(list -> list)
                            .doOnNext(merged::put)
                            .then(Mono.just(merged));
                })
                .flatMap(cb -> {
                    ExtractionResourceBundle transformed = executeAndMeasure(PipelineStage.COPY_REDACT, diagnostics, () ->
                                    batchCopierRedacter.transformBundle(cb, groupsToProcess.allGroups(), diagnostics.batchExclusions(), redactionIssues));
                    recordResourceInclusions(diagnostics, transformed.resourceInclusionCounts());

                    if (transformed.isEmpty()) {
                        return Mono.just(new CoreResult(job.id(), redactionIssues.toIssues(), WorkUnitStatus.SKIPPED,
                                Optional.of(diagnostics)));
                    }

                    return writeBundle(job.id().toString(), transformed)
                            .thenReturn(new CoreResult(job.id(), redactionIssues.toIssues(), WorkUnitStatus.FINISHED,
                                    Optional.of(diagnostics)));
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Persists a batch's consent audit trail as NDJSON, if not empty.
     * <p>
     * Called for both finished and skipped batches, so consent decisions stay traceable even
     * when a batch has no consenting patients.
     *
     * @param jobID        owning job id (directory key)
     * @param batchId      batch id (also used as filename key)
     * @param consentAudit collected consent audit entries for the batch
     * @return completion signal; emits error if writing fails, unless the job was deleted meanwhile
     */
    Mono<Void> writeConsentAudit(String jobID, UUID batchId, ConsentAudit consentAudit) {
        return Mono.<Void>defer(() -> {
            try {
                resultFileManager.saveConsentBatchToNDJSON(jobID, batchId, consentAudit);
                return Mono.empty();
            } catch (IOException e) {
                return Mono.error(e);
            }
        }).onErrorResume(IOException.class, e -> dropIfJobDeleted(jobID, e, "consent audit of batch " + batchId));
    }

    /**
     * Persists the core bundle as NDJSON.
     *
     * @param jobID  owning job id (directory key)
     * @param bundle extracted and transformed core bundle
     * @return completion signal; emits error if writing fails, unless the job was deleted meanwhile
     */
    Mono<Void> writeBundle(String jobID, ExtractionResourceBundle bundle) {
        return Mono.<Void>defer(() -> {
            try {
                resultFileManager.saveCoreBundleToNDJSON(jobID, bundle);
                return Mono.empty();
            } catch (IOException e) {
                return Mono.error(e);
            }
        }).onErrorResume(IOException.class, e -> dropIfJobDeleted(jobID, e, "core result"));
    }

    /**
     * Turns a failed result write into empty completion if the job was deleted while it ran.
     * <p>
     * Deleting a job removes its directory and result files are never written into a recreated one, so a write
     * for a deleted job is expected to fail. Errors for jobs that still exist are propagated unchanged.
     *
     * @param jobID owning job id
     * @param error the write failure
     * @param what  what was being written, for the log message
     * @return empty completion for a deleted job, otherwise the original error
     */
    private Mono<Void> dropIfJobDeleted(String jobID, IOException error, String what) {
        if (persistence.getJob(UUID.fromString(jobID)).isPresent()) {
            return Mono.error(error);
        }
        logger.debug("Job {} was deleted, dropping {}", jobID, what);
        return Mono.empty();
    }

    private PatientBatchWithConsent filterPostCascadeMustHaveViolations(
            PatientBatchWithConsent batch,
            List<AnnotatedAttributeGroup> directPatientGroups
    ) {
        Set<String> survivingPatientIds = batch.bundles().entrySet().stream()
                .filter(entry -> {
                    Optional<String> missingGroup =
                            postCascadeMustHaveChecker.firstMissingGroup(entry.getValue().bundle(), directPatientGroups);
                    missingGroup.ifPresent(groupId -> batch.batchExclusions().addPatientExclusion(
                            new PatientExclusionEvent(PatientExclusionStage.CASCADING_DELETE, entry.getKey(), groupId,
                                    PatientExclusionReason.CASCADING_DELETE, "")));
                    return missingGroup.isEmpty();
                })
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());

        return batch.keep(survivingPatientIds);
    }
}
