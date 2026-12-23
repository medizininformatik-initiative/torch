package de.medizininformatikinitiative.torch;

import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttributeGroup;
import java.util.stream.Collectors;
import ca.uhn.fhir.context.FhirContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.type.TypeFactory;
import de.medizininformatikinitiative.torch.cql.CqlClient;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.BatchExclusions;
import de.medizininformatikinitiative.torch.exceptions.ConsentFormatException;
import de.medizininformatikinitiative.torch.exceptions.ConsentViolatedException;
import de.medizininformatikinitiative.torch.exceptions.MustHaveViolatedException;
import de.medizininformatikinitiative.torch.exceptions.ValidationException;
import de.medizininformatikinitiative.torch.model.consent.NonContinuousPeriod;
import de.medizininformatikinitiative.torch.model.consent.PatientBatchWithConsent;
import de.medizininformatikinitiative.torch.model.consent.Period;
import de.medizininformatikinitiative.torch.model.crtdl.Crtdl;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.management.ResourceBundle;
import de.medizininformatikinitiative.torch.service.CrtdlValidatorService;
import de.medizininformatikinitiative.torch.service.DirectResourceLoader;
import de.medizininformatikinitiative.torch.util.ResultFileManager;
import de.numcodex.sq2cql.Translator;
import de.numcodex.sq2cql.model.structured_query.StructuredQuery;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.UUID;
import java.util.stream.Stream;

import static de.medizininformatikinitiative.torch.util.TimeUtils.durationSecondsSince;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(
        properties = {"spring.main.allow-bean-definition-overriding=true"},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FhirControllerIT {

    private static final Logger logger = LoggerFactory.getLogger(FhirControllerIT.class);
    private static final String RESOURCE_PATH_PREFIX = "src/test/resources/";

    @Autowired
    DirectResourceLoader transformer;
    @Autowired
    @Qualifier("fhirClient")
    WebClient webClient;
    @Autowired
    @Qualifier("flareClient")
    WebClient flareClient;
    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    CqlClient cqlClient;
    @Autowired
    Translator cqlQueryTranslator;
    @Autowired
    FhirContext context;
    @Autowired
    CrtdlValidatorService validatorService;
    @Autowired
    ResultFileManager resultFileManager;

    @Value("${torch.fhir.testPopulation.path}")
    private String testPopulationPath;

    @Value("${server.port}")
    private int port;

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
    void testCapability() {
        TestRestTemplate restTemplate = new TestRestTemplate();
        HttpEntity<String> entity = new HttpEntity<>(null, (HttpHeaders) null);

        ResponseEntity<String> response =
                restTemplate.exchange("http://localhost:" + port + "/fhir/metadata", HttpMethod.GET, entity, String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void testFlare() throws IOException {
        FileInputStream fis = new FileInputStream(RESOURCE_PATH_PREFIX + "CRTDL/CRTDL_diagnosis_female.json");
        String jsonString = new Scanner(fis, StandardCharsets.UTF_8).useDelimiter("\\A").next();
        Crtdl crtdl = objectMapper.readValue(jsonString, Crtdl.class);
        fis.close();

        String responseBody = flareClient.post()
                .uri("/query/execute-cohort")
                .contentType(MediaType.parseMediaType("application/sq+json"))
                .bodyValue(crtdl.cohortDefinition().toString())
                .retrieve()
                .onStatus(status -> status.value() == 404, clientResponse -> {
                    logger.error("Received 404 Not Found");
                    return clientResponse.createException();
                })
                .bodyToMono(String.class)
                .block();

        logger.debug("Response Body: {}", responseBody);
        List<String> patientIds = objectMapper.readValue(
                responseBody,
                TypeFactory.defaultInstance().constructCollectionType(List.class, String.class)
        );

        assertThat(patientIds).hasSize(4);
    }

    @Test
    void testCql() throws IOException {
        try (FileInputStream fis = new FileInputStream(RESOURCE_PATH_PREFIX + "CRTDL/CRTDL_diagnosis_female.json")) {
            String jsonString = new Scanner(fis, StandardCharsets.UTF_8).useDelimiter("\\A").next();
            Crtdl crtdl = objectMapper.readValue(jsonString, Crtdl.class);

            var ccdl = new tools.jackson.databind.ObjectMapper()
                    .readValue(objectMapper.writeValueAsString(crtdl.cohortDefinition()), StructuredQuery.class);
            Flux<String> patientIds = cqlClient.fetchPatientIds(cqlQueryTranslator.toCql(ccdl).print());

            StepVerifier.create(patientIds)
                    .expectNext("1", "2", "4", "VHF00006")
                    .verifyComplete();
        }
    }

    @Test
    void testMustHave() throws IOException, ValidationException, ConsentFormatException {
        try (FileInputStream fis = new FileInputStream(RESOURCE_PATH_PREFIX + "CRTDL/CRTDL_observation_must_have.json")) {
            Crtdl crtdl = objectMapper.readValue(fis, Crtdl.class);
            AnnotatedCrtdl annotatedCrtdl = validatorService.validateAndAnnotate(crtdl);

            PatientBatchWithConsent patients = PatientBatchWithConsent.fromBatch(PatientBatch.of("3"));

            Mono<PatientBatchWithConsent> collectedResourcesMono =
                    transformer.directLoadPatientCompartment(
                            annotatedCrtdl.dataExtraction().attributeGroups(),
                            byId(annotatedCrtdl.dataExtraction().attributeGroups()),
                            patients
                    );

            PatientBatchWithConsent result = collectedResourcesMono.block();
            assertThat(result).isNotNull();

            // Must-have violated at patient-level → patient removed
            assertThat(result.bundles()).isEmpty();

            // Optional: if you expose a snapshot:
            // BatchDiagnostics diag = acc.snapshot(result.patientBatch().ids().size());
            // assertThat(diag.criteria()).isNotEmpty();
        }
    }

    @Test
    void testCoreMustHave() throws IOException, ValidationException, ConsentFormatException {
        try (FileInputStream fis = new FileInputStream(RESOURCE_PATH_PREFIX + "CRTDL/CRTDL_medication_must_have.json")) {
            Crtdl crtdl = objectMapper.readValue(fis, Crtdl.class);
            AnnotatedCrtdl annotatedCrtdl = validatorService.validateAndAnnotate(crtdl);

            Mono<ResourceBundle> collectedResourcesMono =
                    transformer.processCoreAttributeGroups(
                            annotatedCrtdl.dataExtraction().attributeGroups(),
                            byId(annotatedCrtdl.dataExtraction().attributeGroups()),
                            new ResourceBundle(), BatchExclusions.empty()
                    );

            StepVerifier.create(collectedResourcesMono)
                    .expectError(MustHaveViolatedException.class)
                    .verify();
        }
    }

    @Test
    void consentResourceExtractedWhenDateTimeAtConsentPeriodStart() throws IOException, ValidationException, ConsentFormatException, ConsentViolatedException {
        webClient.post()
                .bodyValue(Files.readString(Path.of(RESOURCE_PATH_PREFIX + "Bundle-test-consent-ext.json")))
                .header("Content-Type", "application/fhir+json")
                .retrieve()
                .toBodilessEntity()
                .block();

        // Consent period mirrors the provision: start = 2024-02-23 == dateTime = 2024-02-23 (boundary case)
        var consentPeriod = NonContinuousPeriod.of(Period.of("2024-02-23", "2054-01-31"));
        var batch = PatientBatchWithConsent.fromBatchAndConsent(
                PatientBatch.of("mii-exa-test-data-patient-1"),
                Map.of("mii-exa-test-data-patient-1", consentPeriod)
        );

        Crtdl crtdl;
        try (var fis = new FileInputStream(RESOURCE_PATH_PREFIX + "CrtdlItTests/CRTDL_test_consent-ext.json")) {
            crtdl = objectMapper.readValue(fis, Crtdl.class);
        }
        AnnotatedCrtdl annotatedCrtdl = validatorService.validateAndAnnotate(crtdl);

        PatientBatchWithConsent result = transformer.directLoadPatientCompartment(
                annotatedCrtdl.dataExtraction().attributeGroups(),
                byId(annotatedCrtdl.dataExtraction().attributeGroups()), batch
        ).block();

        assertThat(result).isNotNull();
        assertThat(result.bundles()).hasSize(1);

        var patientBundle = result.bundles().get("mii-exa-test-data-patient-1");
        assertThat(patientBundle).isNotNull();
        assertThat(patientBundle.bundle().cache()).hasSize(2);

        var extractedConsent = patientBundle.get(new ExtractionId("Consent", "mii-exa-test-data-patient-1-consent-1"));
        assertThat(extractedConsent).isPresent();
        var consent = (org.hl7.fhir.r4.model.Consent) extractedConsent.get().resource();
        assertThat(consent.getIdElement().getIdPart()).isEqualTo("mii-exa-test-data-patient-1-consent-1");
        assertThat(consent.getStatus()).isEqualTo(org.hl7.fhir.r4.model.Consent.ConsentState.ACTIVE);

        var extractedPatient = patientBundle.get(new ExtractionId("Patient", "mii-exa-test-data-patient-1"));
        assertThat(extractedPatient).isPresent();
        var patient = (org.hl7.fhir.r4.model.Patient) extractedPatient.get().resource();
        assertThat(patient.getIdElement().getIdPart()).isEqualTo("mii-exa-test-data-patient-1");
        assertThat(patient.getGender()).isEqualTo(org.hl7.fhir.r4.model.Enumerations.AdministrativeGender.MALE);
    }

    /**
     * End-to-end: {@code $extract-data} with {@code consentDiagnostics=true} for one patient, through the
     * real job pipeline (cohort bypass via the {@code patient} parameter, {@link de.medizininformatikinitiative.torch.consent.ConsentHandler}
     * computing periods against live Blaze, {@link de.medizininformatikinitiative.torch.service.DirectResourceLoader}
     * checking consent per resource, {@link de.medizininformatikinitiative.torch.diagnostics.DiagnosticsStore}
     * writing the job-wide consent CSVs at job-merge time) — verifies the three consent CSVs actually land on
     * disk with the expected content, not just that the in-memory wiring compiles.
     */
    @Test
    void consentDiagnosticsProducesConsentCsvsForPatient() throws IOException {
        webClient.post()
                .bodyValue(Files.readString(Path.of(RESOURCE_PATH_PREFIX + "Bundle-test-consent-ext.json")))
                .header("Content-Type", "application/fhir+json")
                .retrieve()
                .toBodilessEntity()
                .block();

        try {
            TestRestTemplate restTemplate = new TestRestTemplate();
            HttpHeaders headers = new HttpHeaders();
            headers.add("content-type", "application/fhir+json");

            String fileContent = Files.readString(
                    Paths.get(RESOURCE_PATH_PREFIX + "CRTDL_Parameters/Parameters_consent_diagnostics.json"),
                    StandardCharsets.UTF_8);
            HttpEntity<String> entity = new HttpEntity<>(fileContent, headers);

            ResponseEntity<String> response = restTemplate.exchange(
                    "http://localhost:" + port + "/fhir/$extract-data", HttpMethod.POST, entity, String.class);
            assertThat(response.getStatusCode().value()).isEqualTo(202);

            List<String> locations = response.getHeaders().get("Content-Location");
            assertThat(locations).hasSize(1);
            String statusUrl = locations.getFirst();

            pollStatusEndpoint(restTemplate, headers, statusUrl, 200);

            String jobId = statusUrl.substring(statusUrl.lastIndexOf('/') + 1);
            Path reportDir = resultFileManager.getJobDirectory(jobId).resolve("reports");

            List<String> rawProvisions = Files.readAllLines(reportDir.resolve("raw-provisions.csv"));
            assertThat(rawProvisions.getFirst()).isEqualTo("\"Batch-ID\",\"Patient-ID\",\"Consent-ID\",\"Code\",\"Permit\",\"Period-Start\",\"Period-End\",\"Shifted-Period-Start\",\"Encounter-ID\"");
            // one permit row each for .6 (data) and .8 (gate), both from the same Consent resource
            assertThat(rawProvisions).hasSize(3);
            assertThat(rawProvisions).anyMatch(line -> line.contains("2.16.840.1.113883.3.1937.777.24.5.3.6")
                    && line.contains("mii-exa-test-data-patient-1-consent-1") && line.contains("2024-02-23") && line.contains("2054-01-31"));
            assertThat(rawProvisions).anyMatch(line -> line.contains("2.16.840.1.113883.3.1937.777.24.5.3.8"));

            List<String> finalPeriods = Files.readAllLines(reportDir.resolve("final-periods.csv"));
            assertThat(finalPeriods.getFirst()).isEqualTo("\"Batch-ID\",\"Patient-ID\",\"Period-Start\",\"Period-End\"");
            // gate (.8) and data (.6) periods are identical here, so the intersection is the one unbroken period
            assertThat(finalPeriods).hasSize(2);
            assertThat(finalPeriods.get(1)).endsWith("\"mii-exa-test-data-patient-1\",\"2024-02-23\",\"2054-01-31\"");

            List<String> consideredResources = Files.readAllLines(reportDir.resolve("consent-considered-resources.csv"));
            assertThat(consideredResources.getFirst()).isEqualTo("\"Batch-ID\",\"Patient-ID\",\"Resource-ID\",\"Included\",\"Date\"");
            // Patient (no date field, auto-included) and Consent (dateTime at the period start, included) both survive
            assertThat(consideredResources).hasSize(3);
            assertThat(consideredResources).allSatisfy(line -> {
                if (!line.equals(consideredResources.getFirst())) {
                    assertThat(line).contains("\"true\"");
                }
            });
            assertThat(consideredResources).anyMatch(line -> line.contains("Patient/mii-exa-test-data-patient-1"));
            assertThat(consideredResources).anyMatch(line -> line.contains("Consent/mii-exa-test-data-patient-1-consent-1") && line.contains("2024-02-23"));

            clearDirectory(jobId);
        } finally {
            // this patient is not part of the fixed test population loaded in @BeforeAll — remove it so
            // JUnit's method-order shuffling can't make it leak into other tests' cohort-query assertions
            // (e.g. testFlare/testCql), regardless of whether this test passes or fails
            deleteConsentTestPatient();
        }
    }

    private void deleteConsentTestPatient() {
        webClient.delete().uri("/Consent/mii-exa-test-data-patient-1-consent-1").retrieve().toBodilessEntity().onErrorComplete().block();
        webClient.delete().uri("/Patient/mii-exa-test-data-patient-1").retrieve().toBodilessEntity().onErrorComplete().block();
    }

    void testExecutor(String filePath, String url, HttpHeaders headers) {
        TestRestTemplate restTemplate = new TestRestTemplate();
        try {
            String fileContent = Files.readString(Paths.get(filePath), StandardCharsets.UTF_8);
            HttpEntity<String> entity = new HttpEntity<>(fileContent, headers);

            try {
                long start = System.nanoTime();
                ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);

                assertThat(response.getStatusCode().value()).isEqualTo(202);
                assertThat(durationSecondsSince(start)).isLessThan(1);

                List<String> locations = response.getHeaders().get("Content-Location");
                assertThat(locations).hasSize(1);

                pollStatusEndpoint(restTemplate, headers, locations.getFirst(), 200);
                clearDirectory(locations.getFirst().substring(locations.getFirst().lastIndexOf('/')));
            } catch (HttpStatusCodeException e) {
                logger.error("HTTP Status code error: {}", e.getStatusCode(), e);
                Assertions.fail("HTTP request failed with status code: " + e.getStatusCode());
            }

        } catch (IOException e) {
            logger.error("CRTDL file not found", e);
        }
    }

    private void pollStatusEndpoint(TestRestTemplate restTemplate, HttpHeaders headers, String statusUrl, int expectedCode) {
        boolean completed = false;
        int i = 0;

        while (!completed) {
            try {
                i++;
                HttpEntity<String> entity = new HttpEntity<>(null, headers);
                ResponseEntity<String> response = restTemplate.exchange(statusUrl, HttpMethod.GET, entity, String.class);

                logger.trace("Poll {}: status={}, body={}", i, response.getStatusCode(), response.getBody());

                if (response.getStatusCode().value() == expectedCode) {
                    completed = true;
                    logger.info("Final status code {} received after {} polls", expectedCode, i);
                    assertThat(expectedCode).isEqualTo(response.getStatusCode().value());

                    logger.debug(response.getBody());
                    if (response.getStatusCode().is4xxClientError() || response.getStatusCode().is5xxServerError()) {
                        assertThat(context.newJsonParser().parseResource(response.getBody())).isInstanceOf(OperationOutcome.class);
                    }
                } else if (response.getStatusCode().is4xxClientError() || response.getStatusCode().is5xxServerError()) {
                    logger.error(response.getBody());
                    Assertions.fail("Polling failed with unexpected error status: " + response.getStatusCode());
                }

                if (i >= 100) {
                    Assertions.fail("Polling failed: exceeded maximum attempts");
                }

            } catch (HttpStatusCodeException e) {
                logger.error("HTTP Status code error: {}", e.getStatusCode(), e);
                logger.error("Response Body: {}", e.getResponseBodyAsString());
                if (e.getStatusCode().is4xxClientError() || e.getStatusCode().is5xxServerError()) {
                    Assertions.fail("Polling status endpoint failed with status code: " + e.getStatusCode());
                }
            }

            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Polling was interrupted", e);
            }
        }
    }

    @Test
    void invalidCohortDefinitionDoesNotCrashPipeline() throws IOException {
        TestRestTemplate restTemplate = new TestRestTemplate();
        HttpHeaders headers = new HttpHeaders();
        headers.add("content-type", "application/fhir+json");

        String fileContent = Files.readString(
                Paths.get("src/test/resources/CRTDL_Parameters/Parameters_invalid_cohort.json"),
                StandardCharsets.UTF_8
        );
        HttpEntity<String> entity = new HttpEntity<>(fileContent, headers);

        long start = System.nanoTime();
        ResponseEntity<String> response = restTemplate.exchange(
                "http://localhost:" + port + "/fhir/$extract-data",
                HttpMethod.POST,
                entity,
                String.class
        );

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(durationSecondsSince(start)).isLessThan(1);

        List<String> locations = response.getHeaders().get("Content-Location");
        assertThat(locations).hasSize(1);

        pollStatusEndpoint(restTemplate, headers, locations.getFirst(), 500);

        testExecutor(
                "src/test/resources/CRTDL_Parameters/Parameters_observation_all_fields_without_refs.json",
                "http://localhost:" + port + "/fhir/$extract-data",
                headers
        );

        clearDirectory(locations.getFirst().substring(locations.getFirst().lastIndexOf('/')));
    }

    private void clearDirectory(String jobId) throws IOException {
        Path jobDir = resultFileManager.getJobDirectory(jobId);

        if (jobDir != null && Files.exists(jobDir)) {
            try (Stream<Path> walk = Files.walk(jobDir)) {
                walk.sorted(Comparator.reverseOrder())
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (IOException e) {
                                logger.error("Failed to delete file: {}", path, e);
                            }
                        });
            }
            logger.info("Cleared job directory: {}", jobDir);
        }
    }

    @Nested
    class Endpoint {

        @ParameterizedTest
        @ValueSource(strings = {
                "src/test/resources/CRTDL_Parameters/Parameters_observation_all_fields_without_refs.json",
                "src/test/resources/CRTDL_Parameters/Parameters_observation_all_fields_without_refs_patients.json"
        })
        void validObservation(String parametersFile) {
            HttpHeaders headers = new HttpHeaders();
            headers.add("content-type", "application/fhir+json");
            testExecutor(parametersFile, "http://localhost:" + port + "/fhir/$extract-data", headers);
        }

        @Test
        void emptyRequestBodyReturnsBadRequest() {
            TestRestTemplate restTemplate = new TestRestTemplate();
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.valueOf("application/fhir+json"));
            HttpEntity<String> entity = new HttpEntity<>("", headers);

            ResponseEntity<String> response =
                    restTemplate.postForEntity("http://localhost:" + port + "/fhir/$extract-data", entity, String.class);

            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(response.getBody()).contains("OperationOutcome");
            assertThat(response.getBody()).contains("Empty request body");
        }

        @Test
        void wrongMethodReturnsMethodNotAllowed() {
            TestRestTemplate restTemplate = new TestRestTemplate();

            ResponseEntity<String> response = restTemplate.getForEntity(
                    "http://localhost:" + port + "/fhir/Task/{id}/$pause", String.class, UUID.randomUUID());

            assertThat(response.getStatusCode().value()).isEqualTo(405);
            assertThat(response.getHeaders().getAllow()).containsExactly(HttpMethod.POST);
            assertThat(response.getBody()).contains("OperationOutcome");
        }

        @Test
        void invalidCRTDLReturnsBadRequest() throws IOException {
            TestRestTemplate restTemplate = new TestRestTemplate();
            HttpHeaders headers = new HttpHeaders();
            headers.add("content-type", "application/fhir+json");

            String fileContent = Files.readString(
                    Paths.get("src/test/resources/CRTDL_Parameters/Parameters_invalid_CRTDL.json"),
                    StandardCharsets.UTF_8
            );

            HttpEntity<String> entity = new HttpEntity<>(fileContent, headers);

            long start = System.nanoTime();
            ResponseEntity<String> response = restTemplate.exchange(
                    "http://localhost:" + port + "/fhir/$extract-data",
                    HttpMethod.POST,
                    entity,
                    String.class
            );

            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(durationSecondsSince(start)).isLessThan(1);
        }

        @Test
        void testPayloadJustBelow2Mb() {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.valueOf("application/fhir+json"));

            String payload = buildJsonPayload(2 * 1024 * 1024 - 50);

            TestRestTemplate restTemplate = new TestRestTemplate();
            HttpEntity<String> entity = new HttpEntity<>(payload, headers);

            ResponseEntity<String> response = restTemplate.postForEntity(
                    "http://localhost:" + port + "/fhir/$extract-data",
                    entity,
                    String.class
            );

            assertThat(response.getStatusCode().value()).isEqualTo(400);
        }

        @Test
        void testPayloadJustAbove2Mb() {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.valueOf("application/fhir+json"));

            String payload = buildJsonPayload(2 * 1024 * 1024 + 50);

            TestRestTemplate restTemplate = new TestRestTemplate();
            HttpEntity<String> entity = new HttpEntity<>(payload, headers);

            ResponseEntity<String> response = restTemplate.postForEntity(
                    "http://localhost:" + port + "/fhir/$extract-data",
                    entity,
                    String.class
            );

            assertThat(response.getStatusCode().is5xxServerError()).isTrue();
        }

        private String buildJsonPayload(int sizeInBytes) {
            return "{\"parameter\":[{\"name\":\"data\",\"valueString\":\"" +
                    "x".repeat(Math.max(0, sizeInBytes)) +
                    "\"}]}";
        }
    }

    private static Map<String, AnnotatedAttributeGroup> byId(List<AnnotatedAttributeGroup> groups) {
        return groups.stream().collect(Collectors.toMap(AnnotatedAttributeGroup::id, g -> g));
    }
}
