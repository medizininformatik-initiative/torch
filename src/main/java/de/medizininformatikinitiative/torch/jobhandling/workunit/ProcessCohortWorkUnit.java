package de.medizininformatikinitiative.torch.jobhandling.workunit;

import de.medizininformatikinitiative.torch.exceptions.JobNotFoundException;
import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobExecutionContext;
import de.medizininformatikinitiative.torch.jobhandling.failure.RetryabilityUtil;
import de.medizininformatikinitiative.torch.jobhandling.result.CohortResult;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.service.CohortQueryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.Optional;

//public record ProcessCohortWorkUnit(Job job) implements WorkUnit<CohortResult> {
public record ProcessCohortWorkUnit(List<String> jobParameterPatients, CohortQueryService queryService, AnnotatedCrtdl crtdl) implements WorkUnit<CohortResult> {
    private static final Logger logger = LoggerFactory.getLogger(ProcessCohortWorkUnit.class);

    /**
     * Executes the CCDL using FLARE or CQL to create PatientBatches.
     * <p>
     * Executed if no patient were given parameters, the CCDL embedded in the CRTDL is executed.
     * Otherwise, persists given parameters as batches directly.
     *
     * @param ctx for the execution
     */
    /*@Override
    public Mono<Void> execute(JobExecutionContext ctx) {
        logger.debug("Starting Job creation");

        Mono<Map.Entry<List<String>, Optional<Long>>> patientIdsMono =
                job.parameters().paramBatch().isEmpty()
                        ? measureCohortQuery(ctx)
                        : Mono.just(Map.entry(job.parameters().paramBatch(), Optional.empty()));

        return patientIdsMono
                .flatMap(entry ->
                        Mono.fromCallable(() -> {
                                    ctx.persistence().onCohortSuccess(job.id(), entry.getKey(), entry.getValue());
                                    return 0;
                                })
                                .subscribeOn(Schedulers.boundedElastic())
                                .then()
                )
                .onErrorResume(JobNotFoundException.class, e -> {
                    logger.debug("Ignoring cohort result for deleted job {}", job.id());
                    return Mono.empty();
                })
                .onErrorResume(t -> {
                    if (RetryabilityUtil.isRetryable(t)) {
                        logger.warn("Cohort query for job {} failed (retryable): {}", job.id(), RetryabilityUtil.rootCauseMessage(t));
                    } else {
                        logger.error("Cohort query failed for job {}", job.id(), t);
                    }
                    return Mono.fromCallable(() -> {
                                Exception ex = (t instanceof Exception e) ? e : new RuntimeException(t);
                                ctx.persistence().onCohortError(job.id(), List.of(), ex);
                                return 0;
                            })
                            .subscribeOn(Schedulers.boundedElastic())
                            .onErrorResume(JobNotFoundException.class, e -> {
                                logger.debug("Ignoring cohort error for deleted job {}", job.id());
                                return Mono.empty();
                            })
                            .then();
                });
    }*/

    @Override
    public Mono<CohortResult> execute() {
        Mono<Map.Entry<List<String>, Optional<Long>>> patientIdsMono =
                jobParameterPatients.isEmpty()
                        ? measureCohortQuery()
                        : Mono.just(Map.entry(jobParameterPatients, Optional.empty()));
        return patientIdsMono
                .map(e -> new CohortResult(e.getKey(), e.getValue()))
                .switchIfEmpty(Mono.just(new CohortResult(List.of(), Optional.empty())));
    }

    private Mono<Map.Entry<List<String>, Optional<Long>>> measureCohortQuery() {
        long start = System.nanoTime();
        return queryService.runCohortQuery(crtdl)
                .map(ids -> Map.entry(ids, Optional.of(System.nanoTime() - start)));
    }
}
