package de.medizininformatikinitiative.torch.jobhandling;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.medizininformatikinitiative.torch.TestUtils;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.CoreResult;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class JobTest {

    public static Job job(UUID id, JobStatus status, WorkUnitState cohortState,
                          Map<UUID, BatchState> batches, WorkUnitState coreState) {
        Instant now = Instant.now();
        return new Job(id, status, cohortState, batches, coreState, 0, now, now,
                Optional.empty(), List.of(),
                new JobParameters(
                        new de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl(
                                new com.fasterxml.jackson.databind.node.JsonNodeFactory(false).objectNode(),
                                new de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedDataExtraction(List.of()),
                                Optional.empty()
                        ),
                        List.of(),
                        null
                ),
                JobPriority.NORMAL, 0L);
    }

    private static BatchResult finishedBatch(Job job, BatchState state) {
        return new BatchResult(
                job.id(),
                state.batchId(),
                state.finishNow(WorkUnitStatus.FINISHED),
                Optional.empty(),
                Optional.empty(),
                List.of()
        );
    }

    private static CoreResult finishedCore(Job job) {
        return new CoreResult(
                job.id(),
                List.of(),
                WorkUnitStatus.FINISHED
        );
    }

    @Test
    void deserializingJobWithoutVersion() throws Exception {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .registerModule(new Jdk8Module());

        Job original = Job.init(UUID.randomUUID(), TestUtils.emptyJobParams());

        ObjectNode tree = mapper.valueToTree(original);
        tree.remove("version");

        Job deserialized = mapper.treeToValue(tree, Job.class);

        assertThat(deserialized.version()).isZero();
    }

    @Test
    void deserializingJobParametersWithoutConsentDiagnostics() throws Exception {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .registerModule(new Jdk8Module());

        Job original = Job.init(UUID.randomUUID(), TestUtils.emptyJobParams());

        ObjectNode tree = mapper.valueToTree(original);
        ((ObjectNode) tree.get("parameters")).remove("consentDiagnostics");

        Job deserialized = mapper.treeToValue(tree, Job.class);

        assertThat(deserialized.parameters().consentDiagnostics()).isFalse();
    }

    @Test
    void negativeVersion_throwsIllegalArgumentException() {
        assertThatThrownBy(() -> new Job(
                UUID.randomUUID(),
                JobStatus.PENDING,
                WorkUnitState.initNow(),
                Map.of(), WorkUnitState.initNow(), 0,
                Instant.now(),
                Instant.now(),
                Optional.empty(),
                List.of(),
                TestUtils.emptyJobParams(),
                JobPriority.NORMAL,
                -1L
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("version must not be negative");
    }

}
