package de.medizininformatikinitiative.torch.diagnostics.exclusions;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PatientExclusionEventTest {

    @Test
    void csvRoundTrip_keepsGroupReasonAndDetail() {
        var event = new PatientExclusionEvent(PatientExclusionStage.DIRECT_LOAD, "pat-1", "lab",
                PatientExclusionReason.NO_RESOURCES_FOUND, "found=0 consent-excluded=0 must-have-violated=0");

        assertThat(PatientExclusionEvent.fromCsv(withBatchId(event.toCsvElements()))).isEqualTo(event);
    }

    @Test
    void csvRoundTrip_stageOnlyEvent() {
        var event = new PatientExclusionEvent(PatientExclusionStage.CONSENT_FETCH, "pat-1");

        assertThat(PatientExclusionEvent.fromCsv(withBatchId(event.toCsvElements()))).isEqualTo(event);
    }

    @Test
    void fromCsv_readsRowWrittenBeforeGroupReasonAndDetailColumns() {
        var row = new String[]{"batch-1", "DIRECT_LOAD", "pat-1"};

        assertThat(PatientExclusionEvent.fromCsv(row))
                .isEqualTo(new PatientExclusionEvent(PatientExclusionStage.DIRECT_LOAD, "pat-1"));
    }

    @Test
    void headerNames_includeNewColumns() {
        assertThat(PatientExclusionEvent.getHeaderNames())
                .containsExactly("Stage", "Patient-ID", "Group", "Reason", "Detail");
    }

    private static String[] withBatchId(String[] elements) {
        var row = new String[elements.length + 1];
        row[0] = "batch-1";
        System.arraycopy(elements, 0, row, 1, elements.length);
        return row;
    }
}
