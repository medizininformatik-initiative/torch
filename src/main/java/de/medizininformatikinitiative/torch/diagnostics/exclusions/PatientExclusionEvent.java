package de.medizininformatikinitiative.torch.diagnostics.exclusions;

import javax.annotation.Nullable;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;

/**
 * Records a moment when a patient is excluded from further processing.
 *
 * <p>
 * For the must-have stages ({@link PatientExclusionStage#DIRECT_LOAD}, {@link PatientExclusionStage#CASCADING_DELETE})
 * the event names the first must-have attribute group that excluded the patient and why. Other stages leave
 * {@code groupId} and {@code detail} empty and {@code reason} {@code null}.
 *
 * @param stage     the stage at which the exclusion is happening
 * @param patientId the ID of the excluded patient
 * @param groupId   the ID of the must-have attribute group that excluded the patient (empty if not available)
 * @param reason    why the group excluded the patient ({@code null} if not available)
 * @param detail    further detail on the reason (empty if not available); for
 *                  {@link PatientExclusionStage#DIRECT_LOAD} the per-patient resource counts of the group
 */
public record PatientExclusionEvent(PatientExclusionStage stage, String patientId, String groupId,
                                    @Nullable PatientExclusionReason reason, String detail) implements ExclusionEvent {

    public PatientExclusionEvent {
        requireNonNull(stage);
        requireNonNull(patientId);
        requireNonNull(groupId);
        requireNonNull(detail);
    }

    /**
     * Creates an event that records only the stage, for stages without a responsible attribute group.
     */
    public PatientExclusionEvent(PatientExclusionStage stage, String patientId) {
        this(stage, patientId, "", null, "");
    }

    /**
     * Converts a set of strings read directly from a CSV row to a {@link PatientExclusionEvent}.
     * <p>
     * Tolerates a row written before the {@code Group}, {@code Reason} and {@code Detail} columns existed (a batch
     * directory read back across a TORCH upgrade while the job was still in flight) by reading them as empty.
     *
     * @param csvRow    the elements of the CSV row
     * @return          the newly converted {@link PatientExclusionEvent}
     */
    public static PatientExclusionEvent fromCsv(String[] csvRow) {
        String reason = column(csvRow, CsvField.REASON);
        return new PatientExclusionEvent(
                PatientExclusionStage.valueOf(csvRow[CsvField.STAGE.columnIndex()]),
                csvRow[CsvField.PATIENT_ID.columnIndex()],
                column(csvRow, CsvField.GROUP),
                reason.isEmpty() ? null : PatientExclusionReason.valueOf(reason),
                column(csvRow, CsvField.DETAIL));
    }

    private static String column(String[] csvRow, CsvField field) {
        return csvRow.length > field.columnIndex() ? csvRow[field.columnIndex()] : "";
    }

    @Override
    public String[] toCsvElements() {
        return CsvDefinition.toCsvElements(CsvField.class, this);
    }

    public static String[] getHeaderNames() {
        return CsvDefinition.getHeaderNames(CsvField.class);
    }

    /**
     * Defines the structure of the {@link PatientExclusionEvent} as ordered fields in a CSV row.
     */
    private enum CsvField implements CsvDefinition<PatientExclusionEvent> {
        STAGE ("Stage", e -> e.stage.toString()),
        PATIENT_ID ("Patient-ID", PatientExclusionEvent::patientId),
        GROUP ("Group", PatientExclusionEvent::groupId),
        REASON ("Reason", e -> e.reason == null ? "" : e.reason.toString()),
        DETAIL ("Detail", PatientExclusionEvent::detail);

        public final String headerName;
        private final Function<PatientExclusionEvent, String> fieldExtractor;

        CsvField(String headerName, Function<PatientExclusionEvent, String> fieldExtractor) {
            this.headerName = headerName;
            this.fieldExtractor = fieldExtractor;
        }

        @Override
        public String getHeaderName() {
            return headerName;
        }

        @Override
        public String getValue(PatientExclusionEvent event) {
            return fieldExtractor.apply(event);
        }
    }
}
