package de.medizininformatikinitiative.torch.jobhandling;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import de.medizininformatikinitiative.torch.jobhandling.failure.Issue;
import de.medizininformatikinitiative.torch.jobhandling.failure.RetryabilityUtil;
import de.medizininformatikinitiative.torch.jobhandling.failure.Severity;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static de.medizininformatikinitiative.torch.jobhandling.failure.Issue.merge;
import static java.util.Objects.requireNonNull;

/**
 * Persistent job state for a single $extract-data run.
 *
 * <p>The job acts as the orchestration state machine:
 * it tracks overall {@link JobStatus}, batch states ({@link BatchState}),
 * core state ({@link WorkUnitState}), and accumulated {@link Issue}s.</p>
 *
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Job(
        @JsonProperty UUID id,
        @JsonProperty JobStatus status,
        @JsonProperty WorkUnitState cohortState,
        @JsonProperty Map<UUID, BatchState> batchStates,
        @JsonProperty WorkUnitState coreState,
        @JsonProperty int cohortSize,
        @JsonProperty Instant startedAt,
        @JsonProperty Instant updatedAt,
        @JsonProperty Optional<Instant> finishedAt,
        @JsonProperty List<Issue> issues,
        @JsonProperty JobParameters parameters,
        @JsonProperty JobPriority priority,
        @JsonProperty(defaultValue = "0") long version) {

    // -------------------- ctor invariants --------------------

    public Job {
        requireNonNull(id);
        requireNonNull(status);
        requireNonNull(cohortState);
        batchStates = Map.copyOf(batchStates);
        requireNonNull(startedAt);
        requireNonNull(updatedAt);
        requireNonNull(finishedAt);
        issues = List.copyOf(issues);
        requireNonNull(parameters);
        requireNonNull(priority);
        requireNonNull(coreState);

        if (version < 0) {
            throw new IllegalArgumentException("version must not be negative");
        }
    }

    // -------------------- factories --------------------

    /**
     * Creates an initial job state for a new extraction run.
     *
     * @param jobId         the job identifier
     * @param jobParameters the JobParameters Object containing CRTDL and optional precalculated cohorts
     * @return a new job in {@link JobStatus#PENDING} state
     */
    public static Job init(UUID jobId, JobParameters jobParameters) {
        Instant now = Instant.now();
        return new Job(
                jobId,
                JobStatus.PENDING,
                WorkUnitState.initNow(),
                Map.of(), WorkUnitState.initNow(), 0,
                now,
                now,
                Optional.empty(),
                List.of(),
                jobParameters,
                JobPriority.NORMAL,
                0L
        );
    }


    /**
     * Handles job-level errors that occur outside work-unit execution
     * (e.g. persistence or orchestration failures like saveCoreBatch/job.json).
     *
     * <p>Retryable infrastructure errors increment the job retry counter and move the job to
     * {@link JobStatus#TEMP_FAILED} to be resumed later by the scheduler.</p>
     *
     * <p>Non-retryable infrastructure errors fail the job immediately.</p>
     *
     * @param e      the failure cause
     * @param issues domain issues to attach
     * @return updated job state
     */
    public Job onJobError(Throwable e, List<Issue> issues) { // TODO also remove
        boolean retryable = RetryabilityUtil.isRetryable(e);

        Severity sev = retryable ? Severity.WARNING : Severity.ERROR;

        Job updated = withIssuesAdded(merge(
                issues,
                List.of(Issue.fromException(
                        sev,
                        "Infrastructure/persistence error: " + e.getMessage(),
                        e
                ))
        ));

        if (!retryable) {
            return updated.withStatus(JobStatus.FAILED);
        }
        return updated.withStatus(JobStatus.TEMP_FAILED);
    }


    /**
     * Pausing only stops new work units from being scheduled. Units already in flight still
     * report back and must be recorded, otherwise they stay IN_PROGRESS and are never rescheduled.
     */
    public boolean isPausedWithBatchInFlight(UUID batchId) {
        BatchState bs = batchStates.get(batchId);
        return status == JobStatus.PAUSED && bs != null && bs.status() == WorkUnitStatus.IN_PROGRESS;
    }

    public boolean isPausedWithCoreInFlight() {
        return status == JobStatus.PAUSED && coreState.status() == WorkUnitStatus.IN_PROGRESS;
    }

    public boolean allBatchesDone(Map<UUID, BatchState> b) {
        return b.values().stream().allMatch(bs ->
                bs.status() == WorkUnitStatus.FINISHED || bs.status() == WorkUnitStatus.SKIPPED
        );
    }

    public Job initBatches(Map<UUID, BatchState> initialBatches, int cohortSize) {
        return new Job(
                id,
                JobStatus.RUNNING_PROCESS_BATCH,
                cohortState.finishNow(WorkUnitStatus.FINISHED),
                initialBatches, coreState, cohortSize,
                startedAt,
                Instant.now(),
                finishedAt,
                issues,
                parameters,
                priority,
                version
        );
    }

    public Job withBatchState(BatchState batch) {
        Map<UUID, BatchState> newBatches = new HashMap<>(batchStates);
        newBatches.put(batch.batchId(), batch);
        return new Job(id, status, cohortState, newBatches, coreState, cohortSize, startedAt, Instant.now(), finishedAt, issues, parameters, priority,
                version);
    }

    public Job withCoreState(WorkUnitState newState) {
        return new Job(id, status, cohortState, batchStates, newState, cohortSize, startedAt, Instant.now(),
                finishedAt, issues, parameters, priority, version);
    }

    public Job withCohortState(WorkUnitState newState) {
        return new Job(id, status, newState, batchStates, coreState, cohortSize, startedAt, Instant.now(),
                finishedAt, issues, parameters, priority, version);
    }

    public Job withIssuesAdded(List<Issue> newIssues) {
        if (newIssues.isEmpty()) return this;
        List<Issue> merged = new ArrayList<>(issues);
        merged.addAll(newIssues);
        return new Job(id, status, cohortState, batchStates, coreState, cohortSize, startedAt, Instant.now(),
                finishedAt, merged, parameters, priority, version);
    }

    public Job withStatus(JobStatus newStatus) {
        Optional<Instant> newFinishedAt = finishedAt;
        if (newStatus.isFinal()) {
            newFinishedAt = Optional.of(Instant.now());
        }
        return new Job(id, newStatus, cohortState, batchStates, coreState, cohortSize, startedAt, Instant.now(),
                newFinishedAt, issues, parameters, priority, version);
    }

    public double calculateBatchProgress() {
        if (!batchStates.isEmpty()) {
            long completedBatches = batchStates.values().stream()
                    .filter(bs -> bs.status().isDone())
                    .count();
            return ((double) completedBatches / batchStates.size()) * 100;
        }
        return 0;
    }

    public Job withPriority(JobPriority jobPriority) {
        return new Job(id, status, cohortState, batchStates, coreState, cohortSize, startedAt, Instant.now(), finishedAt, issues, parameters, jobPriority, version);
    }

    public Job incrementVersion() {
        return new Job(
                id, status, cohortState, batchStates, coreState, cohortSize, startedAt, Instant.now(),
                finishedAt, issues, parameters, priority, version + 1
        );
    }
}
