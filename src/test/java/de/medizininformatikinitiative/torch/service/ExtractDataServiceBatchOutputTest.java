package de.medizininformatikinitiative.torch.service;

import ca.uhn.fhir.context.FhirContext;
import de.medizininformatikinitiative.torch.config.TorchProperties;
import de.medizininformatikinitiative.torch.consent.ConsentHandler;
import de.medizininformatikinitiative.torch.diagnostics.BatchProgressRegistry;
import de.medizininformatikinitiative.torch.diagnostics.PipelineStage;
import de.medizininformatikinitiative.torch.diagnostics.redaction.RedactionIssues;
import de.medizininformatikinitiative.torch.jobhandling.BatchState;
import de.medizininformatikinitiative.torch.jobhandling.DefaultFileIO;
import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchSelection;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.management.CompartmentManager;
import de.medizininformatikinitiative.torch.management.ProcessedGroupFactory;
import de.medizininformatikinitiative.torch.model.consent.PatientBatchWithConsent;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.management.ExtractionRedactionWrapper;
import de.medizininformatikinitiative.torch.model.management.GroupsToProcess;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.management.PatientResourceBundle;
import de.medizininformatikinitiative.torch.util.ElementCopier;
import de.medizininformatikinitiative.torch.util.Redaction;
import de.medizininformatikinitiative.torch.util.ResultFileManager;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Medication;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static de.medizininformatikinitiative.torch.jobhandling.JobTest.job;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests the final stage of {@link ExtractDataService#processBatch} with real result files.
 */
class ExtractDataServiceBatchOutputTest {

    private static final String GROUP = "G1";
    private static final FhirContext CTX = FhirContext.forR4();

    @TempDir
    Path resultsDir;

    private final UUID jobId = UUID.randomUUID();
    private final UUID batchId = UUID.randomUUID();
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final LineTrackingFileIo fileIo = new LineTrackingFileIo();
    private final DirectResourceLoader directResourceLoader = mock(DirectResourceLoader.class);
    private final ReferenceResolver referenceResolver = mock(ReferenceResolver.class);
    private final CascadingDelete cascadingDelete = mock(CascadingDelete.class);
    private final JobPersistenceService persistence = mock(JobPersistenceService.class);

    private ExtractDataService service;
    private BatchSelection selection;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(resultsDir.resolve(jobId.toString()));

        GroupsToProcess groups = new GroupsToProcess(List.of(), List.of(), Map.of());
        ProcessedGroupFactory groupFactory = mock(ProcessedGroupFactory.class);
        when(groupFactory.create(any())).thenReturn(groups);
        CompartmentManager compartmentManager = mock(CompartmentManager.class);
        when(compartmentManager.isInCompartment(any(ExtractionId.class)))
                .thenAnswer(inv -> inv.<ExtractionId>getArgument(0).resourceType().equals("Patient"));

        BatchCopierRedacter copierRedacter = new BatchCopierRedacter(mock(ElementCopier.class), mock(Redaction.class)) {
            @Override
            public Resource transformResource(ExtractionRedactionWrapper wrapper, RedactionIssues issues) {
                events.add("transform " + wrapper.resource().getIdPart());
                return wrapper.resource().copy();
            }
        };

        Job job = job(jobId, JobStatus.PENDING, WorkUnitState.initNow(), Map.of(), WorkUnitState.initNow());
        when(persistence.getJob(jobId)).thenReturn(Optional.of(job));

        selection = mock(BatchSelection.class);
        when(selection.job()).thenReturn(job);
        when(selection.batchState()).thenReturn(new BatchState(batchId, WorkUnitState.initNow()));
        when(selection.batch()).thenReturn(new PatientBatch(List.of(), batchId));

        service = new ExtractDataService(new ResultFileManager(resultsDir.toString(), CTX, fileIo), groupFactory,
                directResourceLoader, referenceResolver, copierRedacter, cascadingDelete,
                new PatientBatchToCoreBundleWriter(compartmentManager), mock(ConsentHandler.class), mock(DataStore.class),
                mock(PostCascadeMustHaveChecker.class), mock(TorchProperties.class), compartmentManager,
                mock(BatchProgressRegistry.class), persistence, Optional.empty());
    }

    private static PatientResourceBundle patient(String id) {
        PatientResourceBundle bundle = new PatientResourceBundle(id);
        bundle.put((Resource) new Patient().setId(id), GROUP, true);
        return bundle;
    }

    private void loaded(PatientResourceBundle... bundles) {
        PatientBatchWithConsent batch = new PatientBatchWithConsent(
                Stream.of(bundles).collect(Collectors.toMap(PatientResourceBundle::patientId, b -> b)),
                batchId, selection.batch().diagnostics());
        when(directResourceLoader.directLoadPatientCompartment(anyList(), anyMap(), any())).thenReturn(Mono.just(batch));
        when(referenceResolver.resolvePatientBatch(any(), anyMap())).thenReturn(Mono.just(batch));
        when(cascadingDelete.handlePatientBatch(any(), anyMap())).thenReturn(batch);
    }

    private BatchResult process() {
        return service.processBatch(selection).block();
    }

    private List<Bundle> output() throws IOException {
        return Files.readAllLines(resultsDir.resolve(jobId.toString()).resolve(batchId + ".ndjson")).stream()
                .map(line -> CTX.newJsonParser().parseResource(Bundle.class, line))
                .toList();
    }

    private List<Path> jobFiles() throws IOException {
        try (Stream<Path> files = Files.list(resultsDir.resolve(jobId.toString()))) {
            return files.toList();
        }
    }

    private static List<String> extractedIds(Bundle bundle) {
        return bundle.getEntry().stream()
                .map(Bundle.BundleEntryComponent::getResource)
                .filter(r -> !r.fhirType().equals("Provenance"))
                .map(Resource::getIdPart)
                .toList();
    }

    @Test
    void writesEachPatientBeforeTransformingTheNext() throws IOException {
        loaded(patient("p2"), patient("p1"), patient("p3"));

        BatchResult result = process();

        assertThat(events).containsExactly("transform p1", "line", "transform p2", "line", "transform p3", "line");
        assertThat(output()).extracting(ExtractDataServiceBatchOutputTest::extractedIds)
                .containsExactly(List.of("p1"), List.of("p2"), List.of("p3"));
        assertThat(result.batchState().status()).isEqualTo(WorkUnitStatus.FINISHED);
    }

    @Test
    void releasesTheLoadedResourcesOfWrittenPatients() {
        PatientResourceBundle p1 = patient("p1");
        PatientResourceBundle p2 = patient("p2");
        loaded(p1, p2);

        process();

        assertThat(p1.bundle().cache()).isEmpty();
        assertThat(p2.bundle().cache()).isEmpty();
    }

    @Test
    void failureOnLaterPatient_leavesNoFiles_andRetryWritesCompleteOutput() throws IOException {
        loaded(patient("p1"), patient("p2"));
        fileIo.failAtLine = 2;

        StepVerifier.create(service.processBatch(selection)).verifyErrorMessage("disk full");

        assertThat(jobFiles()).isEmpty();

        fileIo.failAtLine = 0;
        loaded(patient("p1"), patient("p2"));

        assertThat(process().batchState().status()).isEqualTo(WorkUnitStatus.FINISHED);
        assertThat(output()).hasSize(2);
        assertThat(jobFiles()).hasSize(1);
    }

    @Test
    void failureForDeletedJob_isIgnored() throws IOException {
        loaded(patient("p1"));
        Files.delete(resultsDir.resolve(jobId.toString()));
        when(persistence.getJob(jobId)).thenReturn(Optional.empty());

        assertThat(process()).isNotNull();
        assertThat(resultsDir).isEmptyDirectory();
    }

    @Test
    void emptyPatientInNonEmptyBatch_stillGetsALine() throws IOException {
        loaded(new PatientResourceBundle("p1"), patient("p2"));

        BatchResult result = process();

        assertThat(output()).extracting(ExtractDataServiceBatchOutputTest::extractedIds)
                .containsExactlyInAnyOrder(List.of(), List.of("p2"));
        assertThat(result.batchDiagnostics().orElseThrow().batchDetails().numFinalPatients()).isEqualTo(2);
    }

    @Test
    void onlyEmptyPatients_isSkippedWithoutFile() throws IOException {
        loaded(new PatientResourceBundle("p1"), new PatientResourceBundle("p2"));

        assertThat(process().batchState().status()).isEqualTo(WorkUnitStatus.SKIPPED);
        assertThat(jobFiles()).isEmpty();
    }

    @Test
    void collectsCoreResourcesAndDiagnosticsOverAllPatients() {
        PatientResourceBundle p1 = patient("p1");
        PatientResourceBundle p2 = patient("p2");
        p1.put((Resource) new Medication().setId("m1"), "G2", true);
        p2.put((Resource) new Medication().setId("m2"), "G2", true);
        loaded(p1, p2);

        BatchResult result = process();

        ExtractionId m1 = ExtractionId.fromRelativeUrl("Medication/m1");
        ExtractionId m2 = ExtractionId.fromRelativeUrl("Medication/m2");
        assertThat(result.resultCoreBundle().orElseThrow().extractionInfoMap()).containsOnlyKeys(m1, m2);
        assertThat(result.resultCoreBundle().orElseThrow().cache().values()).allMatch(Optional::isPresent).hasSize(2);
        assertThat(result.batchDiagnostics().orElseThrow().batchDetails().resourceInclusions())
                .isEqualTo(Map.of(GROUP, 2));
        assertThat(result.batchDiagnostics().orElseThrow().batchDetails().nanosElapsed())
                .containsKey(PipelineStage.COPY_REDACT);
    }

    /** Records every finished line and optionally fails while finishing the given one. */
    private class LineTrackingFileIo extends DefaultFileIO {

        private int failAtLine;

        @Override
        public BufferedWriter newBufferedWriter(Path path) throws IOException {
            return new BufferedWriter(super.newBufferedWriter(path)) {
                private int lines;

                @Override
                public void write(String s, int off, int len) throws IOException {
                    if (s.equals("\n")) {
                        if (++lines == failAtLine) {
                            throw new IOException("disk full");
                        }
                        events.add("line");
                    }
                    super.write(s, off, len);
                }
            };
        }
    }
}
