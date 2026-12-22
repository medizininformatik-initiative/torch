package de.medizininformatikinitiative.torch.jobhandling;

import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.WorkResult;
import de.medizininformatikinitiative.torch.jobhandling.workstage.BatchStage;
import de.medizininformatikinitiative.torch.jobhandling.workstage.WorkStage;
import de.medizininformatikinitiative.torch.jobhandling.workunit.ProcessBatchWorkUnit;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnit;
import reactor.core.publisher.Mono;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

//public sealed interface JobState permits OpenJob, ClosedJob {}
public class JobState {

    private WorkStage<?, ?> workStage;
    private int numEnteredWorkers;
    private final Object monitor = new Object();

    /*public Optional<WorkUnit> getNextWorkUnit() {
        synchronized (monitor) {

        }
    }*/

    public Mono<Void> consumeResult(WorkResult result) {
        synchronized (monitor) {
            if (workStage instanceof BatchStage s) {
                //s.consumeResult(result);
            }
        }

        return Mono.empty();
    }

    public Mono<Void> tryCompleteStage() {
        synchronized (monitor) {
            numEnteredWorkers--;
            if (numEnteredWorkers == 0 && workStage.isFinished()) {
                // TODO transition
            }
        }


        return Mono.empty();
    }

    public boolean hasWork() {
        return true;
    }

}
