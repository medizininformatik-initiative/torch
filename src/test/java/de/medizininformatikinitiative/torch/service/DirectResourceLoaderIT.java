package de.medizininformatikinitiative.torch.service;

import java.util.stream.Collectors;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.medizininformatikinitiative.torch.Torch;
import de.medizininformatikinitiative.torch.exceptions.ConsentFormatException;
import de.medizininformatikinitiative.torch.exceptions.ValidationException;
import de.medizininformatikinitiative.torch.model.consent.PatientBatchWithConsent;
import de.medizininformatikinitiative.torch.model.crtdl.Crtdl;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttributeGroup;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.fhir.Query;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.mapping.DseMappingTreeBase;
import org.hl7.fhir.r4.model.AdverseEvent;
import org.hl7.fhir.r4.model.DomainResource;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static de.medizininformatikinitiative.torch.model.fhir.QueryParams.EMPTY;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(
        properties = {"spring.main.allow-bean-definition-overriding=true"},
        classes = Torch.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DirectResourceLoaderIT {

    @Autowired
    CrtdlValidatorService validator;

    @Autowired
    @Qualifier("fhirClient")
    private WebClient webClient;

    @Autowired
    private DirectResourceLoader dLoader;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${torch.fhir.testPopulation.path}")
    private String testPopulationPath;

    @Autowired
    private DseMappingTreeBase dseMappingTreeBase;

    @BeforeAll
    void init() throws IOException {
        webClient.post()
                .bodyValue(Files.readString(Path.of(testPopulationPath)))
                .header("Content-Type", "application/fhir+json")
                .retrieve()
                .toBodilessEntity()
                .block();
    }

    @Test
    void collectPatientsByResource() throws IOException, ValidationException, ConsentFormatException {
        AnnotatedCrtdl crtdl = readCrdtl("src/test/resources/CRTDL/CRTDL_observation_all_fields_withoutReference.json");

        PatientBatchWithConsent bwc =
                PatientBatchWithConsent.fromBatch(new PatientBatch(List.of("1", "2", "4", "VHF00006")));

        Mono<PatientBatchWithConsent> result = dLoader.directLoadPatientCompartment(
                crtdl.dataExtraction().attributeGroups(),
                byId(crtdl.dataExtraction().attributeGroups()),
                bwc
        );

        StepVerifier.create(result)
                .expectNextMatches(map -> map.bundles().containsKey("VHF00006"))
                .verifyComplete();
    }

    @Test
    void testExecuteQueryWithBatchAllPatients() {
        PatientBatch batch = PatientBatch.of("1", "2");
        Query query = new Query("Patient", EMPTY);

        Flux<DomainResource> result = dLoader.executeQueryWithBatch(batch, query);

        StepVerifier.create(result)
                .expectNextMatches(Patient.class::isInstance)
                .expectNextMatches(Patient.class::isInstance)
                .verifyComplete();
    }

    @Test
    void testExecuteQueryWithObservation() {
        PatientBatch batch = PatientBatch.of("1", "2");
        Query query = new Query("Observation", EMPTY);

        Flux<DomainResource> result = dLoader.executeQueryWithBatch(batch, query);

        StepVerifier.create(result)
                .expectNextMatches(Observation.class::isInstance)
                .expectNextMatches(Observation.class::isInstance)
                .verifyComplete();
    }

    @Test
    void testExecuteQueryWithBatch_Success() throws IOException, ValidationException, ConsentFormatException {
        AnnotatedCrtdl crtdl = readCrdtl("src/test/resources/CRTDL/CRTDL_observation_all_fields_withoutReference.json");

        PatientBatch batch = PatientBatch.of("1", "2");
        List<Query> queries = crtdl.dataExtraction()
                .attributeGroups()
                .getFirst()
                .queries(dseMappingTreeBase, "Observation");

        StepVerifier.create(dLoader.executeQueryWithBatch(batch, queries.getFirst()))
                .expectNextMatches(Observation.class::isInstance)
                .expectNextMatches(Observation.class::isInstance)
                .verifyComplete();
    }

    @Test
    void testExecuteQueryWithAdverseEvent() {
        webClient.put()
                .uri("/AdverseEvent/adverse-event-patient-1")
                .bodyValue("""
                        {
                          "resourceType": "AdverseEvent",
                          "id": "adverse-event-patient-1",
                          "actuality": "actual",
                          "subject": {"reference": "Patient/1"}
                        }
                        """)
                .header("Content-Type", "application/fhir+json")
                .retrieve()
                .toBodilessEntity()
                .block();
        PatientBatch batch = PatientBatch.of("1", "2");
        Query query = new Query("AdverseEvent", EMPTY);

        Flux<DomainResource> result = dLoader.executeQueryWithBatch(batch, query);

        StepVerifier.create(result)
                .expectNextMatches(resource -> resource instanceof AdverseEvent adverseEvent
                        && "Patient/1".equals(adverseEvent.getSubject().getReference()))
                .verifyComplete();
    }

    @Test
    void directLoadAssignsCoverageByBeneficiary() {
        String profile = "https://gematik.de/fhir/isik/StructureDefinition/ISiKVersicherungsverhaeltnisGesetzlich";
        webClient.put()
                .uri("/Coverage/coverage-patient-1")
                .bodyValue("""
                        {
                          "resourceType": "Coverage",
                          "id": "coverage-patient-1",
                          "meta": {"profile": ["%s"]},
                          "status": "active",
                          "beneficiary": {"reference": "Patient/1"},
                          "payor": [{"display": "Test Insurance"}]
                        }
                        """.formatted(profile))
                .header("Content-Type", "application/fhir+json")
                .retrieve()
                .toBodilessEntity()
                .block();
        var group = new AnnotatedAttributeGroup("coverage", "Coverage", profile, List.of(), List.of());
        var batch = PatientBatchWithConsent.fromBatch(PatientBatch.of("1", "2"));

        StepVerifier.create(dLoader.directLoadPatientCompartment(List.of(group), byId(List.of(group)), batch))
                .assertNext(result -> assertThat(result.get("1").bundle().cache())
                        .containsKey(ExtractionId.fromRelativeUrl("Coverage/coverage-patient-1")))
                .verifyComplete();
        assertThat(batch.batchExclusions().getResourceExclusions()).isEmpty();
    }

    private AnnotatedCrtdl readCrdtl(String name) throws IOException, ValidationException, ConsentFormatException {
        try (FileInputStream fis = new FileInputStream(name)) {
            return validator.validateAndAnnotate(objectMapper.readValue(fis, Crtdl.class));
        }
    }

    private static Map<String, AnnotatedAttributeGroup> byId(List<AnnotatedAttributeGroup> groups) {
        return groups.stream().collect(Collectors.toMap(AnnotatedAttributeGroup::id, g -> g));
    }
}
