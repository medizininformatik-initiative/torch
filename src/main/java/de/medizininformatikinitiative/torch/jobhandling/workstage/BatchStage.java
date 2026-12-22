package de.medizininformatikinitiative.torch.jobhandling.workstage;

import de.medizininformatikinitiative.torch.jobhandling.BatchState;
import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobExecutionContext;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchSelection;
import de.medizininformatikinitiative.torch.jobhandling.workunit.ProcessBatchWorkUnit;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.service.ExtractDataService;
import de.medizininformatikinitiative.torch.service.JobPersistenceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

public final class BatchStage implements WorkStage<ProcessBatchWorkUnit, BatchResult> {
    private static final Logger logger = LoggerFactory.getLogger(BatchStage.class);

    private Job job;
    private final JobPersistenceService persistenceService;
    private final ExtractDataService extractDataService;
    private final Queue<PatientBatch> batchesToProcess;
    //private final List<BatchResult> results = new LinkedList<>();
    private ExtractionResourceBundle mergedResult = new ExtractionResourceBundle(); // TODO rename to mergedcorebundle?
    private final int numTotalBatches;
    private int batchesConsumed = 0;

    private final Object monitor = new Object(); // TODO make volatile?

    public BatchStage(Job job, JobPersistenceService persistenceService, ExtractDataService extractDataService, List<PatientBatch> patientBatches) {
        this.job = job;
        this.extractDataService = extractDataService;
        this.persistenceService = persistenceService;

        this.batchesToProcess = new ConcurrentLinkedQueue<>(patientBatches.stream()
                .map(b -> b.withConsentDiagnosticsEnabled(job.parameters().consentDiagnostics()))
                .toList());
        this.numTotalBatches = batchesToProcess.size();
    }

    public BatchStage(Job job, JobPersistenceService persistenceService, ExtractDataService extractDataService) {
        this.job = job;
        this.persistenceService = persistenceService;
        this.extractDataService = extractDataService;
        this.numTotalBatches = job.batchStates().size();

        this.batchesToProcess = new ConcurrentLinkedQueue<>();
        job.batchStates().forEach((batchId, batchState) -> {
            if (batchState.status().isDone()) {
                try {
                    ExtractionResourceBundle coreBundle = persistenceService.loadCoreBatch(job.id(), batchState.batchId());
                    mergedResult = mergedResult.merge(coreBundle);
                    logger.info("Loading core info of batch {}", batchState.batchId());
                    batchesConsumed++;
                } catch (IOException e) {
                    throw new RuntimeException(e); // TODO error handling
                }
            } else {
                try {
                    var patientBach = persistenceService.loadBatch(job.id(), batchState.batchId());
                    this.batchesToProcess.add(patientBach.withConsentDiagnosticsEnabled(job.parameters().consentDiagnostics()));
                } catch (IOException e) {
                    throw new RuntimeException(e); // TODO error handling
                }

            }
        });
    }

    public Job job() {
        return job;
    }

    public Optional<ProcessBatchWorkUnit> tryClaimNextWorkUnit() {
        Optional<ProcessBatchWorkUnit> wu = Optional.empty();
        synchronized (monitor) {

            if (!batchesToProcess.isEmpty()) {
                var batch = batchesToProcess.poll();
                job = job.withBatchState(new BatchState(batch.batchId(), WorkUnitState.startNow())).withStatus(JobStatus.RUNNING_PROCESS_BATCH);
                try {
                    persistenceService.saveJob(job);
                } catch (IOException e) {
                    throw new RuntimeException(e); // TODO error handling
                }

                wu = Optional.of(new ProcessBatchWorkUnit(extractDataService, new BatchSelection(job, batch)));
            }
        }

        return wu;
    }

    @Override
    public boolean isFinished() {
        return batchesConsumed == numTotalBatches;
    }

    // Docs: may be called concurrently
    public boolean consumeResult(BatchResult result) {
        //boolean wasLastConsumer;
        synchronized (monitor) {
            //results.add(result);
            logger.debug("Consuming batch result.");
            //wasLastConsumer = results.size() == numTotalBatches;
            result.resultCoreBundle().ifPresent(bundle -> mergedResult = mergedResult.merge(bundle));

            try {
                persistenceService.persistBatchResult(result);
            } catch (IOException e) { // TODO error handling?
                throw new RuntimeException(e);
            }


            var updatedState = job.batchStates().get(result.batchId()).finishNow(WorkUnitStatus.FINISHED);
            job = job.withBatchState(updatedState);

            try {
                persistenceService.saveJob(job);
            } catch (IOException e) { // TODO error handling?
                throw new RuntimeException(e);
            }

            batchesConsumed++;
            logger.info("Done consuming result in class {}", this);
        }

        //return wasLastConsumer;
        return false;
    }


    public boolean hasWork() {
        return !batchesToProcess.isEmpty();
    }

    @Override
    public WorkStage<?, ?> createNext(JobExecutionContext ctx) {
        logger.debug("Creating Core Stage");
        //var batches = results.stream().map(BatchResult::resultCoreBundle).filter(Optional::isPresent).map(Optional::get).toList();

        // TODO merge batches at consume
        return new CoreStage(job, persistenceService, ctx.extract(), mergedResult);
    }

    @Override
    public void markJobPaused() {
        synchronized (monitor) {
            job = job.withStatus(JobStatus.PAUSED);
        }
    }

    @Override
    public void markJobResumed() {
        synchronized (monitor) {
            job = job.withStatus(JobStatus.RUNNING_PROCESS_CORE);
        }
    }
}
