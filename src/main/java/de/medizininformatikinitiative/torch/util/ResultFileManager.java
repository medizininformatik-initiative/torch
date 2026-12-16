package de.medizininformatikinitiative.torch.util;


import ca.uhn.fhir.context.FhirContext;
import de.medizininformatikinitiative.torch.diagnostics.ConsentAudit;
import de.medizininformatikinitiative.torch.diagnostics.ConsentAuditEntry;
import de.medizininformatikinitiative.torch.jobhandling.FileIo;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;

/**
 * Manages persistence of extraction results as NDJSON files.
 * <p>
 * Each job gets its own result directory under the configured base directory. The directory is created once
 * when the job is created and never recreated here, so a write for a deleted job fails instead of bringing
 * its result data back.
 * Patient batches and the final merged core bundle are written in NDJSON format
 * using the provided {@link FhirContext} for serialization.
 */
public class ResultFileManager {

    private static final Logger logger = LoggerFactory.getLogger(ResultFileManager.class);
    private static final String NDJSON = ".ndjson";
    public static final String CONSENT_NDJSON = "_consent" + NDJSON;

    private final Path resultsDirPath;
    private final FhirContext fhirContext;
    private final FileIo fileIo;

    /**
     * Creates a new result file manager.
     *
     * @param resultsDir  base directory for all job result output.
     * @param fhirContext FHIR context used for JSON serialization.
     * @param fileIo      FileIO used for file interaction interface for easier mocking
     */
    public ResultFileManager(String resultsDir, FhirContext fhirContext, FileIo fileIo) {
        this.resultsDirPath = Paths.get(resultsDir).toAbsolutePath();
        this.fhirContext = fhirContext;
        this.fileIo = fileIo;
    }

    /**
     * Returns the result directory for a given job.
     *
     * @param jobId the job id.
     * @return the absolute path to the job's result directory.
     */
    public Path getJobDirectory(String jobId) {
        return resultsDirPath.resolve(jobId);
    }

    /**
     * Checks whether a batch's consent audit trail was written for the given batch.
     *
     * @param jobId   the job id.
     * @param batchId the batch id.
     * @return true if {@code {batchId}_consent.ndjson} exists for this job.
     */
    public boolean consentAuditExists(String jobId, UUID batchId) {
        return fileIo.exists(getJobDirectory(jobId).resolve(batchId + CONSENT_NDJSON));
    }

    /**
     * Writes a patient batch result to an NDJSON file.
     * <p>
     * Each line contains a serialized FHIR bundle for a single patient. The bundles are pulled from the stream
     * one at a time, each only after the previous one was written, so a lazy stream never has to hold the whole
     * batch. The file becomes visible only once all bundles were written. If pulling or writing a bundle fails,
     * nothing is left behind.
     *
     * @param jobId   the job id.
     * @param batchId the batch id.
     * @param bundles the transformed bundles, one per patient.
     * @throws IOException if the file cannot be written, including when the job directory no longer exists.
     */
    public void saveBatchToNDJSON(String jobId, UUID batchId, Stream<ExtractionResourceBundle> bundles) throws IOException {
        requireNonNull(jobId);
        requireNonNull(batchId);
        requireNonNull(bundles);

        Path resultDir = getJobDirectory(jobId);

        Path target = resultDir.resolve(batchId + NDJSON);
        Path tmp = resultDir.resolve(batchId + "-" + NDJSON + ".tmp");
        logger.debug("Writing batch {} for job {} to {}", batchId, jobId, target);

        try {
            try (BufferedWriter out = fileIo.newBufferedWriter(tmp)) {
                Iterator<ExtractionResourceBundle> iterator = bundles.iterator();
                while (iterator.hasNext()) {
                    iterator.next().writeToFhirBundle(fhirContext, out, jobId);
                }
            }
            fileIo.atomicMove(tmp, target);
        } finally {
            deleteTmpFile(tmp);
        }
    }

    /**
     * Deletes a temporary file that was not moved to its target. Does not throw, to keep the original failure.
     */
    private void deleteTmpFile(Path tmp) {
        try {
            fileIo.deleteIfExists(tmp);
        } catch (IOException e) {
            logger.warn("Could not delete temporary file {}: {}", tmp, e.getMessage());
        }
    }

    /**
     * Writes a batch's consent audit trail to an NDJSON file.
     * <p>
     * Each line contains one FHIR collection {@link Bundle} per patient, holding the minimized
     * Consent/Encounter resources used to calculate that patient's consent time window.
     * Written independently of whether the batch itself was finished or skipped, so consent
     * decisions stay traceable even for batches with no consenting patients.
     * Empty audits are ignored.
     *
     * @param jobId        the job id.
     * @param batchId      the batch id.
     * @param consentAudit the collected consent audit entries for the batch.
     * @throws IOException if the file cannot be written, including when the job directory no longer exists.
     */
    public void saveConsentBatchToNDJSON(String jobId, UUID batchId, ConsentAudit consentAudit) throws IOException {
        requireNonNull(jobId);
        requireNonNull(batchId);
        requireNonNull(consentAudit);

        if (consentAudit.isEmpty()) {
            logger.trace("Attempted to save empty consent audit for job {}, batch {}", jobId, batchId);
            return;
        }

        Path resultDir = getJobDirectory(jobId);

        Path target = resultDir.resolve(batchId + CONSENT_NDJSON);
        Path tmp = resultDir.resolve(batchId + CONSENT_NDJSON + ".tmp");
        logger.debug("Writing consent audit for batch {} of job {} to {}", batchId, jobId, target);

        Map<String, List<Resource>> resourcesByPatient = consentAudit.entries().stream()
                .collect(Collectors.groupingBy(ConsentAuditEntry::patientId,
                        Collectors.mapping(ConsentAuditEntry::resource, Collectors.toList())));

        try (BufferedWriter out = fileIo.newBufferedWriter(tmp)) {
            for (List<Resource> resources : resourcesByPatient.values()) {
                Bundle bundle = new Bundle();
                bundle.setType(Bundle.BundleType.COLLECTION);
                bundle.setId(UUID.randomUUID().toString());
                for (Resource resource : resources) {
                    Bundle.BundleEntryComponent entry = new Bundle.BundleEntryComponent();
                    entry.setResource(resource);
                    bundle.addEntry(entry);
                }
                fhirContext.newJsonParser().setPrettyPrint(false).encodeResourceToWriter(bundle, out);
                out.append("\n");
            }
        }
        fileIo.atomicMove(tmp, target);
    }


    /**
     * Writes the final merged core extraction bundle as NDJSON.
     * <p>
     * Each line contains a serialized FHIR resource.
     * Empty bundles are skipped.
     *
     * @param jobId  the job id.
     * @param bundle the merged extraction bundle.
     * @throws IOException if the file cannot be written, including when the job directory no longer exists.
     */
    public void saveCoreBundleToNDJSON(String jobId, ExtractionResourceBundle bundle) throws IOException {
        requireNonNull(jobId);
        requireNonNull(bundle);

        Path resultDir = getJobDirectory(jobId);

        if (bundle.isEmpty()) {
            logger.debug("Skipping core bundle for job {}, since it is empty", jobId);
            return;
        }

        Path target = resultDir.resolve("core" + NDJSON);

        Path tmp = resultDir.resolve("core-" + NDJSON + ".tmp");

        logger.debug("Writing core bundle for job {} to {}", jobId, target);

        try (Writer out = fileIo.newBufferedWriter(tmp)) {
            bundle.writeToFhirBundle(fhirContext, out, jobId);
        }

        fileIo.atomicMove(tmp, target);
    }
}
