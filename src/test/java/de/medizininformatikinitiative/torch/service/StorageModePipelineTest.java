package de.medizininformatikinitiative.torch.service;

import ca.uhn.fhir.context.FhirContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.medizininformatikinitiative.torch.consent.ConsentValidator;
import de.medizininformatikinitiative.torch.management.CompartmentManager;
import de.medizininformatikinitiative.torch.management.ProcessedGroupFactory;
import de.medizininformatikinitiative.torch.management.TestPatientLinkResolver;
import de.medizininformatikinitiative.torch.model.consent.PatientBatchWithConsent;
import de.medizininformatikinitiative.torch.model.crtdl.Crtdl;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import de.medizininformatikinitiative.torch.model.fhir.Query;
import de.medizininformatikinitiative.torch.model.management.GroupsToProcess;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.management.PatientResourceBundle;
import de.medizininformatikinitiative.torch.model.management.ResourceStorage;
import de.medizininformatikinitiative.torch.model.mapping.DseMappingTreeBase;
import de.medizininformatikinitiative.torch.model.consent.ConsentCodeConfig;
import de.medizininformatikinitiative.torch.setup.IntegrationTestSetup;
import de.medizininformatikinitiative.torch.util.ProfileMustHaveChecker;
import de.medizininformatikinitiative.torch.diagnostics.redaction.RedactionIssues;
import de.medizininformatikinitiative.torch.util.ReferenceExtractor;
import de.medizininformatikinitiative.torch.util.ReferenceHandler;
import de.medizininformatikinitiative.torch.util.ResourceClassifier;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.DomainResource;
import org.hl7.fhir.r4.model.Resource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs one patient batch through load, reference resolution, cascading delete and copy/redact, and checks that every
 * {@link ResourceStorage} yields the same output and diagnostics as {@link ResourceStorage#LIVE}.
 */
class StorageModePipelineTest {

    private static final String PATIENT_PROFILE = "https://www.medizininformatik-initiative.de/fhir/core/modul-person/StructureDefinition/PatientPseudonymisiert";
    private static final String ENCOUNTER_PROFILE = "https://www.medizininformatik-initiative.de/fhir/core/modul-fall/StructureDefinition/KontaktGesundheitseinrichtung";
    private static final String CONDITION_PROFILE = "https://www.medizininformatik-initiative.de/fhir/core/modul-diagnose/StructureDefinition/Diagnose";

    private static final String CRTDL = """
            {
              "cohortDefinition": {},
              "dataExtraction": {
                "attributeGroups": [
                  {
                    "id": "patients",
                    "groupReference": "%s",
                    "attributes": [{"attributeRef": "Patient.gender", "mustHave": false}]
                  },
                  {
                    "id": "enc",
                    "groupReference": "%s",
                    "attributes": [
                      {"attributeRef": "Encounter.status", "mustHave": false},
                      {"attributeRef": "Encounter.period", "mustHave": true},
                      {"attributeRef": "Encounter.diagnosis.condition", "mustHave": false, "linkedGroups": ["diag"]}
                    ]
                  },
                  {
                    "id": "diag",
                    "groupReference": "%s",
                    "includeReferenceOnly": true,
                    "attributes": [{"attributeRef": "Condition.code", "mustHave": true}]
                  }
                ]
              }
            }
            """.formatted(PATIENT_PROFILE, ENCOUNTER_PROFILE, CONDITION_PROFILE);

    /**
     * Encounter e1 links Condition/a, its versioned form Condition/a/_history/2 in the same attribute, and
     * Condition/b, which violates the must-have of its group. Encounter e2 violates the must-have of its own group.
     */
    private static final List<String> SERVER_RESOURCES = List.of("""
                    {"resourceType": "Patient", "id": "p1", "meta": {"profile": ["%s"]}, "gender": "female"}
                    """.formatted(PATIENT_PROFILE), """
                    {"resourceType": "Encounter", "id": "e1", "meta": {"profile": ["%s"]}, "status": "finished",
                     "class": {"system": "http://terminology.hl7.org/CodeSystem/v3-ActCode", "code": "IMP"},
                     "subject": {"reference": "Patient/p1"}, "period": {"start": "2024-01-01"},
                     "diagnosis": [
                       {"condition": {"reference": "Condition/a"}},
                       {"condition": {"reference": "Condition/a/_history/2"}},
                       {"condition": {"reference": "Condition/b"}}
                     ]}
                    """.formatted(ENCOUNTER_PROFILE), """
                    {"resourceType": "Encounter", "id": "e2", "meta": {"profile": ["%s"]}, "status": "finished",
                     "class": {"system": "http://terminology.hl7.org/CodeSystem/v3-ActCode", "code": "IMP"},
                     "subject": {"reference": "Patient/p1"}}
                    """.formatted(ENCOUNTER_PROFILE), """
                    {"resourceType": "Condition", "id": "a", "meta": {"profile": ["%s"]},
                     "code": {"coding": [{"system": "http://fhir.de/CodeSystem/bfarm/icd-10-gm", "code": "E13.0"}]},
                     "subject": {"reference": "Patient/p1"}}
                    """.formatted(CONDITION_PROFILE), """
                    {"resourceType": "Condition", "id": "b", "meta": {"profile": ["%s"]},
                     "subject": {"reference": "Patient/p1"}}
                    """.formatted(CONDITION_PROFILE));

    /**
     * Bundle and Provenance IDs and timestamps differ per run.
     */
    private static final Pattern VOLATILE = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|\\d{4}-\\d{2}-\\d{2}T[0-9:.+\\-Z]+");
    private static final Pattern ID_PARAM = Pattern.compile("[?&]_id=([^&]+)");

    private static IntegrationTestSetup setup;
    private static FhirContext ctx;
    private static CompartmentManager compartmentManager;
    private static ConsentValidator consentValidator;
    private static GroupsToProcess groups;
    private static String liveOutput;

    @BeforeAll
    static void setUp() throws Exception {
        setup = new IntegrationTestSetup();
        ctx = setup.fhirContext();
        compartmentManager = new CompartmentManager("compartmentdefinition-patient.json");
        consentValidator = new ConsentValidator(ctx, new ObjectMapper().readTree(new File("mappings/type_to_consent.json")),
                TestPatientLinkResolver.get());
        var validator = new CrtdlValidatorService(setup.structureDefinitionHandler(),
                new StandardAttributeGenerator(compartmentManager, setup.structureDefinitionHandler(), TestPatientLinkResolver.get()),
                new ConsentCodeConfig(List.of()), setup.fhirPathBuilder(), ctx);
        var crtdl = new ObjectMapper().readValue(CRTDL, Crtdl.class);
        groups = new ProcessedGroupFactory(compartmentManager).create(validator.validateAndAnnotate(crtdl));
        liveOutput = extract(ResourceStorage.LIVE);
    }

    @ParameterizedTest
    @EnumSource(ResourceStorage.class)
    void outputMatchesLive(ResourceStorage storage) throws IOException {
        assertThat(liveOutput)
                .contains("\"url\":\"Encounter/e1\"", "\"url\":\"Condition/a\"", "MUST_HAVE")
                .doesNotContain("\"url\":\"Encounter/e2\"", "Condition/b", "_history");
        assertThat(extract(storage)).isEqualTo(liveOutput);
    }

    private static String extract(ResourceStorage storage) throws IOException {
        DataStore dataStore = mockDataStore();
        DseMappingTreeBase mappingTree = mock(DseMappingTreeBase.class);
        var classifier = new ResourceClassifier(new ProfileMustHaveChecker(ctx), new ReferenceExtractor(ctx));
        var loader = new DirectResourceLoader(dataStore, mappingTree, classifier, consentValidator, TestPatientLinkResolver.get(), storage);
        var bundleLoader = new ReferenceBundleLoader(compartmentManager, dataStore, consentValidator, 100, mappingTree, classifier, storage);
        var resolver = new ReferenceResolver(compartmentManager, new ReferenceHandler(classifier), classifier, bundleLoader);
        var copierRedacter = new BatchCopierRedacter(setup.copier(), setup.redaction());

        var batch = loader.directLoadPatientCompartment(groups.directPatientCompartmentGroups(), groups.allGroups(),
                        PatientBatchWithConsent.fromBatch(PatientBatch.of("p1")))
                .flatMap(loaded -> resolver.resolvePatientBatch(loaded, groups.allGroups()))
                .map(resolved -> new CascadingDelete().handlePatientBatch(resolved, groups.allGroups()))
                .block();

        StringWriter out = new StringWriter();
        for (PatientResourceBundle patient : batch.bundles().values().stream()
                .sorted(Comparator.comparing(PatientResourceBundle::patientId)).toList()) {
            copierRedacter.transformBundle(ExtractionResourceBundle.of(patient), groups.allGroups(),
                    batch.batchExclusions(), patient.patientId(), new RedactionIssues()).writeToFhirBundle(ctx, out, "extraction");
        }
        batch.batchExclusions().getResourceExclusions().stream().map(Object::toString).sorted()
                .forEach(line -> out.append(line).append('\n'));
        return VOLATILE.matcher(out.toString()).replaceAll("*");
    }

    /**
     * Answers searches with every server resource of the queried type and batch requests with the resources whose
     * IDs they name, each call with newly parsed resources, as a FHIR server would.
     */
    private static DataStore mockDataStore() {
        DataStore dataStore = mock(DataStore.class);
        when(dataStore.search(any(Query.class), any())).thenAnswer(invocation -> {
            Query query = invocation.getArgument(0);
            return Flux.fromIterable(parsedResources().stream()
                    .filter(r -> r.fhirType().equals(query.type()))
                    .map(DomainResource.class::cast)
                    .toList());
        });
        when(dataStore.executeBundle(any(Bundle.class))).thenAnswer(invocation -> {
            Bundle request = invocation.getArgument(0);
            return Mono.just(request.getEntry().stream()
                    .flatMap(entry -> requested(entry.getRequest().getUrl()).stream())
                    .toList());
        });
        return dataStore;
    }

    private static List<Resource> requested(String url) {
        String type = url.substring(0, url.indexOf('?'));
        Matcher ids = ID_PARAM.matcher(url);
        Set<String> wanted = ids.find()
                ? Arrays.stream(URLDecoder.decode(ids.group(1), StandardCharsets.UTF_8).split(",")).collect(Collectors.toSet())
                : Set.of();
        return parsedResources().stream()
                .filter(r -> r.fhirType().equals(type) && wanted.contains(r.getIdPart()))
                .toList();
    }

    private static List<Resource> parsedResources() {
        var parser = ctx.newJsonParser();
        return SERVER_RESOURCES.stream().map(json -> (Resource) parser.parseResource(json)).toList();
    }
}
