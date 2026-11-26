package de.medizininformatikinitiative.torch.service;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.opencsv.exceptions.CsvValidationException;
import de.medizininformatikinitiative.torch.diagnostics.BatchDetails;
import de.medizininformatikinitiative.torch.diagnostics.BatchDiagnostics;
import de.medizininformatikinitiative.torch.diagnostics.ConsentAudit;
import de.medizininformatikinitiative.torch.diagnostics.consent.ConsentConflicts;
import de.medizininformatikinitiative.torch.diagnostics.consent.ConsentDiagnostics;
import de.medizininformatikinitiative.torch.diagnostics.DiagnosticsStore;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.BatchExclusions;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.PatientExclusionStage;
import de.medizininformatikinitiative.torch.exceptions.JobNotFoundException;
import de.medizininformatikinitiative.torch.exceptions.StateConflictException;
import de.medizininformatikinitiative.torch.exceptions.ValidationException;
import de.medizininformatikinitiative.torch.jobhandling.BatchState;
import de.medizininformatikinitiative.torch.jobhandling.DefaultFileIO;
import de.medizininformatikinitiative.torch.jobhandling.FileIo;
import de.medizininformatikinitiative.torch.jobhandling.Job;
import de.medizininformatikinitiative.torch.jobhandling.JobParameters;
import de.medizininformatikinitiative.torch.jobhandling.JobPriority;
import de.medizininformatikinitiative.torch.jobhandling.JobStatus;
import de.medizininformatikinitiative.torch.jobhandling.failure.Issue;
import de.medizininformatikinitiative.torch.jobhandling.failure.Severity;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnit;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitState;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedCrtdl;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedDataExtraction;
import de.medizininformatikinitiative.torch.jobhandling.result.BatchResult;
import de.medizininformatikinitiative.torch.jobhandling.result.CoreResult;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import de.medizininformatikinitiative.torch.model.extraction.ResourceExtractionInfo;
import de.medizininformatikinitiative.torch.model.fhir.Query;
import de.medizininformatikinitiative.torch.model.fhir.QueryParams;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.management.TermCode;
import de.medizininformatikinitiative.torch.model.mapping.MappingException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.search.MeterNotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static de.medizininformatikinitiative.torch.TestUtils.concat;
import static de.medizininformatikinitiative.torch.TestUtils.readMergedDiagnostics;
import static de.medizininformatikinitiative.torch.diagnostics.DiagnosticsStore.PATIENT_EXCLUSIONS_FILE;
import static de.medizininformatikinitiative.torch.diagnostics.DiagnosticsStore.REPORTS_DIRECTORY;
import static de.medizininformatikinitiative.torch.diagnostics.DiagnosticsStore.RESOURCE_EXCLUSIONS_FILE;
import static de.medizininformatikinitiative.torch.diagnostics.PipelineStage.CASCADING_DELETE;
import static de.medizininformatikinitiative.torch.diagnostics.PipelineStage.CONSENT_FETCH;
import static de.medizininformatikinitiative.torch.diagnostics.PipelineStage.COPY_REDACT;
import static de.medizininformatikinitiative.torch.diagnostics.PipelineStage.DIRECT_LOAD;
import static de.medizininformatikinitiative.torch.diagnostics.PipelineStage.REFERENCE_RESOLVE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobPersistenceServiceTest {

    static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .registerModule(new Jdk8Module())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    static final JobParameters EMPTY_PARAMETERS =
            new JobParameters(
                    new AnnotatedCrtdl(
                            JsonNodeFactory.instance.objectNode(),
                            new AnnotatedDataExtraction(List.of()),
                            Optional.empty()
                    ),
                    List.of(),
                    null
            );


    static Job createJob(UUID jobId) {
        BatchState s1 = BatchState.init();
        BatchState s2 = BatchState.init();

        return new Job(
                jobId,
                JobStatus.RUNNING_GET_COHORT, WorkUnitState.initNow(),
                10,
                Map.of(s1.batchId(), s1, s2.batchId(), s2),
                Instant.now(),
                Instant.now(),
                Optional.empty(),
                List.of(),
                EMPTY_PARAMETERS,
                JobPriority.NORMAL,
                WorkUnitState.initNow(),
                0L);
    }


    // -------------------------------------------------------------------------
    // REAL FILESYSTEM TESTS
    // -------------------------------------------------------------------------
    @Nested
    class RealFileIOTests {

        @TempDir
        Path baseDir;

        JobPersistenceService persistenceService;

        @BeforeEach
        void setUp() throws IOException {
            persistenceService =
                    new JobPersistenceService(
                            new DefaultFileIO(),
                            MAPPER,
                            baseDir.toString(),
                            5,
                            new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                            new SimpleMeterRegistry(), Optional.empty()
                    );
            persistenceService.init();
        }

        @Test
        void saveBatchCreatesNdjson() throws IOException {
            UUID jobId = UUID.randomUUID();
            persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), EMPTY_PARAMETERS.paramBatch(), null);

            PatientBatch batch = new PatientBatch(List.of("A", "B"), UUID.randomUUID());
            persistenceService.saveBatch(batch, jobId);

            Path batchFile = baseDir
                    .resolve(jobId.toString())
                    .resolve("batches")
                    .resolve(batch.batchId() + ".ndjson");

            assertThat(batchFile).exists();


            try (var files = Files.list(baseDir)) {
                assertThat(files.filter(x -> x.endsWith("tmp"))).isEmpty();
            }
        }

        @Test
        void init_SkipsDirectory_WhenJobFileIsUnreadable() throws IOException {
            // GIVEN
            UUID jobId = UUID.randomUUID();
            Path jobDir = baseDir.resolve(jobId.toString());
            Path jobFile = jobDir.resolve("job.json");

            // We need to ensure the directory discovery works but the file reading fails
            FileIo spyIo = spy(new DefaultFileIO());
            Files.createDirectories(jobDir);
            Files.writeString(jobFile, "{ \"corrupt\": \"json\" }"); // Create the file so it exists

            // Force an IOException when trying to read this specific job file
            doThrow(new IOException("Read error")).when(spyIo).newBufferedReader(jobFile);

            JobPersistenceService serviceWithSpy = new JobPersistenceService(spyIo, MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(spyIo, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());

            // WHEN
            serviceWithSpy.init(); // This calls loadAllJobs -> loadJobFromDirectory

            // THEN
            // The job should not be in the registry
            assertThat(serviceWithSpy.getJob(jobId)).isEmpty();
            // Verify it attempted to read it
            verify(spyIo).newBufferedReader(jobFile);
        }

        @Test
        void testCreateJobPersistOnIO() throws IOException {
            Instant before = Instant.now();

            UUID jobId = persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), EMPTY_PARAMETERS.paramBatch(), null);

            Instant after = Instant.now();

            // simulate "process restart"
            JobPersistenceService reloaded = new JobPersistenceService(
                    new DefaultFileIO(),
                    MAPPER,
                    baseDir.toString(),
                    5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty()
            );
            reloaded.init();

            Job actual = reloaded.getJob(jobId).orElseThrow();


            // identity
            assertThat(actual.id()).isEqualTo(jobId);

            // initial job state
            assertThat(actual.status()).isEqualTo(JobStatus.PENDING);
            assertThat(actual.cohortSize()).isZero();
            assertThat(actual.batches()).isEmpty();
            assertThat(actual.priority()).isEqualTo(JobPriority.NORMAL);
            assertThat(actual.parameters()).isEqualTo(EMPTY_PARAMETERS);

            // work unit states exist and are INIT
            assertThat(actual.cohortState().status()).isEqualTo(WorkUnitStatus.INIT);
            assertThat(actual.coreState().status()).isEqualTo(WorkUnitStatus.INIT);

            // timestamps: created once, sane, not mutated
            assertThat(actual.startedAt()).isBetween(before, after);
            assertThat(actual.updatedAt()).isBetween(before, after);
            assertThat(actual.finishedAt()).isEmpty();

            assertThat(actual.cohortState().startedAt()).isBetween(before, after);
            assertThat(actual.coreState().startedAt()).isBetween(before, after);
        }

        @Test
        void testSaveAndLoadUnfinishedBatches() throws IOException {
            UUID jobId = UUID.randomUUID();

            PatientBatch pb1 = new PatientBatch(List.of("A", "B"), UUID.randomUUID());
            PatientBatch pb2 = new PatientBatch(List.of("X", "Y"), UUID.randomUUID());

            persistenceService.saveBatch(pb1, jobId);
            persistenceService.saveBatch(pb2, jobId);

            assertThat(persistenceService.loadBatch(jobId, pb2.batchId()))
                    .isEqualTo(pb2);
        }

        @Test
        void loadAllJobs() throws IOException {
            UUID j1 = UUID.randomUUID();
            UUID j2 = UUID.randomUUID();

            Files.createDirectories(baseDir.resolve(j1.toString()));
            Files.createDirectories(baseDir.resolve(j2.toString()));

            Files.writeString(
                    baseDir.resolve(j1.toString()).resolve("job.json"),
                    MAPPER.writeValueAsString(createJob(j1))
            );
            Files.writeString(
                    baseDir.resolve(j2.toString()).resolve("job.json"),
                    MAPPER.writeValueAsString(createJob(j2))
            );
            persistenceService.init();
            assertThat(persistenceService.getJob(j1)).isPresent();
            assertThat(persistenceService.getJob(j2)).isPresent();
        }

        @Test
        void saveCoreBatch_and_loadCoreInfo_shouldPersistAndReloadSingleCoreBundle()
                throws IOException {

            UUID jobId = UUID.randomUUID();
            persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), EMPTY_PARAMETERS.paramBatch(), null);

            ResourceExtractionInfo rei =
                    new ResourceExtractionInfo(
                            Set.of("G1"),
                            Map.of("Patient.name", Set.of(ExtractionId.fromRelativeUrl("r/rid-1")))
                    );

            ExtractionResourceBundle cb =
                    new ExtractionResourceBundle(
                            new ConcurrentHashMap<>(Map.of(ExtractionId.fromRelativeUrl("r/rid-1"), rei)),
                            new ConcurrentHashMap<>()
                    );

            persistenceService.saveCoreBatch(jobId, UUID.randomUUID(), cb);

            ExtractionResourceBundle merged =
                    persistenceService.loadCoreInfo(jobId);

            assertThat(merged.extractionInfoMap()).containsOnlyKeys(ExtractionId.fromRelativeUrl("r/rid-1"));
            assertThat(merged.extractionInfoMap().get(ExtractionId.fromRelativeUrl("r/rid-1")).groups())
                    .containsExactly("G1");
        }
    }

    @Nested
    @ExtendWith(MockitoExtension.class)
    class MockedIOTests {
        @TempDir
        Path baseDir;
        @Mock
        FileIo io;

        JobPersistenceService service;

        @BeforeEach
        void init() {
            service = new JobPersistenceService(io, MAPPER, "Any", 10, new DiagnosticsStore(io, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
        }

        @Test
        void failsWhenSaveJobFailsWithIOException() throws IOException {
            doNothing().when(io).createDirectories(any());
            when(io.newBufferedWriter(any())).thenThrow(new IOException("boom"));

            assertThatThrownBy(() -> service.createJob(EMPTY_PARAMETERS.crtdl(), EMPTY_PARAMETERS.paramBatch(), null))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Failed to initialize job");
        }

        @Test
        void failsWhenAtomicMoveFails() throws IOException {
            BufferedWriter writer = mock(BufferedWriter.class);
            when(io.newBufferedWriter(any())).thenReturn(writer);

            doThrow(new IOException("atomic move failed"))
                    .when(io).atomicMove(any(), any());

            assertThatThrownBy(() -> service.createJob(EMPTY_PARAMETERS.crtdl(), EMPTY_PARAMETERS.paramBatch(), null))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Failed to initialize job");
        }

        @Test
        void failsWhenBatchWritingFails() throws IOException {
            PatientBatch batch = new PatientBatch(List.of("1", "2"), UUID.randomUUID());

            doNothing().when(io).createDirectories(any());
            when(io.newBufferedWriter(any())).thenThrow(new IOException("boom"));

            assertThatThrownBy(() -> service.saveBatch(batch, UUID.randomUUID()))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("boom");
        }

        @Test
        void loadAllJobs_ReturnsEmpty_WhenBaseDirDoesNotExist() throws IOException {
            when(io.exists(baseDir)).thenReturn(false);
            JobPersistenceService serviceWithMock = new JobPersistenceService(io, MAPPER, baseDir.toString(), 5
                    , new DiagnosticsStore(io, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());

            // WHEN - init calls loadAllJobs
            serviceWithMock.init();

            // THEN
            verify(io).createDirectories(baseDir);
            assertThat(serviceWithMock.getJob(UUID.randomUUID())).isEmpty();
        }

        @Test
        void failsWhenCreatingJobDirFails() throws IOException {
            doThrow(new IOException("mkdir fail"))
                    .when(io).createDirectories(any());

            assertThatThrownBy(() -> service.createJob(EMPTY_PARAMETERS.crtdl(), EMPTY_PARAMETERS.paramBatch(), null))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Failed to initialize job");
        }

        @Test
        void savingWritesToDir() throws IOException {
            doNothing().when(io).createDirectories(any());

            BufferedWriter writer = mock(BufferedWriter.class);
            when(io.newBufferedWriter(any())).thenReturn(writer);
            doNothing().when(io).atomicMove(any(), any());

            UUID jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), EMPTY_PARAMETERS.paramBatch(), null);

            verify(io).newBufferedWriter(argThat(path ->
                    path.toString().contains(jobId.toString())
            ));
        }
    }

    @Nested
    class ResumeAfterRestartTests {

        @TempDir
        Path baseDir;

        Clock clock = Clock.fixed(Instant.parse("2026-01-22T12:00:00Z"), ZoneId.of("UTC"));

        private JobPersistenceService restart() throws IOException {
            JobPersistenceService s = new JobPersistenceService(
                    new DefaultFileIO(),
                    MAPPER,
                    baseDir.toString(),
                    5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty()
            );
            s.init();
            return s;
        }

        private Path prepareJobDir(UUID jobId) throws IOException {
            Path jobDir = baseDir.resolve(jobId.toString());
            Files.createDirectories(jobDir);
            Files.createDirectories(jobDir.resolve("batches"));
            Files.createDirectories(jobDir.resolve("core_batches"));
            return jobDir;
        }

        @Test
        void resumeAfterRestart_coreOnly_rollsBackAndPersists_thenCanAcquire() throws IOException {
            UUID jobId = UUID.randomUUID();
            Path jobDir = prepareJobDir(jobId);

            Job crashed = new Job(
                    jobId,
                    JobStatus.RUNNING_PROCESS_CORE, WorkUnitState.initNow(),
                    10,
                    Map.of(),
                    clock.instant(),
                    clock.instant(),
                    Optional.empty(),
                    List.of(),
                    EMPTY_PARAMETERS,
                    JobPriority.NORMAL,
                    // IN_PROGRESS
                    WorkUnitState.startNow(),
                    0L);

            Files.writeString(jobDir.resolve("job.json"), MAPPER.writeValueAsString(crashed));

            Job before = MAPPER.readValue(Files.readString(jobDir.resolve("job.json")), Job.class);
            assertThat(before.coreState().status()).isEqualTo(WorkUnitStatus.IN_PROGRESS);

            JobPersistenceService restarted = restart();

            Job resumed = restarted.getJob(jobId).orElseThrow();
            assertThat(resumed.coreState().status()).isEqualTo(WorkUnitStatus.INIT);

            Job after = MAPPER.readValue(Files.readString(jobDir.resolve("job.json")), Job.class);
            assertThat(after.coreState().status()).isEqualTo(WorkUnitStatus.INIT);

            assertThat(restarted.tryMarkCoreInProgress(jobId)).isTrue();
            assertThat(restarted.getJob(jobId).orElseThrow().coreState().status())
                    .isEqualTo(WorkUnitStatus.IN_PROGRESS);
        }

        @Test
        void resumeAfterRestart_batchInProgress_rollsBackToInit_andPersists() throws IOException {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();
            Path jobDir = prepareJobDir(jobId);

            // batch file exists so later resume can actually load it
            Files.writeString(jobDir.resolve("batches").resolve(batchId + ".ndjson"), "A\nB\n");

            BatchState inProgress = new BatchState(
                    batchId, WorkUnitState.startNow()
            );

            Job crashed = new Job(
                    jobId,
                    JobStatus.RUNNING_PROCESS_BATCH, WorkUnitState.initNow(),
                    10,
                    Map.of(batchId, inProgress),
                    clock.instant(),
                    clock.instant(),
                    Optional.empty(),
                    List.of(),
                    EMPTY_PARAMETERS,
                    JobPriority.NORMAL,
                    WorkUnitState.initNow(),
                    0L);

            Files.writeString(jobDir.resolve("job.json"), MAPPER.writeValueAsString(crashed));

            JobPersistenceService restarted = restart();

            Job resumed = restarted.getJob(jobId).orElseThrow();
            assertThat(resumed.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.INIT);

            Job persisted = MAPPER.readValue(Files.readString(jobDir.resolve("job.json")), Job.class);
            assertThat(persisted.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.INIT);

            PatientBatch pb = restarted.loadBatch(jobId, batchId);
            assertThat(pb.ids()).containsExactly("A", "B");

            Job afterTake = restarted.getJob(jobId).orElseThrow();
            assertThat(afterTake.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.INIT);
        }

        @Test
        void resumeAfterRestart_batchInit_isNotChanged() throws IOException {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();
            Path jobDir = prepareJobDir(jobId);

            BatchState init = new BatchState(
                    batchId, WorkUnitState.initNow()
            );

            Job job = new Job(
                    jobId,
                    JobStatus.RUNNING_PROCESS_BATCH, WorkUnitState.initNow(),
                    10,
                    Map.of(batchId, init),
                    clock.instant(),
                    clock.instant(),
                    Optional.empty(),
                    List.of(),
                    EMPTY_PARAMETERS,
                    JobPriority.NORMAL,
                    WorkUnitState.initNow(),
                    0L);

            Files.writeString(jobDir.resolve("job.json"), MAPPER.writeValueAsString(job));

            JobPersistenceService restarted = restart();

            Job loaded = restarted.getJob(jobId).orElseThrow();
            assertThat(loaded.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.INIT);

            Job persisted = MAPPER.readValue(Files.readString(jobDir.resolve("job.json")), Job.class);
            assertThat(persisted.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.INIT);
        }

        @Test
        void resumeAfterRestart_finalJob_isNotResumed_coreCannotBeAcquired() throws IOException {
            UUID jobId = UUID.randomUUID();
            Path jobDir = prepareJobDir(jobId);

            // This assumes COMPLETED is "final". Adjust if your enum differs.
            Job completedButHasCore = new Job(
                    jobId,
                    JobStatus.COMPLETED, WorkUnitState.initNow(),
                    10,
                    Map.of(),
                    clock.instant(),
                    clock.instant(),
                    Optional.of(clock.instant()),
                    List.of(),
                    EMPTY_PARAMETERS,
                    JobPriority.NORMAL,
                    // even if persisted wrongly, final job should not resume
                    WorkUnitState.startNow(),
                    0L);

            Files.writeString(jobDir.resolve("job.json"), MAPPER.writeValueAsString(completedButHasCore));

            JobPersistenceService restarted = restart();

            Job loaded = restarted.getJob(jobId).orElseThrow();
            assertThat(loaded.status()).isEqualTo(JobStatus.COMPLETED);
        }

        @Test
        void resumeAfterRestart_missingCoreState_behavesLikeInitForAcquire() throws IOException {
            UUID jobId = UUID.randomUUID();
            Path jobDir = prepareJobDir(jobId);

            Job noCoreState = new Job(
                    jobId,
                    JobStatus.RUNNING_PROCESS_CORE, WorkUnitState.initNow(),
                    10,
                    Map.of(),
                    clock.instant(),
                    clock.instant(),
                    Optional.empty(),
                    List.of(),
                    EMPTY_PARAMETERS,
                    JobPriority.NORMAL,
                    // coreState missing
                    WorkUnitState.initNow(),
                    0L);

            Files.writeString(jobDir.resolve("job.json"), MAPPER.writeValueAsString(noCoreState));

            JobPersistenceService restarted = restart();

            // tryMarkCoreInProgress treats missing as INIT (your code does .orElse(INIT))
            assertThat(restarted.tryMarkCoreInProgress(jobId)).isTrue();
            assertThat(restarted.getJob(jobId).orElseThrow().coreState().status())
                    .isEqualTo(WorkUnitStatus.IN_PROGRESS);
        }
    }

    @Nested
    class OnBatchErrorTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(
                    new DefaultFileIO(),
                    MAPPER,
                    baseDir.toString(),
                    5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty()
            );
            service.init();
        }

        private Path prepareJobDir(UUID jobId) throws IOException {
            Path jobDir = baseDir.resolve(jobId.toString());
            Files.createDirectories(jobDir);
            Files.createDirectories(jobDir.resolve("batches"));
            Files.createDirectories(jobDir.resolve("core_batches"));
            return jobDir;
        }

        private void persistJob(Path jobDir, Job job) throws IOException {
            Files.writeString(jobDir.resolve("job.json"), MAPPER.writeValueAsString(job));
            service.putJobForTest(job);
        }

        @Test
        void onBatchErrorTempFailedEscalatesJob() throws IOException {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();
            Path jobDir = prepareJobDir(jobId);

            BatchState tempFailed = new BatchState(
                    batchId, WorkUnitState.startNow().markFailed()
            );

            Job job = new Job(
                    jobId,
                    JobStatus.RUNNING_PROCESS_BATCH, WorkUnitState.initNow(),
                    10,
                    Map.of(batchId, tempFailed),
                    Instant.now(),
                    Instant.now(),
                    Optional.empty(),
                    List.of(),
                    EMPTY_PARAMETERS,
                    JobPriority.NORMAL,
                    WorkUnitState.initNow(),
                    0L);

            persistJob(jobDir, job);

            service.onBatchError(jobId, batchId, List.of(), new IOException("still flaky"));
            service.onBatchError(jobId, batchId, List.of(), new IOException("still flaky"));
            service.onBatchError(jobId, batchId, List.of(), new IOException("still flaky"));
            service.onBatchError(jobId, batchId, List.of(), new IOException("still flaky"));

            Job updated = service.getJob(jobId).orElseThrow();

            assertThat(updated.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.TEMP_FAILED);

            // escalation
            assertThat(updated.status()).isEqualTo(JobStatus.TEMP_FAILED); // rename if needed

            Job persisted = MAPPER.readValue(Files.readString(jobDir.resolve("job.json")), Job.class);
            assertThat(persisted.status()).isEqualTo(JobStatus.TEMP_FAILED);
            assertThat(persisted.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.TEMP_FAILED);
        }

        @Test
        void onBatchErrorNonRetryableEscalatesJobImmediately() throws IOException {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();
            Path jobDir = prepareJobDir(jobId);

            BatchState init = new BatchState(batchId, WorkUnitState.initNow());
            // or if you have it: BatchState.init(batchId)

            Job job = new Job(
                    jobId,
                    JobStatus.RUNNING_PROCESS_BATCH, WorkUnitState.initNow(),
                    10,
                    Map.of(batchId, init),
                    Instant.now(),
                    Instant.now(),
                    Optional.empty(),
                    List.of(),
                    EMPTY_PARAMETERS,
                    JobPriority.NORMAL,
                    WorkUnitState.initNow(),
                    0L
            );

            persistJob(jobDir, job);

            service.onBatchError(jobId, batchId, List.of(), new IllegalArgumentException("bad input"));

            Job updated = service.getJob(jobId).orElseThrow();

            assertThat(updated.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.FAILED);
            assertThat(updated.status()).isEqualTo(JobStatus.FAILED);

            Job persisted = MAPPER.readValue(Files.readString(jobDir.resolve("job.json")), Job.class);
            assertThat(persisted.status()).isEqualTo(JobStatus.FAILED);
            assertThat(persisted.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.FAILED);
        }
    }

    @Nested
    class StateTransitionTests {
        @TempDir
        Path baseDir;
        JobPersistenceService service;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 2,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            service.selectNextWorkUnit(); // advance PENDING → RUNNING_GET_COHORT
        }

        @Test
        void onCohortSuccess_CreatesBatchesAndUpdatesState() {
            List<String> patientIds = List.of("P1", "P2", "P3");

            service.onCohortSuccess(jobId, patientIds, Optional.empty());

            Job job = service.getJob(jobId).orElseThrow();
            assertThat(job.cohortSize()).isEqualTo(3);
            assertThat(job.batches()).hasSize(2); // Batch size is 2, so 3 patients = 2 batches
            assertThat(job.status()).isEqualTo(JobStatus.RUNNING_PROCESS_BATCH);
        }

        @Test
        void onCohortSuccess_EmptyCohort_TransitionsToCore() {
            service.onCohortSuccess(jobId, List.of(), Optional.empty());

            Job job = service.getJob(jobId).orElseThrow();
            assertThat(job.status()).isEqualTo(JobStatus.RUNNING_PROCESS_CORE);
            assertThat(job.issues()).extracting("msg").contains("Empty cohort");
        }

        @Test
        void tryStartBatch_TransitionsStatus() {
            service.onCohortSuccess(jobId, List.of("P1"), Optional.empty());
            UUID batchId = service.getJob(jobId).orElseThrow().batches().keySet().iterator().next();

            boolean started = service.tryStartBatch(jobId, batchId);

            assertThat(started).isTrue();
            assertThat(service.getJob(jobId).orElseThrow().batches().get(batchId).status())
                    .isEqualTo(WorkUnitStatus.IN_PROGRESS);
        }

        @Test
        void selectNextWorkUnit_OrdersByPriority() throws IOException {
            // Job 1: Normal Priority
            service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            // Job 2: High Priority
            UUID j2 = UUID.randomUUID();
            Job highPrio = createJob(j2).withPriority(JobPriority.HIGH).withStatus(JobStatus.PENDING);
            service.putJobForTest(highPrio);

            Optional<WorkUnit> wu = service.selectNextWorkUnit();

            assertThat(wu).isPresent();
            assertThat(wu.orElseThrow().job().id()).isEqualTo(j2);
        }

        @Test
        void onBatchError_PersistsIssues() {
            service.onCohortSuccess(jobId, List.of("P1"), Optional.empty());
            UUID batchId = service.getJob(jobId).orElseThrow().batches().keySet().iterator().next();

            service.onBatchError(jobId, batchId, List.of(new Issue(Severity.ERROR, "Fail", "Detail")), new RuntimeException("Error"));

            Job job = service.getJob(jobId).orElseThrow();
            assertThat(job.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.FAILED);
            assertThat(job.issues()).isNotEmpty();
        }

        @Test
        void onCoreErrorFailsCore() throws IOException, JobNotFoundException {
            UUID jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);

            Job runningCore = service.getJob(jobId).orElseThrow().withStatus(JobStatus.RUNNING_PROCESS_CORE).withCoreState(WorkUnitState.startNow());

            service.putJobForTest(runningCore);

            service.onCoreError(jobId, List.of(new Issue(Severity.ERROR, "Core failed", "details")), new IllegalArgumentException("boom"));

            Job updated = service.getJob(jobId).orElseThrow();

            assertThat(updated.status()).isEqualTo(JobStatus.FAILED);
            assertThat(updated.coreState().status()).isEqualTo(WorkUnitStatus.FAILED);
            assertThat(updated.issues()).isNotEmpty();
        }

        @Test
        void updateJobAndReturn_HandlesExceptionsGracefully() {
            // Trigger a RuntimeException inside the atomic update
            service.onCohortError(jobId, List.of(), new RuntimeException("Unexpected crash"));

            Job job = service.getJob(jobId).orElseThrow();
            assertThat(job.status()).isEqualTo(JobStatus.FAILED);
        }
    }

    @Nested
    @ExtendWith(MockitoExtension.class) // Ensures @Mock fields are initialized
    class UnhappyPathTests {

        // Use a real mapper since the service relies on it for JSON logic
        private final ObjectMapper mapper = MAPPER;
        @TempDir
        Path baseDir;
        @Mock
        FileIo mockIo;
        JobPersistenceService service;

        @BeforeEach
        void setUp() {
            // Line 65 in your service is requireNonNull.
            // We must pass the mock and the mapper explicitly here.
            service = new JobPersistenceService(mockIo, mapper, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
        }

        @Test
        void init_HandlesListingFailureGracefully() throws IOException {
            // GIVEN: io.exists returns true but listing files fails
            when(mockIo.exists(any())).thenReturn(true);
            when(mockIo.list(any())).thenThrow(new IOException("FileSystem unreachable"));

            // WHEN/THEN
            assertThatThrownBy(() -> service.init())
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("FileSystem unreachable");
        }

        @Test
        void loadBatch_ThrowsWhenFileMissing() {
            // GIVEN
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();
            when(mockIo.exists(any())).thenReturn(false);

            // WHEN/THEN
            assertThatThrownBy(() -> service.loadBatch(jobId, batchId))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Batch file missing");
        }

        @Test
        void updateJobAndReturn_HandlesPersistenceFailure() throws IOException {
            // GIVEN: A job exists in the registry
            UUID jobId = UUID.randomUUID();
            Job job = createJob(jobId);
            service.putJobForTest(job);

            // Simulate a failure during the atomic move / write
            when(mockIo.newBufferedWriter(any())).thenThrow(new IOException("Disk Full"));

            // WHEN: We trigger an update (e.g., via onCohortError)
            service.onCohortError(jobId, List.of(), new RuntimeException("Original error"));

            // THEN: The service should have tried to save, failed,
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.TEMP_FAILED);
        }

        @Test
        void loadAllCoreBatchParts_HandlesCorruptedJson() throws IOException {
            // GIVEN: A directory exists but contains malformed JSON
            Path corruptFile = baseDir.resolve("corrupt.json");
            // We use a real file path but mock the behavior of io.list and io.newBufferedReader
            when(mockIo.exists(any())).thenReturn(true);
            when(mockIo.list(any())).thenReturn(Stream.of(corruptFile));

            // Mock a reader that returns garbage
            BufferedReader reader = new BufferedReader(new StringReader("!!not json!!"));
            when(mockIo.newBufferedReader(corruptFile)).thenReturn(reader);

            // WHEN/THEN
            assertThatThrownBy(() -> service.loadCoreInfo(UUID.randomUUID()))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Failed to load core batch file");
        }
    }

    @Nested
    class GranularCoverageTests {
        @TempDir
        Path baseDir;
        JobPersistenceService service;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 10,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
        }

        @Test
        void tryStartBatch_ReturnsFalse_WhenStatusNotInit() {
            UUID jobId = UUID.randomUUID();
            UUID batchId = UUID.randomUUID();
            // Create a job where the batch is already IN_PROGRESS
            BatchState inProgress = new BatchState(batchId, WorkUnitState.startNow());
            Job job = createJob(jobId).withBatchState(inProgress);
            service.putJobForTest(job);

            // Branch: bs.status() != WorkUnitStatus.INIT
            boolean started = service.tryStartBatch(jobId, batchId);
            assertThat(started).isFalse();
        }

        @Test
        void tryMarkCoreInProgress_ReturnsFalse_WhenAlreadyStarted() {
            UUID jobId = UUID.randomUUID();
            Job job = createJob(jobId).withCoreState(WorkUnitState.startNow());
            service.putJobForTest(job);

            // Branch: job.coreState().status() != WorkUnitStatus.INIT
            boolean result = service.tryMarkCoreInProgress(jobId);
            assertThat(result).isFalse();
        }

        @Test
        void selectNextWorkUnit_ReturnsEmpty_WhenNoSchedulableJobs() {
            // Either registry is empty, or all jobs are COMPLETED (final)
            UUID jobId = UUID.randomUUID();
            Job completedJob = createJob(jobId).withStatus(JobStatus.COMPLETED);
            service.putJobForTest(completedJob);

            // Branch: filter(job -> !job.status().isFinal()) results in empty stream
            Optional<WorkUnit> result = service.selectNextWorkUnit();
            assertThat(result).isEmpty();
        }

        @Test
        void updateJobAndReturn_ReturnsNull_WhenJobMissing() {
            // Branch: jobRegistry.computeIfPresent does nothing if ID is missing
            UUID missingId = UUID.randomUUID();
            Boolean result = service.tryStartBatch(missingId, UUID.randomUUID());
            assertThat(result).isFalse();
        }
    }

    @Nested
    class InternalBranchTests {
        @TempDir
        Path tempDir;

        @Test
        void init_ContinueLoop_WhenSaveJobFails() throws IOException {
            // GIVEN: A directory with one valid job
            UUID j1 = UUID.randomUUID();
            Path j1Dir = tempDir.resolve(j1.toString());
            Files.createDirectories(j1Dir);
            Job job = createJob(j1);
            Files.writeString(j1Dir.resolve("job.json"), MAPPER.writeValueAsString(job));

            // Use a Spy of the real implementation so we can use real logic for loading
            FileIo spyIo = spy(new DefaultFileIO());

            doThrow(new IOException("Disk Full")).when(spyIo).newBufferedWriter(argThat(p -> p.toString().endsWith(".tmp")));

            JobPersistenceService s = new JobPersistenceService(spyIo, MAPPER, tempDir.toString(), 5,
                    new DiagnosticsStore(spyIo, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());

            // WHEN
            // This hits the loop: loads job -> tries to save reconciled state -> fails -> logs warn
            s.init();

            // THEN: Registry should be empty because the save failed
            assertThat(s.getJob(j1)).isEmpty();
        }

        @Test
        void loadAllCoreBatchParts_ReturnsEmpty_WhenDirMissing() throws IOException {
            FileIo mockIo = mock(FileIo.class);
            JobPersistenceService s = new JobPersistenceService(mockIo, MAPPER, tempDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());

            when(mockIo.exists(any())).thenReturn(false);

            ExtractionResourceBundle result = s.loadCoreInfo(UUID.randomUUID());
            assertThat(result.extractionInfoMap()).isEmpty();
        }
    }

    @Nested
    class JobLifecycleTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
        }

        @Test
        void deleteJob_throwsJobNotFoundException_whenUnknown() {
            UUID unknownId = UUID.randomUUID();
            assertThatThrownBy(() -> service.deleteJob(unknownId))
                    .isInstanceOf(de.medizininformatikinitiative.torch.exceptions.JobNotFoundException.class);
        }

        @Test
        void pauseJob_transitionsJobToPaused() throws IOException {
            service.selectNextWorkUnit(); // PENDING → RUNNING_GET_COHORT
            service.pauseJob(jobId);
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.PAUSED);
        }

        @Test
        void cancelJob_transitionsJobToCancelled() throws IOException {
            service.selectNextWorkUnit(); // PENDING → RUNNING_GET_COHORT
            service.cancelJob(jobId);
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.CANCELLED);
        }

        @Test
        void resumeJob_resumesFromPausedState() throws IOException {
            service.selectNextWorkUnit(); // PENDING → RUNNING_GET_COHORT (cohortState still INIT)
            service.pauseJob(jobId);
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.PAUSED);
            service.resumeJob(jobId);
            // cohortState is INIT (not done), so inferRunnableStatusFromSubstates returns PENDING
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.PENDING);
        }

        @Test
        void jobDiagnosticsExists_returnsFalse_whenNotYetSaved() {
            assertThat(service.jobSummaryExists(jobId)).isFalse();
        }

        @Test
        void consentDiagnosticsExist_returnFalse_whenNotYetSaved() {
            assertThat(service.rawProvisionsExists(jobId)).isFalse();
            assertThat(service.finalPeriodsExists(jobId)).isFalse();
            assertThat(service.consentConsideredResourcesExists(jobId)).isFalse();
        }
    }

    @Nested
    class DiagnosticsTests {
        static final String GROUP_1 = "group-id-1";
        static final String RESOURCE_1 = "resource-id-1";
        static final String ATTRIBUTE_1 = "attribute-1";
        static final String PATIENT_1 = "pat-id-1";
        static final String GROUP_2 = "group-id-2";
        static final String RESOURCE_2 = "resource-id-2";
        static final String ATTRIBUTE_2 = "attribute-2";
        static final String PATIENT_2 = "pat-id-2";

        @TempDir
        Path baseDir;
        JobPersistenceService persistenceService;

        @BeforeEach
        void setUp() {
            persistenceService = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
        }

        @Test
        void testMergedExclusionsSimple() throws CsvValidationException, IOException {
            var diagnostics_1 = createDiagnostics_1();
            var diagnostics_2 = createDiagnostics_2();
            var jobId = persistenceService.createJob(new AnnotatedCrtdl(
                    JsonNodeFactory.instance.objectNode(),
                    new AnnotatedDataExtraction(List.of()),
                    Optional.empty()), List.of(), "");

            persistenceService.selectNextInternal(jobId);
            persistenceService.onCohortSuccess(jobId, List.of(), Optional.empty());
            persistenceService.onBatchProcessingSuccess(createBatchResult(diagnostics_1, jobId, UUID.randomUUID()));
            persistenceService.onBatchProcessingSuccess(createBatchResult(diagnostics_2, jobId, UUID.randomUUID()));
            persistenceService.onCoreSuccess(new CoreResult(jobId, List.of(), WorkUnitStatus.FINISHED));

            var writtenExclusions = readMergedDiagnostics(
                    baseDir.resolve(jobId.toString()).resolve(REPORTS_DIRECTORY).resolve(RESOURCE_EXCLUSIONS_FILE).toFile(),
                    baseDir.resolve(jobId.toString()).resolve(REPORTS_DIRECTORY).resolve(PATIENT_EXCLUSIONS_FILE).toFile());
            assertThat(writtenExclusions.getPatientExclusions())
                    .containsExactlyInAnyOrderElementsOf(
                            concat(diagnostics_1.batchExclusions().getPatientExclusions(),
                                    diagnostics_2.batchExclusions().getPatientExclusions()));
            assertThat(writtenExclusions.getResourceExclusions())
                    .containsExactlyInAnyOrderElementsOf(
                            concat(diagnostics_1.batchExclusions().getResourceExclusions(),
                                    diagnostics_2.batchExclusions().getResourceExclusions()));
        }

        @Test
        void testMergedExclusions_BatchWrittenTwice() throws CsvValidationException, IOException {
            var diagnostics_1 = createDiagnostics_1();
            var diagnostics_2 = createDiagnostics_2();
            var jobId = persistenceService.createJob(new AnnotatedCrtdl(
                    JsonNodeFactory.instance.objectNode(),
                    new AnnotatedDataExtraction(List.of()),
                    Optional.empty()), List.of(), "");
            var batchId1 = UUID.randomUUID();
            var batchId2 = UUID.randomUUID();

            persistenceService.selectNextInternal(jobId);
            persistenceService.onCohortSuccess(jobId, List.of(), Optional.empty());
            persistenceService.onBatchProcessingSuccess(createBatchResult(diagnostics_1, jobId, batchId1));
            persistenceService.onBatchProcessingSuccess(createBatchResult(diagnostics_2, jobId, batchId2));
            persistenceService.onBatchProcessingSuccess(createBatchResult(diagnostics_2, jobId, batchId2));
            persistenceService.onCoreSuccess(new CoreResult(jobId, List.of(), WorkUnitStatus.FINISHED));

            var writtenExclusions = readMergedDiagnostics(
                    baseDir.resolve(jobId.toString()).resolve(REPORTS_DIRECTORY).resolve(RESOURCE_EXCLUSIONS_FILE).toFile(),
                    baseDir.resolve(jobId.toString()).resolve(REPORTS_DIRECTORY).resolve(PATIENT_EXCLUSIONS_FILE).toFile());
            assertThat(writtenExclusions.getPatientExclusions())
                    .containsExactlyInAnyOrderElementsOf(
                            concat(diagnostics_1.batchExclusions().getPatientExclusions(),
                                    diagnostics_2.batchExclusions().getPatientExclusions()));
            assertThat(writtenExclusions.getResourceExclusions())
                    .containsExactlyInAnyOrderElementsOf(
                            concat(diagnostics_1.batchExclusions().getResourceExclusions(),
                                    diagnostics_2.batchExclusions().getResourceExclusions()));
        }

        static BatchDiagnostics createDiagnostics_1() {
            var details_1 = new BatchDetails(Map.of(
                    CONSENT_FETCH, 3677L,
                    DIRECT_LOAD, 7678L,
                    REFERENCE_RESOLVE, 1500L,
                    CASCADING_DELETE, 3439L,
                    COPY_REDACT, 1096L), 5426, 7316, Map.of());
            var batchExclusions_1 = BatchExclusions.empty();
            batchExclusions_1.addMustHaveExclusionCore(GROUP_1, RESOURCE_1, ATTRIBUTE_1);
            batchExclusions_1.addReferenceNotFoundExclusionCore(GROUP_1, RESOURCE_1);
            batchExclusions_1.addPatientExclusion(PatientExclusionStage.DIRECT_LOAD, PATIENT_1);
            return new BatchDiagnostics(batchExclusions_1, details_1, ConsentAudit.empty(), ConsentDiagnostics.disabled(), ConsentConflicts.empty());
        }

        static BatchDiagnostics createDiagnostics_2() {
            var details_2 = new BatchDetails(Map.of(
                    DIRECT_LOAD, 4887L,
                    REFERENCE_RESOLVE, 3503L,
                    CASCADING_DELETE, 6772L,
                    COPY_REDACT, 4847L), 8860, 9659, Map.of());
            var batchExclusions_2 = BatchExclusions.empty();
            batchExclusions_2.addMustHaveExclusionCore(GROUP_2, RESOURCE_2, ATTRIBUTE_2);
            batchExclusions_2.addReferenceNotFoundExclusionCore(GROUP_2, RESOURCE_2);
            batchExclusions_2.addPatientExclusion(PatientExclusionStage.DIRECT_LOAD, PATIENT_2);
            return new BatchDiagnostics(batchExclusions_2, details_2, ConsentAudit.empty(), ConsentDiagnostics.disabled(), ConsentConflicts.empty());
        }

        static BatchResult createBatchResult(BatchDiagnostics diagnostics, UUID jobId, UUID batchId) {
            var batchState = BatchState.init();
            batchState.finishNow(WorkUnitStatus.FINISHED);
            return new BatchResult(jobId, batchId, batchState, Optional.empty(),
                    Optional.of(diagnostics), List.of());
        }

        @Test
        void onCoreSuccess_patientCountsConsistent_noWarningIssueAdded() throws IOException {
            var jobId = persistenceService.createJob(new AnnotatedCrtdl(
                    JsonNodeFactory.instance.objectNode(),
                    new AnnotatedDataExtraction(List.of()),
                    Optional.empty()), List.of(), "");

            var details = new BatchDetails(Map.of(), 2, 1, Map.of());
            var batchExclusions = BatchExclusions.empty();
            batchExclusions.addPatientExclusion(PatientExclusionStage.DIRECT_LOAD, PATIENT_1);
            var diagnostics = new BatchDiagnostics(batchExclusions, details, ConsentAudit.empty(), ConsentDiagnostics.disabled(), ConsentConflicts.empty());

            persistenceService.selectNextInternal(jobId);
            persistenceService.onCohortSuccess(jobId, List.of(), Optional.empty());
            persistenceService.onBatchProcessingSuccess(createBatchResult(diagnostics, jobId, UUID.randomUUID()));
            persistenceService.onCoreSuccess(new CoreResult(jobId, List.of(), WorkUnitStatus.FINISHED));

            assertThat(persistenceService.getJob(jobId).orElseThrow().issues())
                    .noneMatch(issue -> issue.severity() == Severity.WARNING && issue.msg().contains("Cohort patient count"));
        }

        @Test
        void onCoreSuccess_patientCountsMismatch_addsWarningIssue() throws IOException {
            var jobId = persistenceService.createJob(new AnnotatedCrtdl(
                    JsonNodeFactory.instance.objectNode(),
                    new AnnotatedDataExtraction(List.of()),
                    Optional.empty()), List.of(), "");

            var details = new BatchDetails(Map.of(), 2, 1, Map.of());
            var diagnostics = new BatchDiagnostics(BatchExclusions.empty(), details, ConsentAudit.empty(), ConsentDiagnostics.disabled(), ConsentConflicts.empty());

            persistenceService.selectNextInternal(jobId);
            persistenceService.onCohortSuccess(jobId, List.of(), Optional.empty());
            persistenceService.onBatchProcessingSuccess(createBatchResult(diagnostics, jobId, UUID.randomUUID()));
            persistenceService.onCoreSuccess(new CoreResult(jobId, List.of(), WorkUnitStatus.FINISHED));

            var job = persistenceService.getJob(jobId).orElseThrow();
            assertThat(job.status()).isEqualTo(JobStatus.COMPLETED);
            assertThat(job.issues())
                    .anyMatch(issue -> issue.severity() == Severity.WARNING && issue.msg().contains("Cohort patient count"));
        }
    }

    @Nested
    class MicrometerTests {
        @TempDir
        Path baseDir;
        JobPersistenceService persistenceService;
        MeterRegistry meterRegistry = new SimpleMeterRegistry();


        @BeforeEach
        void setUp() {
            meterRegistry.clear();
            persistenceService = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER), meterRegistry, Optional.empty());
        }

        @Nested
        class StatusGaugeTests {
            final String STATUS_GAUGE_NAME = "jobs.status.count";

            @Test
            void testZeroOnInit() throws IOException {
                persistenceService.init();

                assertThat(JobStatus.values()).allSatisfy(status ->
                        assertThat(meterRegistry.get(STATUS_GAUGE_NAME).tag("status", status.name()).gauge().value())
                                .isZero());
            }

            @Test
            void testPendingAfterJobCreation() throws IOException {
                persistenceService.init();

                persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);

                assertThat(meterRegistry.get(STATUS_GAUGE_NAME).tag("status", JobStatus.PENDING.name()).gauge().value())
                        .isOne();
                assertThat(Arrays.stream(JobStatus.values()).filter(status -> !status.equals(JobStatus.PENDING)))
                        .allSatisfy(status ->
                                assertThat(meterRegistry.get(STATUS_GAUGE_NAME).tag("status", status.name()).gauge().value())
                                        .isZero());
            }

            @Test
            void testMultipleJobsMultipleIncrements() throws IOException {
                persistenceService.init();

                persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
                persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
                var canceledJob = persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
                persistenceService.cancelJob(canceledJob);

                assertThat(meterRegistry.get(STATUS_GAUGE_NAME).tag("status", JobStatus.PENDING.name()).gauge().value())
                        .isEqualTo(2);
                assertThat(meterRegistry.get(STATUS_GAUGE_NAME).tag("status", JobStatus.CANCELLED.name()).gauge().value())
                        .isOne();
                assertThat(Arrays.stream(JobStatus.values()).filter(status ->
                        !status.equals(JobStatus.PENDING) && !status.equals(JobStatus.CANCELLED)))
                        .allSatisfy(status ->
                                assertThat(meterRegistry.get(STATUS_GAUGE_NAME).tag("status", status.name()).gauge().value())
                                        .isZero());
            }
        }

        @Nested
        class DurationGaugeTests {
            final String DURATION_GAUGE_NAME = "jobs.completed.durations";
            final long PROCESSING_TIME = 10;

            @Test
            void testSingleJob() throws IOException, InterruptedException {
                persistenceService.init();

                var jobId = persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
                Thread.sleep(PROCESSING_TIME);
                persistenceService.cancelJob(jobId);
                persistenceService.updateDurationGauge();

                assertThat(meterRegistry.get(DURATION_GAUGE_NAME)
                        .tags("id", jobId.toString(), "status", JobStatus.CANCELLED.toString()).gauge().value())
                        .isGreaterThanOrEqualTo(PROCESSING_TIME);
            }

            @Test
            void testSingleJobWithStatusUpdate() throws IOException, InterruptedException {
                persistenceService.init();

                var jobId = persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
                Thread.sleep(PROCESSING_TIME);
                persistenceService.cancelJob(jobId);
                DeleteJobTests.markDeleted(persistenceService, jobId);
                persistenceService.updateDurationGauge();

                assertThrows(MeterNotFoundException.class, () ->
                        meterRegistry.get(DURATION_GAUGE_NAME)
                                .tags("id", jobId.toString(), "status", JobStatus.CANCELLED.toString()).gauge());
                assertThat(meterRegistry.get(DURATION_GAUGE_NAME)
                        .tags("id", jobId.toString(), "status", JobStatus.DELETED.toString()).gauge().value())
                        .isGreaterThanOrEqualTo(PROCESSING_TIME);
            }

        }
    }

    @Nested
    class OnBatchProcessingSuccessTests {

        @TempDir
        Path baseDir;

        @Test
        void coreBatchWriteIOException_propagatesAndMarksJobTempFailed() throws IOException {
            FileIo spyIo = spy(new DefaultFileIO());
            JobPersistenceService service = new JobPersistenceService(spyIo, MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(spyIo, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            UUID jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            service.selectNextWorkUnit();
            service.onCohortSuccess(jobId, List.of(), Optional.empty());

            ResourceExtractionInfo rei = new ResourceExtractionInfo(
                    Set.of("G1"),
                    Map.of("Patient.name", Set.of(ExtractionId.fromRelativeUrl("r/rid-1")))
            );
            ExtractionResourceBundle coreBundle = new ExtractionResourceBundle(
                    new ConcurrentHashMap<>(Map.of(ExtractionId.fromRelativeUrl("r/rid-1"), rei)),
                    new ConcurrentHashMap<>()
            );
            BatchState batchState = BatchState.init();
            batchState.finishNow(WorkUnitStatus.FINISHED);
            BatchResult result = new BatchResult(jobId, batchState.batchId(), batchState,
                    Optional.of(coreBundle), Optional.empty(), List.of());

            doThrow(new IOException("Disk full"))
                    .when(spyIo).newBufferedWriter(argThat(p -> p.toString().contains("core_batches")));

            service.onBatchProcessingSuccess(result);

            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.TEMP_FAILED);
        }
    }

    @Nested
    class UpdateJobAndReturnBranchTests {

        @TempDir
        Path baseDir;

        JobPersistenceService persistenceService;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            persistenceService = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            persistenceService.init();
            jobId = persistenceService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            persistenceService.selectNextWorkUnit(); // advance PENDING → RUNNING_GET_COHORT
        }

        @Test
        void testUpdateJobAndReturn_Branch_IOExceptionInLogic() {
            String result = persistenceService.updateJobAndReturn(jobId, job -> {
                throw new IOException("Simulated logic-level IO failure");
            });

            assertThat(result).isNull();
            Job updated = persistenceService.getJob(jobId).orElseThrow();
            assertThat(updated.status()).isEqualTo(JobStatus.TEMP_FAILED);
        }

        @Test
        void testUpdateJobAndReturn_Branch_RuntimeExceptionInLogic() {
            assertThatThrownBy(() -> persistenceService.updateJobAndReturn(jobId, job -> {
                throw new RuntimeException("Unexpected runtime bug");
            }))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("Unexpected runtime bug");
        }

        @Test
        void testUpdateJobAndReturn_Branch_NoChangeDetected() {
            Job currentJob = persistenceService.getJob(jobId).orElseThrow();

            String result = persistenceService.updateJobAndReturn(jobId, job ->
                    new JobPersistenceService.JobAndResult<>(currentJob, "identities-match")
            );

            assertThat(result).isEqualTo("identities-match");
        }

        @Test
        void testUpdateJobAndReturn_Branch_SaveJobFails() throws IOException {
            FileIo spyIo = org.mockito.Mockito.spy(new DefaultFileIO());
            JobPersistenceService serviceWithSpy = new JobPersistenceService(spyIo, MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            serviceWithSpy.putJobForTest(persistenceService.getJob(jobId).orElseThrow());
            org.mockito.Mockito.doThrow(new IOException("Disk quota exceeded"))
                    .when(spyIo).newBufferedWriter(org.mockito.ArgumentMatchers.argThat(p -> p.toString().endsWith(".tmp")));

            serviceWithSpy.onCohortError(jobId, List.of(), new Exception("Trigger save"));

            assertThat(serviceWithSpy.getJob(jobId)).isPresent();
            assertThat(serviceWithSpy.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.TEMP_FAILED);
        }
    }

    @Nested
    class DeleteJobTests {

        /**
         * Persists the DELETED marker without starting the background removal, so GC can be tested in isolation.
         */
        static void markDeleted(JobPersistenceService service, UUID jobId) {
            service.updateJobAndReturn(jobId, job -> new JobPersistenceService.JobAndResult<>(job.delete(), null));
        }

        void awaitRemoved(UUID id) {
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(baseDir.resolve(id.toString())).doesNotExist());
        }

        @TempDir
        Path baseDir;

        JobPersistenceService service;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
        }

        @Test
        void deleteJob_hidesJobImmediately() throws Exception {
            service.deleteJob(jobId);

            assertThat(service.getJob(jobId)).isEmpty();
            awaitRemoved(jobId);
        }

        @Test
        void deleteJob_removesJobDirectoryInBackground() throws Exception {
            service.deleteJob(jobId);

            awaitRemoved(jobId);
        }

        @Test
        void deleteJob_secondDelete_throwsJobNotFoundException() throws Exception {
            service.deleteJob(jobId);

            assertThatThrownBy(() -> service.deleteJob(jobId)).isInstanceOf(JobNotFoundException.class);
            awaitRemoved(jobId);
        }

        @Test
        void deleteJob_secondDeleteAfterRemoval_throwsJobNotFoundException() throws Exception {
            service.deleteJob(jobId);
            awaitRemoved(jobId);

            assertThatThrownBy(() -> service.deleteJob(jobId)).isInstanceOf(JobNotFoundException.class);
        }

        @Test
        void deleteJob_runningJob_lateUpdateDoesNotRecreateDirectory() throws Exception {
            service.selectNextWorkUnit();
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.RUNNING_GET_COHORT);

            service.deleteJob(jobId);
            awaitRemoved(jobId);
            service.onBatchProcessingSuccess(lateBatchResult(jobId));

            assertThat(baseDir.resolve(jobId.toString())).doesNotExist();
            assertThat(service.getJob(jobId)).isEmpty();
        }

        @Test
        void lateBatchSuccess_whileDeletedJobIsStillRegistered_doesNotRecreateDirectory() throws Exception {
            markDeleted(service, jobId);
            Path jobDir = baseDir.resolve(jobId.toString());
            try (Stream<Path> walk = Files.walk(jobDir)) {
                for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }

            service.onBatchProcessingSuccess(lateBatchResult(jobId));

            assertThat(jobDir).doesNotExist();
        }

        /**
         * A finished batch carrying diagnostics and a core bundle, so persisting it writes into the job directory.
         */
        static BatchResult lateBatchResult(UUID jobId) {
            ResourceExtractionInfo rei = new ResourceExtractionInfo(
                    Set.of("G1"),
                    Map.of("Patient.name", Set.of(ExtractionId.fromRelativeUrl("r/rid-1")))
            );
            ExtractionResourceBundle coreBundle = new ExtractionResourceBundle(
                    new ConcurrentHashMap<>(Map.of(ExtractionId.fromRelativeUrl("r/rid-1"), rei)),
                    new ConcurrentHashMap<>()
            );
            BatchState batchState = BatchState.init();
            batchState.finishNow(WorkUnitStatus.FINISHED);
            return new BatchResult(jobId, batchState.batchId(), batchState,
                    Optional.of(coreBundle), Optional.of(BatchDiagnostics.empty()), List.of());
        }

        @Test
        void updateJob_deletedJob_skipsUpdateFunction() {
            service.putJobForTest(service.getJob(jobId).orElseThrow().withStatus(JobStatus.DELETED));

            Object result = service.updateJobAndReturn(jobId, job -> {
                throw new AssertionError("update function must not run for a deleted job");
            });

            assertThat(result).isNull();
        }

        @Test
        void removeDeletedJob_partialFailure_keepsDeletedMarker() throws Exception {
            FileIo spyIo = spy(new DefaultFileIO());
            JobPersistenceService spyService = new JobPersistenceService(spyIo, MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(spyIo, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            spyService.init();
            UUID id = spyService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            Path jobDir = baseDir.resolve(id.toString());
            doThrow(new IOException("permission denied")).when(spyIo).deleteDir(jobDir.resolve("batches"));

            spyService.deleteJob(id);
            spyService.removeDeletedJob(id);

            assertThat(jobDir.resolve("job.json")).exists();
            JobPersistenceService reloaded = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            reloaded.gcDeletedJobs();
            assertThat(jobDir).doesNotExist();
        }

        @Test
        void deleteJob_unknownJob_throwsJobNotFoundException() {
            UUID unknownJobId = UUID.randomUUID();

            assertThatThrownBy(() -> service.deleteJob(unknownJobId))
                    .isInstanceOf(JobNotFoundException.class)
                    .hasMessageContaining(unknownJobId.toString());
        }

        @Test
        void deleteJobSaveFailure() throws IOException, JobNotFoundException {
            FileIo spyIo = spy(new DefaultFileIO());
            JobPersistenceService spyService = new JobPersistenceService(spyIo, MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(spyIo, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            spyService.init();
            UUID id = spyService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);

            doThrow(new IOException("disk full")).when(spyIo).newBufferedWriter(argThat(p -> p.toString().endsWith(".tmp")));

            assertThatThrownBy(() -> spyService.deleteJob(id)).isInstanceOf(IOException.class);
            assertThat(spyService.getJob(id)).isNotEmpty();
            assertThat(baseDir.resolve(id.toString())).exists();
        }

        @Test
        void gcDeletedJobs_removesDeletedDirectories() {
            markDeleted(service, jobId);
            assertThat(baseDir.resolve(jobId.toString())).exists();

            service.gcDeletedJobs();

            assertThat(baseDir.resolve(jobId.toString())).doesNotExist();
        }

        @Test
        void gcDeletedJobs_deleteDirFailure_doesNotThrow() throws IOException {
            FileIo spyIo = spy(new DefaultFileIO());
            JobPersistenceService spyService = new JobPersistenceService(spyIo, MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(spyIo, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            spyService.init();
            UUID id = spyService.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            markDeleted(spyService, id);

            doThrow(new IOException("permission denied")).when(spyIo).deleteDir(any());

            assertThatCode(spyService::gcDeletedJobs).doesNotThrowAnyException();
        }

        @Test
        void gcDeletedJobs_loadAllJobsFailure_doesNotThrow() throws IOException {
            FileIo spyIo = spy(new DefaultFileIO());
            JobPersistenceService spyService = new JobPersistenceService(spyIo, MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(spyIo, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            spyService.init();

            doThrow(new IOException("list failed")).when(spyIo).list(any());

            assertThatCode(spyService::gcDeletedJobs).doesNotThrowAnyException();
        }

        @Test
        void findJobs_excludesDeletedJobsInRegistry() {
            Job deleted = service.getJob(jobId).orElseThrow().withStatus(JobStatus.DELETED);
            service.putJobForTest(deleted);

            assertThat(service.findJobs(Set.of(), Set.of())).noneMatch(j -> j.id().equals(jobId));
        }

        @Test
        void init_doesNotLoadDeletedJobs() throws IOException {
            markDeleted(service, jobId);

            JobPersistenceService freshService = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            freshService.init();

            assertThat(freshService.getJob(jobId)).isEmpty();
        }

    }

    @Nested
    class SelectNextWorkUnitTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
        }

        @Test
        void emptyWhenNoJobCanBeSelected() {
            assertThat(service.selectNextWorkUnit()).isEmpty();
        }
    }

    @Nested
    class SelectNextInternalTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
        }

        @Test
        void returnsEmptyWhenJobMissing() {
            UUID missingJobId = UUID.randomUUID();

            assertThat(service.selectNextInternal(missingJobId)).isEmpty();
        }

        @Test
        void returnsEmptyWhenJobHasNoNextWorkUnit() {
            UUID jobId = UUID.randomUUID();
            Job completedJob = Job.init(jobId, EMPTY_PARAMETERS)
                    .withStatus(JobStatus.COMPLETED);

            service.putJobForTest(completedJob);

            assertThat(service.selectNextInternal(jobId)).isEmpty();
        }

        @Test
        void returnsWorkUnitWhenJobSchedulable() throws IOException {
            UUID jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);

            Optional<WorkUnit> result = service.selectNextInternal(jobId);

            assertThat(result).isPresent();
        }
    }

    @Nested
    class PauseJobTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
        }

        @Test
        void changed() throws JobNotFoundException {
            Job job = service.getJob(jobId).orElseThrow().withStatus(JobStatus.RUNNING_PROCESS_BATCH);
            service.putJobForTest(job);

            Job result = service.pauseJob(jobId);

            assertThat(result.status()).isEqualTo(JobStatus.PAUSED);
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.PAUSED);
        }

        @Test
        void noOp() throws JobNotFoundException {
            Job job = service.getJob(jobId).orElseThrow().withStatus(JobStatus.PAUSED);
            service.putJobForTest(job);

            Job result = service.pauseJob(jobId);

            assertThat(result.status()).isEqualTo(JobStatus.PAUSED);
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.PAUSED);
        }

        @Test
        void conflict() throws JobNotFoundException {
            Job job = service.getJob(jobId).orElseThrow().withStatus(JobStatus.COMPLETED);
            service.putJobForTest(job);

            assertThatThrownBy(() -> service.pauseJob(jobId))
                    .isInstanceOf(StateConflictException.class)
                    .hasMessageContaining(job.status().display());
        }

        @Test
        void throwsUnknownJobException() {
            assertThatThrownBy(() -> service.pauseJob(UUID.randomUUID()))
                    .isInstanceOf(JobNotFoundException.class);
        }
    }

    @Nested
    class CancelJobTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
        }

        @Test
        void changed() throws JobNotFoundException {
            Job job = service.getJob(jobId).orElseThrow()
                    .withStatus(JobStatus.RUNNING_PROCESS_CORE);
            service.putJobForTest(job);

            Job result = service.cancelJob(jobId);

            assertThat(result.status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.CANCELLED);
        }

        @Test
        void noOp() throws JobNotFoundException {
            Job job = service.getJob(jobId).orElseThrow()
                    .withStatus(JobStatus.CANCELLED);
            service.putJobForTest(job);

            Job result = service.cancelJob(jobId);

            assertThat(result.status()).isEqualTo(JobStatus.CANCELLED);
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.CANCELLED);
        }

        @Test
        void conflict() {
            Job job = service.getJob(jobId).orElseThrow()
                    .withStatus(JobStatus.FAILED);
            service.putJobForTest(job);

            assertThatThrownBy(() -> service.cancelJob(jobId))
                    .isInstanceOf(StateConflictException.class)
                    .hasMessageContaining(job.status().display());
        }

        @Test
        void throwsUnknownJobException() {
            assertThatThrownBy(() -> service.cancelJob(UUID.randomUUID()))
                    .isInstanceOf(JobNotFoundException.class);
        }
    }

    @Nested
    class ResumeJobTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
        }

        @Test
        void changedFromPaused() throws JobNotFoundException {
            Job job = service.getJob(jobId).orElseThrow()
                    .withStatus(JobStatus.PAUSED)
                    .withCohortState(WorkUnitState.initNow().finishNow(WorkUnitStatus.FINISHED))
                    .withCoreState(WorkUnitState.initNow());
            service.putJobForTest(job);

            Job result = service.resumeJob(jobId);

            assertThat(result.status()).isEqualTo(JobStatus.RUNNING_PROCESS_CORE);
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.RUNNING_PROCESS_CORE);
        }

        @Test
        void changedFromTempFailed() throws JobNotFoundException {
            UUID batchId = UUID.randomUUID();

            Job job = service.getJob(jobId).orElseThrow()
                    .withStatus(JobStatus.TEMP_FAILED)
                    .withCohortState(WorkUnitState.initNow().finishNow(WorkUnitStatus.FINISHED))
                    .withBatchState(new BatchState(batchId, WorkUnitState.startNow().markTempFailed()));
            service.putJobForTest(job);

            Job result = service.resumeJob(jobId);

            assertThat(result.status()).isEqualTo(JobStatus.RUNNING_PROCESS_BATCH);
            assertThat(result.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.INIT);

            Job updated = service.getJob(jobId).orElseThrow();
            assertThat(updated.status()).isEqualTo(JobStatus.RUNNING_PROCESS_BATCH);
            assertThat(updated.batches().get(batchId).status()).isEqualTo(WorkUnitStatus.INIT);
        }

        @Test
        void noOp() throws JobNotFoundException {
            Job job = service.getJob(jobId).orElseThrow()
                    .withStatus(JobStatus.RUNNING_PROCESS_BATCH);
            service.putJobForTest(job);

            Job result = service.resumeJob(jobId);

            assertThat(result.status()).isEqualTo(JobStatus.RUNNING_PROCESS_BATCH);
            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.RUNNING_PROCESS_BATCH);
        }

        @Test
        void conflict() {
            Job job = service.getJob(jobId).orElseThrow()
                    .withStatus(JobStatus.FAILED);
            service.putJobForTest(job);

            assertThatThrownBy(() -> service.resumeJob(jobId))
                    .isInstanceOf(StateConflictException.class)
                    .hasMessageContaining(job.status().display());
        }

        @Test
        void throwsUnknownJobException() {
            assertThatThrownBy(() -> service.resumeJob(UUID.randomUUID()))
                    .isInstanceOf(JobNotFoundException.class);
        }
    }

    @Nested
    class ChangePriorityTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
        }

        @Test
        void changesFromNormalToHigh() throws JobNotFoundException {
            Job before = service.getJob(jobId).orElseThrow();
            assertThat(before.priority()).isEqualTo(JobPriority.NORMAL);

            Job result = service.changePriority(jobId, JobPriority.HIGH, before.version());

            assertThat(result.priority()).isEqualTo(JobPriority.HIGH);
            assertThat(service.getJob(jobId).orElseThrow().priority()).isEqualTo(JobPriority.HIGH);
        }

        @Test
        void versionIsIncrementedAfterChange() throws JobNotFoundException {
            Job before = service.getJob(jobId).orElseThrow();
            long versionBefore = before.version();

            Job result = service.changePriority(jobId, JobPriority.HIGH, versionBefore);

            assertThat(result.version()).isGreaterThan(versionBefore);
        }

        @Test
        void versionConflictThrows() {
            Job before = service.getJob(jobId).orElseThrow();
            long staleVersion = before.version() + 99;

            assertThatThrownBy(() -> service.changePriority(jobId, JobPriority.HIGH, staleVersion))
                    .isInstanceOf(de.medizininformatikinitiative.torch.exceptions.VersionConflictException.class);
        }

        @Test
        void throwsUnknownJobException() {
            assertThatThrownBy(() -> service.changePriority(UUID.randomUUID(), JobPriority.HIGH, 0L))
                    .isInstanceOf(JobNotFoundException.class);
        }
    }

    @Nested
    class FindJobsTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;
        UUID jobId1;
        UUID jobId2;
        UUID jobId3;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId1 = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            jobId2 = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            jobId3 = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);

            service.putJobForTest(service.getJob(jobId2).orElseThrow().withStatus(JobStatus.COMPLETED));
            service.putJobForTest(service.getJob(jobId3).orElseThrow().withStatus(JobStatus.FAILED));
        }

        @Test
        void noFiltersReturnsAll() {
            List<Job> result = service.findJobs(Set.of(), Set.of());

            assertThat(result).hasSize(3);
        }

        @Test
        void filterByIdReturnsOnlyMatchingJob() {
            List<Job> result = service.findJobs(Set.of(jobId1), Set.of());

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().id()).isEqualTo(jobId1);
        }

        @Test
        void filterByMultipleIdsReturnsAll() {
            List<Job> result = service.findJobs(Set.of(jobId1, jobId2), Set.of());

            assertThat(result).hasSize(2);
            assertThat(result).extracting(Job::id).containsExactlyInAnyOrder(jobId1, jobId2);
        }

        @Test
        void filterByStatusReturnsMatchingJobs() {
            List<Job> result = service.findJobs(Set.of(), Set.of(JobStatus.COMPLETED));

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().id()).isEqualTo(jobId2);
        }

        @Test
        void filterByIdAndStatusCombined() {
            List<Job> result = service.findJobs(Set.of(jobId2, jobId3), Set.of(JobStatus.COMPLETED));

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().id()).isEqualTo(jobId2);
        }

        @Test
        void unknownIdReturnsEmpty() {
            List<Job> result = service.findJobs(Set.of(UUID.randomUUID()), Set.of());

            assertThat(result).isEmpty();
        }

        @Test
        void resultsAreOrderedByStartedAtDescending() {
            List<Job> result = service.findJobs(Set.of(), Set.of());

            assertThat(result).isSortedAccordingTo(
                    Comparator.comparing(Job::startedAt).reversed()
            );
        }
    }

    @Nested
    class CohortTimingTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
        }

        @Test
        void onCohortSuccess_timingIOException_doesNotThrow() throws IOException {
            service.selectNextWorkUnit();
            FileIo spyIo = spy(new DefaultFileIO());
            JobPersistenceService spySvc = new JobPersistenceService(spyIo, MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(spyIo, MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            spySvc.init();
            UUID id = spySvc.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            spySvc.selectNextWorkUnit();

            doThrow(new IOException("disk full"))
                    .when(spyIo).newAppendingWriter(any());

            assertThatCode(() -> spySvc.onCohortSuccess(id, List.of("P1"), Optional.empty()))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    class CoreLifecycleTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;
        UUID jobId;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
            jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            service.selectNextWorkUnit(); // PENDING → RUNNING_GET_COHORT
            service.onCohortSuccess(jobId, List.of(), Optional.empty()); // empty cohort → RUNNING_PROCESS_CORE
        }

        @Test
        void onCoreSuccess_withFinished_completesJob() {
            service.tryMarkCoreInProgress(jobId);

            service.onCoreSuccess(new CoreResult(jobId, List.of(), WorkUnitStatus.FINISHED));

            assertThat(service.getJob(jobId).orElseThrow().status()).isEqualTo(JobStatus.COMPLETED);
        }

        @Test
        void onCoreError_transitionsJobToErrorState() {
            service.tryMarkCoreInProgress(jobId);

            service.onCoreError(jobId, List.of(), new RuntimeException("core processing failed"));

            assertThat(service.getJob(jobId).orElseThrow().status()).isNotIn(
                    JobStatus.RUNNING_PROCESS_CORE, JobStatus.COMPLETED, JobStatus.PENDING);
        }

        @Test
        void onJobError_transitionsJobToErrorState() {
            service.onJobError(jobId, List.of(), new RuntimeException("orchestration failed"));

            assertThat(service.getJob(jobId).orElseThrow().status()).isNotIn(
                    JobStatus.RUNNING_PROCESS_CORE, JobStatus.COMPLETED, JobStatus.PENDING);
        }
    }

    @Nested
    class TryStartBatchEdgeCaseTests {

        @TempDir
        Path baseDir;

        JobPersistenceService service;

        @BeforeEach
        void setUp() throws IOException {
            service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER),
                    new SimpleMeterRegistry(), Optional.empty());
            service.init();
        }

        @Test
        void tryStartBatch_throwsIllegalStateException_whenBatchIdNotInJob() throws IOException {
            UUID jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);
            UUID missingBatchId = UUID.randomUUID();

            assertThatThrownBy(() -> service.tryStartBatch(jobId, missingBatchId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(missingBatchId.toString());
        }
    }

    @Nested
    class InclusionQueriesTests {

        static final List<List<OrQuery>> TRANSLATION = List.of(List.of(OrQuery.of(
                Query.of("Condition", QueryParams.of("code", QueryParams.stringValue("icd10|E11,icd10|E12"))),
                Optional.of("recorded-date"))));
        static final List<List<OrQuery>> OTHER_TRANSLATION = List.of(List.of(OrQuery.of(
                Query.of("Patient", QueryParams.of("gender", QueryParams.stringValue("female"))), Optional.empty())));
        static final AnnotatedCrtdl CRTDL_WITH_CONSENT = new AnnotatedCrtdl(
                JsonNodeFactory.instance.objectNode().put("version", "cohort"),
                new AnnotatedDataExtraction(List.of()),
                Optional.of(Set.of(new TermCode("sys", "consent"))));

        @TempDir
        Path baseDir;

        JobPersistenceService service(InclusionConsentChecker checker) throws IOException {
            return service(new DefaultFileIO(), checker);
        }

        JobPersistenceService service(FileIo io, InclusionConsentChecker checker) throws IOException {
            var service = new JobPersistenceService(io, MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER), new SimpleMeterRegistry(), Optional.of(checker));
            service.init();
            return service;
        }

        static InclusionConsentChecker checkerTranslatingTo(List<List<OrQuery>> translation) throws Exception {
            var checker = mock(InclusionConsentChecker.class);
            when(checker.translate(CRTDL_WITH_CONSENT.cohortDefinition())).thenReturn(translation);
            return checker;
        }

        Path inclusionQueriesFile(UUID jobId) {
            return baseDir.resolve(jobId.toString()).resolve("inclusion-queries.json");
        }

        void overwriteInclusionQueriesFile(UUID jobId, List<List<OrQuery>> orGroups) throws IOException {
            Files.writeString(inclusionQueriesFile(jobId), MAPPER.writeValueAsString(orGroups));
        }

        @Test
        void createJob_translatesOnceAndServesTheTranslationToEveryBatch() throws Exception {
            var checker = checkerTranslatingTo(TRANSLATION);
            var service = service(checker);

            UUID jobId = service.createJob(CRTDL_WITH_CONSENT, List.of(), null);

            assertThat(inclusionQueriesFile(jobId)).exists();
            assertThat(service.inclusionQueries(jobId)).isEqualTo(TRANSLATION);
            assertThat(service.inclusionQueries(jobId)).isEqualTo(TRANSLATION);
            verify(checker, times(1)).translate(any());
        }

        @Test
        void createJob_withPatientIds_doesNotTranslate() throws Exception {
            var checker = mock(InclusionConsentChecker.class);
            var service = service(checker);

            UUID jobId = service.createJob(CRTDL_WITH_CONSENT, List.of("p1"), null);

            assertThat(inclusionQueriesFile(jobId)).doesNotExist();
            verify(checker, never()).translate(any());
        }

        @Test
        void createJob_withoutConsentCodes_doesNotTranslate() throws Exception {
            var checker = mock(InclusionConsentChecker.class);
            var service = service(checker);

            UUID jobId = service.createJob(EMPTY_PARAMETERS.crtdl(), List.of(), null);

            assertThat(inclusionQueriesFile(jobId)).doesNotExist();
            verify(checker, never()).translate(any());
        }

        @Test
        void createJob_withCheckDisabled_acceptsAnOrGroupMixingConsentAndClinicalCriteria() throws Exception {
            var service = new JobPersistenceService(new DefaultFileIO(), MAPPER, baseDir.toString(), 5,
                    new DiagnosticsStore(new DefaultFileIO(), MAPPER), new SimpleMeterRegistry(), Optional.empty());
            service.init();
            var mixed = new AnnotatedCrtdl(MAPPER.readTree("""
                    {"inclusionCriteria": [[
                      {"context": {"code": "Einwilligung"}, "termCodes": [{"system": "sys", "code": "consent"}]},
                      {"context": {"code": "Diagnose"}, "termCodes": [{"system": "icd10", "code": "E11"}]}]]}
                    """), new AnnotatedDataExtraction(List.of()), Optional.of(Set.of(new TermCode("sys", "consent"))));

            UUID jobId = service.createJob(mixed, List.of(), null);

            assertThat(service.getJob(jobId)).isPresent();
            assertThat(inclusionQueriesFile(jobId)).doesNotExist();
        }

        void assertNoJobCreated(JobPersistenceService service) throws IOException {
            assertThat(service.findJobs(Set.of(), Set.of())).isEmpty();
            try (var entries = Files.list(baseDir)) {
                assertThat(entries).isEmpty();
            }
        }

        @Test
        void createJob_leavesNoJobDirectory_whenSavingTheJobFails() throws Exception {
            var io = spy(new DefaultFileIO());
            doThrow(new IOException("disk full")).when(io)
                    .atomicMove(any(), argThat(target -> target.getFileName().toString().equals("job.json")));
            var service = service(io, checkerTranslatingTo(TRANSLATION));

            assertThatThrownBy(() -> service.createJob(CRTDL_WITH_CONSENT, List.of(), null))
                    .isInstanceOf(IOException.class);
            assertNoJobCreated(service);
        }

        @Test
        void createJob_validatesTheTranslation() throws Exception {
            var checker = checkerTranslatingTo(TRANSLATION);

            service(checker).createJob(CRTDL_WITH_CONSENT, List.of(), null);

            verify(checker).validate(TRANSLATION);
        }

        @Test
        void createJob_rejectsTheCrtdlWithoutCreatingTheJob_whenTranslationFails() throws Exception {
            var checker = mock(InclusionConsentChecker.class);
            when(checker.translate(any())).thenThrow(new MappingException("no mapping"));
            var service = service(checker);

            assertThatThrownBy(() -> service.createJob(CRTDL_WITH_CONSENT, List.of(), null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Inclusion criterion cannot be checked against consent: no mapping");
            assertNoJobCreated(service);
        }

        @Test
        void createJob_rejectsTheCrtdlWithoutCreatingTheJob_whenACriterionCannotBeParsed() throws Exception {
            var checker = mock(InclusionConsentChecker.class);
            when(checker.translate(any())).thenThrow(new JsonMappingException(null, "bad criterion"));
            var service = service(checker);

            assertThatThrownBy(() -> service.createJob(CRTDL_WITH_CONSENT, List.of(), null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Inclusion criterion cannot be checked against consent: bad criterion");
            assertNoJobCreated(service);
        }

        @Test
        void createJob_rejectsTheCrtdlWithoutCreatingTheJob_whenValidationFails() throws Exception {
            var checker = checkerTranslatingTo(TRANSLATION);
            doThrow(new ValidationException("Inclusion criterion cannot be checked against consent: unsupported"))
                    .when(checker).validate(TRANSLATION);
            var service = service(checker);

            assertThatThrownBy(() -> service.createJob(CRTDL_WITH_CONSENT, List.of(), null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Inclusion criterion cannot be checked against consent: unsupported");
            assertNoJobCreated(service);
        }

        @Test
        void inclusionQueries_afterRestart_usesTheFileWithoutTranslatingAgain() throws Exception {
            UUID jobId = service(checkerTranslatingTo(TRANSLATION)).createJob(CRTDL_WITH_CONSENT, List.of(), null);
            var changedOntology = checkerTranslatingTo(OTHER_TRANSLATION);

            var restarted = service(changedOntology);

            assertThat(restarted.inclusionQueries(jobId)).isEqualTo(TRANSLATION);
            verify(changedOntology, never()).translate(any());
        }

        @Test
        void inclusionQueries_whenFileIsMissing_translatesOnceAndWritesTheFile() throws Exception {
            UUID jobId = service(checkerTranslatingTo(TRANSLATION)).createJob(CRTDL_WITH_CONSENT, List.of(), null);
            Files.delete(inclusionQueriesFile(jobId));
            var checker = checkerTranslatingTo(OTHER_TRANSLATION);
            var restarted = service(checker);

            assertThat(restarted.inclusionQueries(jobId)).isEqualTo(OTHER_TRANSLATION);
            assertThat(restarted.inclusionQueries(jobId)).isEqualTo(OTHER_TRANSLATION);

            verify(checker, times(1)).translate(any());
            assertThat(service(checkerTranslatingTo(TRANSLATION)).inclusionQueries(jobId)).isEqualTo(OTHER_TRANSLATION);
        }

        @Test
        void inclusionQueries_whenFileIsCorrupt_failsWithoutTranslating() throws Exception {
            var checker = checkerTranslatingTo(TRANSLATION);
            var service = service(checker);
            UUID jobId = service.createJob(CRTDL_WITH_CONSENT, List.of(), null);
            Files.writeString(inclusionQueriesFile(jobId), "{ corrupt");

            assertThatThrownBy(() -> service(checker).inclusionQueries(jobId)).isInstanceOf(IOException.class);
            verify(checker, times(1)).translate(any());
        }

        @Test
        void inclusionQueries_areCachedWhileTheJobRunsAndEvictedWhenItIsCancelled() throws Exception {
            var service = service(checkerTranslatingTo(TRANSLATION));
            UUID jobId = service.createJob(CRTDL_WITH_CONSENT, List.of(), null);
            service.inclusionQueries(jobId);
            overwriteInclusionQueriesFile(jobId, OTHER_TRANSLATION);

            assertThat(service.inclusionQueries(jobId)).isEqualTo(TRANSLATION);

            service.cancelJob(jobId);

            assertThat(service.inclusionQueries(jobId)).isEqualTo(OTHER_TRANSLATION);
            overwriteInclusionQueriesFile(jobId, TRANSLATION);
            assertThat(service.inclusionQueries(jobId)).isEqualTo(TRANSLATION);
        }

        @Test
        void inclusionQueries_ofADeletedJob_failsWithoutTranslating() throws Exception {
            var checker = checkerTranslatingTo(TRANSLATION);
            var service = service(checker);
            UUID jobId = service.createJob(CRTDL_WITH_CONSENT, List.of(), null);
            service.inclusionQueries(jobId);

            service.deleteJob(jobId);

            assertThatThrownBy(() -> service.inclusionQueries(jobId)).isInstanceOf(JobNotFoundException.class);
            verify(checker, times(1)).translate(any());
        }
    }
}
