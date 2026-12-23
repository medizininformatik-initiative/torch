package de.medizininformatikinitiative.torch.service;


import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import de.medizininformatikinitiative.torch.model.management.ResourceStorage;
import ca.uhn.fhir.context.FhirContext;
import de.medizininformatikinitiative.torch.consent.ConsentValidator;
import de.medizininformatikinitiative.torch.exceptions.ConsentViolatedException;
import de.medizininformatikinitiative.torch.management.CompartmentManager;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttribute;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttributeGroup;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.management.PatientResourceBundle;
import de.medizininformatikinitiative.torch.model.management.ReferenceWrapper;
import de.medizininformatikinitiative.torch.model.management.ResourceBundle;
import de.medizininformatikinitiative.torch.model.mapping.DseMappingTreeBase;
import de.medizininformatikinitiative.torch.util.ProfileMustHaveChecker;
import de.medizininformatikinitiative.torch.util.ReferenceExtractor;
import de.medizininformatikinitiative.torch.util.ResourceClassifier;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReferenceBundleLoaderTest {
    public static final ExtractionId OBSERVATION_REF = ExtractionId.fromRelativeUrl("Observation/12");
    int pageCount = 4;
    @Mock
    private CompartmentManager compartmentManager;
    @Mock
    private DataStore dataStore;
    @Mock
    private ConsentValidator consentValidator;
    private ReferenceBundleLoader referenceBundleLoader;

    private static final FhirContext CTX = FhirContext.forR4();
    private static final String OBS_PROFILE = "http://example.org/Observation";
    private static final Map<String, AnnotatedAttributeGroup> GROUP_MAP = Map.of("obsGroup",
            new AnnotatedAttributeGroup("obsGroup", "Observation", OBS_PROFILE, List.of(), List.of()));
    private static final Map<String, AnnotatedAttributeGroup> FOCUS_GROUP_MAP = Map.of("focusGroup",
            new AnnotatedAttributeGroup("focusGroup", "Observation", OBS_PROFILE,
                    List.of(new AnnotatedAttribute("Observation.focus", "Observation.focus", false, List.of("conditionGroup"))),
                    List.of()));
    private final ResourceClassifier classifier =
            new ResourceClassifier(new ProfileMustHaveChecker(CTX), new ReferenceExtractor(CTX));

    AnnotatedAttribute referenceAttribute = new AnnotatedAttribute("Encounter.evidence", "Encounter.evidence", true, List.of("Medication1"));
    ReferenceWrapper referenceWrapper;
    DseMappingTreeBase mappingTree = null;


    @BeforeEach
    void setup() {
        referenceBundleLoader = new ReferenceBundleLoader(compartmentManager, dataStore, consentValidator, pageCount, mappingTree, classifier, ResourceStorage.LIVE);
        referenceWrapper = new ReferenceWrapper(referenceAttribute, List.of(OBSERVATION_REF), "Encounter1", ExtractionId.fromRelativeUrl("Encounter/123"));
    }

    @Test
    void fetchUnknownResources_skipsMalformedFetchedResourcesWithoutId() {
        // given
        AnnotatedAttributeGroup mockGroup = mock(AnnotatedAttributeGroup.class);
        when(mockGroup.resourceType()).thenReturn("Patient");
        when(mockGroup.queries(any(), any())).thenReturn(List.of()); // no entries needed for this test
        Map<String, AnnotatedAttributeGroup> groupMap = Map.of("linkedGroup", mockGroup);

        // A fetched resource missing an id => ResourceUtils.getRelativeURL(resource) should fail / be considered malformed
        Resource malformed = new org.hl7.fhir.r4.model.Patient(); // no id set

        // A fetched resource with a valid id
        org.hl7.fhir.r4.model.Patient ok = new org.hl7.fhir.r4.model.Patient();
        ok.setId("Patient/42"); // ensure idPart exists

        when(dataStore.executeBundle(any()))
                .thenReturn(Mono.just(List.of(malformed, ok)));

        List<ExtractionId> refs = List.of(
                ExtractionId.fromRelativeUrl("Patient/1"),
                ExtractionId.fromRelativeUrl("Patient/2")
        );

        // when / then
        StepVerifier.create(referenceBundleLoader.fetchUnknownResources(refs, "linkedGroup", groupMap))
                .assertNext(resources -> {
                    assertThat(resources).hasSize(1);
                    assertThat(resources.getFirst().getResourceType().name()).isEqualTo("Patient");
                    assertThat(resources.getFirst().getIdElement().getIdPart()).isEqualTo("42");
                })
                .verifyComplete();
    }

    @Test
    void maxInFlightIsOne() {
        referenceBundleLoader = new ReferenceBundleLoader(compartmentManager, dataStore, consentValidator, 1, mappingTree, classifier, ResourceStorage.LIVE);
        AnnotatedAttributeGroup mockGroup = mock(AnnotatedAttributeGroup.class);
        when(mockGroup.resourceType()).thenReturn("Patient");
        when(mockGroup.queries(any(), any())).thenReturn(List.of());
        Map<String, AnnotatedAttributeGroup> groupMap = Map.of("linkedGroup", mockGroup);

        AtomicInteger activeCalls = new AtomicInteger(0);
        AtomicInteger maxActive = new AtomicInteger(0);

        when(dataStore.executeBundle(any())).thenAnswer(inv -> {
            // Increment happens when the Mono is created/subscribed
            int current = activeCalls.incrementAndGet();
            maxActive.updateAndGet(prev -> Math.max(prev, current));

            return Mono.just(List.<Resource>of())
                    .delayElement(Duration.ofMillis(50))
                    .flatMap(result -> {
                        activeCalls.decrementAndGet();
                        return Mono.just(result);
                    })
                    .doOnError(e -> activeCalls.decrementAndGet())
                    .doOnCancel(activeCalls::decrementAndGet);
        });

        List<ExtractionId> refs = Stream.of("Patient/1", "Patient/2", "Patient/3").map(ExtractionId::fromRelativeUrl).toList();

        StepVerifier.create(referenceBundleLoader.fetchUnknownResources(refs, "linkedGroup", groupMap))
                .expectNextCount(1)
                .verifyComplete();

        assertThat(maxActive.get())
                .as("Max concurrent executeBundle calls should be 1")
                .isEqualTo(1);
    }

    @Nested
    class TestCacheSearchResults {

        @Test
        void withNullPatientBundle_patientResource_doesNotNPE() {
            org.hl7.fhir.r4.model.Patient patient = new org.hl7.fhir.r4.model.Patient();
            patient.setId("Patient/42");
            ResourceBundle coreBundle = new ResourceBundle();

            when(compartmentManager.isInCompartment(any(ExtractionId.class))).thenReturn(true);

            assertThatCode(() -> referenceBundleLoader.cacheSearchResults(null, coreBundle, false, patient, GROUP_MAP))
                    .doesNotThrowAnyException();
            assertThat(coreBundle.contains(ExtractionId.fromRelativeUrl("Patient/42"))).isTrue();
        }
    }

    @Nested
    class TestChunkReferences {
        String REF_1 = "ref-1";
        String REF_2 = "ref-2";
        String REF_3 = "ref-3";

        @Test
        void testSingleChunk() {
            var refsPerLinkedGroup = Stream.of("Resource/" + REF_1, "Resource/" + REF_2, "Resource/" + REF_3).map(ExtractionId::fromRelativeUrl).toList();

            var chunks = referenceBundleLoader.chunkRefs(refsPerLinkedGroup, 10);

            assertThat(chunks).containsExactly(Set.of(REF_1, REF_2, REF_3));
        }

        @Test
        void withChunking() {
            var refsPerLinkedGroup = Stream.of("Resource/" + REF_1, "Resource/" + REF_2, "Resource/" + REF_3).map(ExtractionId::fromRelativeUrl).toList();

            var chunks = referenceBundleLoader.chunkRefs(refsPerLinkedGroup, 2);

            assertThat(chunks).containsExactly(
                    Set.of(REF_1, REF_2),
                    Set.of(REF_3));
        }

    }

    @Nested
    class CacheSearchResults {

        @Test
        void coreResource_cachedInCoreBundle() {
            var obs = new Observation();
            obs.setId("Observation/obs1");
            obs.getMeta().addProfile(OBS_PROFILE);
            var coreBundle = new ResourceBundle();
            when(compartmentManager.isInCompartment(any(ExtractionId.class))).thenReturn(false);

            referenceBundleLoader.cacheSearchResults(null, coreBundle, false, obs, GROUP_MAP);

            assertThat(coreBundle.get(ExtractionId.fromRelativeUrl("Observation/obs1"))).isPresent();
            assertThat(coreBundle.classifications().get(ExtractionId.fromRelativeUrl("Observation/obs1")).group("obsGroup")
                    .mustHave().fulfilled()).isTrue();
        }

        @Test
        void patientResource_cachedInPatientBundle() throws Exception {
            var patient = new Patient();
            patient.setId("Patient/p1");
            var patientBundle = new PatientResourceBundle("p1");
            var coreBundle = new ResourceBundle();
            when(compartmentManager.isInCompartment(any(ExtractionId.class))).thenReturn(true);

            referenceBundleLoader.cacheSearchResults(patientBundle, coreBundle, false, patient, GROUP_MAP);

            assertThat(patientBundle.bundle().get(ExtractionId.fromRelativeUrl("Patient/p1"))).isPresent();
            assertThat(patientBundle.bundle().classifications()).containsKey(ExtractionId.fromRelativeUrl("Patient/p1"));
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void refetchedResource_replacesClassification(boolean isPatientResource) {
            var patientBundle = new PatientResourceBundle("p1");
            var coreBundle = new ResourceBundle();
            var holder = isPatientResource ? patientBundle.bundle() : coreBundle;
            when(compartmentManager.isInCompartment(any(ExtractionId.class))).thenReturn(isPatientResource);

            referenceBundleLoader.cacheSearchResults(patientBundle, coreBundle, false, focusing("Condition/first"), FOCUS_GROUP_MAP);
            referenceBundleLoader.cacheSearchResults(patientBundle, coreBundle, false, focusing("Condition/second"), FOCUS_GROUP_MAP);

            var references = holder.classifications().get(ExtractionId.fromRelativeUrl("Observation/obs1"))
                    .group("focusGroup").references();
            assertThat(references).singleElement()
                    .satisfies(wrapper -> assertThat(wrapper.references())
                            .containsExactly(ExtractionId.fromRelativeUrl("Condition/second")));
        }

        private static Observation focusing(String reference) {
            var obs = new Observation();
            obs.setId("Observation/obs1");
            obs.getMeta().addProfile(OBS_PROFILE);
            obs.addFocus(new Reference(reference));
            return obs;
        }

        @Test
        void patientResource_consentViolated_putsEmptyOptionalInPatientBundle() throws Exception {
            var patient = new Patient();
            patient.setId("Patient/p1");
            var patientBundle = new PatientResourceBundle("p1");
            var coreBundle = new ResourceBundle();
            when(compartmentManager.isInCompartment(any(ExtractionId.class))).thenReturn(true);
            doThrow(new ConsentViolatedException("consent violated"))
                    .when(consentValidator).checkPatientIdAndConsent(any(), any(Boolean.class), any());

            referenceBundleLoader.cacheSearchResults(patientBundle, coreBundle, true, patient, GROUP_MAP);

            var cached = patientBundle.bundle().get(ExtractionId.fromRelativeUrl("Patient/p1"));
            assertThat(cached).isNotNull().isEmpty();
            assertThat(patientBundle.bundle().classifications()).isEmpty();
        }
    }
}
