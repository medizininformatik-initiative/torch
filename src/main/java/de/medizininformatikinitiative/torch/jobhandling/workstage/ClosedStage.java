package de.medizininformatikinitiative.torch.jobhandling.workstage;

import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobExecutionContext;
import de.medizininformatikinitiative.torch.jobhandling.JobOutcome;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.result.WorkResult;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnit;

import java.util.Optional;

public record ClosedStage(Job job, JobOutcome outcome) implements WorkStage<WorkUnit<WorkResult>, WorkResult> {


    @Override
    public Optional tryClaimNextWorkUnit() {
        return Optional.empty();
    }

    @Override
    public boolean isFinished() {
        return true;
    }

    @Override
    public boolean consumeResult(WorkResult result) {
        return false;
    }

    @Override
    public boolean hasWork() {
        return false;
    }

    @Override
    public WorkStage<?, ?> createNext(JobExecutionContext ctx) {
        return null;
    }

    @Override
    public void markJobPaused() {
        // TODO?
    }

    @Override
    public void markJobResumed() {
        // TODO?
    }
}
