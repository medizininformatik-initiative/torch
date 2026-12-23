package de.medizininformatikinitiative.torch.model.management;

import ca.uhn.fhir.context.FhirContext;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.Coding;
import org.hl7.fhir.r4.model.Extension;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Quantity;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Resource;
import org.hl7.fhir.r4.model.StringType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.UncheckedIOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourceStorageTest {

    private static String json(Resource resource) {
        return FhirContext.forR4Cached().newJsonParser().encodeResourceToString(resource);
    }

    private static Observation observation() {
        Observation observation = new Observation();
        observation.setId("obs-1");
        observation.getMeta().addProfile("http://example.org/Observation").setVersionId("3");
        observation.setStatus(Observation.ObservationStatus.FINAL);
        observation.setCode(new CodeableConcept(new Coding("http://loinc.org", "1234-5", "Example")));
        observation.setSubject(new Reference("Patient/p1"));
        observation.setValue(new Quantity(5.10).setUnit("mg").setSystem("http://unitsofmeasure.org").setCode("mg"));
        observation.getCode().getCodingFirstRep().getDisplayElement()
                .addExtension(new Extension("http://example.org/translation", new StringType("Beispiel")));
        return observation;
    }

    @ParameterizedTest
    @EnumSource(ResourceStorage.class)
    void storedResource_hasSameContentAsOriginal(ResourceStorage storage) {
        Observation original = observation();

        Resource restored = storage.store(original).resource();

        assertThat(json(restored)).isEqualTo(json(original));
        assertThat(restored.getIdElement().getIdPart()).isEqualTo("obs-1");
    }

    @ParameterizedTest
    @EnumSource(ResourceStorage.class)
    void storedResource_keepsVersionedReferences(ResourceStorage storage) {
        Observation original = observation();
        original.addFocus(new Reference("Condition/a/_history/2"));

        Observation restored = (Observation) storage.store(original).resource();

        assertThat(restored.getFocusFirstRep().getReference()).isEqualTo("Condition/a/_history/2");
    }

    @Test
    void compressed_withCorruptData_failsToRead() {
        StoredResource corrupt = new StoredResource.Compressed(new byte[]{1, 2, 3});

        assertThatThrownBy(corrupt::resource).isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void live_returnsTheOriginalObject() {
        Observation original = observation();

        assertThat(ResourceStorage.LIVE.store(original).resource()).isSameAs(original);
    }

    @Test
    void bytes_returnsANewObjectPerCall() {
        StoredResource stored = ResourceStorage.BYTES.store(observation());

        assertThat(stored.resource()).isNotSameAs(stored.resource());
    }

    @Test
    void compressed_isSmallerThanBytesForRepetitiveContent() {
        Observation observation = observation();
        for (int i = 0; i < 20; i++) {
            observation.addComponent().setCode(new CodeableConcept(new Coding("http://loinc.org", "1234-" + i, "Example")));
        }

        var bytes = (StoredResource.Json) ResourceStorage.BYTES.store(observation);
        var compressed = (StoredResource.Compressed) ResourceStorage.COMPRESSED.store(observation);

        assertThat(compressed.deflated().length).isLessThan(bytes.json().length);
    }
}
