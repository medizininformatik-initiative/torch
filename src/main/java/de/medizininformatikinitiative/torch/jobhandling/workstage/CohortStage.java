package de.medizininformatikinitiative.torch.jobhandling.workstage;

import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobExecutionContext;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.result.CohortResult;
import de.medizininformatikinitiative.torch.jobhandling.workunit.ProcessCohortWorkUnit;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.service.CohortQueryService;
import de.medizininformatikinitiative.torch.service.JobPersistenceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

public final class CohortStage implements WorkStage<ProcessCohortWorkUnit, CohortResult> {
    private static final Logger logger = LoggerFactory.getLogger(CohortStage.class);

    private Job job;
    private final JobPersistenceService persistenceService;
    private final CohortQueryService queryService;
    private final AnnotatedCrtdl crtdl;
    private final int batchSize;
    private final boolean consentDiagnosticsEnabled;

    private final Object monitor = new Object();
    private boolean isClaimed = false;
    private List<PatientBatch> resultPatientBatches = null;

    public CohortStage(Job job, JobPersistenceService persistenceService, CohortQueryService queryService, AnnotatedCrtdl crtdl, int batchSize, boolean consentDiagnosticsEnabled) {
        this.job = job;
        this.persistenceService = persistenceService;
        this.queryService = queryService;
        this.crtdl = crtdl;
        this.batchSize = batchSize;
        this.consentDiagnosticsEnabled = consentDiagnosticsEnabled;
    }

    public Job job() {
        return job; // TODO copy? (also at other classes)
    }

    @Override
    public Optional<ProcessCohortWorkUnit> tryClaimNextWorkUnit() {
        Optional<ProcessCohortWorkUnit> wu = Optional.empty();
        synchronized (monitor) {
            if (!isClaimed) {
                isClaimed = true;

                wu = Optional.of(new ProcessCohortWorkUnit(job.parameters().paramBatch(), queryService, crtdl));
                job = job.withCohortState(WorkUnitState.startNow()).withStatus(JobStatus.RUNNING_GET_COHORT);
                try {
                    persistenceService.saveJob(job);
                } catch (IOException e) {
                    throw new RuntimeException(e); // TODO error handling
                }
                logger.debug("Started Cohort Work Stage");
            }
        }
        return wu;
    }

    @Override
    public boolean isFinished() {
        // TODO synchronize? (also other methods)
        return resultPatientBatches != null;
    }

    @Override
    public boolean consumeResult(CohortResult result) {
        synchronized (monitor) {
            this.resultPatientBatches = splitToBatches(result.patientIds());
            this.resultPatientBatches.forEach(
                    batch -> persistenceService.persistCohortIds(batch.ids(), batch.batchId(), job.id()));
            persistenceService.persistCohortTimeMeasurement(result.queryDurationNanos(), job.id());

            job = job.withCohortState(job.cohortState().finishNow(WorkUnitStatus.FINISHED));
            try {
                persistenceService.saveJob(job);
            } catch (IOException e) {
                throw new RuntimeException(e); // TODO error handling
            }
        }

        return true;
    }

    @Override
    public boolean hasWork() {
        return !isClaimed;
    }

    @Override
    public BatchStage createNext(JobExecutionContext ctx) {
        return new BatchStage(job, persistenceService, ctx.extract(), resultPatientBatches);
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
            job = job.withStatus(JobStatus.RUNNING_GET_COHORT);
        }
    }

    private List<PatientBatch> splitToBatches(List<String> patientIds) {
        return PatientBatch.of(patientIds).split(batchSize).stream()
                .map(b -> b.withConsentDiagnosticsEnabled(consentDiagnosticsEnabled))
                .toList();
    }
}
