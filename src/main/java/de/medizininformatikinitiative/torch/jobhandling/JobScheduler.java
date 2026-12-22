package de.medizininformatikinitiative.torch.jobhandling;


import de.medizininformatikinitiative.torch.config.TorchProperties;
import de.medizininformatikinitiative.torch.exceptions.JobNotFoundException;
import de.medizininformatikinitiative.torch.jobhandling.failure.RetryabilityUtil;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.WorkResult;
import de.medizininformatikinitiative.torch.jobhandling.workstage.BatchStage;
import de.medizininformatikinitiative.torch.jobhandling.workstage.ClosedStage;
import de.medizininformatikinitiative.torch.jobhandling.workstage.CohortStage;
import de.medizininformatikinitiative.torch.jobhandling.workstage.CoreStage;
import de.medizininformatikinitiative.torch.jobhandling.workstage.WorkStage;
import de.medizininformatikinitiative.torch.jobhandling.workunit.ProcessBatchWorkUnit;
import de.medizininformatikinitiative.torch.jobhandling.workunit.ProcessCohortWorkUnit;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnit;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.service.CohortQueryService;
import de.medizininformatikinitiative.torch.service.ExtractDataService;
import de.medizininformatikinitiative.torch.service.JobPersistenceService;
import de.medizininformatikinitiative.torch.util.TimeUtils;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static de.medizininformatikinitiative.torch.jobhandling.JobOutcome.COMPLETED;

/**
 * Schedules and executes {@link WorkUnit}s using a fixed-size worker pool.
 * <p>
 * Workers continuously poll persistence for the next executable work unit
 * and execute it synchronously, respecting the configured maximum concurrency.
 */
@Service
public class JobScheduler {
    private static final Logger logger = LoggerFactory.getLogger(JobScheduler.class);

    private final int maxConcurrency;
    private final ExecutorService executor;
    private final JobPersistenceService persistenceService;
    private final JobExecutionContext ctx;
    private final CohortQueryService queryService;
    private final ExtractDataService extractDataService;
    private volatile boolean running = true; // TODO ???
    private final AtomicInteger activeWorkers = new AtomicInteger();

    static long RETRY_SLEEP_MS = 1000;
    static int MAX_RETRYABLE_FAILURES = 30;

    private final Map<UUID, RegistryEntry> jobRegistry = new HashMap<>();
    private final Object monitor = new Object();

    /**
     * Creates a new scheduler with a fixed worker pool.
     *
     * @param properties configuration providing maximum concurrency
     * @param ctx        execution context passed to work units
     */
    public JobScheduler(TorchProperties properties, JobPersistenceService persistenceService, JobExecutionContext ctx, CohortQueryService queryService, ExtractDataService extractDataService) {
        this.maxConcurrency = properties.maxConcurrency();
        this.executor = Executors.newFixedThreadPool(maxConcurrency);
        this.persistenceService = persistenceService;
        this.ctx = ctx;
        logger.info("JobScheduler constructed");
        this.queryService = queryService;
        this.extractDataService = extractDataService;
    }

    /**
     * Starts worker threads after application start
     */
    @EventListener(ApplicationReadyEvent.class)
    void init() throws IOException {
        initJobRegistry();

        logger.warn("JobScheduler starting with maxConcurrency={}", maxConcurrency);
        running = true;
        for (int i = 0; i < maxConcurrency; i++) {
            logger.info("Started worker {} ", i);
            //executor.submit(this::workerLoop);
            executor.submit(this::tempWorkerLoop);
        }
    }

    /**
     * Stops workers and shuts down the executor on application shutdown.
     *
     * @throws InterruptedException if shutdown is interrupted
     */
    @PreDestroy
    void shutdown() throws InterruptedException {
        running = false;
        executor.shutdown();
        if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
            logger.warn("Forcing shutdown after timeout");
            executor.shutdownNow();
        }
    }

    // loads existing job info from disk and builds the job registry from it
    private void initJobRegistry() throws IOException {
        for (Job jobInfo : persistenceService.loadAllJobs()) {
            var workStage = switch(jobInfo.status()) {
                case RUNNING_GET_COHORT, PENDING -> new CohortStage(jobInfo, persistenceService, queryService, jobInfo.parameters().crtdl(), ctx.batchsize(), jobInfo.parameters().consentDiagnostics());
                case RUNNING_PROCESS_BATCH -> new BatchStage(jobInfo, persistenceService, extractDataService);
                //case RUNNING_PROCESS_CORE -> new CoreStage(jobInfo, persistenceService, extractDataService, )
                default -> new ClosedStage(jobInfo, COMPLETED); // TODO
            };
            jobRegistry.put(jobInfo.id(), new JobScheduler.RegistryEntry(workStage, jobInfo.status().equals(JobStatus.PAUSED)));
        }
    }



    /**
     * Visible for testing - allows us to spy and prevent JVM exit during JUnit runs.
     */
    void terminate() {
        System.exit(1);
    }

    public UUID createJob(AnnotatedCrtdl crtdl, List<String> patientIds, boolean consentDiagnostics, String kickOffUrl) throws IOException {
        UUID jobId = UUID.randomUUID();
        Job job = Job.init(jobId, new JobParameters(crtdl, patientIds, kickOffUrl, consentDiagnostics));
        // TODO persist job
        CohortStage initialStage = WorkStage.createInitialStage(job, persistenceService, ctx.cohortQueryService(), crtdl, ctx.batchsize(), consentDiagnostics);
        synchronized (monitor) {
            jobRegistry.put(jobId, RegistryEntry.running(initialStage));
        }
        logger.debug("Created Job");
        return jobId;
    }


    private <R extends WorkResult, T extends WorkUnit<R>> void processStage(UUID jobId, WorkStage<T,R> stage) {
        stage.tryClaimNextWorkUnit().ifPresent(wu -> wu.execute()
                .map(stage::consumeResult)
                //.doOnSuccess(wasLastConsumer -> finishStage(wasLastConsumer, stage, jobId))
                .doOnError(e -> logger.error("Error after stage processing: {}. Stacktrace: {}", e.getMessage(), e.getStackTrace()))
                .block()); // TODO use subscribe instead?

    }

    void finishStage(WorkStage<?, ?> stage, UUID jobId) {
        synchronized (monitor) {
            if (!jobRegistry.get(jobId).workStage.equals(stage) || !stage.isFinished()) // TODO what if it was paused and resumed in-between?
                return;
            logger.info("Finishing stage of class {}.", stage.getClass());
            jobRegistry.replace(jobId, RegistryEntry.running(stage.createNext(ctx)));
        }
    }

    void tempWorkerLoop() {

        while (running && !Thread.currentThread().isInterrupted()) {
            var potentialJob = getAvailableJob(); // TODO block/ notify?
            potentialJob.ifPresent(job -> {
                if (job.getValue().workStage instanceof ClosedStage)
                    return;
                try {
                    if(job.getValue().workStage.isFinished()) {
                        finishStage(job.getValue().workStage(), job.getKey());
                    } else {
                        processStage(job.getKey(), job.getValue().workStage);
                    }
                } catch (Exception e) {
                    logger.error("Some Exception in worker thread: {}. Stacktrace: {}", e.getMessage(), e.getStackTrace());
                }

            });

            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                logger.error(e.getMessage());
            }

        }
    }

     private Optional<Map.Entry<UUID, RegistryEntry>> getAvailableJob() {
        Optional<Map.Entry<UUID, RegistryEntry>> job = Optional.empty();
        synchronized (monitor) { // TODO do the notify thing
            if (!jobRegistry.isEmpty()) {
                 job = jobRegistry.entrySet().stream()
                         .filter(e -> (!(e.getValue().workStage instanceof ClosedStage)))
                         .filter(e -> (e.getValue().workStage.hasWork() || e.getValue().workStage.isFinished()) && !e.getValue().isPaused)
                         .findFirst();
                 if (job.isPresent())
                    logger.debug("Giving Job to Worker");
            }
        }
        return job;
    }

    public void pauseJob(UUID jobId) {
        synchronized (monitor) {
            if (jobRegistry.containsKey(jobId)) {
                var stage = jobRegistry.get(jobId).workStage;
                stage.markJobPaused();
                jobRegistry.replace(jobId, RegistryEntry.paused(stage));
            }
        }
    }

    public void resumeJob(UUID jobId) {
        synchronized (monitor) {
            if (jobRegistry.containsKey(jobId)) {
                var stage = jobRegistry.get(jobId).workStage;
                stage.markJobResumed();
                jobRegistry.replace(jobId, RegistryEntry.running(stage));
            }
        }
    }

    public void cancelJob(UUID jobId) {
        synchronized (monitor) {
            var job = jobRegistry.get(jobId).workStage.job().withStatus(JobStatus.CANCELLED);
            ClosedStage canceledJob = new ClosedStage(job, JobOutcome.CANCELED);
            jobRegistry.replace(jobId, new RegistryEntry(canceledJob, false));
        }
    }

    private record RegistryEntry(WorkStage<?, ?> workStage, boolean isPaused) {

        static RegistryEntry running(WorkStage<?, ?> workStage) {
            return new RegistryEntry(workStage, false);
        }

        static RegistryEntry paused(WorkStage<?, ?> workStage) {
            return new RegistryEntry(workStage, true);
        }
    }

}
