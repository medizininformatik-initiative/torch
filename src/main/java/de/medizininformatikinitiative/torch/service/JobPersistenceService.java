package de.medizininformatikinitiative.torch.service;

import ca.uhn.fhir.context.FhirContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opencsv.exceptions.CsvValidationException;
import de.medizininformatikinitiative.torch.diagnostics.BatchDiagnostics;
import de.medizininformatikinitiative.torch.diagnostics.ConsentAudit;
import de.medizininformatikinitiative.torch.diagnostics.DiagnosticsStore;
import de.medizininformatikinitiative.torch.diagnostics.JobDiagnosticSummary;
import de.medizininformatikinitiative.torch.diagnostics.PipelineStage;
import de.medizininformatikinitiative.torch.exceptions.JobNotFoundException;
import de.medizininformatikinitiative.torch.exceptions.StateConflictException;
import de.medizininformatikinitiative.torch.exceptions.VersionConflictException;
import de.medizininformatikinitiative.torch.jobhandling.BatchState;
import de.medizininformatikinitiative.torch.jobhandling.FileIo;
import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobParameters;
import de.medizininformatikinitiative.torch.jobhandling.JobPriority;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.failure.Issue;
import de.medizininformatikinitiative.torch.jobhandling.failure.RetryabilityUtil;
import de.medizininformatikinitiative.torch.jobhandling.failure.Severity;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.CoreResult;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionPatientBatch;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import de.medizininformatikinitiative.torch.model.extraction.ResourceExtractionInfo;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.management.ResourceBundle;
import de.medizininformatikinitiative.torch.util.ResultFileManager;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import jakarta.annotation.PostConstruct;
import org.hl7.fhir.r4.model.Bundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static de.medizininformatikinitiative.torch.jobhandling.failure.Issue.merge;
import static java.util.Objects.requireNonNull;

@Service
public class JobPersistenceService {

    private static final Logger logger = LoggerFactory.getLogger(JobPersistenceService.class);

    private static final String JOB_FILE_NAME = "job.json";
    private static final String BATCH_DIR_NAME = "batches";
    private static final String CORE_DIR_NAME = "core_batches";

    private final FileIo io;
    private final ObjectMapper mapper;
    private final Path baseDir;
    private final Map<UUID, Job> jobRegistry = new ConcurrentHashMap<>();
    private final int batchSize;

    private final DiagnosticsStore diagnosticsStore;
    private final MultiGauge jobDurationGauge;
    private final ResultFileManager resultFileManager;
    private final FhirContext fhirContext;

    public JobPersistenceService(
            FileIo io,
            ObjectMapper mapper,
            @Value("${torch.results.dir}") String dir,
            @Value("${torch.batchsize}") int batchSize,
            DiagnosticsStore diagnosticsStore,
            MeterRegistry meterRegistry,
            ResultFileManager resultFileManager,
            FhirContext fhirContext
    ) {
        this.io = requireNonNull(io);
        this.mapper = requireNonNull(mapper);
        this.diagnosticsStore = requireNonNull(diagnosticsStore);
        this.baseDir = Paths.get(dir).toAbsolutePath();
        this.batchSize = batchSize;
        this.jobDurationGauge = MultiGauge.builder("jobs.completed.durations").register(meterRegistry);
        this.resultFileManager = resultFileManager;
        this.fhirContext = fhirContext;
        initStatusGauges(meterRegistry);
    }

    // TEST-ONLY. Package-private on purpose.
    void putJobForTest(Job job) {
        jobRegistry.put(job.id(), job);
    }


    /**
     * Initializes the persistence layer and in-memory registry.
     *
     * <p>Ensures {@code baseDir} exists, loads jobs from disk
     * persists reconciled state, and registers jobs in memory.</p>
     *
     * @throws IOException if base directory creation or listing fails
     */
    @PostConstruct
    public void init() throws IOException {
        if (!io.exists(baseDir)) {
            io.createDirectories(baseDir);
        }

        for (Job loaded : loadAllJobs()) {
            if (loaded.status() == JobStatus.DELETED) {
                continue;
            }

            Job reconciled = loaded.status().isFinal()
                    ? loaded
                    : rollbackJob(loaded);

            try {
                saveJob(reconciled);
                jobRegistry.put(reconciled.id(), reconciled);
            } catch (IOException e) {
                logger.warn("Skip loading job {} because persisting reconciled state failed: {}",
                        reconciled.id(), e.getMessage(), e);
            }
        }

        logger.info("Loaded {} jobs from {}", jobRegistry.size(), baseDir);
    }

    /**
     * Initializes gauges that provide job status counts to Prometheus.
     *
     * @param meterRegistry the micrometer registry to register the gauges to
     */
    private void initStatusGauges(MeterRegistry meterRegistry) {
        for (JobStatus status : JobStatus.values()) {
            Gauge.builder("jobs.status.count", () ->
                            jobRegistry.values().stream().filter(job -> job.status().equals(status)).count())
                    .tag("status", status.name())
                    .register(meterRegistry);
        }
    }


    @Scheduled(fixedRateString="${torch.micrometer.schedule:1000}")
    protected void updateDurationGauge() {
        jobDurationGauge.register(jobRegistry.values().stream().filter(job -> job.finishedAt().isPresent())
                .map(job -> MultiGauge.Row.of(
                        Tags.of("id", job.id().toString(), "status", job.status().toString()),
                        () -> Duration.between(job.startedAt(), job.finishedAt().get()).toMillis())).collect(Collectors.toList()), true);
    }
    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Creates a new job and persists its initial state.
     *
     * @param crtdl      annotated CRTDL
     * @param patientIds initial cohort patient ids
     * @return created job id
     * @throws IOException if persistence fails
     */
    public UUID createJob(AnnotatedCrtdl crtdl, List<String> patientIds, String kickOffUrl) throws IOException {
        return createJob(crtdl, patientIds, false, kickOffUrl);
    }

    /**
     * Creates a new job and persists its initial state.
     *
     * @param crtdl              annotated CRTDL
     * @param patientIds         initial cohort patient ids
     * @param consentDiagnostics whether the opt-in raw-provisions/final-periods/consent-considered-resources
     *                           diagnostics are recorded for this job's batches
     * @return created job id
     * @throws IOException if persistence fails
     */
    public UUID createJob(AnnotatedCrtdl crtdl, List<String> patientIds, boolean consentDiagnostics, String kickOffUrl) throws IOException {
        UUID jobId = UUID.randomUUID();
        Job initial = Job.init(jobId, new JobParameters(crtdl, patientIds, kickOffUrl, consentDiagnostics));
        initJob(initial);
        return jobId;
    }

    /**
     * Returns the in-memory job state (if present).
     *
     * @param jobId job id
     * @return optional job
     */
    public Optional<Job> getJob(UUID jobId) {
        return Optional.ofNullable(jobRegistry.get(jobId));
    }


    /**
     * Marks a job as deleted to be removed from the registry by GC.
     *
     * <p>The {@link JobStatus#DELETED} marker is written to disk before the job is removed
     * from the in-memory registry. This ensures that a concurrent job update cannot resurrect
     * the job after deletion, and that the job is not reloaded on the next TORCH startup even
     * if the GC sweep has not yet run. The actual removal of the job directory is handled
     * asynchronously by {@link #gcDeletedJobs()}.</p>
     *
     * @param jobId job id
     * @throws JobNotFoundException if Job is unknown to the registry
     */
    public void deleteJob(UUID jobId) throws JobNotFoundException {
        Job deleted = updateJobAndReturn(jobId, job -> {
            Job d = deleteJob(job);
            return new JobAndResult<>(d, d);
        });
        if (deleted == null) throw new JobNotFoundException(jobId);
        logger.info("Marked job {} as deleted – directory will be removed by GC", jobId);
    }

    /**
     * Removes directories of deleted jobs from disk.
     *
     * <p>Runs on a fixed delay. Directories of jobs marked {@link JobStatus#DELETED}
     * are removed; failures are logged and retried on the next sweep.</p>
     */
    @Scheduled(fixedDelayString = "${torch.gc.job-deletion-delay-ms:86400000}")
    void gcDeletedJobs() {
        List<Job> jobs;
        try {
            jobs = loadAllJobs();
        } catch (IOException e) {
            logger.warn("GC: failed to list job directories: {}", e.getMessage(), e);
            return;
        }
        for (Job job : jobs) {
            if (job.status() == JobStatus.DELETED) {
                try {
                    io.deleteDir(jobDir(job.id()));
                    logger.info("GC: removed job directory from file system {}", job.id());
                    jobRegistry.remove(job.id());
                } catch (IOException e) {
                    logger.warn("GC: failed to delete job directory {}: {}", job.id(), e.getMessage(), e);
                }
            }
        }
    }

    /**
     * Pauses a job.
     *
     * <p>If the job is already in a final state, the request has no effect.</p>
     *
     * @param jobId job id
     * @return result containing the updated job and previous status
     * @throws JobNotFoundException if Job is unknown to the registry
     */
    public Job pauseJob(UUID jobId) throws JobNotFoundException {
        Job result = updateJobAndReturn(jobId, job -> {
            Job r = pauseJob(job);
            return new JobAndResult<>(r, r);
        });
        if (result == null) throw new JobNotFoundException(jobId);
        return result;
    }

    /**
     * Cancels a job.
     *
     * <p>If the job is already in a final state, the request has no effect.</p>
     *
     * @param jobId job id
     * @return result containing the updated job and previous status
     * @throws JobNotFoundException if Job is unknown to the registry
     */
    public Job cancelJob(UUID jobId) throws JobNotFoundException {
        Job result = updateJobAndReturn(jobId, job -> {
            Job r = cancelJob(job);
            return new JobAndResult<>(r, r);
        });
        if (result == null) throw new JobNotFoundException(jobId);
        return result;
    }

    /**
     * Resumes a job.
     *
     * <p>If the job is not in a resumable state, the request has no effect.</p>
     *
     * @param jobId job id
     * @return result containing the updated job and previous status
     * @throws JobNotFoundException if Job is unknown to the registry
     */
    public Job resumeJob(UUID jobId) throws JobNotFoundException {
        Job result = updateJobAndReturn(jobId, job -> {
            Job r = resumeJob(job);
            return new JobAndResult<>(r, r);
        });
        if (result == null) throw new JobNotFoundException(jobId);
        return result;
    }

    /**
     * Resumes a frozen job.
     * <p>
     * If the status is {@link JobStatus#PAUSED}, the next runnable status is inferred from the
     * current substates. If the status is {@link JobStatus#TEMP_FAILED}, this delegates to
     * {@link #rollbackJob(Job job)}.
     * <p>
     * Otherwise, this is a no-op.
     *
     * @return a resumed job if the current status supports resuming, otherwise {@code this}
     * @throws StateConflictException on final states
     */
    public Job resumeJob(Job job) {
        return switch (job.status()) {
            case PAUSED -> job.withStatus(inferRunnableStatusFromSubstates(job));
            case TEMP_FAILED -> rollbackJob(job);
            case PENDING, RUNNING_GET_COHORT, RUNNING_PROCESS_BATCH, RUNNING_PROCESS_CORE -> job;
            default -> throw new StateConflictException("Final state " + job.status().display() + " cannot be resumed");
        };
    }

    /**
     * Infers which runnable status the job should be in based purely on substates.
     * Order: cohort -> batches -> core.
     */
    public JobStatus inferRunnableStatusFromSubstates(Job job) {
        // any permanent failure => failed
        if (job.cohortState().status().isTerminalFailure()) return JobStatus.FAILED;
        if (job.coreState().status().isTerminalFailure()) return JobStatus.FAILED;
        if (job.batchStates().values().stream().anyMatch(bs -> bs.status().isTerminalFailure())) return JobStatus.FAILED;

        // cohort not done => PENDING
        if (!job.cohortState().status().isDone()) return JobStatus.PENDING;

        // batches not all done => process batches
        boolean batchesRemain = job.batchStates().values().stream().anyMatch(bs -> !bs.status().isDone());
        if (batchesRemain) return JobStatus.RUNNING_PROCESS_BATCH;

        // core not done => process core
        if (!job.coreState().status().isDone()) return JobStatus.RUNNING_PROCESS_CORE;

        return JobStatus.COMPLETED;
    }

    /**
     * Changes the priority of a job.
     *
     * <p>The {@code expectedVersion} is used for optimistic concurrency: if the job's
     * current version differs, a {@link VersionConflictException} is thrown.</p>
     *
     * @param jobId           job id
     * @param priority        the new priority
     * @param expectedVersion version the caller last observed
     * @return the updated job
     * @throws JobNotFoundException     if the job is unknown to the registry
     * @throws VersionConflictException if the current version does not match {@code expectedVersion}
     */
    public Job changePriority(UUID jobId, JobPriority priority, long expectedVersion) throws JobNotFoundException {
        Job result = updateJobAndReturn(jobId, job -> {
            if (job.version() != expectedVersion) {
                throw new VersionConflictException(jobId, expectedVersion, job.version());
            }
            Job updated = job.withPriority(priority);
            return new JobAndResult<>(updated, updated);
        });
        if (result == null) throw new JobNotFoundException(jobId);
        return result;
    }

    /**
     * Returns all jobs matching the given filters.
     *
     * <p>Both filters are optional: an empty {@code ids} set means "any id";
     * an empty {@code statuses} set means "any status".</p>
     *
     * @param ids      job IDs to include (empty = all)
     * @param statuses job statuses to include (empty = all)
     * @return matching jobs, ordered by start time descending
     */
    public List<Job> findJobs(Set<UUID> ids, Set<JobStatus> statuses) {
        return jobRegistry.values().stream()
                .filter(job -> job.status() != JobStatus.DELETED)
                .filter(job -> ids.isEmpty() || ids.contains(job.id()))
                .filter(job -> statuses.isEmpty() || statuses.contains(job.status()))
                .sorted(Comparator.comparing(Job::startedAt).reversed())
                .toList();
    }

    /**
     * Selects the next schedulable work unit across all non-final jobs.
     *
     * @return optional work unit
     */
    /*public Optional<WorkUnit> selectNextWorkUnit() {
        return jobRegistry.values().stream()
                .filter(job -> !job.status().isFinal())
                .sorted(Comparator
                        .comparing(Job::priority).reversed()
                        .thenComparing(Job::startedAt, Comparator.reverseOrder()))
                .flatMap(job -> selectNextInternal(job.id()).stream())
                .findFirst(); // TODO filter empty -> if high priority job has now WU, get WU of lower priority job
    }
*/
    /**
     * Attempts to claim a batch by transitioning INIT -> IN_PROGRESS.
     *
     * @param jobId   job id
     * @param batchId batch id
     * @return true if claimed; false otherwise
     */
    public boolean tryStartBatch(UUID jobId, UUID batchId) {
        return Boolean.TRUE.equals(updateJobAndReturn(jobId, job -> {
            BatchState bs = job.batchStates().get(batchId);
            if (bs == null) {
                throw new IllegalStateException("Missing batch " + batchId);
            }
            if (bs.status() != WorkUnitStatus.INIT) {
                return new JobAndResult<>(job, false);
            }
            return new JobAndResult<>(job.withBatchState(bs.startNow()), true);
        }));
    }

    /**
     * Loads a persisted patient batch from disk.
     *
     * @param jobId   owning job id
     * @param batchId batch id
     * @return loaded patient batch
     * @throws IOException if missing or unreadable
     */
    public PatientBatch loadBatch(UUID jobId, UUID batchId) throws IOException {
        Path file = batchDir(jobId).resolve(batchId + ".ndjson");
        if (!io.exists(file)) {
            throw new IOException("Batch file missing: " + file);
        }
        try (Stream<String> lines = io.lines(file)) {
            return new PatientBatch(lines.toList(), batchId).withConsentDiagnosticsEnabled(consentDiagnosticsEnabled(jobId));
        }
    }

    private boolean consentDiagnosticsEnabled(UUID jobId) {
        return Optional.ofNullable(jobRegistry.get(jobId))
                .map(job -> job.parameters().consentDiagnostics())
                .orElse(false);
    }

    /**
     * Persists a patient batch as NDJSON (one patient id per line).
     *
     * @param batch patient batch
     * @param jobId owning job id
     * @throws IOException if persistence fails
     */
    public void persistCohortIds(List<String> patientIds, UUID batchId, UUID jobId) {
        try {
            ensureDirectoryStructure(jobId);

            Path file = batchDir(jobId).resolve(batchId + ".ndjson");
            Path tmp = file.resolveSibling(batchId + ".tmp");

            try (BufferedWriter writer = io.newBufferedWriter(tmp)) {
                for (String id : patientIds) {
                    writer.write(id);
                    writer.newLine();
                }
            }

            io.atomicMove(tmp, file);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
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
     * @return completion signal; emits error if writing fails
     */
    public Mono<Void> writeConsentAudit(String jobID, UUID batchId, ConsentAudit consentAudit) {
        return Mono.defer(() -> {
            try {
                resultFileManager.saveConsentBatchToNDJSON(jobID, batchId, consentAudit);
                return Mono.empty();
            } catch (IOException e) {
                return Mono.error(e);
            }
        });
    }

    /**
     * Persists the core bundle as NDJSON.
     *
     * @param jobID  owning job id (directory key)
     * @param bundle extracted and transformed core bundle
     * @return completion signal; emits error if writing fails
     */
    public Mono<Void> writeBundle(String jobID, ExtractionResourceBundle bundle) {
        return Mono.defer(() -> {
            try {
                resultFileManager.saveCoreBundleToNDJSON(jobID, bundle);
                return Mono.empty();
            } catch (IOException e) {
                return Mono.error(e);
            }
        });
    }

    /**
     * Persists a single batch as NDJSON.
     *
     * @param jobID owning job id (directory key)
     * @param batch extracted batch content
     * @return completion signal; emits error if writing fails
     */
    private Mono<Void> writeBatch(String jobID, ExtractionPatientBatch batch) {
        return Mono.defer(() -> {
            try {
                resultFileManager.saveBatchToNDJSON(jobID, batch);
                return Mono.empty();
            } catch (IOException e) {
                return Mono.error(e);
            }
        });
    }

    /**
     * Applies cohort success: persists batches, job-wide cohort query timing and advances job state.
     *
     * @param jobId                    job id
     * @param ids                      cohort ids
     * @param queryDurationNanos       elapsed time of the cohort query, empty if patient IDs were given directly
     */
    public void onCohortSuccess(UUID jobId, List<String> ids, Optional<Long> queryDurationNanos) {
        boolean consentDiagnostics = consentDiagnosticsEnabled(jobId);
        List<PatientBatch> batches = PatientBatch.of(ids).split(batchSize).stream()
                .map(b -> b.withConsentDiagnosticsEnabled(consentDiagnostics))
                .toList();

        updateJobAndReturn(jobId, job -> {
            Map<UUID, BatchState> stateMap = new HashMap<>();
            for (PatientBatch b : batches) {
                //persistCohortIds(b, jobId);
                stateMap.put(b.batchId(), new BatchState(b.batchId(), WorkUnitState.initNow()));
            }

            if (queryDurationNanos.isPresent()) {
                BatchDiagnostics diagnostics = BatchDiagnostics.empty();
                diagnostics.batchDetails().nanosElapsed().put(PipelineStage.COHORT_QUERY, queryDurationNanos.get());
                diagnosticsStore.writeDiagnostics(diagnostics, jobDir(jobId), "cohort");
            }

            if (job.status() != JobStatus.RUNNING_GET_COHORT) {
                return new JobAndResult<>(job, null);
            }
            Job updated = job.initBatches(stateMap, ids.size());

            if (ids.isEmpty()) {
                updated = updated.withStatus(JobStatus.RUNNING_PROCESS_CORE)
                        .withIssuesAdded(List.of(new Issue(
                                Severity.WARNING,
                                "Empty cohort",
                                "Cohort size = 0. Skipping patient batches and continuing with core processing."
                        )));
            } else {
                updated = updated.withStatus(JobStatus.RUNNING_PROCESS_BATCH);
            }

            return new JobAndResult<>(updated, null);
        });
    }

    public void persistCohortTimeMeasurement(Optional<Long> queryDurationNanos, UUID jobId)  {
        queryDurationNanos.ifPresent(duration -> {
            BatchDiagnostics diagnostics = BatchDiagnostics.empty();
            diagnostics.batchDetails().nanosElapsed().put(PipelineStage.COHORT_QUERY, duration);
            // TODO create issue to not do this with the diagnostics store/ at least not this way
            try {
                diagnosticsStore.writeDiagnostics(diagnostics, jobDir(jobId), "cohort");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });


    }

    /**
     * Applies cohort error transition.
     *
     * @param jobId  job id
     * @param issues issues to attach
     * @param e      cause
     */
    public void onCohortError(UUID jobId, List<Issue> issues, Exception e) {
        updateJobAndReturn(jobId, job -> {
            if (job.status() != JobStatus.RUNNING_GET_COHORT) {
                return new JobAndResult<>(job, null);
            }
            boolean retryable = RetryabilityUtil.isRetryable(e);
            WorkUnitState out = job.cohortState().onFailure(retryable);
            Job updated = job.withCohortState(out)
                    .withIssuesAdded(merge(issues, List.of(Issue.fromException(
                            retryable ? Severity.WARNING : Severity.ERROR,
                            "Cohort query failed: " + e.getMessage(),
                            e
                    ))));
            if (retryable)
                updated = updated.withStatus(JobStatus.TEMP_FAILED);
            else
                updated = updated.withStatus(JobStatus.FAILED);


            return new JobAndResult<>(updated, null);
        });
    }

    public void persistBatchResult(BatchResult result) throws IOException {
        UUID jobId = result.jobId();
        if (result.resultCoreBundle().isPresent()) {
            saveCoreBatch(jobId, result.batchState().batchId(), result.resultCoreBundle().get());
        }

        writeBatch(jobId.toString(), result.patientBatch())
                .then(writeConsentAudit(jobId.toString(), result.batchId(), result.consentAudit()))
                .block();

        result.batchDiagnostics().ifPresent(diag -> {
            try {
                diagnosticsStore.writeDiagnostics(diag, jobDir(jobId), result.batchId().toString());
            } catch (IOException e) {
                logger.warn("Failed to save batch diagnostics for batch {}: {}",
                        result.batchId(), e.getMessage(), e);
            }
        });
    }


    /**
     * Applies batch success transition and persists the core-batch part and diagnostics.
     *
     * @param result batch result
     */
    public void onBatchProcessingSuccess(BatchResult result) {
        UUID jobId = result.jobId();

        updateJobAndReturn(jobId, job -> {
            if (result.resultCoreBundle().isPresent()) {
                saveCoreBatch(jobId, result.batchState().batchId(), result.resultCoreBundle().get());
            }

            result.batchDiagnostics().ifPresent(diag -> {
                try {
                    diagnosticsStore.writeDiagnostics(diag, jobDir(jobId), result.batchId().toString());
                } catch (IOException e) {
                    logger.warn("Failed to save batch diagnostics for batch {}: {}",
                            result.batchId(), e.getMessage(), e);
                }
            });


            if (job.status() != JobStatus.RUNNING_PROCESS_BATCH && !job.isPausedWithBatchInFlight(result.batchId())) {
                return new JobAndResult<>(job, null);
            }
            Job updated = job.withBatchState(result.batchState())
                    .withIssuesAdded(result.issues());

            if (job.allBatchesDone(updated.batchStates())) {
                Job withCore = updated.withCoreState(WorkUnitState.initNow());
                updated =  job.status() == JobStatus.PAUSED ? withCore : withCore.withStatus(JobStatus.RUNNING_PROCESS_CORE);
            }

            return new JobAndResult<>(updated, null);
        });
    }

    /**
     * Applies batch error transition.
     *
     * @param jobId   job id
     * @param batchId batch id
     * @param issues  issues to attach
     * @param e       cause
     */
    public void onBatchError(UUID jobId, UUID batchId, List<Issue> issues, Throwable e) {
        updateJobAndReturn(jobId, job -> {
            if (job.status() != JobStatus.RUNNING_PROCESS_BATCH && !job.isPausedWithBatchInFlight(batchId)) {
                return new JobAndResult<>(job, null);
            }
            boolean retryable = RetryabilityUtil.isRetryable(e);
            Job updated = job.withIssuesAdded(merge(issues, List.of(Issue.fromException(
                    retryable ? Severity.WARNING : Severity.ERROR,
                    "Batch " + batchId + " failed: " + e.getMessage(),
                    e
            ))));

            BatchState bs = updated.batchStates().get(batchId);
            if (bs == null) {
                Issue issue = Issue.fromException(
                        Severity.ERROR,
                        "Missing batch " + batchId + " in job " +job.id(),
                        e
                );
                updated = updated.withIssuesAdded(List.of(issue))
                        .withStatus(JobStatus.FAILED);
                new JobAndResult<>(updated, null);
            }

            BatchState out = bs.onFailure(retryable);

            Job withBatch = updated.withBatchState(out);
            if (!retryable) {
                updated = withBatch.withStatus(JobStatus.FAILED);
            } else {
                updated = withBatch.withStatus(JobStatus.TEMP_FAILED);
            }

            return new JobAndResult<>(updated, null);
        });
    }

    public void persistCoreResult(CoreResult result) {
        // TODO also persist core bundle? (remove from ExtractDataService?)
        result.diagnostics().ifPresent(diag -> {
            try {
                diagnosticsStore.writeDiagnostics(diag, jobDir(result.jobId()), "core");
            } catch (IOException e) {
                logger.warn("Failed to save core diagnostics for job {}: {}",
                        result.jobId(), e.getMessage(), e);
            }
        });
    }

    /**
     * Applies core success transition and builds the job-level diagnostics summary.
     *
     * @param result core result
     */
    public void onCoreSuccess(CoreResult result) {
        updateJobAndReturn(result.jobId(), job -> {
            result.diagnostics().ifPresent(diag -> {
                try {
                    diagnosticsStore.writeDiagnostics(diag, jobDir(job.id()), "core");
                } catch (IOException e) {
                    logger.warn("Failed to save core diagnostics for job {}: {}",
                            result.jobId(), e.getMessage(), e);
                }
            });

            Job updated;
            if (job.status() != JobStatus.RUNNING_PROCESS_CORE && !job.isPausedWithCoreInFlight()) {
                updated = job;
            } else {
                updated = job.withStatus(JobStatus.COMPLETED)
                        .withIssuesAdded(result.issues())
                        .withCoreState(job.coreState().finishNow(result.status()));
            }


            if (updated.status() == JobStatus.COMPLETED) {
                try {
                    JobDiagnosticSummary summary = buildAndSaveDiagnosticsSummary(result.jobId());
                    Optional<String> mismatch = summary.verifyPatientCounts();
                    if (mismatch.isPresent()) {
                        logger.warn("Job {} diagnostics inconsistency: {}", result.jobId(), mismatch.get());
                        updated = updated.withIssuesAdded(List.of(Issue.simple(Severity.WARNING, mismatch.get())));
                    }
                } catch (IOException | CsvValidationException e) {
                    logger.warn("Failed to build job diagnostics summary for job {}: {}",
                            result.jobId(), e.getMessage(), e);
                }
            }
            return new JobAndResult<>(updated, null);
        });
    }

    /**
     * Applies core error transition.
     *
     * @param jobId  job id
     * @param issues issues to attach
     * @param e      cause
     */
    public void onCoreError(UUID jobId, List<Issue> issues, Throwable e) {
        updateJobAndReturn(jobId, job -> {
            if (job.status() != JobStatus.RUNNING_PROCESS_CORE && !job.isPausedWithCoreInFlight()) {
                return new JobAndResult<>(job, null);
            }
            boolean retryable = RetryabilityUtil.isRetryable(e);

            WorkUnitState out = job.coreState().onFailure(retryable);

            List<Issue> mergedIssues = merge(
                    issues,
                    List.of(Issue.fromException(
                            retryable ? Severity.WARNING : Severity.ERROR,
                            "CoreState failed: " + e.getMessage(),
                            e
                    ))
            );

            Job updated = job.withCoreState(out).withIssuesAdded(mergedIssues);

            if (!retryable) {
                updated = updated.withStatus(JobStatus.FAILED);
            } else {
                updated = updated.withStatus(JobStatus.TEMP_FAILED);
            }

            return new JobAndResult<>(updated, null);
        });
    }

    /**
     * Applies orchestration/persistence error transition.
     *
     * @param jobId  job id
     * @param issues issues to attach
     * @param t      cause
     */
    public void onJobError(UUID jobId, List<Issue> issues, Throwable t) {
        updateJobAndReturn(jobId, job -> new JobAndResult<>(job.onJobError(t, issues), null));
    }

    /**
     * Attempts to mark core processing INIT -> IN_PROGRESS.
     *
     * @param jobId job id
     * @return true if claimed; false otherwise
     */
    public boolean tryMarkCoreInProgress(UUID jobId) {
        return Boolean.TRUE.equals(updateJobAndReturn(jobId, job -> {
            if (job.coreState().status() != WorkUnitStatus.INIT) {
                return new JobAndResult<>(job, false);
            }
            return new JobAndResult<>(job.withCoreState(WorkUnitState.startNow()), true);
        }));
    }

    /**
     * Loads and merges all core-batch parts into a single bundle.
     *
     * @param jobId job id
     * @return merged bundle
     * @throws IOException if loading fails
     */
    public ExtractionResourceBundle loadCoreInfo(UUID jobId) throws IOException {
        List<ExtractionResourceBundle> parts = loadAllCoreBatchParts(jobId);
        ExtractionResourceBundle merged = new ExtractionResourceBundle();
        for (ExtractionResourceBundle part : parts) {
            merged = merged.merge(part);
        }
        return merged;
    }

    /**
     * Persists a core-batch extraction result for a batch.
     *
     * @param jobId   job id
     * @param batchId batch id
     * @param cb      core extraction bundle
     * @throws IOException if persistence fails
     */
    public void saveCoreBatch(UUID jobId, UUID batchId, ExtractionResourceBundle cb) throws IOException {
        ensureDirectoryStructure(jobId);

        Path file = coreBatchDir(jobId).resolve(batchId + ".json");
        Path tmp = file.resolveSibling(batchId + ".json.tmp");

        try (Writer writer = io.newBufferedWriter(tmp)) {
            mapper.writeValue(writer, cb.extractionInfoMap());
        }
        logger.debug("Writing core bundle for job {} to {}", jobId, file);

        /*try (Writer writer = io.newBufferedWriter(tmp)) {
            cb.writeToFhirBundle(fhirContext, writer, jobId.toString());
        };*/

        io.atomicMove(tmp, file);
    }

    public ExtractionResourceBundle loadCoreBatch(UUID jobId, UUID batchId) throws IOException {
        Path file = coreBatchDir(jobId).resolve(batchId + ".json");
        ConcurrentHashMap<ExtractionId, ResourceExtractionInfo> infoMap;
        try (Reader reader = io.newBufferedReader(file)) {
            infoMap =
                    mapper.readValue(reader, new TypeReference<>() {
                    });
        }

        return new ExtractionResourceBundle(infoMap, new ConcurrentHashMap<>());

    }

    // -------------------------------------------------------------------------
    // Atomic update primitive
    // -------------------------------------------------------------------------

    /**
     * Atomically updates a job in the registry and persists {@code job.json}
     * if the job changed by applying the function fn to the job.
     * <p>
     * Package private for testing
     *
     * @param jobId job id
     * @param fn    update function
     * @param <T>   result type
     * @return result or {@code null} if update/persist failed
     */
    <T> T updateJobAndReturn(UUID jobId, JobUpdate<T> fn) {
        requireNonNull(jobId);
        requireNonNull(fn);

        AtomicReference<T> resultRef = new AtomicReference<>();

        jobRegistry.computeIfPresent(jobId, (id, current) -> {
            Job updatedJob;
            try {
                JobAndResult<T> jr = fn.apply(current);
                updatedJob = jr.job();
                resultRef.set(jr.result());
            } catch (IOException e) {
                Issue issue = Issue.fromException(
                        Severity.ERROR,
                        "Job update/persistence failed: " + e.getMessage(),
                        e
                );
                updatedJob = current.onJobError(e, List.of(issue));
            }
            if (current.equals(updatedJob)) {
                return current;
            }
            try {
                Job saved = saveJob(updatedJob.incrementVersion());
                // If the caller set result == job, replace it with the version-incremented saved job
                if (resultRef.get() == updatedJob) {
                    @SuppressWarnings("unchecked")
                    T savedAsT = (T) saved;
                    resultRef.set(savedAsT);
                }
                return saved;
            } catch (IOException e) {
                logger.error("Failed to save job.json for {}: {}", id, e.getMessage(), e);
                return current.onJobError(e, List.of());
            }
        });

        return resultRef.get();
    }

    private void initJob(Job initialJob) throws IOException {
        requireNonNull(initialJob);

        UUID jobId = initialJob.id();
        if (jobRegistry.containsKey(jobId)) {
            throw new IllegalStateException("Job " + jobId + " already exists");
        }

        try {
            ensureDirectoryStructure(jobId);
            saveJob(initialJob);
            jobRegistry.put(jobId, initialJob);
            logger.debug("Initialized new job {}", jobId);
        } catch (IOException e) {
            throw new IOException("Failed to initialize job " + jobId, e);
        }
    }


    public Job saveJob(Job job) throws IOException {
        ensureDirectoryStructure(job.id());
        UUID jobId = job.id();
        Path jobFile = jobDir(jobId).resolve(JOB_FILE_NAME);
        Path jobTmpFile = jobFile.resolveSibling(JOB_FILE_NAME + ".tmp");

        try {
            try (Writer out = io.newBufferedWriter(jobTmpFile)) {
                mapper.writeValue(out, job);
            }
            io.atomicMove(jobTmpFile, jobFile);
            return job;
        } catch (IOException e) {
            throw new IOException(
                    "Failed to initialize job " + jobId,
                    e
            );
        }
    }

    public JobDiagnosticSummary loadJobSummary(UUID jobId) throws IOException {
        return diagnosticsStore.readSummary(jobDir(jobId));
    }

    public JobDiagnosticSummary buildAndSaveDiagnosticsSummary(UUID jobId) throws IOException, CsvValidationException {
        Map<String, BatchDiagnostics> batchDiagnostics = diagnosticsStore.loadAllDiagnostics(jobDir(jobId));
        JobDiagnosticSummary summary = JobDiagnosticSummary.initFromBatches(batchDiagnostics.values().stream().toList());

        diagnosticsStore.writeMergedExclusions(batchDiagnostics, jobDir(jobId));
        diagnosticsStore.writeSummary(summary, jobDir(jobId));

        diagnosticsStore.deleteIntermediateDiagnostics(jobDir(jobId));

        return summary;
    }

    // -------------------------------------------------------------------------
    // Persistence internals
    // -------------------------------------------------------------------------





    /**
     * Rolls back unstable work after restart (or before retry).
     *
     * <p>Rules:
     * <ul>
     *   <li>If job is in {@link JobStatus#RUNNING_GET_COHORT}, it is rolled back to {@link JobStatus#PENDING}
     *       so {@link #selectNextWorkUnit()} re-emits the cohort work unit deterministically.</li>
     *   <li>Any unit substate left in {@link WorkUnitStatus#IN_PROGRESS} is rerolled to {@code INIT}.</li>
     * </ul>
     *
     * @return rolled-back job
     */
    public Job rollbackJob(Job job) {
        if (job.status().isFinal()) return job;

        // 0) stable terminal substates should win (as-is)
        if (job.cohortState().status().isTerminalFailure()) return job.withStatus(JobStatus.FAILED);
        if (job.coreState().status().isTerminalFailure()) return job.withStatus(JobStatus.FAILED);
        if (job.batchStates().values().stream().anyMatch(bs -> bs.status().isTerminalFailure())) {
            return job.withStatus(JobStatus.FAILED);
        }

        Job updated = job;

        // 1) reroll only unstable substates:
        //    - TEMP_FAILED => retry++ and INIT (or FAILED if exhausted)
        //    - IN_PROGRESS (and other "unstable") => INIT (no retry++)
        if (updated.cohortState().status() == WorkUnitStatus.TEMP_FAILED) {
            updated = updated.withCohortState(updated.cohortState().rerollFromTempFailed());
        } else if (updated.cohortState().status().shouldRerollToInit()) {
            updated = updated.withCohortState(WorkUnitState.initNow());
        }

        if (updated.coreState().status() == WorkUnitStatus.TEMP_FAILED) {
            updated = updated.withCoreState(updated.coreState().rerollFromTempFailed());
        } else if (updated.coreState().status().shouldRerollToInit()) {
            updated = updated.withCoreState(WorkUnitState.initNow());
        }

        for (BatchState bs : updated.batchStates().values()) {
            if (bs.status() == WorkUnitStatus.TEMP_FAILED) {
                // requires BatchState.rerollFromTempFailed() (see note below)
                updated = updated.withBatchState(bs.rerollFromTempFailed());
            } else if (bs.status().shouldRerollToInit()) {
                updated = updated.withBatchState(bs.rerollToInit());
            }
        }

        Optional<Job> failed = failIfRetriesExhaustedAfterReroll(updated);
        if (failed.isPresent()) return failed.get();

        // 2) cohort stage always rerolls to PENDING
        if (updated.status() == JobStatus.RUNNING_GET_COHORT) {
            return updated.withStatus(JobStatus.PENDING);
        }

        // 3) TEMP_FAILED resumes into inferred stage (including COMPLETED/FAILED)
        if (updated.status() == JobStatus.TEMP_FAILED) {
            JobStatus inferred = inferRunnableStatusFromSubstates(updated);
            return updated.withStatus(inferred);
        }

        // 4) otherwise keep stage (but substates may now allow reselection)
        return updated;
    }

    /**
     * Fails the job if any work unit transitioned to a terminal failure state
     * as a result of a reroll (i.e. retry exhaustion).
     *
     * <p>This method is intended to be called <em>after</em> rerolling
     * {@link WorkUnitStatus#TEMP_FAILED} units via
     * {@link WorkUnitState#rerollFromTempFailed()}.</p>
     *
     * <p>If at least one substate (cohort, core, or batch) is now in a terminal
     * failure state, the job is escalated to {@link JobStatus#FAILED} and an
     * {@link Issue} is attached explaining that retries were exhausted.</p>
     *
     * <p>If no terminal failures are detected, the job is returned unchanged.</p>
     *
     * @param updated the job state after rerolling unstable substates
     * @return an {@link Optional} containing a failed job if retries were exhausted,
     * or {@link Optional#empty()} if the job may continue
     */
    public Optional<Job> failIfRetriesExhaustedAfterReroll(Job updated) {
        List<String> exhausted = new ArrayList<>();

        if (updated.cohortState().status().isTerminalFailure()) {
            exhausted.add("cohort");
        }
        if (updated.coreState().status().isTerminalFailure()) {
            exhausted.add("core");
        }
        for (BatchState bs : updated.batchStates().values()) {
            if (bs.status().isTerminalFailure()) {
                exhausted.add("batch " + bs.batchId());
            }
        }

        if (exhausted.isEmpty()) {
            return Optional.empty();
        }

        Issue issue = Issue.fromException(
                Severity.ERROR,
                "Retries exhausted after reroll: " + String.join(", ", exhausted),
                null
        );

        return Optional.of(
                updated.withIssuesAdded(List.of(issue))
                        .withStatus(JobStatus.FAILED)
        );
    }

    /**
     * @return a paused job, or {@code this} if the job is already in a final state
     * @throws StateConflictException on final states
     */
    public Job pauseJob(Job job) {
        if (job.status() == JobStatus.PAUSED) {
            return job;
        }
        if (job.status().isFinal()) {
            throw new StateConflictException("Final state " + job.status().display() + " cannot be paused");
        }
        return job.withStatus(JobStatus.PAUSED);
    }

    /**
     * @return a cancelled job, or {@code this} if the job is already in a final state
     * @throws StateConflictException on final states
     */
    public Job cancelJob(Job job) {
        if (job.status() == JobStatus.CANCELLED) {
            return job;
        }
        if (job.status().isFinal()) {
            throw new StateConflictException("Final state " + job.status().display() + " cannot be cancelled");
        }
        return job.withStatus(JobStatus.CANCELLED);
    }

    /**
     * Marks this job as deleted.
     *
     * <p>The actual directory removal is handled asynchronously by a GC process.</p>
     *
     * @return a deleted job
     */
    public Job deleteJob(Job job) {
        return job.withStatus(JobStatus.DELETED);
    }



    private Path jobDir(UUID jobId) {
        return baseDir.resolve(jobId.toString());
    }

    private Optional<Job> loadJobFromDirectory(Path dir) {
        Path jobFile = dir.resolve(JOB_FILE_NAME);
        try (var reader = io.newBufferedReader(jobFile)) {
            return Optional.ofNullable(mapper.readValue(reader, Job.class));
        } catch (IOException e) {
            logger.warn("Skipping job directory {}: failed to read {}", dir, jobFile, e);
            return Optional.empty();
        }
    }

    public List<Job> loadAllJobs() throws IOException {
        if (!io.exists(baseDir)) {
            return List.of();
        }
        try (Stream<Path> files = io.list(baseDir)) {
            return files
                    .filter(io::isDirectory)
                    .map(this::loadJobFromDirectory)
                    .flatMap(Optional::stream)
                    .toList();
        }
    }

    private Path batchDir(UUID jobId) {
        return jobDir(jobId).resolve(BATCH_DIR_NAME);
    }

    private Path coreBatchDir(UUID jobId) {
        return jobDir(jobId).resolve(CORE_DIR_NAME);
    }

    private void ensureDirectoryStructure(UUID jobId) throws IOException {
        io.createDirectories(jobDir(jobId));
        io.createDirectories(batchDir(jobId));
        io.createDirectories(coreBatchDir(jobId));
        diagnosticsStore.ensureDirectoryStructure(jobDir(jobId));
    }

    public boolean jobSummaryExists(UUID jobId) {
        return diagnosticsStore.jobSummaryExists(jobDir(jobId));
    }

    public boolean resourceExclusionsExists(UUID jobId) {
        return diagnosticsStore.resourceExclusionsExists(jobDir(jobId));
    }

    public boolean patientExclusionsExists(UUID jobId) {
        return diagnosticsStore.patientExclusionsExists(jobDir(jobId));
    }

    public boolean rawProvisionsExists(UUID jobId) {
        return diagnosticsStore.rawProvisionsExists(jobDir(jobId));
    }

    public boolean finalPeriodsExists(UUID jobId) {
        return diagnosticsStore.finalPeriodsExists(jobDir(jobId));
    }

    public boolean consentConsideredResourcesExists(UUID jobId) {
        return diagnosticsStore.consentConsideredResourcesExists(jobDir(jobId));
    }

    public boolean consentConflictsExists(UUID jobId) {
        return diagnosticsStore.consentConflictsExists(jobDir(jobId));
    }

    @FunctionalInterface
    interface JobUpdate<T> {
        JobAndResult<T> apply(Job job) throws IOException;
    }

    record JobAndResult<T>(Job job, T result) {
        JobAndResult {
            requireNonNull(job);
        }
    }

    private List<ExtractionResourceBundle> loadAllCoreBatchParts(UUID jobId) throws IOException {
        Path dir = coreBatchDir(jobId);
        if (!io.exists(dir)) return List.of();

        try (Stream<Path> files = io.list(dir)) {
            List<ExtractionResourceBundle> results = new ArrayList<>();
            for (Path path : files.filter(p -> p.toString().endsWith(".json")).toList()) {
                try (var reader = io.newBufferedReader(path)) {
                    Map<ExtractionId, ResourceExtractionInfo> infoMap =
                            mapper.readValue(reader, new TypeReference<>() {
                            });
                    results.add(new ExtractionResourceBundle(
                            new ConcurrentHashMap<>(infoMap),
                            new ConcurrentHashMap<>()
                    ));
                } catch (Exception e) {
                    throw new IOException("Failed to load core batch file: " + path, e);
                }
            }
            return results;
        }
    }
}
