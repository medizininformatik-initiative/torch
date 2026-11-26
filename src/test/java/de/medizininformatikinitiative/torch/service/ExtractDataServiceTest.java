package de.medizininformatikinitiative.torch.service;

import de.medizininformatikinitiative.torch.config.TorchProperties;
import de.medizininformatikinitiative.torch.consent.ConsentHandler;
import de.medizininformatikinitiative.torch.diagnostics.BatchDiagnostics;
import de.medizininformatikinitiative.torch.diagnostics.BatchProgressRegistry;
import de.medizininformatikinitiative.torch.diagnostics.ConsentAudit;
import de.medizininformatikinitiative.torch.diagnostics.PipelineStage;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.BatchExclusions;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.ResourceExclusionEvent;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.ResourceExclusionReason;
import de.medizininformatikinitiative.torch.diagnostics.redaction.RedactionIssues;
import de.medizininformatikinitiative.torch.diagnostics.redaction.RedactionViolationReason;
import de.medizininformatikinitiative.torch.exceptions.ConsentViolatedException;
import de.medizininformatikinitiative.torch.exceptions.MustHaveViolatedException;
import de.medizininformatikinitiative.torch.jobhandling.BatchState;
import de.medizininformatikinitiative.torch.TestUtils;
import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobParameters;
import de.medizininformatikinitiative.torch.jobhandling.JobPriority;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.failure.Issue;
import de.medizininformatikinitiative.torch.jobhandling.failure.Severity;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchSelection;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.management.CompartmentManager;
import de.medizininformatikinitiative.torch.management.ProcessedGroupFactory;
import de.medizininformatikinitiative.torch.model.consent.PatientBatchWithConsent;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionPatientBatch;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import de.medizininformatikinitiative.torch.model.fhir.Query;
import de.medizininformatikinitiative.torch.model.fhir.QueryParams;
import de.medizininformatikinitiative.torch.model.management.GroupsToProcess;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.management.ResourceBundle;
import de.medizininformatikinitiative.torch.model.management.ResourceGroup;
import de.medizininformatikinitiative.torch.model.management.TermCode;
import de.medizininformatikinitiative.torch.util.ResultFileManager;
import org.hl7.fhir.r4.model.Observation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static de.medizininformatikinitiative.torch.jobhandling.JobTest.job;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(org.mockito.junit.jupiter.MockitoExtension.class)
class ExtractDataServiceTest {

    @Mock
    ResultFileManager resultFileManager;
    @Mock
    ProcessedGroupFactory processedGroupFactory;
    @Mock
    DirectResourceLoader directResourceLoader;
    @Mock
    ReferenceResolver referenceResolver;
    @Mock
    BatchCopierRedacter batchCopierRedacter;
    @Mock
    CascadingDelete cascadingDelete;
    @Mock
    ConsentHandler consentHandler;
    @Mock
    PatientBatchToCoreBundleWriter batchToCoreWriter;
    @Mock
    DataStore dataStore;
    @Mock
    PostCascadeMustHaveChecker postCascadeMustHaveChecker;
    @Mock
    TorchProperties torchProperties;
    @Mock
    CompartmentManager compartmentManager;
    @Mock
    BatchProgressRegistry batchProgressRegistry;
    @Mock
    JobPersistenceService persistence;
    @Mock
    InclusionConsentChecker inclusionConsentChecker;

    ExtractDataService service;
    ExtractDataService spyService;

    private static Job jobWithParameters(UUID jobId, JobStatus status, JobParameters params) {
        Instant now = Instant.now();
        return new Job(
                jobId,
                status,
                WorkUnitState.initNow(),
                0,
                Map.of(),
                now,
                now,
                Optional.empty(),
                List.of(),
                params,
                JobPriority.NORMAL,
                WorkUnitState.initNow(),
                0L
        );
    }

    private static void recordUnmaskableComponent(RedactionIssues issues) {
        Observation observation = new Observation();
        observation.setId("o1");
        issues.record(observation, "Observation.component", "BackboneElement", RedactionViolationReason.UNMASKABLE_REQUIRED_CHILD);
    }

    private static void isUnmaskableComponentIssue(Issue issue) {
        assertThat(issue.severity()).isEqualTo(Severity.WARNING);
        assertThat(issue.redactionViolation().elementId()).isEqualTo("Observation.component");
        assertThat(issue.diagnostics()).isEqualTo("count=1; reason=UNMASKABLE_REQUIRED_CHILD; examples=Observation/o1");
    }

    @BeforeEach
    void setUp() {
        service = new ExtractDataService(
                resultFileManager,
                processedGroupFactory,
                directResourceLoader,
                referenceResolver,
                batchCopierRedacter,
                cascadingDelete,
                batchToCoreWriter,
                consentHandler,
                dataStore,
                postCascadeMustHaveChecker,
                torchProperties,
                compartmentManager,
                batchProgressRegistry,
                persistence,
                Optional.empty()
        );
        spyService = Mockito.spy(service);
    }

    // -------------------------------------------------------------------------
    // processBatch branches
    // -------------------------------------------------------------------------

    @Nested
    class ProcessBatchTests {

        @Test
        void processBatch_whenNoConsentCodes_happyPath_finishesAndEmitsCoreBundle() {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(any())).thenReturn(groups);
            when(groups.directPatientCompartmentGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            PatientBatch rawBatch = mock(PatientBatch.class);
            when(rawBatch.batchId()).thenReturn(batchId);
            when(rawBatch.ids()).thenReturn(List.of());
            when(rawBatch.diagnostics()).thenReturn(BatchDiagnostics.empty());

            BatchState batchState = mock(BatchState.class);
            BatchState finishedState = mock(BatchState.class);
            when(batchState.finishNow(WorkUnitStatus.FINISHED)).thenReturn(finishedState);

            BatchSelection selection = mock(BatchSelection.class);
            when(selection.job()).thenReturn(job);
            when(selection.batchState()).thenReturn(batchState);
            when(selection.batch()).thenReturn(rawBatch);
            PatientBatchWithConsent bwc = mock(PatientBatchWithConsent.class);
            when(bwc.keep(any())).thenReturn(bwc);
            when(bwc.diagnostics()).thenReturn(BatchDiagnostics.empty());

            when(directResourceLoader.directLoadPatientCompartment(anyList(), any()))
                    .thenReturn(Mono.just(bwc));
            when(referenceResolver.resolvePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(Mono.just(bwc));
            when(cascadingDelete.handlePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(bwc);

            ExtractionPatientBatch ofResult = mock(ExtractionPatientBatch.class);
            try (MockedStatic<ExtractionPatientBatch> mocked = mockStatic(ExtractionPatientBatch.class)) {
                mocked.when(() -> ExtractionPatientBatch.of(any()))
                        .thenReturn(ofResult);

                ExtractionPatientBatch extracted = mock(ExtractionPatientBatch.class);
                when(extracted.resourceInclusionCounts(any())).thenReturn(Map.of());
                when(batchCopierRedacter.transformBatch(eq(ofResult), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                        .thenReturn(extracted);

                ExtractionResourceBundle coreBundle = mock(ExtractionResourceBundle.class);
                when(batchToCoreWriter.toCoreBundle(extracted)).thenReturn(coreBundle);

                doReturn(Mono.empty()).when(spyService).writeBatch(eq(jobId.toString()), eq(extracted));

                StepVerifier.create(spyService.processBatch(selection))
                        .assertNext(res -> {
                            assertThat(res.jobId()).isEqualTo(jobId);
                            assertThat(res.batchId()).isEqualTo(batchId);
                            assertThat(res.batchState()).isSameAs(finishedState);
                            assertThat(res.resultCoreBundle()).containsSame(coreBundle);
                            assertThat(res.issues()).isEmpty();
                        })
                        .verifyComplete();

                // optional but nice: prove the static conversion was invoked
                mocked.verify(() -> ExtractionPatientBatch.of(any()));

                verifyNoInteractions(consentHandler); // consentCodes empty branch
                verify(spyService).writeBatch(jobId.toString(), extracted);

                verify(batchProgressRegistry).enter(batchId, PipelineStage.CONSENT_FETCH);
                verify(batchProgressRegistry).enter(batchId, PipelineStage.DIRECT_LOAD);
                verify(batchProgressRegistry).enter(batchId, PipelineStage.REFERENCE_RESOLVE);
                verify(batchProgressRegistry).enter(batchId, PipelineStage.CASCADING_DELETE);
                verify(batchProgressRegistry).enter(batchId, PipelineStage.COPY_REDACT);
                verify(batchProgressRegistry, timeout(1000)).clear(batchId);
            }
        }

        @Test
        void processBatch_reportsRedactionIssuesInBatchResult() {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(any())).thenReturn(groups);
            when(groups.directPatientCompartmentGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            PatientBatch rawBatch = mock(PatientBatch.class);
            when(rawBatch.batchId()).thenReturn(batchId);
            when(rawBatch.ids()).thenReturn(List.of());
            when(rawBatch.diagnostics()).thenReturn(BatchDiagnostics.empty());

            BatchState batchState = mock(BatchState.class);
            when(batchState.finishNow(WorkUnitStatus.FINISHED)).thenReturn(mock(BatchState.class));

            BatchSelection selection = mock(BatchSelection.class);
            when(selection.job()).thenReturn(job);
            when(selection.batchState()).thenReturn(batchState);
            when(selection.batch()).thenReturn(rawBatch);
            PatientBatchWithConsent bwc = mock(PatientBatchWithConsent.class);
            when(bwc.keep(any())).thenReturn(bwc);
            when(bwc.diagnostics()).thenReturn(BatchDiagnostics.empty());

            when(directResourceLoader.directLoadPatientCompartment(anyList(), any())).thenReturn(Mono.just(bwc));
            when(referenceResolver.resolvePatientBatch(eq(bwc), anyMap())).thenReturn(Mono.just(bwc));
            when(cascadingDelete.handlePatientBatch(eq(bwc), anyMap())).thenReturn(bwc);

            ExtractionPatientBatch ofResult = mock(ExtractionPatientBatch.class);
            try (MockedStatic<ExtractionPatientBatch> mocked = mockStatic(ExtractionPatientBatch.class)) {
                mocked.when(() -> ExtractionPatientBatch.of(any())).thenReturn(ofResult);

                ExtractionPatientBatch extracted = mock(ExtractionPatientBatch.class);
                when(extracted.resourceInclusionCounts(any())).thenReturn(Map.of());
                when(batchCopierRedacter.transformBatch(eq(ofResult), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                        .thenAnswer(invocation -> {
                            recordUnmaskableComponent(invocation.getArgument(3));
                            return extracted;
                        });
                when(batchToCoreWriter.toCoreBundle(extracted)).thenReturn(mock(ExtractionResourceBundle.class));
                doReturn(Mono.empty()).when(spyService).writeBatch(eq(jobId.toString()), eq(extracted));

                StepVerifier.create(spyService.processBatch(selection))
                        .assertNext(res -> assertThat(res.issues()).singleElement()
                                .satisfies(ExtractDataServiceTest::isUnmaskableComponentIssue))
                        .verifyComplete();
            }
        }

        @Test
        void processBatch_recordsResourceInclusionCounts() {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(any())).thenReturn(groups);
            when(groups.directPatientCompartmentGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            PatientBatch rawBatch = mock(PatientBatch.class);
            when(rawBatch.batchId()).thenReturn(batchId);
            when(rawBatch.ids()).thenReturn(List.of());
            when(rawBatch.diagnostics()).thenReturn(BatchDiagnostics.empty());

            BatchState batchState = mock(BatchState.class);
            BatchState finishedState = mock(BatchState.class);
            when(batchState.finishNow(WorkUnitStatus.FINISHED)).thenReturn(finishedState);

            BatchSelection selection = mock(BatchSelection.class);
            when(selection.job()).thenReturn(job);
            when(selection.batchState()).thenReturn(batchState);
            when(selection.batch()).thenReturn(rawBatch);

            BatchDiagnostics diagnostics = BatchDiagnostics.empty();
            PatientBatchWithConsent bwc = mock(PatientBatchWithConsent.class);
            when(bwc.keep(any())).thenReturn(bwc);
            when(bwc.diagnostics()).thenReturn(diagnostics);

            when(directResourceLoader.directLoadPatientCompartment(anyList(), any()))
                    .thenReturn(Mono.just(bwc));
            when(referenceResolver.resolvePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(Mono.just(bwc));
            when(cascadingDelete.handlePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(bwc);

            ExtractionPatientBatch ofResult = mock(ExtractionPatientBatch.class);
            try (MockedStatic<ExtractionPatientBatch> mocked = mockStatic(ExtractionPatientBatch.class)) {
                mocked.when(() -> ExtractionPatientBatch.of(any()))
                        .thenReturn(ofResult);

                ExtractionPatientBatch extracted = mock(ExtractionPatientBatch.class);
                when(extracted.resourceInclusionCounts(any())).thenReturn(Map.of("G1", 3, "G2", 1));
                when(batchCopierRedacter.transformBatch(eq(ofResult), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                        .thenReturn(extracted);

                ExtractionResourceBundle coreBundle = mock(ExtractionResourceBundle.class);
                when(batchToCoreWriter.toCoreBundle(extracted)).thenReturn(coreBundle);

                doReturn(Mono.empty()).when(spyService).writeBatch(eq(jobId.toString()), eq(extracted));

                StepVerifier.create(spyService.processBatch(selection))
                        .assertNext(res -> assertThat(res.batchState()).isSameAs(finishedState))
                        .verifyComplete();

                assertThat(diagnostics.batchDetails().resourceInclusions())
                        .containsExactlyInAnyOrderEntriesOf(Map.of("G1", 3, "G2", 1));
            }
        }

        @Test
        void processBatch_whenConsentCodesPresent_callsConsentHandler() {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();


            // Mock crtdl to have consent code
            AnnotatedCrtdl crtdl = mock(AnnotatedCrtdl.class);
            TermCode termcode = new TermCode("sys", "val");
            when(crtdl.consentCodes()).thenReturn(Optional.of(Set.of(termcode)));

            JobParameters params = mock(JobParameters.class);
            when(params.crtdl()).thenReturn(crtdl);

            Job job = jobWithParameters(jobId, JobStatus.PENDING, params);

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(crtdl)).thenReturn(groups);
            when(groups.directPatientCompartmentGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            PatientBatch rawBatch = mock(PatientBatch.class);
            when(rawBatch.batchId()).thenReturn(batchId);
            when(rawBatch.diagnostics()).thenReturn(BatchDiagnostics.empty());

            BatchState batchState = mock(BatchState.class);
            BatchState finishedState = mock(BatchState.class);
            when(batchState.finishNow(WorkUnitStatus.FINISHED)).thenReturn(finishedState);

            BatchSelection selection = mock(BatchSelection.class);
            when(selection.job()).thenReturn(job);
            when(selection.batchState()).thenReturn(batchState);
            when(selection.batch()).thenReturn(rawBatch);

            PatientBatchWithConsent bwc = mock(PatientBatchWithConsent.class);
            when(bwc.id()).thenReturn(batchId);
            when(bwc.diagnostics()).thenReturn(BatchDiagnostics.empty());
            when(bwc.patientIds()).thenReturn(List.of("p1"));
            when(bwc.keep(any())).thenReturn(bwc);

            when(consentHandler.fetchAndBuildConsentInfo(Set.of(termcode), rawBatch))
                    .thenReturn(Mono.just(bwc));

            when(directResourceLoader.directLoadPatientCompartment(anyList(), eq(bwc)))
                    .thenReturn(Mono.just(bwc));
            when(referenceResolver.resolvePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(Mono.just(bwc));
            when(cascadingDelete.handlePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(bwc);

            ExtractionPatientBatch ofResult = mock(ExtractionPatientBatch.class);
            try (MockedStatic<ExtractionPatientBatch> mocked = mockStatic(ExtractionPatientBatch.class)) {
                mocked.when(() -> ExtractionPatientBatch.of(any()))
                        .thenReturn(ofResult);

                ExtractionPatientBatch extracted = mock(ExtractionPatientBatch.class);
                when(extracted.resourceInclusionCounts(any())).thenReturn(Map.of());
                when(batchCopierRedacter.transformBatch(eq(ofResult), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                        .thenReturn(extracted);

                ExtractionResourceBundle coreBundle = mock(ExtractionResourceBundle.class);
                when(batchToCoreWriter.toCoreBundle(extracted)).thenReturn(coreBundle);

                doReturn(Mono.empty()).when(spyService).writeBatch(eq(jobId.toString()), eq(extracted));

                StepVerifier.create(spyService.processBatch(selection))
                        .assertNext(res -> assertThat(res.batchState()).isSameAs(finishedState))
                        .verifyComplete();

                // Assert we actually hit the static conversion
                mocked.verify(() -> ExtractionPatientBatch.of(any()));

                verify(consentHandler).fetchAndBuildConsentInfo(Set.of(termcode), rawBatch);
            }
        }

        @Test
        void processBatch_whenDisableConsentCalculationTrue_skipsConsentHandlerEvenWithConsentCodes() {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();

            // Mock crtdl to have consent codes, to prove the flag overrides their presence.
            // Stub is lenient because the disabled branch never even reads consentCodes().
            AnnotatedCrtdl crtdl = mock(AnnotatedCrtdl.class);
            TermCode termcode = new TermCode("sys", "val");
            lenient().when(crtdl.consentCodes()).thenReturn(Optional.of(Set.of(termcode)));

            JobParameters params = mock(JobParameters.class);
            when(params.crtdl()).thenReturn(crtdl);

            Job job = jobWithParameters(jobId, JobStatus.PENDING, params);

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(crtdl)).thenReturn(groups);
            when(groups.directPatientCompartmentGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            PatientBatch rawBatch = mock(PatientBatch.class);
            when(rawBatch.batchId()).thenReturn(batchId);
            when(rawBatch.ids()).thenReturn(List.of());
            when(rawBatch.diagnostics()).thenReturn(BatchDiagnostics.empty());

            BatchState batchState = mock(BatchState.class);
            BatchState finishedState = mock(BatchState.class);
            when(batchState.finishNow(WorkUnitStatus.FINISHED)).thenReturn(finishedState);

            BatchSelection selection = mock(BatchSelection.class);
            when(selection.job()).thenReturn(job);
            when(selection.batchState()).thenReturn(batchState);
            when(selection.batch()).thenReturn(rawBatch);

            when(torchProperties.disableConsentCalculation()).thenReturn(true);

            PatientBatchWithConsent bwc = mock(PatientBatchWithConsent.class);
            when(bwc.keep(any())).thenReturn(bwc);
            when(bwc.diagnostics()).thenReturn(BatchDiagnostics.empty());

            when(directResourceLoader.directLoadPatientCompartment(anyList(), any()))
                    .thenReturn(Mono.just(bwc));
            when(referenceResolver.resolvePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(Mono.just(bwc));
            when(cascadingDelete.handlePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(bwc);

            ExtractionPatientBatch ofResult = mock(ExtractionPatientBatch.class);
            try (MockedStatic<ExtractionPatientBatch> mocked = mockStatic(ExtractionPatientBatch.class)) {
                mocked.when(() -> ExtractionPatientBatch.of(any()))
                        .thenReturn(ofResult);

                ExtractionPatientBatch extracted = mock(ExtractionPatientBatch.class);
                when(extracted.resourceInclusionCounts(any())).thenReturn(Map.of());
                when(batchCopierRedacter.transformBatch(eq(ofResult), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                        .thenReturn(extracted);

                ExtractionResourceBundle coreBundle = mock(ExtractionResourceBundle.class);
                when(batchToCoreWriter.toCoreBundle(extracted)).thenReturn(coreBundle);

                doReturn(Mono.empty()).when(spyService).writeBatch(eq(jobId.toString()), eq(extracted));

                StepVerifier.create(spyService.processBatch(selection))
                        .assertNext(res -> assertThat(res.batchState()).isSameAs(finishedState))
                        .verifyComplete();

                verifyNoInteractions(consentHandler);
                verify(batchProgressRegistry, never()).enter(eq(batchId), eq(PipelineStage.CONSENT_FETCH));
                verify(batchProgressRegistry).enter(batchId, PipelineStage.DIRECT_LOAD);
                verify(batchProgressRegistry, timeout(1000)).clear(batchId);
            }
        }

        @Test
        void processBatch_whenConsentViolated_switchIfEmptyReturnsSkippedResult() throws Exception {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();

            AnnotatedCrtdl crtdl = mock(AnnotatedCrtdl.class);
            TermCode termcode = new TermCode("sys", "val");
            when(crtdl.consentCodes()).thenReturn(Optional.of(Set.of(termcode)));

            JobParameters params = mock(JobParameters.class);
            when(params.crtdl()).thenReturn(crtdl);

            Job job = jobWithParameters(jobId, JobStatus.PENDING, params);

            when(processedGroupFactory.create(crtdl)).thenReturn(mock(GroupsToProcess.class));

            PatientBatch rawBatch = mock(PatientBatch.class);
            when(rawBatch.batchId()).thenReturn(batchId);
            when(rawBatch.diagnostics()).thenReturn(BatchDiagnostics.empty());

            BatchState batchState = mock(BatchState.class);
            when(batchState.batchId()).thenReturn(batchId);
            BatchState skippedState = mock(BatchState.class);
            when(batchState.skip()).thenReturn(skippedState);

            BatchSelection selection = mock(BatchSelection.class);
            when(selection.job()).thenReturn(job);
            when(selection.batchState()).thenReturn(batchState);
            when(selection.batch()).thenReturn(rawBatch);

            when(consentHandler.fetchAndBuildConsentInfo(Set.of(termcode), rawBatch))
                    .thenReturn(Mono.error(new ConsentViolatedException("no consent")));

            StepVerifier.create(spyService.processBatch(selection))
                    .assertNext(res -> {
                        assertThat(res.jobId()).isEqualTo(jobId);
                        assertThat(res.batchId()).isEqualTo(batchId);
                        assertThat(res.batchState()).isSameAs(skippedState);
                        assertThat(res.resultCoreBundle()).isEmpty();
                        assertThat(res.issues()).hasSize(1);
                        assertThat(res.issues().get(0).severity()).isEqualTo(Severity.WARNING);
                        assertThat(res.issues().get(0).msg()).contains("skipped");
                    })
                    .verifyComplete();

            verifyNoInteractions(directResourceLoader, referenceResolver, batchCopierRedacter, batchToCoreWriter);
            verify(resultFileManager).saveConsentBatchToNDJSON(eq(jobId.toString()), eq(batchId), any());
            verify(batchProgressRegistry, timeout(1000)).clear(batchId);
        }

        @Test
        void processBatch_whenInclusionConsentCheckRemovesAllPatients_returnsSkippedResult() throws IOException {
            service = new ExtractDataService(resultFileManager, processedGroupFactory, directResourceLoader,
                    referenceResolver, batchCopierRedacter, cascadingDelete, batchToCoreWriter, consentHandler, dataStore,
                    postCascadeMustHaveChecker, torchProperties, compartmentManager, batchProgressRegistry, persistence,
                    Optional.of(inclusionConsentChecker));
            UUID batchId = UUID.randomUUID();

            AnnotatedCrtdl crtdl = mock(AnnotatedCrtdl.class);
            TermCode termcode = new TermCode("sys", "val");
            when(crtdl.consentCodes()).thenReturn(Optional.of(Set.of(termcode)));

            JobParameters params = mock(JobParameters.class);
            when(params.crtdl()).thenReturn(crtdl);

            when(processedGroupFactory.create(crtdl)).thenReturn(mock(GroupsToProcess.class));

            PatientBatch rawBatch = mock(PatientBatch.class);
            when(rawBatch.batchId()).thenReturn(batchId);
            when(rawBatch.diagnostics()).thenReturn(BatchDiagnostics.empty());

            BatchState batchState = mock(BatchState.class);
            when(batchState.batchId()).thenReturn(batchId);
            BatchState skippedState = mock(BatchState.class);
            when(batchState.skip()).thenReturn(skippedState);

            BatchSelection selection = mock(BatchSelection.class);
            UUID jobId = UUID.randomUUID();
            when(selection.job()).thenReturn(jobWithParameters(jobId, JobStatus.PENDING, params));
            when(selection.batchState()).thenReturn(batchState);
            when(selection.batch()).thenReturn(rawBatch);

            PatientBatchWithConsent bwc = mock(PatientBatchWithConsent.class);
            when(consentHandler.fetchAndBuildConsentInfo(Set.of(termcode), rawBatch)).thenReturn(Mono.just(bwc));
            List<List<OrQuery>> orGroups = List.of(List.of(
                    OrQuery.of(Query.of("Condition", QueryParams.of("code", QueryParams.stringValue("icd10|E11"))), Optional.empty())));
            when(persistence.inclusionQueries(jobId)).thenReturn(orGroups);
            when(inclusionConsentChecker.filter(orGroups, bwc)).thenReturn(Mono.empty());

            StepVerifier.create(service.processBatch(selection))
                    .assertNext(res -> {
                        assertThat(res.batchState()).isSameAs(skippedState);
                        assertThat(res.issues()).extracting(Issue::msg).containsExactly(
                                "Batch " + batchId + " skipped because no patient has a consented resource for every inclusion criterion");
                        assertThat(res.batchDiagnostics().orElseThrow().batchDetails().nanosElapsed())
                                .containsKey(PipelineStage.INCLUSION_CONSENT);
                    })
                    .verifyComplete();

            verify(batchProgressRegistry).enter(batchId, PipelineStage.INCLUSION_CONSENT);
            verifyNoInteractions(directResourceLoader);
        }

        /**
         * Patient ids given by the client bypass the cohort selection, which the inclusion consent check refines.
         */
        @Test
        void processBatch_withPatientIds_skipsTheInclusionConsentCheck() throws IOException {
            service = new ExtractDataService(resultFileManager, processedGroupFactory, directResourceLoader,
                    referenceResolver, batchCopierRedacter, cascadingDelete, batchToCoreWriter, consentHandler, dataStore,
                    postCascadeMustHaveChecker, torchProperties, compartmentManager, batchProgressRegistry, persistence,
                    Optional.of(inclusionConsentChecker));
            UUID batchId = UUID.randomUUID();

            AnnotatedCrtdl crtdl = mock(AnnotatedCrtdl.class);
            TermCode termcode = new TermCode("sys", "val");
            when(crtdl.consentCodes()).thenReturn(Optional.of(Set.of(termcode)));

            JobParameters params = mock(JobParameters.class);
            when(params.crtdl()).thenReturn(crtdl);
            when(params.paramBatch()).thenReturn(List.of("p1"));

            when(processedGroupFactory.create(crtdl)).thenReturn(mock(GroupsToProcess.class));

            PatientBatch rawBatch = mock(PatientBatch.class);
            when(rawBatch.diagnostics()).thenReturn(BatchDiagnostics.empty());

            BatchSelection selection = mock(BatchSelection.class);
            when(selection.job()).thenReturn(jobWithParameters(UUID.randomUUID(), JobStatus.PENDING, params));
            when(selection.batchState()).thenReturn(mock(BatchState.class));
            when(selection.batch()).thenReturn(rawBatch);

            PatientBatchWithConsent bwc = mock(PatientBatchWithConsent.class);
            when(bwc.id()).thenReturn(batchId);
            when(bwc.diagnostics()).thenReturn(BatchDiagnostics.empty());
            when(consentHandler.fetchAndBuildConsentInfo(Set.of(termcode), rawBatch)).thenReturn(Mono.just(bwc));
            when(directResourceLoader.directLoadPatientCompartment(any(), eq(bwc)))
                    .thenReturn(Mono.error(new RuntimeException("direct load reached")));

            StepVerifier.create(service.processBatch(selection))
                    .verifyErrorMessage("direct load reached");

            verifyNoInteractions(inclusionConsentChecker);
            verify(persistence, never()).inclusionQueries(any());
        }

        @Test
        void processBatch_whenExtractedBatchEmpty_returnsSkipped() {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(any())).thenReturn(groups);
            when(groups.directPatientCompartmentGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            PatientBatch rawBatch = mock(PatientBatch.class);
            when(rawBatch.batchId()).thenReturn(batchId);
            when(rawBatch.ids()).thenReturn(List.of());
            when(rawBatch.diagnostics()).thenReturn(BatchDiagnostics.empty());

            BatchState batchState = mock(BatchState.class);
            BatchState skippedState = mock(BatchState.class);
            when(batchState.finishNow(WorkUnitStatus.SKIPPED)).thenReturn(skippedState);

            BatchSelection selection = mock(BatchSelection.class);
            when(selection.job()).thenReturn(job);
            when(selection.batchState()).thenReturn(batchState);
            when(selection.batch()).thenReturn(rawBatch);

            PatientBatchWithConsent bwc = mock(PatientBatchWithConsent.class);
            when(bwc.keep(any())).thenReturn(bwc);
            when(bwc.diagnostics()).thenReturn(BatchDiagnostics.empty());

            when(directResourceLoader.directLoadPatientCompartment(anyList(), any()))
                    .thenReturn(Mono.just(bwc));
            when(referenceResolver.resolvePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(Mono.just(bwc));
            when(cascadingDelete.handlePatientBatch(eq(bwc), anyMap()))
                    .thenReturn(bwc);

            ExtractionPatientBatch ofResult = mock(ExtractionPatientBatch.class);
            try (MockedStatic<ExtractionPatientBatch> mocked = mockStatic(ExtractionPatientBatch.class)) {
                mocked.when(() -> ExtractionPatientBatch.of(any())).thenReturn(ofResult);

                ExtractionPatientBatch extracted = mock(ExtractionPatientBatch.class);
                when(extracted.isEmpty()).thenReturn(true);
                when(extracted.resourceInclusionCounts(any())).thenReturn(Map.of());
                when(batchCopierRedacter.transformBatch(eq(ofResult), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class))).thenReturn(extracted);

                ExtractionResourceBundle coreBundle = mock(ExtractionResourceBundle.class);
                when(batchToCoreWriter.toCoreBundle(extracted)).thenReturn(coreBundle);

                doReturn(Mono.empty()).when(spyService).writeBatch(eq(jobId.toString()), eq(extracted));

                StepVerifier.create(spyService.processBatch(selection))
                        .assertNext(res -> {
                            assertThat(res.batchState()).isSameAs(skippedState);
                            assertThat(res.issues()).isEmpty();
                        })
                        .verifyComplete();
            }
        }
    }

    // -------------------------------------------------------------------------
    // writeBatch / writeBundle branches
    // -------------------------------------------------------------------------

    @Nested
    class WriteMethodsTests {

        static final UUID JOB_ID = UUID.randomUUID();

        void jobIsLive() {
            when(persistence.getJob(JOB_ID)).thenReturn(Optional.of(Job.init(JOB_ID, TestUtils.emptyJobParams())));
        }

        void jobIsDeleted() {
            when(persistence.getJob(JOB_ID)).thenReturn(Optional.empty());
        }

        @Test
        void writeBatch_success_completes() throws Exception {
            ExtractionPatientBatch batch = mock(ExtractionPatientBatch.class);

            StepVerifier.create(service.writeBatch("job", batch))
                    .verifyComplete();

            verify(resultFileManager).saveBatchToNDJSON("job", batch);
        }

        @Test
        void writeBatch_whenIOException_emitsError() throws Exception {
            ExtractionPatientBatch batch = mock(ExtractionPatientBatch.class);
            doThrow(new IOException("disk full"))
                    .when(resultFileManager).saveBatchToNDJSON(JOB_ID.toString(), batch);
            jobIsLive();

            StepVerifier.create(service.writeBatch(JOB_ID.toString(), batch))
                    .verifyErrorSatisfies(e -> {
                        assertThat(e).isInstanceOf(IOException.class);
                        assertThat(e).hasMessageContaining("disk full");
                    });
        }

        @Test
        void writeBundle_success_completes() throws Exception {
            ExtractionResourceBundle bundle = mock(ExtractionResourceBundle.class);

            StepVerifier.create(service.writeBundle("job", bundle))
                    .verifyComplete();

            verify(resultFileManager).saveCoreBundleToNDJSON("job", bundle);
        }

        @Test
        void writeBundle_whenIOException_emitsError() throws Exception {
            ExtractionResourceBundle bundle = mock(ExtractionResourceBundle.class);
            doThrow(new IOException("no space"))
                    .when(resultFileManager).saveCoreBundleToNDJSON(JOB_ID.toString(), bundle);
            jobIsLive();

            StepVerifier.create(service.writeBundle(JOB_ID.toString(), bundle))
                    .verifyErrorSatisfies(e -> {
                        assertThat(e).isInstanceOf(IOException.class);
                        assertThat(e).hasMessageContaining("no space");
                    });
        }

        @Test
        void writeConsentAudit_success_completes() throws Exception {
            UUID batchId = UUID.randomUUID();
            ConsentAudit audit = ConsentAudit.empty();

            StepVerifier.create(service.writeConsentAudit("job", batchId, audit))
                    .verifyComplete();

            verify(resultFileManager).saveConsentBatchToNDJSON("job", batchId, audit);
        }

        @Test
        void writeConsentAudit_whenIOException_emitsError() throws Exception {
            UUID batchId = UUID.randomUUID();
            ConsentAudit audit = ConsentAudit.empty();
            doThrow(new IOException("disk full"))
                    .when(resultFileManager).saveConsentBatchToNDJSON(JOB_ID.toString(), batchId, audit);
            jobIsLive();

            StepVerifier.create(service.writeConsentAudit(JOB_ID.toString(), batchId, audit))
                    .verifyErrorSatisfies(e -> {
                        assertThat(e).isInstanceOf(IOException.class);
                        assertThat(e).hasMessageContaining("disk full");
                    });
        }

        @Test
        void writeBatch_whenIOExceptionForDeletedJob_completes() throws Exception {
            ExtractionPatientBatch batch = mock(ExtractionPatientBatch.class);
            doThrow(new IOException("no such directory"))
                    .when(resultFileManager).saveBatchToNDJSON(JOB_ID.toString(), batch);
            jobIsDeleted();

            StepVerifier.create(service.writeBatch(JOB_ID.toString(), batch))
                    .verifyComplete();
        }

        @Test
        void writeBundle_whenIOExceptionForDeletedJob_completes() throws Exception {
            ExtractionResourceBundle bundle = mock(ExtractionResourceBundle.class);
            doThrow(new IOException("no such directory"))
                    .when(resultFileManager).saveCoreBundleToNDJSON(JOB_ID.toString(), bundle);
            jobIsDeleted();

            StepVerifier.create(service.writeBundle(JOB_ID.toString(), bundle))
                    .verifyComplete();
        }

        @Test
        void writeConsentAudit_whenIOExceptionForDeletedJob_completes() throws Exception {
            UUID batchId = UUID.randomUUID();
            ConsentAudit audit = ConsentAudit.empty();
            doThrow(new IOException("no such directory"))
                    .when(resultFileManager).saveConsentBatchToNDJSON(JOB_ID.toString(), batchId, audit);
            jobIsDeleted();

            StepVerifier.create(service.writeConsentAudit(JOB_ID.toString(), batchId, audit))
                    .verifyComplete();
        }
    }

    // -------------------------------------------------------------------------
    // processCore branches (transformed empty vs not)
    // -------------------------------------------------------------------------

    @Nested
    class ProcessCoreTests {

        @Test
        void processCore_whenTransformedEmpty_returnsSkipped_andDoesNotWrite() {
            UUID jobId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());
            AnnotatedCrtdl crtdl = job.parameters().crtdl();

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(crtdl)).thenReturn(groups);
            when(groups.directNoPatientGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            ResourceBundle rb = new ResourceBundle();
            when(directResourceLoader.processCoreAttributeGroups(anyList(), any(ResourceBundle.class), any()))
                    .thenReturn(Mono.just(rb));
            when(referenceResolver.resolveCoreBundle(eq(rb), anyMap(), any()))
                    .thenReturn(Mono.just(rb));

            // keep datastore phase trivial (no missing chunks)
            when(dataStore.groupReferencesByTypeInChunks(any())).thenReturn(List.of());

            ExtractionResourceBundle transformed = mock(ExtractionResourceBundle.class);
            when(transformed.isEmpty()).thenReturn(true);

            when(transformed.resourceInclusionCounts()).thenReturn(Map.of());
            when(batchCopierRedacter.transformBundle(any(ExtractionResourceBundle.class), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                    .thenReturn(transformed);


            StepVerifier.create(spyService.processCore(job, new ExtractionResourceBundle()))
                    .assertNext(res -> {
                        assertThat(res.jobId()).isEqualTo(jobId);
                        assertThat(res.status()).isEqualTo(WorkUnitStatus.SKIPPED);
                    })
                    .verifyComplete();

            verify(spyService, never()).writeBundle(anyString(), any());
        }

        @Test
        void processCore_whenTransformedNonEmpty_writesAndReturnsFinished() {
            UUID jobId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());
            AnnotatedCrtdl crtdl = job.parameters().crtdl();

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(crtdl)).thenReturn(groups);
            when(groups.directNoPatientGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            ResourceBundle rb = new ResourceBundle();
            when(directResourceLoader.processCoreAttributeGroups(anyList(), any(ResourceBundle.class), any()))
                    .thenReturn(Mono.just(rb));
            when(referenceResolver.resolveCoreBundle(eq(rb), anyMap(), any()))
                    .thenReturn(Mono.just(rb));

            when(dataStore.groupReferencesByTypeInChunks(any())).thenReturn(List.of());

            ExtractionResourceBundle transformed = mock(ExtractionResourceBundle.class);
            when(transformed.isEmpty()).thenReturn(false);

            when(transformed.resourceInclusionCounts()).thenReturn(Map.of());
            when(batchCopierRedacter.transformBundle(any(ExtractionResourceBundle.class), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                    .thenReturn(transformed);

            doReturn(Mono.empty()).when(spyService).writeBundle(eq(jobId.toString()), eq(transformed));

            StepVerifier.create(spyService.processCore(job, new ExtractionResourceBundle()))
                    .assertNext(res -> {
                        assertThat(res.jobId()).isEqualTo(jobId);
                        assertThat(res.status()).isEqualTo(WorkUnitStatus.FINISHED);
                    })
                    .verifyComplete();

            verify(spyService).writeBundle(jobId.toString(), transformed);
        }

        @Test
        void processCore_reportsRedactionIssuesInCoreResult() {
            UUID jobId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(job.parameters().crtdl())).thenReturn(groups);
            when(groups.directNoPatientGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            ResourceBundle rb = new ResourceBundle();
            when(directResourceLoader.processCoreAttributeGroups(anyList(), any(ResourceBundle.class), any())).thenReturn(Mono.just(rb));
            when(referenceResolver.resolveCoreBundle(eq(rb), anyMap(), any())).thenReturn(Mono.just(rb));
            when(dataStore.groupReferencesByTypeInChunks(any())).thenReturn(List.of());

            ExtractionResourceBundle transformed = mock(ExtractionResourceBundle.class);
            when(transformed.isEmpty()).thenReturn(false);
            when(transformed.resourceInclusionCounts()).thenReturn(Map.of());
            when(batchCopierRedacter.transformBundle(any(ExtractionResourceBundle.class), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                    .thenAnswer(invocation -> {
                        recordUnmaskableComponent(invocation.getArgument(3));
                        return transformed;
                    });
            doReturn(Mono.empty()).when(spyService).writeBundle(eq(jobId.toString()), eq(transformed));

            StepVerifier.create(spyService.processCore(job, new ExtractionResourceBundle()))
                    .assertNext(res -> assertThat(res.issues()).singleElement()
                            .satisfies(ExtractDataServiceTest::isUnmaskableComponentIssue))
                    .verifyComplete();
        }

        @Test
        void processCore_recordsResourceInclusionCounts() {
            UUID jobId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());
            AnnotatedCrtdl crtdl = job.parameters().crtdl();

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(crtdl)).thenReturn(groups);
            when(groups.directNoPatientGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            ResourceBundle rb = new ResourceBundle();
            when(directResourceLoader.processCoreAttributeGroups(anyList(), any(ResourceBundle.class), any()))
                    .thenReturn(Mono.just(rb));
            when(referenceResolver.resolveCoreBundle(eq(rb), anyMap(), any()))
                    .thenReturn(Mono.just(rb));

            when(dataStore.groupReferencesByTypeInChunks(any())).thenReturn(List.of());

            ExtractionResourceBundle transformed = mock(ExtractionResourceBundle.class);
            when(transformed.isEmpty()).thenReturn(false);
            when(transformed.resourceInclusionCounts()).thenReturn(Map.of("G1", 2));

            when(batchCopierRedacter.transformBundle(any(ExtractionResourceBundle.class), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                    .thenReturn(transformed);

            doReturn(Mono.empty()).when(spyService).writeBundle(eq(jobId.toString()), eq(transformed));

            StepVerifier.create(spyService.processCore(job, new ExtractionResourceBundle()))
                    .assertNext(res -> assertThat(res.diagnostics().orElseThrow().batchDetails().resourceInclusions())
                            .containsExactlyInAnyOrderEntriesOf(Map.of("G1", 2)))
                    .verifyComplete();
        }

        @Test
        void processCore_whenPostCascadeMustHaveFails_emitsError() throws Exception {
            UUID jobId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());
            AnnotatedCrtdl crtdl = job.parameters().crtdl();

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(crtdl)).thenReturn(groups);

            @SuppressWarnings("unchecked")
            List directNoPatientGroups = List.of();
            when(groups.directNoPatientGroups()).thenReturn(directNoPatientGroups);
            when(groups.allGroups()).thenReturn(Map.of());

            ResourceBundle rb = new ResourceBundle();
            when(directResourceLoader.processCoreAttributeGroups(anyList(), any(ResourceBundle.class), any()))
                    .thenReturn(Mono.just(rb));
            when(referenceResolver.resolveCoreBundle(eq(rb), anyMap(), any()))
                    .thenReturn(Mono.just(rb));

            doThrow(new MustHaveViolatedException.GroupViolated("required direct core group missing"))
                    .when(postCascadeMustHaveChecker).validate(rb, directNoPatientGroups);

            StepVerifier.create(spyService.processCore(job, new ExtractionResourceBundle()))
                    .verifyErrorSatisfies(e -> {
                        assertThat(e).isInstanceOf(MustHaveViolatedException.class);
                        assertThat(e).hasMessageContaining("required direct core group missing");
                    });

            verify(postCascadeMustHaveChecker).validate(rb, directNoPatientGroups);
            verify(spyService, never()).writeBundle(anyString(), any());
            verifyNoInteractions(dataStore);
        }

        @Test
        void processCore_recordsCascadingDeleteExclusionForGroupsNewlyInvalidatedByHandleBundle() {
            UUID jobId = UUID.randomUUID();

            Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());
            AnnotatedCrtdl crtdl = job.parameters().crtdl();

            GroupsToProcess groups = mock(GroupsToProcess.class);
            when(processedGroupFactory.create(crtdl)).thenReturn(groups);
            when(groups.directNoPatientGroups()).thenReturn(List.of());
            when(groups.allGroups()).thenReturn(Map.of());

            ResourceBundle rb = new ResourceBundle();
            when(directResourceLoader.processCoreAttributeGroups(anyList(), any(ResourceBundle.class), any()))
                    .thenReturn(Mono.just(rb));
            when(referenceResolver.resolveCoreBundle(eq(rb), anyMap(), any()))
                    .thenReturn(Mono.just(rb));

            ResourceGroup newlyInvalidatedGroup = new ResourceGroup(ExtractionId.fromRelativeUrl("Observation/obs-1"), "group-1");
            when(cascadingDelete.handleBundle(eq(rb), anyMap())).thenReturn(Set.of(newlyInvalidatedGroup));

            when(dataStore.groupReferencesByTypeInChunks(any())).thenReturn(List.of());

            ExtractionResourceBundle transformed = mock(ExtractionResourceBundle.class);
            when(transformed.isEmpty()).thenReturn(false);

            when(batchCopierRedacter.transformBundle(any(ExtractionResourceBundle.class), anyMap(), any(BatchExclusions.class), any(RedactionIssues.class)))
                    .thenReturn(transformed);

            doReturn(Mono.empty()).when(spyService).writeBundle(eq(jobId.toString()), eq(transformed));

            StepVerifier.create(spyService.processCore(job, new ExtractionResourceBundle()))
                    .assertNext(res -> {
                        assertThat(res.diagnostics()).isPresent();
                        assertThat(res.diagnostics().get().batchExclusions().getResourceExclusions())
                                .extracting(ResourceExclusionEvent::reason, ResourceExclusionEvent::groupId,
                                        ResourceExclusionEvent::resourceId, ResourceExclusionEvent::patientId, ResourceExclusionEvent::attributeRef)
                                .containsExactly(tuple(ResourceExclusionReason.CASCADING_DELETE, "group-1", "Observation/obs-1", "", ""));
                    })
                    .verifyComplete();
        }
    }
}
