# Job Diagnostics

When a job completes, TORCH writes three diagnostic reports: a job summary, patient exclusions and resource exclusions. 
The job summary has a fixed size containing only a few measurements and is therefore directly injected into the status response.
The patient excluisons and resource exclusions list as many exclusion events as occured during processing, and can therefore
grow to arbitrary sizes. The URLs to the files are provided in the completion manifest via the `torch-patient-exclusions`
and `torch-resource-exclusions` extensions (see [API — Job Completion Manifest Extensions](./api#job-completion-manifest-extensions)).

Three further reports, the [consent diagnostics](#consent-diagnostics), are written only if explicitly requested via the opt-in
`consentDiagnostics` request parameter (see [API — Request Body Structure](./api#request-body-structure)).

The [consent conflicts](#consent-conflicts) report is always collected and written only if at least one conflicting
consent encoding was found.

# Job Summary
A JSON object containing the following fields:
- `Num-Cohort-Patients`: the number of patients of the initial cohort before extraction.
- `Num-Final-Patients`: the number of patients after extraction, which can be smaller when patients were discarded due to
consent violations or other reasons (see [Patient Exclusions](#patient-exclusions)).
- `Cohort-Query-Duration-Ms`: the amount of milliseconds the job-wide cohort query took to run, or absent if patient
IDs were supplied directly instead of being determined by a cohort query. This is a single job-wide measurement, not
a per-batch one, and is therefore not part of `Duration-Measurements`.
- `Duration-Measurements`: the per-stage average and median amount of milliseconds it took each batch in the job to finish the stage.
Stages are: `CONSENT_FETCH`, `INCLUSION_CONSENT` (only with `TORCH_INCLUSIONCONSENTCHECK_ENABLED`), `DIRECT_LOAD`, `REFERENCE_RESOLVE`, `CASCADING_DELETE`, `COPY_REDACT`.

---

## Patient Exclusions

A CSV file where each row represents a single patient exclusion event that occurred during processing. If there is for
example consent required in the CRTDL, but there is no consent data for a patient on the FHIR server, the patient and
their corresponding resources will not be processed further and the patient is therefore marked as excluded.

### Example
```csv
"Batch-ID","Stage","Patient-ID","Group","Reason","Detail"
"fe95e52b-7db6-428b-b610-df697b13dae0","DIRECT_LOAD","pat-2","lab-group","NO_RESOURCES_FOUND","found=0 consent-excluded=0 must-have-violated=0"
"fe95e52b-7db6-428b-b610-df697b13dae0","DIRECT_LOAD","pat-3","med-adm-group","MUST_HAVE","found=2 consent-excluded=1 must-have-violated=1"
"fe95e52b-7db6-428b-b610-df697b13dae0","CASCADING_DELETE","pat-4","med-adm-group","CASCADING_DELETE",""
"fe95e52b-7db6-428b-b610-df697b13dae0","CONSENT_FETCH","pat-1","","",""
```

### Explanation

| Column       | Description                                                                                                                  |
|--------------|------------------------------------------------------------------------------------------------------------------------------|
| `Batch-ID`   | The ID of the batch in which the patient was part of                                                                         |
| `Stage`      | The stage at which the patient was excluded (one of `CONSENT_FETCH`, `INCLUSION_CONSENT`, `DIRECT_LOAD`, `CASCADING_DELETE`) |
| `Patient-ID` | The ID of the patient that was excluded                                                                                      |
| `Group`      | For `DIRECT_LOAD` and `CASCADING_DELETE`: the ID of the must-have AttributeGroup that excluded the patient; empty otherwise   |
| `Reason`     | For `DIRECT_LOAD` and `CASCADING_DELETE`: why that group excluded the patient (see below); empty otherwise                   |
| `Detail`     | For `DIRECT_LOAD`: the patient's resource counts of that group (see below); empty otherwise                                   |

A patient is excluded at `DIRECT_LOAD` or `CASCADING_DELETE` when a group with a `mustHave` attribute has no valid
resource for them (see [Must-Have](../implementation/must-have.md)). Only the **first** such group is reported: at
`DIRECT_LOAD` in processing order, at `CASCADING_DELETE` in CRTDL order. Further failing groups are not listed.

#### Reasons for Patient Exclusions

- `NO_RESOURCES_FOUND` (`DIRECT_LOAD`): the group's search returned no resource for the patient. Nothing about these
  resources appears in the resource exclusions, so check the group's filters (codes, dates, profile) against the
  patient's data.
- `CONSENT` (`DIRECT_LOAD`): resources were found, but the consent check removed all of them. The
  [resource exclusions](#resource-exclusions) list them with reason `CONSENT` and the consent outcome in `Detail`.
- `MUST_HAVE` (`DIRECT_LOAD`): at least one resource passed the consent check, but none fulfilled the group's
  must-have attributes. Violations are listed in the resource exclusions with reason `MUST_HAVE`.
- `CASCADING_DELETE` (`CASCADING_DELETE`): the group had valid resources after direct load, but reference resolution
  and cascading delete removed all of them.

For `DIRECT_LOAD`, `Detail` holds the patient's resource counts of the group, e.g.
`found=2 consent-excluded=1 must-have-violated=1`: resources returned by the search, removed by the consent check, and
violating a must-have attribute. A resource that is neither consent-excluded nor violating must-have but still does not
count (e.g. because its profile does not match the group) is only included in `found`.

The resource exclusions show what happened to the individual resources of the patient (search for the `Patient-ID`).

---

### Resource Exclusions

A CSV file where each row represents a single resource exclusion event that occurred during processing.

### Example
```csv
"Batch-ID","Reason","Group","Attribute","Resource-ID","Patient-ID","Detail"
"fe95e52b-7db6-428b-b610-df697b13dae0","MUST_HAVE","med-adm-group","MedicationAdministration.category","MedicationAdministration/med-adm-1","pat-1",""
"fe95e52b-7db6-428b-b610-df697b13dae0","MUST_HAVE","med-adm-group","MedicationAdministration.category","MedicationAdministration/med-adm-2","pat-2",""
"3e8ed3b3-92b2-431c-b311-5fda0aa18460","CONSENT","med-adm-group","","MedicationAdministration/med-adm-3","pat-3","OUTSIDE_PERIODS"
"3e8ed3b3-92b2-431c-b311-5fda0aa18460","CASCADING_DELETE","med-adm-group","","MedicationAdministration/med-adm-4","pat-3",""
```

### Explanation

| Column        | Description                                                                                                                    |
|---------------|--------------------------------------------------------------------------------------------------------------------------------|
| `Batch-ID`    | The ID of the batch in which the patient was part of                                                                           |
| `Reason`      | The reason why the resource was excluded in that moment (see [Resons for Resource Excusions](#reasons-for-resource-exclusions) |
| `Group`       | The ID of the AttributeGroup the resources originated from                                                                     |
| `Attribute`   | The attribute reference that might be the reason for the exclusion (can be empty)                                              |
| `Resource-ID` | The ID of the excluded resource                                                                                                |
| `Patient-ID`  | The ID of the patient corresponding to the resource (can be empty if it is a core resource)                                    |
| `Detail`      | Further detail on the reason (can be empty); for `CONSENT` the outcome of the consent check, e.g. `OUTSIDE_PERIODS` or `NO_DATE_VALUE` |


### Reasons for Resource Exclusions
- `CONSENT`: The resource is not consented (see [Consent Documentation](../implementation/consent.md)).  
- `MUST_HAVE`: The resource violates a must-have constraint. In this case the `Attribute` field is always filled.
- `REFERENCE_NOT_FOUND`: A referenced resource could not be fetched (i.e. if referential integrity on the FHIR server is violated)
- `RESOURCE_OUTSIDE_BATCH`: A patient resource was referenced during core processing (Should usually not happen at all. 
Might indicate FHIR profile violations or bugs in TORCH).
- `CASCADING_DELETE`: The resource was not itself invalid, but was removed because a resource it depended on (directly or
transitively) was invalidated. The `Attribute` field is always empty for this reason - see
[Cascading Delete](../implementation/cascading-delete.md) for how invalidation propagates through the reference graph.

Each chain of cascading invalidation has an origin where a resource was invalidated *before* cascading delete ran; that
origin resource is marked by one of the other reasons stated above (e.g. `MUST_HAVE`, `REFERENCE_NOT_FOUND`), not
`CASCADING_DELETE`. This includes the case where a must-have reference resolves to a target that itself turns out
invalid: that is discovered and reported (as `MUST_HAVE`) during reference resolution, before cascading delete ever
runs, even though the underlying cause is transitive.

---

## Consent Conflicts

`reports/consent-conflicts.csv` (extension `torch-consent-conflicts`) lists every permit and deny of the same consent
code whose periods overlap within one signing event, i.e. `Consent` resources sharing a `dateTime`. A signed consent
document records one decision per code, so such an overlap is an invalid encoding that should be corrected at the
source. The deny wins for the overlap (see [Consent Documentation](../implementation/consent.md)). The file is always
collected, without `consentDiagnostics`, sorted by `Patient-ID`, and only written if at least one conflict was found.

### Example
```csv
"Batch-ID","Patient-ID","Consent-DateTime","Code","Permit-Consent-ID","Deny-Consent-ID","Overlap-Start","Overlap-End"
"fe95e52b-7db6-428b-b610-df697b13dae0","pat-1","2025-01-01","2.16.840.1.113883.3.1937.777.24.5.3.8","consent-2","consent-2","2025-01-01","2050-12-31"
```

### Explanation

| Column              | Description                                                                                  |
|---------------------|----------------------------------------------------------------------------------------------|
| `Batch-ID`          | The ID of the batch in which the patient was part of                                         |
| `Patient-ID`        | The ID of the patient                                                                        |
| `Consent-DateTime`  | The `dateTime` shared by the `Consent` resources of the signing event                        |
| `Code`              | The conflicting consent code                                                                 |
| `Permit-Consent-ID` | The ID of the `Consent` resource carrying the permit                                         |
| `Deny-Consent-ID`   | The ID of the `Consent` resource carrying the deny; may be the same as `Permit-Consent-ID`   |
| `Overlap-Start`     | The start of the overlap, based on the permit's period before any encounter shift            |
| `Overlap-End`       | The end of the overlap                                                                       |

## Consent Diagnostics

An opt-in breakdown of how each patient's consent was calculated and applied, enabled by setting the
`consentDiagnostics` request parameter to `true` (see [API — Request Body Structure](./api#request-body-structure)).
It consists of three job-wide CSV files, each linked via its own extension (see
[API — Job Completion Manifest Extensions](./api#job-completion-manifest-extensions)):

```
reports/
  raw-provisions.csv                 (torch-raw-provisions)
  final-periods.csv                  (torch-final-periods)
  consent-considered-resources.csv   (torch-consent-considered-resources)
```

All three files list every patient, sorted by `Patient-ID`, so that all rows of a patient are contiguous — to debug a
single patient, search for its ID. A file is only written if it contains at least one row. A patient whose consent
evaluation produced no final periods has no rows in `final-periods.csv`, but is listed with stage `CONSENT_FETCH` in the
[Patient Exclusions](#patient-exclusions).

### Raw Provisions

`raw-provisions.csv` lists every consent provision fetched from the patients' `Consent` resources — TORCH's "Initial
Provision Periods" — together with the outcome of the encounter shift, and every virtual deny applied for a
`Consent` without nested provisions (see [Consent Documentation](../implementation/consent.md)).

#### Example
```csv
"Batch-ID","Patient-ID","Consent-ID","Code","Permit","Period-Start","Period-End","Shifted-Period-Start","Encounter-ID","Virtual"
"fe95e52b-7db6-428b-b610-df697b13dae0","pat-1","consent-1","2.16.840.1.113883.3.1937.777.24.5.3.6","true","2021-01-01","2025-12-31","2020-12-28","encounter-1","false"
"fe95e52b-7db6-428b-b610-df697b13dae0","pat-1","consent-1","2.16.840.1.113883.3.1937.777.24.5.3.8","true","2021-01-01","2025-12-31","","","false"
"fe95e52b-7db6-428b-b610-df697b13dae0","pat-1","consent-2","2.16.840.1.113883.3.1937.777.24.5.3.6","false","2024-03-01","9999-12-31","","","true"
"fe95e52b-7db6-428b-b610-df697b13dae0","pat-1","consent-2","2.16.840.1.113883.3.1937.777.24.5.3.8","false","2024-03-01","9999-12-31","","","true"
```

#### Explanation

| Column                 | Description                                                                                              |
|------------------------|----------------------------------------------------------------------------------------------------------|
| `Batch-ID`             | The ID of the batch in which the patient was part of                                                     |
| `Patient-ID`           | The ID of the patient the provision belongs to                                                           |
| `Consent-ID`           | The ID of the source `Consent` resource                                                                  |
| `Code`                 | The provision's consent code                                                                             |
| `Permit`               | Whether the provision is a permit (`true`) or a deny (`false`)                                           |
| `Period-Start`         | The provision's period start, as fetched                                                                 |
| `Period-End`           | The provision's period end                                                                               |
| `Shifted-Period-Start` | The provision's period start after the encounter shift; empty if the encounter shift did not move it     |
| `Encounter-ID`         | The ID of the `Encounter` whose start the provision was shifted to; empty if the encounter shift did not move it |
| `Virtual`              | Whether the row is a virtual deny derived from the top-level provision of a `Consent` without nested provisions (`true`) rather than a provision of the resource itself; an open end is `9999-12-31` |

### Final Periods

`final-periods.csv` lists each patient's final, intersected data-extraction consent periods — the disjoint segments
computed after combining all raw provisions.

#### Example
```csv
"Batch-ID","Patient-ID","Period-Start","Period-End"
"fe95e52b-7db6-428b-b610-df697b13dae0","pat-1","2021-01-01","2025-12-31"
```

#### Explanation

| Column         | Description                                          |
|----------------|------------------------------------------------------|
| `Batch-ID`     | The ID of the batch in which the patient was part of |
| `Patient-ID`   | The ID of the patient the period belongs to          |
| `Period-Start` | The segment's start                                  |
| `Period-End`   | The segment's end                                    |

### Consent-Considered Resources

`consent-considered-resources.csv` lists every resource for which the patient's consent was checked during
extraction, whether the resource was kept or excluded.

#### Example
```csv
"Batch-ID","Patient-ID","Resource-ID","Included","Date"
"fe95e52b-7db6-428b-b610-df697b13dae0","pat-1","Observation/obs-1","true","2022-04-20"
"fe95e52b-7db6-428b-b610-df697b13dae0","pat-1","Condition/cond-1","false","2018-04-20"
```

#### Explanation

| Column        | Description                                                                     |
|---------------|-----------------------------------------------------------------------------------|
| `Batch-ID`    | The ID of the batch in which the patient was part of                              |
| `Patient-ID`  | The ID of the patient the resource belongs to                                     |
| `Resource-ID` | The ID of the considered resource                                                 |
| `Included`    | Whether the resource passed the consent check                                     |
| `Date`        | The date value evaluated against the consent periods, empty if not applicable     |
