package de.medizininformatikinitiative.torch.service;

import de.medizininformatikinitiative.torch.model.management.ResourceStorage;
import de.medizininformatikinitiative.torch.model.management.StoredResource;
import ca.uhn.fhir.context.FhirContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.medizininformatikinitiative.torch.consent.ConsentCheckOutcome;
import de.medizininformatikinitiative.torch.consent.ConsentCheckResult;
import de.medizininformatikinitiative.torch.consent.ConsentValidator;
import de.medizininformatikinitiative.torch.diagnostics.BatchDiagnostics;
import de.medizininformatikinitiative.torch.diagnostics.MustHaveEvaluation;
import de.medizininformatikinitiative.torch.diagnostics.consent.ConsentConsideredResourceEvent;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.BatchExclusions;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.PatientExclusionEvent;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.PatientExclusionReason;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.PatientExclusionStage;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.ResourceExclusionEvent;
import de.medizininformatikinitiative.torch.exceptions.MustHaveViolatedException;
import de.medizininformatikinitiative.torch.management.TestPatientLinkResolver;
import de.medizininformatikinitiative.torch.model.consent.NonContinuousPeriod;
import de.medizininformatikinitiative.torch.model.consent.PatientBatchWithConsent;
import de.medizininformatikinitiative.torch.model.consent.Period;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttribute;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttributeGroup;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.fhir.Query;
import de.medizininformatikinitiative.torch.model.management.PatientResourceBundle;
import de.medizininformatikinitiative.torch.model.management.ResourceBundle;
import de.medizininformatikinitiative.torch.model.management.ResourceGroup;
import de.medizininformatikinitiative.torch.model.mapping.DseMappingTreeBase;
import de.medizininformatikinitiative.torch.util.ProfileMustHaveChecker;
import de.medizininformatikinitiative.torch.util.ReferenceExtractor;
import de.medizininformatikinitiative.torch.util.ResourceClassifier;
import org.hl7.fhir.r4.model.Account;
import org.hl7.fhir.r4.model.Coverage;
import org.hl7.fhir.r4.model.DateTimeType;
import org.hl7.fhir.r4.model.DomainResource;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Procedure;
import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.io.File;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static de.medizininformatikinitiative.torch.diagnostics.exclusions.ResourceExclusionReason.CONSENT;
import static de.medizininformatikinitiative.torch.diagnostics.exclusions.ResourceExclusionReason.MULTIPLE_PATIENTS;
import static de.medizininformatikinitiative.torch.diagnostics.exclusions.ResourceExclusionReason.MUST_HAVE;
import static de.medizininformatikinitiative.torch.diagnostics.exclusions.ResourceExclusionReason.PATIENT_NOT_FOUND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DirectResourceLoaderTest {

    @Mock
    DataStore dataStore;

    @Mock
    ConsentValidator consentValidator;

    @Mock
    DseMappingTreeBase dseMappingTreeBase;

    @Mock
    ProfileMustHaveChecker profileMustHaveChecker;

    @Mock
    ReferenceExtractor referenceExtractor;

    static Map<String, AnnotatedAttributeGroup> byId(List<AnnotatedAttributeGroup> groups) {
        return groups.stream().collect(Collectors.toMap(AnnotatedAttributeGroup::id, g -> g));
    }

    DirectResourceLoader directResourceLoader;

    @BeforeEach
    void setUp() {
        directResourceLoader = new DirectResourceLoader(
                dataStore,
                dseMappingTreeBase,
                new ResourceClassifier(profileMustHaveChecker, referenceExtractor),
                consentValidator,
                TestPatientLinkResolver.get(),
                ResourceStorage.LIVE
        );
    }

    @Nested
    class ProcessCoreAttributeGroupCoverage {

        @Test
        void processCoreAttributeGroup_withoutMustHave_andNoResources_completes() {
            var attr = new AnnotatedAttribute("Observation.code", "Observation.code", false);
            var group = new AnnotatedAttributeGroup("core", "Observation", "groupId", List.of(attr), List.of());

            when(dataStore.search(any(Query.class), eq(DomainResource.class)))
                    .thenReturn(Flux.empty());

            ResourceBundle bundle = spy(new ResourceBundle());

            StepVerifier.create(directResourceLoader.processCoreAttributeGroup(group, Map.of(group.id(), group), bundle, BatchExclusions.empty()))
                    .verifyComplete();
        }

        @Test
        void processCoreAttributeGroup_withMustHave_andNoResources_errors() {
            var attr = new AnnotatedAttribute("Observation.code", "Observation.code", true);
            var group = new AnnotatedAttributeGroup("core", "Observation", "groupId", List.of(attr), List.of());

            when(dataStore.search(any(Query.class), eq(DomainResource.class)))
                    .thenReturn(Flux.empty());

            ResourceBundle bundle = spy(new ResourceBundle());

            StepVerifier.create(directResourceLoader.processCoreAttributeGroup(group, Map.of(group.id(), group), bundle, BatchExclusions.empty()))
                    .expectError(MustHaveViolatedException.class)
                    .verify();
        }

        @Test
        void processCoreAttributeGroup_nonApplicable_putsInvalidWithoutMustHaveDiagnostic() {
            var attr = new AnnotatedAttribute("Observation.code", "Observation.code", true);
            var group = new AnnotatedAttributeGroup("core", "Observation", "groupId", List.of(attr), List.of());

            Observation obs = new Observation();
            obs.setId("Observation/xyz");

            when(dataStore.search(any(Query.class), eq(DomainResource.class)))
                    .thenReturn(Flux.just(obs));

            MustHaveEvaluation eval = new MustHaveEvaluation.NotApplicable();
            when(profileMustHaveChecker.evaluateFirst(eq(obs), eq(group), any())).thenReturn(eval);

            ResourceBundle bundle = spy(new ResourceBundle());
            BatchExclusions batchExclusions = BatchExclusions.empty();

            StepVerifier.create(directResourceLoader.processCoreAttributeGroup(group, Map.of(group.id(), group), bundle, batchExclusions))
                    .expectError(MustHaveViolatedException.class)
                    .verify();

            verify(bundle).put(obs, ResourceStorage.LIVE, "core", false);

            assertThat(batchExclusions.getResourceExclusions()).isEmpty();
        }

        @Test
        void shouldPutValidTrue_andComplete_whenAtLeastOneResourceIsValid() {
            var attr = new AnnotatedAttribute("Observation.subject", "Observation.subject", true);
            var groupRef = "http://example.org/StructureDefinition/test";
            var group = new AnnotatedAttributeGroup("core", "Observation", groupRef, List.of(attr), List.of());

            Observation obs = new Observation();
            obs.setId("Observation/xyz");

            when(dataStore.search(any(Query.class), eq(DomainResource.class)))
                    .thenReturn(Flux.just(obs));

            MustHaveEvaluation ok = new MustHaveEvaluation.Fulfilled();

            when(profileMustHaveChecker.evaluateFirst(eq(obs), eq(group), any()))
                    .thenReturn(ok);

            ResourceBundle bundle = spy(new ResourceBundle());

            StepVerifier.create(directResourceLoader.processCoreAttributeGroup(group, Map.of(group.id(), group), bundle, BatchExclusions.empty()))
                    .verifyComplete();

            verify(bundle).put(obs, ResourceStorage.LIVE, "core", true);
        }

        @Test
        void shouldPutValidFalse_andThenError_whenMustHaveAndNoValidResource() {
            var attr = new AnnotatedAttribute("Observation.subject", "Observation.subject", true);
            var groupRef = "http://example.org/StructureDefinition/test";
            var group = new AnnotatedAttributeGroup("core", "Observation", groupRef, List.of(attr), List.of());

            Observation obs = new Observation();
            obs.setId("Observation/xyz");

            when(dataStore.search(any(Query.class), eq(DomainResource.class)))
                    .thenReturn(Flux.just(obs));

            MustHaveEvaluation violated = new MustHaveEvaluation.Violated(attr);

            when(profileMustHaveChecker.evaluateFirst(eq(obs), eq(group), any()))
                    .thenReturn(violated);

            ResourceBundle bundle = spy(new ResourceBundle());
            BatchExclusions batchExclusions = BatchExclusions.empty();

            StepVerifier.create(directResourceLoader.processCoreAttributeGroup(group, Map.of(group.id(), group), bundle, batchExclusions))
                    .expectError(MustHaveViolatedException.class)
                    .verify();

            verify(bundle).put(obs, ResourceStorage.LIVE, "core", false);

            assertThat(batchExclusions.getResourceExclusions()).containsExactly(new ResourceExclusionEvent(MUST_HAVE, group.id(), "Observation/xyz", "",
                    "Observation.subject", ""));
        }
    }

    @Nested
    class ProcessPatientAttributeGroups {
        @Test
        void processPatientAttributeGroups_consentDenied_dropsResource_andCountsDiagnostic() {
            var attr = new AnnotatedAttribute("Observation.code", "Observation.code", false);
            var group = new AnnotatedAttributeGroup("test", "Observation", "groupRef", List.of(attr), List.of());

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = new PatientBatchWithConsent(
                    Map.of("1", patientBundle),
                    true,
                    new ResourceBundle(),
                    UUID.randomUUID(),
                    BatchDiagnostics.empty()
            );
            var safeSet = new HashSet<>(List.of("1"));

            Observation observation = new Observation();
            observation.setId("Observation/xyz");
            observation.setSubject(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));
            when(consentValidator.checkConsent(eq(observation), eq("1"), eq(batchWithConsent)))
                    .thenReturn(ConsentCheckResult.of(ConsentCheckOutcome.OUTSIDE_PERIODS));


            StepVerifier.create(directResourceLoader.processPatientAttributeGroups(
                            List.of(group),
                            byId(List.of(group)),
                            batchWithConsent,
                            safeSet
                    ))
                    .assertNext(res -> {
                        assertThat(res.get("1").bundle().cache())
                                .doesNotContainKey(ExtractionId.fromRelativeUrl("Observation/xyz"));
                    })
                    .verifyComplete();

            assertThat(batchWithConsent.diagnostics().batchExclusions().getResourceExclusions()).containsExactly(
                    new ResourceExclusionEvent(CONSENT, "test", "Observation/xyz", "1", "", "OUTSIDE_PERIODS")
            );
        }

        @Test
        void processPatientAttributeGroups_noPatientResourceBundle_dropsResource_withNoPatientBundleDetail() {
            var attr = new AnnotatedAttribute("Observation.code", "Observation.code", false);
            var group = new AnnotatedAttributeGroup("test", "Observation", "groupRef", List.of(attr), List.of());

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = new PatientBatchWithConsent(
                    Map.of("1", patientBundle),
                    true,
                    new ResourceBundle(),
                    UUID.randomUUID(),
                    BatchDiagnostics.empty().withConsentDiagnosticsEnabled(true)
            );
            var safeSet = new HashSet<>(List.of("1"));

            Observation observation = new Observation();
            observation.setId("Observation/xyz");
            observation.setSubject(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));
            // ConsentValidator found the resource's patient ID but no tracked PatientResourceBundle for it —
            // a reportable outcome, not an empty result
            when(consentValidator.checkConsent(eq(observation), eq("1"), eq(batchWithConsent)))
                    .thenReturn(ConsentCheckResult.of(ConsentCheckOutcome.NO_PATIENT_BUNDLE));

            StepVerifier.create(directResourceLoader.processPatientAttributeGroups(
                            List.of(group),
                            byId(List.of(group)),
                            batchWithConsent,
                            safeSet
                    ))
                    .assertNext(res -> {
                        assertThat(res.get("1").bundle().cache())
                                .doesNotContainKey(ExtractionId.fromRelativeUrl("Observation/xyz"));
                    })
                    .verifyComplete();

            assertThat(batchWithConsent.diagnostics().batchExclusions().getResourceExclusions()).containsExactly(
                    new ResourceExclusionEvent(CONSENT, "test", "Observation/xyz", "1", "", "NO_PATIENT_BUNDLE")
            );
            assertThat(batchWithConsent.diagnostics().consentDiagnostics().getConsideredResources()).containsExactly(
                    new ConsentConsideredResourceEvent("1", "Observation/xyz", false, "")
            );
        }

        @Test
        void processPatientAttributeGroups_consentIncluded_withDiagnosticsEnabled_keepsResource_andRecordsConsidered() {
            var attr = new AnnotatedAttribute("Observation.code", "Observation.code", false);
            var group = new AnnotatedAttributeGroup("test", "Observation", "groupRef", List.of(attr), List.of());

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = new PatientBatchWithConsent(
                    Map.of("1", patientBundle),
                    true,
                    new ResourceBundle(),
                    UUID.randomUUID(),
                    BatchDiagnostics.empty().withConsentDiagnosticsEnabled(true)
            );
            var safeSet = new HashSet<>(List.of("1"));

            Observation observation = new Observation();
            observation.setId("Observation/xyz");
            observation.setSubject(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));
            when(consentValidator.checkConsent(eq(observation), eq("1"), eq(batchWithConsent)))
                    .thenReturn(ConsentCheckResult.of(ConsentCheckOutcome.IN_PERIOD));
            when(profileMustHaveChecker.evaluateFirst(eq(observation), eq(group), any()))
                    .thenReturn(new MustHaveEvaluation.Fulfilled());

            StepVerifier.create(directResourceLoader.processPatientAttributeGroups(
                            List.of(group),
                            byId(List.of(group)),
                            batchWithConsent,
                            safeSet
                    ))
                    .assertNext(res -> {
                        assertThat(res.get("1").bundle().cache())
                                .isEqualTo(Map.of(
                                        ExtractionId.fromRelativeUrl("Observation/xyz"),
                                        Optional.of(new StoredResource.Live(observation))
                                ));
                    })
                    .verifyComplete();

            assertThat(batchWithConsent.diagnostics().batchExclusions().getResourceExclusions()).isEmpty();
            assertThat(batchWithConsent.diagnostics().consentDiagnostics().getConsideredResources()).containsExactly(
                    new ConsentConsideredResourceEvent("1", "Observation/xyz", true, "")
            );
        }

        @Test
        void processPatientAttributeGroups_patientLinkedViaBeneficiary_isLoadedIntoPatientBundle() {
            var group = new AnnotatedAttributeGroup("coverage", "Coverage", "groupRef", List.of(), List.of());
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(new PatientResourceBundle("1")));

            Coverage coverage = new Coverage();
            coverage.setId("Coverage/cov");
            coverage.setBeneficiary(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(coverage));
            when(profileMustHaveChecker.evaluateFirst(eq(coverage), eq(group), any()))
                    .thenReturn(new MustHaveEvaluation.Fulfilled());

            StepVerifier.create(directResourceLoader.processPatientAttributeGroups(
                            List.of(group),
                            byId(List.of(group)), batchWithConsent, new HashSet<>(List.of("1"))))
                    .assertNext(res -> assertThat(res.get("1").bundle().cache())
                            .containsKey(ExtractionId.fromRelativeUrl("Coverage/cov")))
                    .verifyComplete();
        }

        @Test
        void processPatientAttributeGroups_severalPatientsLinked_recordsMultiplePatients() {
            var group = new AnnotatedAttributeGroup("account", "Account", "groupRef", List.of(), List.of());
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(new PatientResourceBundle("1")));

            Account account = new Account();
            account.setId("Account/acc");
            account.addSubject(new Reference("Practitioner/x"));
            account.addSubject(new Reference("Patient/2"));
            account.addSubject(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(account));

            StepVerifier.create(directResourceLoader.processPatientAttributeGroups(
                            List.of(group),
                            byId(List.of(group)), batchWithConsent, new HashSet<>(List.of("1"))))
                    .assertNext(res -> assertThat(res.get("1").bundle().cache())
                            .doesNotContainKey(ExtractionId.fromRelativeUrl("Account/acc")))
                    .verifyComplete();
            assertThat(batchWithConsent.diagnostics().batchExclusions().getResourceExclusions()).containsExactly(
                    new ResourceExclusionEvent(MULTIPLE_PATIENTS, "account", "Account/acc", "", "", "")
            );
        }

        @Test
        void processPatientAttributeGroups_samePatientLinkedTwice_isLoaded() {
            var group = new AnnotatedAttributeGroup("account", "Account", "groupRef", List.of(), List.of());
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(new PatientResourceBundle("1")));

            Account account = new Account();
            account.setId("Account/acc");
            account.addSubject(new Reference("Patient/1"));
            account.addSubject(new Reference("Practitioner/x"));
            account.addSubject(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(account));
            when(profileMustHaveChecker.evaluateFirst(eq(account), eq(group), any()))
                    .thenReturn(new MustHaveEvaluation.Fulfilled());

            StepVerifier.create(directResourceLoader.processPatientAttributeGroups(
                            List.of(group),
                            byId(List.of(group)), batchWithConsent, new HashSet<>(List.of("1"))))
                    .assertNext(res -> assertThat(res.get("1").bundle().cache())
                            .containsKey(ExtractionId.fromRelativeUrl("Account/acc")))
                    .verifyComplete();
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void processPatientAttributeGroups_noPatientLinked_recordsPatientNotFoundOnce(boolean applyConsent) {
            var group = new AnnotatedAttributeGroup("coverage", "Coverage", "groupRef", List.of(), List.of());
            var batchWithConsent = new PatientBatchWithConsent(
                    Map.of("1", new PatientResourceBundle("1")),
                    applyConsent,
                    new ResourceBundle(),
                    UUID.randomUUID(),
                    BatchDiagnostics.empty().withConsentDiagnosticsEnabled(true)
            );

            Coverage coverage = new Coverage();
            coverage.setId("Coverage/cov");
            coverage.setBeneficiary(new Reference("RelatedPerson/r"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(coverage));

            StepVerifier.create(directResourceLoader.processPatientAttributeGroups(
                            List.of(group),
                            byId(List.of(group)), batchWithConsent, new HashSet<>(List.of("1"))))
                    .assertNext(res -> assertThat(res.get("1").bundle().cache())
                            .doesNotContainKey(ExtractionId.fromRelativeUrl("Coverage/cov")))
                    .verifyComplete();

            assertThat(batchWithConsent.diagnostics().batchExclusions().getResourceExclusions()).containsExactly(
                    new ResourceExclusionEvent(PATIENT_NOT_FOUND, "coverage", "Coverage/cov", "", "", "")
            );
        }

        @Test
        void processPatientAttributeGroups_nonApplicable_marksInvalid_andRemovesPatientFromSafeSet() {
            var mustHaveAttr = new AnnotatedAttribute("Observation.code", "Observation.code", true);
            var group = new AnnotatedAttributeGroup("test", "Observation", "groupId", List.of(mustHaveAttr), List.of());

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            Observation observation = new Observation();
            observation.setId("Observation/xyz");
            observation.setSubject(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));

            MustHaveEvaluation eval = new MustHaveEvaluation.NotApplicable();

            when(profileMustHaveChecker.evaluateFirst(eq(observation), eq(group), any())).thenReturn(eval);

            StepVerifier.create(directResourceLoader.processPatientAttributeGroups(
                            List.of(group),
                            byId(List.of(group)),
                            batchWithConsent,
                            safeSet
                    ))
                    .assertNext(processedBatch -> {
                        assertThat(processedBatch.get("1").bundle().cache())
                                .containsEntry(
                                        ExtractionId.fromRelativeUrl("Observation/xyz"),
                                        Optional.of(new StoredResource.Live(observation))
                                );

                        assertThat(processedBatch.get("1").bundle().getValidResourceGroups())
                                .doesNotContain(new ResourceGroup(
                                        ExtractionId.fromRelativeUrl("Observation/xyz"),
                                        "test"
                                ));
                    })
                    .verifyComplete();

            assertThat(safeSet).isEmpty();

            assertThat(batchWithConsent.diagnostics().batchExclusions().getPatientExclusions()).containsExactly(
                    new PatientExclusionEvent(PatientExclusionStage.DIRECT_LOAD, "1", "test", PatientExclusionReason.MUST_HAVE,
                            "found=1 consent-excluded=0 must-have-violated=0")
            );
        }

        @Test
        void directLoadPatientCompartment_mustHaveResourceOutsideConsentWindow_dropsPatient() throws Exception {
            var realConsentValidator = new ConsentValidator(FhirContext.forR4(),
                    new ObjectMapper().readTree(new File("mappings/type_to_consent.json")), TestPatientLinkResolver.get());
            var loader = new DirectResourceLoader(dataStore, dseMappingTreeBase, new ResourceClassifier(profileMustHaveChecker, referenceExtractor),
                    realConsentValidator, TestPatientLinkResolver.get(), ResourceStorage.LIVE);

            var mustHaveAttr = new AnnotatedAttribute("Procedure.code", "Procedure.code", true);
            var group = new AnnotatedAttributeGroup("procedure", "Procedure", "groupId", List.of(mustHaveAttr), List.of());

            var consentWindow = NonContinuousPeriod.of(Period.of(LocalDate.of(2020, 1, 1), LocalDate.of(2025, 12, 31)));
            var outside = new PatientResourceBundle("outside", consentWindow, new ResourceBundle());
            var inside = new PatientResourceBundle("inside", consentWindow, new ResourceBundle());
            var batch = new PatientBatchWithConsent(
                    Map.of("outside", outside, "inside", inside),
                    true,
                    new ResourceBundle(),
                    UUID.randomUUID(),
                    BatchDiagnostics.empty()
            );

            Procedure outsideProcedure = new Procedure();
            outsideProcedure.setId("Procedure/p-outside");
            outsideProcedure.setSubject(new Reference("Patient/outside"));
            outsideProcedure.setPerformed(new DateTimeType("2019-06-01"));

            Procedure insideProcedure = new Procedure();
            insideProcedure.setId("Procedure/p-inside");
            insideProcedure.setSubject(new Reference("Patient/inside"));
            insideProcedure.setPerformed(new DateTimeType("2021-06-01"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(outsideProcedure, insideProcedure));
            when(profileMustHaveChecker.evaluateFirst(any(), eq(group), any())).thenReturn(new MustHaveEvaluation.Fulfilled());

            StepVerifier.create(loader.directLoadPatientCompartment(List.of(group), byId(List.of(group)), batch))
                    .assertNext(result -> assertThat(result.patientBatch().ids()).containsExactly("inside"))
                    .verifyComplete();

            verify(profileMustHaveChecker, never()).evaluateFirst(eq(outsideProcedure), any(), any());
            assertThat(batch.diagnostics().batchExclusions().getResourceExclusions()).containsExactly(
                    new ResourceExclusionEvent(CONSENT, "procedure", "Procedure/p-outside", "outside", "", "OUTSIDE_PERIODS")
            );
            assertThat(batch.diagnostics().batchExclusions().getPatientExclusions()).containsExactly(
                    new PatientExclusionEvent(PatientExclusionStage.DIRECT_LOAD, "outside", "procedure",
                            PatientExclusionReason.CONSENT, "found=1 consent-excluded=1 must-have-violated=0")
            );
        }

        @Test
        void directLoadPatientCompartment_mustHaveGroupWithoutResources_recordsNoResourcesFound() {
            var mustHaveAttr = new AnnotatedAttribute("Observation.code", "Observation.code", true);
            var group = new AnnotatedAttributeGroup("lab", "Observation", "groupId", List.of(mustHaveAttr), List.of());
            var batch = PatientBatchWithConsent.fromList(List.of(new PatientResourceBundle("1")));

            when(dataStore.search(any(), any())).thenReturn(Flux.empty());

            StepVerifier.create(directResourceLoader.directLoadPatientCompartment(List.of(group), byId(List.of(group)), batch))
                    .assertNext(result -> assertThat(result.patientBatch().ids()).isEmpty())
                    .verifyComplete();

            assertThat(batch.diagnostics().batchExclusions().getPatientExclusions()).containsExactly(
                    new PatientExclusionEvent(PatientExclusionStage.DIRECT_LOAD, "1", "lab",
                            PatientExclusionReason.NO_RESOURCES_FOUND, "found=0 consent-excluded=0 must-have-violated=0")
            );
        }

        @Test
        void directLoadPatientCompartment_severalFailingMustHaveGroups_recordsOnlyFirstGroup() {
            var mustHaveAttr = new AnnotatedAttribute("Observation.code", "Observation.code", true);
            var first = new AnnotatedAttributeGroup("first", "Observation", "groupId", List.of(mustHaveAttr), List.of());
            var second = new AnnotatedAttributeGroup("second", "Observation", "groupId", List.of(mustHaveAttr), List.of());
            var batch = PatientBatchWithConsent.fromList(List.of(new PatientResourceBundle("1")));

            when(dataStore.search(any(), any())).thenReturn(Flux.empty());

            StepVerifier.create(directResourceLoader.directLoadPatientCompartment(List.of(first, second), byId(List.of(first, second)), batch))
                    .assertNext(result -> assertThat(result.patientBatch().ids()).isEmpty())
                    .verifyComplete();

            assertThat(batch.diagnostics().batchExclusions().getPatientExclusions())
                    .extracting(PatientExclusionEvent::groupId)
                    .containsExactly("first");
        }

        @Test
        void directLoadPatientCompartment_keepsOnlySafePatients() {
            var mustHaveAttr = new AnnotatedAttribute("Observation.code", "Observation.code", true);
            var group = new AnnotatedAttributeGroup("test", "Observation", "groupId", List.of(mustHaveAttr), List.of());

            var p1 = new PatientResourceBundle("1");
            var p2 = new PatientResourceBundle("2");

            var batch = new PatientBatchWithConsent(
                    Map.of("1", p1, "2", p2),
                    false,
                    new ResourceBundle(),
                    UUID.randomUUID(),
                    BatchDiagnostics.empty()
            );

            Observation obs1 = new Observation();
            obs1.setId("Observation/o1");
            obs1.setSubject(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(obs1));

            MustHaveEvaluation eval = new MustHaveEvaluation.Fulfilled();

            when(profileMustHaveChecker.evaluateFirst(eq(obs1), eq(group), any())).thenReturn(eval);


            StepVerifier.create(directResourceLoader.directLoadPatientCompartment(
                            List.of(group),
                            byId(List.of(group)),
                            batch
                    ))
                    .assertNext(result -> {
                        assertThat(result.bundles()).containsKey("1");
                        assertThat(result.bundles()).doesNotContainKey("2");
                        assertThat(result.patientBatch().ids()).containsExactly("1");
                    })
                    .verifyComplete();
        }

        @Test
        void testIgnoresEmptyFlux() {
            var attribute = new AnnotatedAttribute("Observation.name", "Observation.name", false);
            var attributeGroup = new AnnotatedAttributeGroup("test", "Observation", "groupId", List.of(attribute), List.of());
            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.empty());

            var result = directResourceLoader.processPatientAttributeGroups(
                    List.of(attributeGroup),
                    byId(List.of(attributeGroup)),
                    batchWithConsent,
                    safeSet
            );

            StepVerifier.create(result)
                    .assertNext(res -> {
                        assertThat(res.bundles()).containsKey("1");
                        assertThat(res.get("1").bundle().cache())
                                .doesNotContainKey(ExtractionId.fromRelativeUrl("Observation/xyz"));
                    })
                    .verifyComplete();
        }

        @Test
        void testIgnoresEmptyResource() {
            var attribute = new AnnotatedAttribute("Observation.name", "Observation.name", false);
            var attributeGroup = new AnnotatedAttributeGroup("test", "Observation", "groupId", List.of(attribute), List.of());
            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            Observation observation = new Observation();
            observation.setId("Observation/xyz");
            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));

            var result = directResourceLoader.processPatientAttributeGroups(
                    List.of(attributeGroup),
                    byId(List.of(attributeGroup)),
                    batchWithConsent,
                    safeSet
            );

            StepVerifier.create(result)
                    .assertNext(res -> {
                        assertThat(res.bundles()).containsKey("1");
                        assertThat(res.get("1").bundle().cache())
                                .doesNotContainKey(ExtractionId.fromRelativeUrl("Observation/xyz"));
                    })
                    .verifyComplete();
            assertThat(batchWithConsent.diagnostics().batchExclusions().getResourceExclusions()).containsExactly(
                    new ResourceExclusionEvent(PATIENT_NOT_FOUND, "test", "Observation/xyz", "", "", "")
            );
        }

        @Test
        void testIgnoresObservationOfUnknownPatient() {
            var attribute = new AnnotatedAttribute("Observation.name", "Observation.name", false);
            var attributeGroup = new AnnotatedAttributeGroup("test", "Observation", "groupId", List.of(attribute), List.of());

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            Observation observation = new Observation();
            observation.setId("Observation/xyz");
            observation.setSubject(new Reference("Patient/2"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));

            var result = directResourceLoader.processPatientAttributeGroups(
                    List.of(attributeGroup),
                    byId(List.of(attributeGroup)),
                    batchWithConsent,
                    safeSet
            );

            StepVerifier.create(result)
                    .assertNext(res -> {
                        assertThat(res.bundles()).containsKey("1");
                        assertThat(res.get("1").bundle().cache())
                                .doesNotContainKey(ExtractionId.fromRelativeUrl("Observation/xyz"));
                    })
                    .verifyComplete();
        }

        @Test
        void testIgnoresResourceWithoutPatientReference() {
            var attribute = new AnnotatedAttribute("Observation.name", "Observation.name", false);
            var attributeGroup = new AnnotatedAttributeGroup("test", "Observation", "groupId", List.of(attribute), List.of());
            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            Observation observation = new Observation();
            observation.setId("Observation/xyz");

            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));

            var result = directResourceLoader.processPatientAttributeGroups(
                    List.of(attributeGroup),
                    byId(List.of(attributeGroup)),
                    batchWithConsent,
                    safeSet
            );

            StepVerifier.create(result)
                    .assertNext(res -> {
                        assertThat(res.bundles()).containsKey("1");
                        assertThat(res.get("1").bundle().cache())
                                .doesNotContainKey(ExtractionId.fromRelativeUrl("Observation/xyz"));
                    })
                    .verifyComplete();
        }

        @Test
        void testStoresObservationWithInvalidMustHave() {
            var mustHaveAttr = new AnnotatedAttribute("Observation.id", "Observation.id", true);
            var attributeGroup = new AnnotatedAttributeGroup("test", "Observation", "groupId", List.of(mustHaveAttr), List.of());

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            Observation observation = new Observation();
            observation.setId("Observation/xyz");
            observation.setSubject(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));

            MustHaveEvaluation eval = new MustHaveEvaluation.Violated(mustHaveAttr);

            when(profileMustHaveChecker.evaluateFirst(eq(observation), eq(attributeGroup), any())).thenReturn(eval);

            var result = directResourceLoader.processPatientAttributeGroups(
                    List.of(attributeGroup),
                    byId(List.of(attributeGroup)),
                    batchWithConsent,
                    safeSet
            );

            StepVerifier.create(result)
                    .assertNext(processedBatch -> {
                        assertThat(processedBatch).isNotNull();
                        assertThat(processedBatch.patientBatch().ids()).containsExactly("1");

                        assertThat(processedBatch.get("1").bundle().cache())
                                .isEqualTo(Map.of(
                                        ExtractionId.fromRelativeUrl("Observation/xyz"),
                                        Optional.of(new StoredResource.Live(observation))
                                ));

                        assertThat(processedBatch.get("1").bundle().getValidResourceGroups())
                                .doesNotContain(new ResourceGroup(
                                        ExtractionId.fromRelativeUrl("Observation/xyz"),
                                        "test"
                                ));
                    })
                    .verifyComplete();

            assertThat(batchWithConsent.diagnostics().batchExclusions().getPatientExclusions()).containsExactly(
                    new PatientExclusionEvent(PatientExclusionStage.DIRECT_LOAD, "1", "test", PatientExclusionReason.MUST_HAVE,
                            "found=1 consent-excluded=0 must-have-violated=1")
            );
            assertThat(batchWithConsent.diagnostics().batchExclusions().getResourceExclusions()).containsExactly(
                    new ResourceExclusionEvent(MUST_HAVE, "test", "Observation/xyz", "1",
                            "Observation.id", "")
            );
        }

        @Test
        void enrichesPatientMetaProfileWhenMissing() {
            var groupRef = "https://www.medizininformatik-initiative.de/fhir/core/modul-person/StructureDefinition/PatientPseudonymisiert";
            var patientGroup = new AnnotatedAttributeGroup("patGroup", "Patient", groupRef,
                    List.of(new AnnotatedAttribute("Patient.name", "Patient.name", false)), List.of());

            Patient patient = new Patient();
            patient.setId("1");

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(patient));
            when(profileMustHaveChecker.evaluateFirst(any(), any(), any())).thenReturn(new MustHaveEvaluation.NotApplicable());

            directResourceLoader.processPatientAttributeGroups(List.of(patientGroup), byId(List.of(patientGroup)), batchWithConsent, safeSet).block();

            assertThat(patient.getMeta().getProfile()).hasSize(1);
            assertThat(patient.getMeta().getProfile().getFirst().getValue()).isEqualTo(groupRef);
        }

        @Test
        void replacesExistingPatientMetaProfileWithTarget() {
            var groupRef = "https://www.medizininformatik-initiative.de/fhir/core/modul-person/StructureDefinition/PatientPseudonymisiert";
            var existingProfile = "https://example.org/existing-profile";
            var patientGroup = new AnnotatedAttributeGroup("patGroup", "Patient", groupRef,
                    List.of(new AnnotatedAttribute("Patient.name", "Patient.name", false)), List.of());

            Patient patient = new Patient();
            patient.setId("1");
            patient.getMeta().addProfile(existingProfile);

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(patient));
            when(profileMustHaveChecker.evaluateFirst(any(), any(), any())).thenReturn(new MustHaveEvaluation.NotApplicable());

            directResourceLoader.processPatientAttributeGroups(List.of(patientGroup), byId(List.of(patientGroup)), batchWithConsent, safeSet).block();

            assertThat(patient.getMeta().getProfile()).hasSize(1);
            assertThat(patient.getMeta().getProfile().getFirst().getValue()).isEqualTo(groupRef);
        }

        @Test
        void doesNotEnrichMetaProfileForNonPatientResources() {
            var groupRef = "https://www.medizininformatik-initiative.de/fhir/core/modul-labor/StructureDefinition/ObservationLab";
            var observationGroup = new AnnotatedAttributeGroup("obsGroup", "Observation", groupRef,
                    List.of(new AnnotatedAttribute("Observation.code", "Observation.code", false)), List.of());

            Observation observation = new Observation();
            observation.setId("obs1");
            observation.setSubject(new Reference("Patient/1"));

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));
            when(profileMustHaveChecker.evaluateFirst(any(), any(), any())).thenReturn(new MustHaveEvaluation.NotApplicable());

            directResourceLoader.processPatientAttributeGroups(List.of(observationGroup), byId(List.of(observationGroup)), batchWithConsent, safeSet).block();

            assertThat(observation.getMeta().getProfile()).isEmpty();
        }

        @Test
        void testStoresObservationWithKnownPatient() {
            var mustHaveAttr = new AnnotatedAttribute("Observation.id", "Observation.id", true);
            var attributeGroup = new AnnotatedAttributeGroup("test", "Observation", "groupId", List.of(mustHaveAttr), List.of());

            var patientBundle = new PatientResourceBundle("1");
            var batchWithConsent = PatientBatchWithConsent.fromList(List.of(patientBundle));
            var safeSet = new HashSet<>(List.of("1"));

            Observation observation = new Observation();
            observation.setId("Observation/xyz");
            observation.setSubject(new Reference("Patient/1"));

            when(dataStore.search(any(), any())).thenReturn(Flux.just(observation));

            MustHaveEvaluation eval = new MustHaveEvaluation.Fulfilled();

            when(profileMustHaveChecker.evaluateFirst(eq(observation), eq(attributeGroup), any())).thenReturn(eval);

            var result = directResourceLoader.processPatientAttributeGroups(
                    List.of(attributeGroup),
                    byId(List.of(attributeGroup)),
                    batchWithConsent,
                    safeSet
            );

            StepVerifier.create(result)
                    .assertNext(processedBatch -> {
                        assertThat(processedBatch).isNotNull();
                        assertThat(processedBatch.patientBatch().ids()).containsExactly("1");

                        assertThat(processedBatch.get("1").bundle().cache())
                                .isEqualTo(Map.of(
                                        ExtractionId.fromRelativeUrl("Observation/xyz"),
                                        Optional.of(new StoredResource.Live(observation))
                                ));

                        assertThat(processedBatch.get("1").bundle().getValidResourceGroups())
                                .containsExactly(new ResourceGroup(
                                        ExtractionId.fromRelativeUrl("Observation/xyz"),
                                        "test"
                                ));
                    })
                    .verifyComplete();
        }
    }
}
