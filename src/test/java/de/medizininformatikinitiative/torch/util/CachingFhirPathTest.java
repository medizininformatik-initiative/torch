package de.medizininformatikinitiative.torch.util;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.fhirpath.FhirPathExecutionException;
import org.hl7.fhir.r4.model.Base;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CachingFhirPathTest {

    private static final FhirContext CTX = FhirContext.forR4();
    private static final String SUBJECT = "Observation.subject.reference";

    private final CachingFhirPath fhirPath = new CachingFhirPath(CTX);

    private static Observation observation(String patientId) {
        return new Observation().setSubject(new Reference("Patient/" + patientId));
    }

    private static List<String> values(List<Base> elements) {
        return elements.stream().map(Base::primitiveValue).toList();
    }

    @Test
    void evaluatesLikeUncachedEngine() {
        Observation observation = observation("1");

        assertThat(values(fhirPath.evaluate(observation, SUBJECT)))
                .isEqualTo(values(CTX.newFhirPath().evaluate(observation, SUBJECT, Base.class)));
    }

    @Test
    void evaluatesSameExpressionOnDifferentResources() {
        assertThat(values(fhirPath.evaluate(observation("1"), SUBJECT))).containsExactly("Patient/1");
        assertThat(values(fhirPath.evaluate(observation("2"), SUBJECT))).containsExactly("Patient/2");
    }

    @Test
    void returnsEmptyListWhenNothingMatches() {
        assertThat(fhirPath.evaluate(new Observation(), SUBJECT)).isEmpty();
    }

    @Test
    void rejectsInvalidExpression() {
        Observation observation = observation("1");

        assertThatThrownBy(() -> fhirPath.evaluate(observation, "Observation.subject.("))
                .isInstanceOf(FhirPathExecutionException.class)
                .hasMessageContaining("Observation.subject.(");
    }

    @Test
    void sharesParsedExpressionAcrossThreads() {
        List<String> results = IntStream.range(0, 2000).parallel()
                .mapToObj(i -> values(fhirPath.evaluate(observation(String.valueOf(i)), SUBJECT)).getFirst())
                .toList();

        assertThat(results).isEqualTo(IntStream.range(0, 2000).mapToObj(i -> "Patient/" + i).toList());
    }
}
