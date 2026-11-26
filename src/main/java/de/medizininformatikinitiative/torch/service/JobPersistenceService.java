package de.medizininformatikinitiative.torch.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opencsv.exceptions.CsvValidationException;
import de.medizininformatikinitiative.torch.diagnostics.BatchDiagnostics;
import de.medizininformatikinitiative.torch.diagnostics.DiagnosticsStore;
import de.medizininformatikinitiative.torch.diagnostics.JobDiagnosticSummary;
import de.medizininformatikinitiative.torch.diagnostics.PipelineStage;
import de.medizininformatikinitiative.torch.exceptions.JobNotFoundException;
import de.medizininformatikinitiative.torch.exceptions.ValidationException;
import de.medizininformatikinitiative.torch.exceptions.VersionConflictException;
import de.medizininformatikinitiative.torch.jobhandling.BatchState;
import de.medizininformatikinitiative.torch.jobhandling.FileIo;
import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobParameters;
import de.medizininformatikinitiative.torch.jobhandling.JobPriority;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.failure.Issue;
import de.medizininformatikinitiative.torch.jobhandling.failure.Severity;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.CoreResult;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnit;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import de.medizininformatikinitiative.torch.model.extraction.ResourceExtractionInfo;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.mapping.MappingException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.scheduler.Schedulers;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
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
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;

@Service
public class JobPersistenceService {

    private static final Logger logger = LoggerFactory.getLogger(JobPersistenceService.class);

    private static final String JOB_FILE_NAME = "job.json";
    private static final String BATCH_DIR_NAME = "batches";
    private static final String CORE_DIR_NAME = "core_batches";
    private static final String INCLUSION_QUERIES_FILE_NAME = "inclusion-queries.json";
    private static final TypeReference<List<List<OrQuery>>> INCLUSION_QUERIES_TYPE = new TypeReference<>() {
    };

    private final FileIo io;
    private final ObjectMapper mapper;
    private final Path baseDir;
    private final Map<UUID, Job> jobRegistry = new ConcurrentHashMap<>();
    private final int batchSize;

    private final DiagnosticsStore diagnosticsStore;
    private final MultiGauge jobDurationGauge;
    private final Optional<InclusionConsentChecker> inclusionConsentChecker;
    private final Map<UUID, List<List<OrQuery>>> inclusionQueriesCache = new ConcurrentHashMap<>();

    public JobPersistenceService(
            FileIo io,
            ObjectMapper mapper,
            @Value("${torch.results.dir}") String dir,
            @Value("${torch.batchsize}") int batchSize,
            DiagnosticsStore diagnosticsStore,
            MeterRegistry meterRegistry,
            Optional<InclusionConsentChecker> inclusionConsentChecker
    ) {
        this.io = requireNonNull(io);
        this.inclusionConsentChecker = requireNonNull(inclusionConsentChecker);
        this.mapper = requireNonNull(mapper);
        this.diagnosticsStore = requireNonNull(diagnosticsStore);
        this.baseDir = Paths.get(dir).toAbsolutePath();
        this.batchSize = batchSize;
        this.jobDurationGauge = MultiGauge.builder("jobs.completed.durations").register(meterRegistry);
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
                    : loaded.rollback();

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
     * <p>If the inclusion consent check is enabled and the CRTDL has consent codes, the inclusion criteria are
     * translated and {@linkplain InclusionConsentChecker#validate validated} now and stored next to the job, so that
     * all batches use the same translation (see {@link #inclusionQueries}).</p>
     *
     * @param crtdl              annotated CRTDL
     * @param patientIds         initial cohort patient ids
     * @param consentDiagnostics whether the opt-in raw-provisions/final-periods/consent-considered-resources
     *                           diagnostics are recorded for this job's batches
     * @return created job id
     * @throws IllegalArgumentException if an inclusion criterion cannot be checked against consent; nothing is written
     * @throws IOException              if persistence fails; the job is not created
     */
    public UUID createJob(AnnotatedCrtdl crtdl, List<String> patientIds, boolean consentDiagnostics, String kickOffUrl) throws IOException {
        UUID jobId = UUID.randomUUID();
        Job initial = Job.init(jobId, new JobParameters(crtdl, patientIds, kickOffUrl, consentDiagnostics));
        // patient ids bypass the cohort selection, which the inclusion consent check refines
        if (inclusionConsentChecker.isPresent() && crtdl.consentCodes().isPresent() && patientIds.isEmpty()) {
            List<List<OrQuery>> inclusionQueries = translateInclusionQueries(inclusionConsentChecker.get(), crtdl);
            try {
                inclusionConsentChecker.get().validate(inclusionQueries);
            } catch (ValidationException e) {
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            try {
                ensureDirectoryStructure(jobId);
                saveInclusionQueries(jobId, inclusionQueries);
                initJob(initial);
            } catch (IOException e) {
                try {
                    io.deleteDir(jobDir(jobId));
                } catch (IOException cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                }
                throw e;
            }
            return jobId;
        }
        initJob(initial);
        return jobId;
    }

    /**
     * Returns the inclusion criteria of a job as translated at job creation, for the inclusion consent check.
     *
     * <p>Blocking: reads the translation from the job directory on first access and caches it in memory until the job
     * reaches a final status. A stored translation is never redone, also not after a restart, so the job keeps its
     * translation even if the ontology changes. Only if the file is missing, e.g. for a job created before
     * translations were stored, the criteria are translated once more and the file is written.</p>
     *
     * <p>Must only be called if the inclusion consent check is enabled, the job's CRTDL has consent codes and the job
     * has no patient ids given by the client.</p>
     *
     * @param jobId job id
     * @return the OR-groups (combined with AND), each holding its queries (combined with OR)
     * @throws JobNotFoundException     if the job is unknown or deleted
     * @throws IllegalArgumentException if a missing translation cannot be redone
     * @throws IOException              if the stored translation cannot be read, or a missing one cannot be written
     */
    public List<List<OrQuery>> inclusionQueries(UUID jobId) throws IOException {
        Job job = getJob(jobId).orElseThrow(() -> new JobNotFoundException(jobId));
        List<List<OrQuery>> inclusionQueries;
        try {
            inclusionQueries = inclusionQueriesCache.computeIfAbsent(jobId, id -> {
                try {
                    return loadOrTranslateInclusionQueries(job);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        // a batch still running when the job finished must not re-add the evicted entry
        if (getJob(jobId).map(current -> current.status().isFinal()).orElse(true)) {
            inclusionQueriesCache.remove(jobId);
        }
        return inclusionQueries;
    }

    private List<List<OrQuery>> loadOrTranslateInclusionQueries(Job job) throws IOException {
        Path file = jobDir(job.id()).resolve(INCLUSION_QUERIES_FILE_NAME);
        if (io.exists(file)) {
            try (Reader reader = io.newBufferedReader(file)) {
                return mapper.readValue(reader, INCLUSION_QUERIES_TYPE);
            }
        }
        logger.warn("Job {} has no {}, translating its inclusion criteria with the current ontology",
                job.id(), INCLUSION_QUERIES_FILE_NAME);
        List<List<OrQuery>> inclusionQueries = translateInclusionQueries(inclusionConsentChecker.orElseThrow(),
                job.parameters().crtdl());
        saveInclusionQueries(job.id(), inclusionQueries);
        return inclusionQueries;
    }

    private static List<List<OrQuery>> translateInclusionQueries(InclusionConsentChecker checker, AnnotatedCrtdl crtdl) {
        try {
            return checker.translate(crtdl.cohortDefinition());
        } catch (JsonProcessingException | MappingException e) {
            throw new IllegalArgumentException("Inclusion criterion cannot be checked against consent: " + e.getMessage(), e);
        }
    }

    private void saveInclusionQueries(UUID jobId, List<List<OrQuery>> inclusionQueries) throws IOException {
        Path file = jobDir(jobId).resolve(INCLUSION_QUERIES_FILE_NAME);
        Path tmp = file.resolveSibling(INCLUSION_QUERIES_FILE_NAME + ".tmp");
        try (Writer out = io.newBufferedWriter(tmp)) {
            mapper.writeValue(out, inclusionQueries);
        }
        io.atomicMove(tmp, file);
    }

    /**
     * Returns the in-memory job state (if present).
     *
     * @param jobId job id
     * @return optional job; empty for unknown and deleted jobs
     */
    public Optional<Job> getJob(UUID jobId) {
        return Optional.ofNullable(jobRegistry.get(jobId))
                .filter(job -> job.status() != JobStatus.DELETED);
    }


    /**
     * Marks a job as deleted and starts removing its directory in the background.
     *
     * <p>The {@link JobStatus#DELETED} marker is written to disk first. From then on the job is hidden from
     * {@link #getJob} and {@link #findJobs}, ignored by job updates, and not reloaded on the next TORCH startup.
     * The directory is then removed asynchronously on {@link Schedulers#boundedElastic()}; if that fails,
     * {@link #gcDeletedJobs()} retries it.</p>
     *
     * @param jobId job id
     * @throws JobNotFoundException if the job is unknown or already deleted
     * @throws IOException          if the deletion marker could not be written; the job is left unchanged
     */
    public void deleteJob(UUID jobId) throws JobNotFoundException, IOException {
        UpdateOutcome<Void> outcome = updateJob(jobId, job -> new JobAndResult<>(job.delete(), null), (current, e) -> current);
        if (outcome instanceof UpdateOutcome.Skipped<Void>) {
            throw new JobNotFoundException(jobId);
        }
        if (outcome instanceof UpdateOutcome.PersistFailed<Void> failed) {
            throw new IOException("Failed to delete job " + jobId, failed.cause());
        }
        logger.info("Marked job {} as deleted", jobId);
        Schedulers.boundedElastic().schedule(() -> removeDeletedJob(jobId));
    }

    /**
     * Removes directories of deleted jobs from disk.
     *
     * <p>Runs at startup and then on a fixed delay. Retries removals that failed after
     * {@link #deleteJob(UUID)}, and cleans up jobs marked {@link JobStatus#DELETED} before a restart.</p>
     *
     * <p>Each run reads and parses the {@code job.json} of every job directory, so its cost grows with the number
     * of jobs kept in the results directory.</p>
     */
    @Scheduled(fixedDelayString = "${torch.gc.job-deletion-delay-ms:300000}")
    void gcDeletedJobs() {
        List<Job> jobs;
        try {
            jobs = loadAllJobs();
        } catch (IOException e) {
            logger.warn("GC: failed to list job directories: {}", e.getMessage(), e);
            return;
        }
        jobs.stream()
                .filter(job -> job.status() == JobStatus.DELETED)
                .forEach(job -> removeDeletedJob(job.id()));
    }

    /**
     * Removes the directory of a deleted job and then drops the job from the registry.
     *
     * <p>{@code job.json}, which holds the deletion marker, is removed last, so a partial failure leaves a
     * directory that {@link #gcDeletedJobs()} still recognizes as deleted. Failures are logged, not thrown.</p>
     *
     * @param jobId id of a job marked {@link JobStatus#DELETED}
     */
    void removeDeletedJob(UUID jobId) {
        Path dir = jobDir(jobId);
        try {
            if (io.exists(dir)) {
                Path jobFile = dir.resolve(JOB_FILE_NAME);
                List<Path> children;
                try (Stream<Path> listed = io.list(dir)) {
                    children = listed.filter(child -> !child.equals(jobFile)).toList();
                }
                for (Path child : children) {
                    io.deleteDir(child);
                }
                io.deleteDir(dir);
            }
            jobRegistry.remove(jobId);
            logger.info("Removed result files of deleted job {}", jobId);
        } catch (IOException e) {
            logger.warn("Failed to remove result files of deleted job {}, will retry on the next GC run: {}",
                    jobId, e.getMessage(), e);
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
            Job r = job.pause();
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
            Job r = job.cancel();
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
            Job r = job.resume();
            return new JobAndResult<>(r, r);
        });
        if (result == null) throw new JobNotFoundException(jobId);
        return result;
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
    public Optional<WorkUnit> selectNextWorkUnit() {
        return jobRegistry.values().stream()
                .filter(job -> !job.status().isFinal())
                .sorted(Comparator
                        .comparing(Job::priority).reversed()
                        .thenComparing(Job::startedAt, Comparator.reverseOrder()))
                .flatMap(job -> selectNextInternal(job.id()).stream())
                .findFirst();
    }

    /**
     * Attempts to claim a batch by transitioning INIT -> IN_PROGRESS.
     *
     * @param jobId   job id
     * @param batchId batch id
     * @return true if claimed; false otherwise
     */
    public boolean tryStartBatch(UUID jobId, UUID batchId) {
        return Boolean.TRUE.equals(updateJobAndReturn(jobId, job -> {
            BatchState bs = job.batches().get(batchId);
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
    public void saveBatch(PatientBatch batch, UUID jobId) throws IOException {
        ensureDirectoryStructure(jobId);

        Path file = batchDir(jobId).resolve(batch.batchId() + ".ndjson");
        Path tmp = file.resolveSibling(batch.batchId() + ".tmp");

        try (BufferedWriter writer = io.newBufferedWriter(tmp)) {
            for (String id : batch.ids()) {
                writer.write(id);
                writer.newLine();
            }
        }

        io.atomicMove(tmp, file);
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
                saveBatch(b, jobId);
                stateMap.put(b.batchId(), new BatchState(b.batchId(), WorkUnitState.initNow()));
            }

            if (queryDurationNanos.isPresent()) {
                BatchDiagnostics diagnostics = BatchDiagnostics.empty();
                diagnostics.batchDetails().nanosElapsed().put(PipelineStage.COHORT_QUERY, queryDurationNanos.get());
                diagnosticsStore.writeDiagnostics(diagnostics, jobDir(jobId), "cohort");
            }

            return new JobAndResult<>(job.onCohortSuccess(stateMap, ids.size()), null);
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
        updateJobAndReturn(jobId, job -> new JobAndResult<>(job.onCohortError(e, issues), null));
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

            return new JobAndResult<>(
                    job.onBatchProcessingSuccess(result),
                    null
            );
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
        updateJobAndReturn(jobId, job -> new JobAndResult<>(job.onBatchError(batchId, e, issues), null));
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

            Job updated = job.onCoreSuccess(result);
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
        updateJobAndReturn(jobId, job -> new JobAndResult<>(job.onCoreError(e, issues), null));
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

        io.atomicMove(tmp, file);
    }

    // -------------------------------------------------------------------------
    // Atomic update primitive
    // -------------------------------------------------------------------------

    /**
     * Atomically updates a job in the registry and persists {@code job.json}
     * if the job changed by applying the function fn to the job.
     * <p>
     * Deleted jobs are skipped: {@code fn} is not applied, so no state or files are written for them.
     * If persisting fails, the job is marked failed in memory.
     * <p>
     * Package private for testing
     *
     * @param jobId job id
     * @param fn    update function
     * @param <T>   result type
     * @return result of {@code fn} (also when persisting failed), or {@code null} if the job is unknown or deleted
     */
    <T> T updateJobAndReturn(UUID jobId, JobUpdate<T> fn) {
        return switch (updateJob(jobId, fn, (current, e) -> current.onJobError(e, List.of()))) {
            case UpdateOutcome.Updated<T> updated -> updated.result();
            case UpdateOutcome.PersistFailed<T> failed -> failed.result();
            case UpdateOutcome.Skipped<T>() -> null;
        };
    }

    /**
     * Atomically applies {@code fn} to a job and persists {@code job.json} if the job changed.
     * <p>
     * Unknown and deleted jobs are skipped without applying {@code fn}. An {@link IOException} thrown by {@code fn}
     * marks the job failed. If persisting fails, the registry keeps {@code onPersistFailure(current, cause)}.
     *
     * @param jobId            job id
     * @param fn               update function
     * @param onPersistFailure job to keep in the registry when {@code job.json} could not be written
     * @param <T>              result type
     * @return what happened to the job
     */
    private <T> UpdateOutcome<T> updateJob(UUID jobId, JobUpdate<T> fn,
                                           BiFunction<Job, IOException, Job> onPersistFailure) {
        requireNonNull(jobId);
        requireNonNull(fn);

        AtomicReference<UpdateOutcome<T>> outcome = new AtomicReference<>(new UpdateOutcome.Skipped<>());

        jobRegistry.computeIfPresent(jobId, (id, current) -> {
            if (current.status() == JobStatus.DELETED) {
                return current;
            }
            Job updatedJob;
            T result;
            try {
                JobAndResult<T> jr = fn.apply(current);
                updatedJob = jr.job();
                result = jr.result();
            } catch (IOException e) {
                Issue issue = Issue.fromException(
                        Severity.ERROR,
                        "Job update/persistence failed: " + e.getMessage(),
                        e
                );
                updatedJob = current.onJobError(e, List.of(issue));
                result = null;
            }
            if (current.equals(updatedJob)) {
                outcome.set(new UpdateOutcome.Updated<>(result));
                return current;
            }
            try {
                Job saved = saveJob(updatedJob.incrementVersion());
                if (saved.status().isFinal()) {
                    inclusionQueriesCache.remove(id);
                }
                // If the caller set result == job, replace it with the version-incremented saved job
                if (result == updatedJob) {
                    @SuppressWarnings("unchecked")
                    T savedAsT = (T) saved;
                    result = savedAsT;
                }
                outcome.set(new UpdateOutcome.Updated<>(result));
                return saved;
            } catch (IOException e) {
                logger.error("Failed to save job.json for {}: {}", id, e.getMessage(), e);
                outcome.set(new UpdateOutcome.PersistFailed<>(result, e));
                return onPersistFailure.apply(current, e);
            }
        });

        return outcome.get();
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


    private Job saveJob(Job job) throws IOException {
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

    Optional<WorkUnit> selectNextInternal(UUID jobId) {
        return Optional.ofNullable(updateJobAndReturn(jobId, job -> {
            Optional<WorkUnit> maybeWU = job.selectNextWorkUnit();
            if (maybeWU.isEmpty()) {
                return new JobAndResult<>(job, null);
            }
            WorkUnit wu = maybeWU.orElseThrow();
            return new JobAndResult<>(wu.job(), wu);
        }));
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

    private List<Job> loadAllJobs() throws IOException {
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

    /**
     * Outcome of {@link #updateJob}: the update was applied, the job was unknown or deleted, or {@code job.json}
     * could not be written.
     */
    sealed interface UpdateOutcome<T> {
        record Updated<T>(T result) implements UpdateOutcome<T> {
        }

        record Skipped<T>() implements UpdateOutcome<T> {
        }

        record PersistFailed<T>(T result, IOException cause) implements UpdateOutcome<T> {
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
