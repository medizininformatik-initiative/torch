package de.medizininformatikinitiative.torch.jobhandling.workstage;

import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobExecutionContext;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.WorkResult;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnit;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.service.CohortQueryService;
import de.medizininformatikinitiative.torch.service.JobPersistenceService;

import java.util.Optional;

// , R extends WorkResult
public sealed interface WorkStage<T extends WorkUnit<R>, R extends WorkResult> permits BatchStage, CohortStage, CoreStage, ClosedStage {
    Optional<T> tryClaimNextWorkUnit();

    //void initNext(WorkStage nextStage);


    // boolean isCaptured()
    // void enter() / capture / take / takeWork/ accept
    //Optional<WorkUnit> tryAccept();

   //boolean release(boolean temp); // leave/ release
   // boolean isFullyReleased();
    boolean isFinished();
    boolean consumeResult(R result);
    boolean hasWork();

    WorkStage<?, ?> createNext(JobExecutionContext ctx);

    static CohortStage createInitialStage(Job job, JobPersistenceService persistenceService, CohortQueryService queryService,
                                          AnnotatedCrtdl crtdl, int batchSize, boolean consentDiagnosticsEnabled) {
        return new CohortStage(job, persistenceService, queryService, crtdl, batchSize, consentDiagnosticsEnabled);
    };

    Job job();

    void markJobPaused();
    void markJobResumed();
}
