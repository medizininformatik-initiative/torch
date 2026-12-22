package de.medizininformatikinitiative.torch.jobhandling.result;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public record CohortResult(List<String> patientIds, Optional<Long> queryDurationNanos) implements WorkResult {
}
