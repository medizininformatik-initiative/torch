package de.medizininformatikinitiative.torch.diagnostics.exclusions;

/**
 * Reasons why a must-have attribute group excluded a patient.
 */
public enum PatientExclusionReason {
    /** The group's search returned no resource for the patient. */
    NO_RESOURCES_FOUND,
    /** Resources were found, but the consent check removed all of them. */
    CONSENT,
    /** Resources passed the consent check, but none fulfilled the group's must-have attributes. */
    MUST_HAVE,
    /** Cascading delete left the group without a valid resource for the patient. */
    CASCADING_DELETE
}
