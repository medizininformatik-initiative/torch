package de.medizininformatikinitiative.torch.util;

import ca.uhn.fhir.context.FhirContext;
import de.medizininformatikinitiative.torch.diagnostics.ConsentAudit;
import de.medizininformatikinitiative.torch.jobhandling.DefaultFileIO;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Consent;
import org.hl7.fhir.r4.model.Encounter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResultFileManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void saveCoreBundleToNDJSON_writesWhateverBundleWrites() throws IOException {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());

        ExtractionResourceBundle bundle = mock(ExtractionResourceBundle.class);
        when(bundle.isEmpty()).thenReturn(false);

        // Write one JSON line into the Writer that ResultFileManager provides
        doAnswer(inv -> {
            Writer out = inv.getArgument(1, Writer.class);
            out.write("{\"resourceType\":\"Bundle\"}\n");
            return null;
        }).when(bundle).writeToFhirBundle(eq(ctx), any(Writer.class), eq("jobX"));

        Files.createDirectories(tempDir.resolve("jobX"));
        manager.saveCoreBundleToNDJSON("jobX", bundle);

        Path ndjson = tempDir.resolve("jobX").resolve("core.ndjson");
        assertThat(ndjson).exists();

        var lines = Files.readAllLines(ndjson);
        assertThat(lines).containsExactly("{\"resourceType\":\"Bundle\"}");
        verify(bundle, times(1)).writeToFhirBundle(eq(ctx), any(Writer.class), eq("jobX"));
    }

    @Test
    void saveCoreBundleToNDJSON_skipsWhenBundleEmpty() throws IOException {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());

        ExtractionResourceBundle bundle = mock(ExtractionResourceBundle.class);
        when(bundle.isEmpty()).thenReturn(true);

        manager.saveCoreBundleToNDJSON("jobX", bundle);

        Path ndjson = tempDir.resolve("jobX").resolve("core.ndjson");
        assertThat(ndjson).doesNotExist();
        verify(bundle, never()).writeToFhirBundle(any(), any(), any());
    }

    @Test
    void saveBatchToNDJSON_writesOneLinePerBundle() throws IOException {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());
        UUID batchId = UUID.randomUUID();
        Files.createDirectories(tempDir.resolve("jobY"));

        manager.saveBatchToNDJSON("jobY", batchId, Stream.of(new ExtractionResourceBundle(), new ExtractionResourceBundle()));

        assertThat(Files.readAllLines(tempDir.resolve("jobY").resolve(batchId + ".ndjson")))
                .hasSize(2)
                .allSatisfy(line -> assertThat(line).startsWith("{\"resourceType\":\"Bundle\""));
    }

    @Test
    void saveBatchToNDJSON_failingBundleStream_leavesNoFiles() throws IOException {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());
        Path jobDir = Files.createDirectories(tempDir.resolve("jobY"));
        Stream<ExtractionResourceBundle> bundles = Stream.of(1, 2).map(patient -> {
            if (patient == 2) {
                throw new IllegalStateException("transformation failed");
            }
            return new ExtractionResourceBundle();
        });

        assertThatThrownBy(() -> manager.saveBatchToNDJSON("jobY", UUID.randomUUID(), bundles))
                .hasMessage("transformation failed");
        assertThat(jobDir).isEmptyDirectory();
    }

    @Test
    void saveConsentBatchToNDJSON_skipsWhenAuditEmpty() throws IOException {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());

        UUID batchId = UUID.randomUUID();
        manager.saveConsentBatchToNDJSON("jobZ", batchId, ConsentAudit.empty());

        Path ndjson = tempDir.resolve("jobZ").resolve(batchId + "_consent.ndjson");
        assertThat(ndjson).doesNotExist();
    }

    @Test
    void saveConsentBatchToNDJSON_writesOneCollectionBundlePerPatient() throws IOException {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());

        UUID batchId = UUID.randomUUID();
        ConsentAudit audit = ConsentAudit.empty();

        Consent consent1 = new Consent();
        consent1.setId("consent-1");
        Encounter encounter1 = new Encounter();
        encounter1.setId("encounter-1");
        audit.add("patient-1", consent1);
        audit.add("patient-1", encounter1);

        Consent consent2 = new Consent();
        consent2.setId("consent-2");
        audit.add("patient-2", consent2);

        Files.createDirectories(tempDir.resolve("jobZ"));
        manager.saveConsentBatchToNDJSON("jobZ", batchId, audit);

        Path ndjson = tempDir.resolve("jobZ").resolve(batchId + "_consent.ndjson");
        assertThat(ndjson).exists();

        List<String> lines = Files.readAllLines(ndjson);
        assertThat(lines).hasSize(2);

        List<Bundle> bundles = lines.stream()
                .map(line -> ctx.newJsonParser().parseResource(Bundle.class, line))
                .toList();

        assertThat(bundles).allMatch(b -> b.getType() == Bundle.BundleType.COLLECTION);
        assertThat(bundles.stream().map(b -> b.getEntry().size()).sorted().toList())
                .containsExactly(1, 2);
    }

    @Test
    void consentAuditExists_trueAfterWrite_falseOtherwise() throws IOException {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());

        UUID writtenBatchId = UUID.randomUUID();
        UUID missingBatchId = UUID.randomUUID();
        ConsentAudit audit = ConsentAudit.empty();
        audit.add("patient-1", new Consent().setId("consent-1"));

        Files.createDirectories(tempDir.resolve("jobZ"));
        manager.saveConsentBatchToNDJSON("jobZ", writtenBatchId, audit);

        assertThat(manager.consentAuditExists("jobZ", writtenBatchId)).isTrue();
        assertThat(manager.consentAuditExists("jobZ", missingBatchId)).isFalse();
    }

    @Test
    void saveCoreBundleToNDJSON_missingJobDirectory_failsWithoutRecreatingIt() {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());
        ExtractionResourceBundle bundle = mock(ExtractionResourceBundle.class);
        when(bundle.isEmpty()).thenReturn(false);

        assertThatThrownBy(() -> manager.saveCoreBundleToNDJSON("deletedJob", bundle)).isInstanceOf(IOException.class);
        assertThat(tempDir.resolve("deletedJob")).doesNotExist();
    }

    @Test
    void saveBatchToNDJSON_missingJobDirectory_failsWithoutRecreatingIt() {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());

        assertThatThrownBy(() -> manager.saveBatchToNDJSON("deletedJob", UUID.randomUUID(), Stream.of(new ExtractionResourceBundle())))
                .isInstanceOf(IOException.class);
        assertThat(tempDir.resolve("deletedJob")).doesNotExist();
    }

    @Test
    void saveConsentBatchToNDJSON_missingJobDirectory_failsWithoutRecreatingIt() {
        FhirContext ctx = FhirContext.forR4();
        ResultFileManager manager = new ResultFileManager(tempDir.toString(), ctx, new DefaultFileIO());
        ConsentAudit audit = ConsentAudit.empty();
        audit.add("patient-1", new Consent().setId("consent-1"));

        assertThatThrownBy(() -> manager.saveConsentBatchToNDJSON("deletedJob", UUID.randomUUID(), audit))
                .isInstanceOf(IOException.class);
        assertThat(tempDir.resolve("deletedJob")).doesNotExist();
    }
}
