package de.medizininformatikinitiative.torch.jobhandling.workstage;

import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobExecutionContext;
import de.medizininformatikinitiative.torch.jobhandling.JobOutcome;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.CohortResult;
import de.medizininformatikinitiative.torch.jobhandling.result.CoreResult;
import de.medizininformatikinitiative.torch.jobhandling.workunit.ProcessCoreWorkUnit;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import de.medizininformatikinitiative.torch.service.ExtractDataService;
import de.medizininformatikinitiative.torch.service.JobPersistenceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Optional;

public final class CoreStage implements WorkStage<ProcessCoreWorkUnit, CoreResult> {
    private static final Logger logger = LoggerFactory.getLogger(CoreStage.class);

    private Job job;
    private final JobPersistenceService persistenceService;
    private final ExtractDataService extractDataService;
    private final ExtractionResourceBundle coreBundle;

    private boolean isClaimed = false;
    private final Object monitor = new Object();
    private CoreResult result = null;

    public CoreStage(Job job, JobPersistenceService persistenceService, ExtractDataService extractDataService, ExtractionResourceBundle coreBundle) {
        this.job = job;
        this.persistenceService = persistenceService;
        this.extractDataService = extractDataService;
        this.coreBundle = coreBundle;
    }

    public Job job() {
        return job;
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

    @Override
    public Optional<ProcessCoreWorkUnit> tryClaimNextWorkUnit() {
        Optional<ProcessCoreWorkUnit> wu = Optional.empty();
        synchronized (monitor) {
            if (!isClaimed) {
                wu = Optional.of(new ProcessCoreWorkUnit(job, extractDataService, coreBundle));
                isClaimed = true;
                job = job.withCoreState(WorkUnitState.startNow()).withStatus(JobStatus.RUNNING_PROCESS_CORE);

                try {
                    persistenceService.saveJob(job);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }

        }

        return wu;
    }

    @Override
    public boolean isFinished() {
        return result != null; // TODO?
    }

    @Override
    public boolean consumeResult(CoreResult result) {
        job = job.withCoreState(job.coreState().finishNow(WorkUnitStatus.FINISHED)).withStatus(JobStatus.COMPLETED);

        persistenceService.writeBundle(result.jobId().toString(), result.coreBundle());
        try {
            persistenceService.saveJob(job);
        } catch (IOException e) {
            throw new RuntimeException(e); // TODO error handling
        }
        logger.debug("Finished Core Work Stage");

        persistenceService.persistCoreResult(result);

        this.result = result;
        return false;
    }

    @Override
    public boolean hasWork() {
        return !isClaimed;
    }

    @Override
    public ClosedStage createNext(JobExecutionContext ctx) {
        return new ClosedStage(job, JobOutcome.COMPLETED); // TODO
    }
}
