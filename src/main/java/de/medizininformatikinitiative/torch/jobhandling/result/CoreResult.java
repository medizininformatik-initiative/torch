package de.medizininformatikinitiative.torch.jobhandling.result;

import de.medizininformatikinitiative.torch.diagnostics.BatchDiagnostics;
import de.medizininformatikinitiative.torch.jobhandling.failure.Issue;
import de.medizininformatikinitiative.torch.jobhandling.workunit.WorkUnitStatus;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Result of processing the core (non-batch) part of a job.
 *
 * <p>Captures the final {@link WorkUnitStatus}, any {@link Issue}s produced while processing
 * the core resources, and optional {@link BatchDiagnostics} recording resource exclusions.</p>
 */
public record CoreResult(UUID jobId, List<Issue> issues, WorkUnitStatus status, Optional<BatchDiagnostics> diagnostics, ExtractionResourceBundle coreBundle)  implements WorkResult  {
    public CoreResult(UUID jobId, List<Issue> issues, WorkUnitStatus status, ExtractionResourceBundle coreBundle) {
        this(jobId, issues, status, Optional.empty(), coreBundle);
    }
}
