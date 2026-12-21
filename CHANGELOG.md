# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),

## [v1.1.3] - 2026-12-21

This release contains all changes of v1.2.0-alpha.1. The inclusion criteria check stays experimental and off by
default.

### Added

- Record Group And Reason For Must-Have Patient Exclusions [#1482](https://github.com/medizininformatik-initiative/torch/pull/1482)

### Changed

- Stream Copy, Redaction And NDJSON Writing Per Patient [#1477](https://github.com/medizininformatik-initiative/torch/pull/1477)

## [v1.2.0-alpha.1] - 2026-12-08

### Added

- Explore Flare-style inclusion criteria check for consent restriction in TORCH [#1343](https://github.com/medizininformatik-initiative/torch/pull/1343)

### Changed

- Update hapi to v7.0.8 [#1442](https://github.com/medizininformatik-initiative/torch/pull/1442)
- Update hapi to v7.0.9 [#1453](https://github.com/medizininformatik-initiative/torch/pull/1453)
- Mark Prerelease Tags As GitHub Prereleases [#1458](https://github.com/medizininformatik-initiative/torch/pull/1458)

### Fixed

- Offload Blocking Job Creation in Extract-Data Submission to boundedElastic [#1440](https://github.com/medizininformatik-initiative/torch/pull/1440)

## [v1.1.2] - 2026-11-26

### Security

- Update Spring Boot to `4.2.0` to address [CVE-2026-75595](https://nvd.nist.gov/vuln/detail/CVE-2026-75595) in Netty. [#1414](https://github.com/medizininformatik-initiative/torch/pull/1414)
- Update HAPI FHIR to `9.0.0` to address [CVE-2026-102554](https://nvd.nist.gov/vuln/detail/CVE-2026-102554) in Guava. [#1433](https://github.com/medizininformatik-initiative/torch/pull/1433)

### Added

- Include a CycloneDX SBOM in the Torch jar. [#1385](https://github.com/medizininformatik-initiative/torch/pull/1385)

### Changed

- Update HAPI FHIR Core to `7.0.7`. [#1436](https://github.com/medizininformatik-initiative/torch/pull/1436)

### Fixed

- Remove deleted Tasks and their result files immediately. [#1394](https://github.com/medizininformatik-initiative/torch/pull/1394)
- Exclude resources with an empty patient reference instead of failing the batch. [#1435](https://github.com/medizininformatik-initiative/torch/pull/1435)

## [v1.1.1] - 2026-11-23

### Security

- Update the Java runtime in the Torch Docker image to Eclipse Temurin JRE `25.0.5.1` to address CVE-2026-114938. [#1409](https://github.com/medizininformatik-initiative/torch/pull/1409)

### Changed

- Update HAPI FHIR Core to `7.0.6`. [#1399](https://github.com/medizininformatik-initiative/torch/pull/1399)
- Update the OpenAPI UI to `3.2.1`. [#1411](https://github.com/medizininformatik-initiative/torch/pull/1411)
- Update the UCUM library for units of measure to `1.0.11`. [#1410](https://github.com/medizininformatik-initiative/torch/pull/1410)

## [v1.1.0] - 2026-11-17

### Added

- Report resources that violate required cardinality after redaction as job issues [#1383](https://github.com/medizininformatik-initiative/torch/pull/1383)

### Changed

- Update Onto To V5.2.2 [#1389](https://github.com/medizininformatik-initiative/torch/pull/1389)
- Use CompartmentDefinition search parameters for compartment search and patient resolution [#1386](https://github.com/medizininformatik-initiative/torch/pull/1386)
  - Compartment resources without a patient reference are excluded as `PATIENT_NOT_FOUND`, resources linked to several patients as `MULTIPLE_PATIENTS`; `job-summary.json` gets additive `Patient-Not-Found` and `Multiple-Patients` counts

### Fixed

- Fix rejection of choice-type slices with types missing from HAPI R4 Factory [#1377](https://github.com/medizininformatik-initiative/torch/pull/1377)
- Add required children to masked data-absent-reason stubs of complex types, so masked CodeableConcepts and Codings carry masked required children (e.g. coding, system, code) [#1383](https://github.com/medizininformatik-initiative/torch/pull/1383)
- Mask absent elements required by the base FHIR specification even if the profile doesn't list them (e.g. Annotation.text) [#1383](https://github.com/medizininformatik-initiative/torch/pull/1383)
- Fix masking of required Reference and canonical elements whose type names target profiles, e.g. Signature.who [#1383](https://github.com/medizininformatik-initiative/torch/pull/1383)


## [v1.0.4] - 2026-11-13

### Changed

- Update Onto To V5.2.1 [#1368](https://github.com/medizininformatik-initiative/torch/pull/1368)
- Return 405 instead of 404 for wrong HTTP method on FHIR endpoints [#1326](https://github.com/medizininformatik-initiative/torch/pull/1326)
- Update HAPI FHIR core from 6.10.4 to 7.0.5 [#1333](https://github.com/medizininformatik-initiative/torch/pull/1333), [#1346](https://github.com/medizininformatik-initiative/torch/pull/1346), [#1370](https://github.com/medizininformatik-initiative/torch/pull/1370)

### Fixed

- Fix docs release deployment for single-tag releases [#1360](https://github.com/medizininformatik-initiative/torch/pull/1360)

### Documentation

- Document that consent filtering precedes must-have checks [#1340](https://github.com/medizininformatik-initiative/torch/pull/1340)
- Update implementation overview to match current pipeline [#1329](https://github.com/medizininformatik-initiative/torch/pull/1329)


## [v1.0.3] - 2026-10-12

### Added

- Add diagnostics fetch script [#1287](https://github.com/medizininformatik-initiative/torch/pull/1287)
- Add encounter shift data to raw provisions diagnostics [#1294](https://github.com/medizininformatik-initiative/torch/pull/1294)
- Flag conflicting consent permits and denies within a signing event and aggregate provisions per event [#1321](https://github.com/medizininformatik-initiative/torch/pull/1321)

### Changed

- Update Onto To V5.0.1 [#1276](https://github.com/medizininformatik-initiative/torch/pull/1276)
- Restrict consent encounter shift to inpatient encounters [#1299](https://github.com/medizininformatik-initiative/torch/pull/1299)

### Fixed

- Normalize relative patient ids in extract-data patient parameter [#1289](https://github.com/medizininformatik-initiative/torch/pull/1289)
- Fix TORCH_ENABLE_ENCOUNTER_SHIFT not being applied [#1297](https://github.com/medizininformatik-initiative/torch/pull/1297)
- Fix expired FHIR search page links failing the whole job [#1301](https://github.com/medizininformatik-initiative/torch/pull/1301)
- Fix transfer script failing on large CRTDLs and lowercase Content-Location header [#1302](https://github.com/medizininformatik-initiative/torch/pull/1302)
- Fix flaky task-api-test [#1318](https://github.com/medizininformatik-initiative/torch/pull/1318)

### Documentation

- Add versioned documentation following Aether's approach [#1313](https://github.com/medizininformatik-initiative/torch/pull/1313)


## [v1.0.2] - 2026-09-30

### Added

- Expose cohort size, batch size, and batch progress via the Task API [#1221](https://github.com/medizininformatik-initiative/torch/pull/1221)
- Add cohort evaluation endpoint [#1222](https://github.com/medizininformatik-initiative/torch/pull/1222)
- Offer Full Prometheus Based Diagnostics Setup [#1252](https://github.com/medizininformatik-initiative/torch/pull/1252)
- Record BatchCopierRedacter Redaction Failures In BatchDiagnostics [#1266](https://github.com/medizininformatik-initiative/torch/pull/1266)
- Add additional consent diagnostics [#1267](https://github.com/medizininformatik-initiative/torch/pull/1267)

### Changed

- Update Onto To V5.0.0 [#1227](https://github.com/medizininformatik-initiative/torch/pull/1227)
- Stop generating Repeated Log Messages [#1240](https://github.com/medizininformatik-initiative/torch/pull/1240)

### Fixed

- Fix NullPointerException When Redacting Already-Masked References [#1239](https://github.com/medizininformatik-initiative/torch/pull/1239)
- Exclude deny provisions from consent encounter-based start shift [#1253](https://github.com/medizininformatik-initiative/torch/pull/1253)
- Apply Configured Buffer Size to Flare WebClient [#1255](https://github.com/medizininformatik-initiative/torch/pull/1255)
- Fix consent calculation to process resources in chronological order [#1264](https://github.com/medizininformatik-initiative/torch/pull/1264)
- Reset .6 consent on .45/.46 deny and fix same-dateTime ordering [#1258](https://github.com/medizininformatik-initiative/torch/pull/1258)
- Fix Duplicate Counts In Diagnostics [#1280](https://github.com/medizininformatik-initiative/torch/pull/1280)


## [v1.0.1] - 2026-08-24

### Added

- Add Encounter Shift Toggle In Consent [#1197](https://github.com/medizininformatik-initiative/torch/pull/1197)

### Changed

- Update hapi to v6.10.2 [#1195](https://github.com/medizininformatik-initiative/torch/pull/1195)

### Fixed

- Fix Missing Reference With DAR Creating Malformed Resource [#1231](https://github.com/medizininformatik-initiative/torch/pull/1231)


## [v1.0.0] - 2026-08-11

### Fixed

- Fix DiscriminatorResolver.resolveType Comparing The Wrong Element's Type [#1178](https://github.com/medizininformatik-initiative/torch/pull/1178)
- Fix Slicing.generateConditionsForFHIRPath Emitting Unsubstituted Placeholders For Type And Profile Discriminators [#1181](https://github.com/medizininformatik-initiative/torch/pull/1181)
- Fix misleading success log for invalid FHIR transaction responses [#1189](https://github.com/medizininformatik-initiative/torch/pull/1189)

### Documentation

- Document Consent Audit Output In Task API [#1165](https://github.com/medizininformatik-initiative/torch/pull/1165)


## [v1.0.0-beta.7.2] - 2026-08-09

### Added

- Add Heap Warn Log [#1147](https://github.com/medizininformatik-initiative/torch/pull/1147)
- Verify Cohort Patient Count Against Exclusions And Final Patients [#1151](https://github.com/medizininformatik-initiative/torch/pull/1151)
- Expose Torch Prometheus Metrics Endpoint [#1156](https://github.com/medizininformatik-initiative/torch/pull/1156)
- Add Positive Outcome To Diagnostics [#1166](https://github.com/medizininformatik-initiative/torch/pull/1166)

### Changed

- Improve Job Diagnostics [#1089](https://github.com/medizininformatik-initiative/torch/pull/1089)
- Hand Must Have Violation Information Over In Cascading Delete [#1152](https://github.com/medizininformatik-initiative/torch/pull/1152)
- Extend Diagnostics [#1154](https://github.com/medizininformatik-initiative/torch/pull/1154)
- Extract Consent Source Data and Encounter Metadata Separately [#1161](https://github.com/medizininformatik-initiative/torch/pull/1161)
- Extend PatientListParams [#1169](https://github.com/medizininformatik-initiative/torch/pull/1169)
- Update hapi to v6.10.1 [#1176](https://github.com/medizininformatik-initiative/torch/pull/1176)

### Fixed

- Fix Core Batch Write Failures Being Silently Swallowed in JobPersistenceService [#1170](https://github.com/medizininformatik-initiative/torch/pull/1170)
- Fix Discriminator Pattern Matching Only First Value Of Repeating Elements [#1171](https://github.com/medizininformatik-initiative/torch/pull/1171)
- Fix NullPointerException In DiscriminatorResolver.resolveType For Unresolvable Type Discriminator Paths [#1175](https://github.com/medizininformatik-initiative/torch/pull/1175)


## [v1.0.0-beta.7.1] - 2026-08-03

### Fixed

- Fix Redaction Stripping Nested Content From Composite Extensions [#1139](https://github.com/medizininformatik-initiative/torch/pull/1139)


## [v1.0.0-beta.7] - 2026-07-27

### Added

- Add INFO-Level Visibility Into Long-Running Cohort Queries And Job Wait Times [#1119](https://github.com/medizininformatik-initiative/torch/pull/1119)
- Support Deactivation Of Consent Calculation [#1131](https://github.com/medizininformatik-initiative/torch/pull/1131)

### Changed

- Update hapi to v8.10.1 [#1118](https://github.com/medizininformatik-initiative/torch/pull/1118)
- Parameterize Torch Service Environment Variables In docker-compose.yml [#1128](https://github.com/medizininformatik-initiative/torch/pull/1128)

### Fixed

- Fix Extension Slices Missing URL Filter in Generated FHIRPath [#1108](https://github.com/medizininformatik-initiative/torch/pull/1108)
- FHIR WebClient connection pool has no idle timeout [#1107](https://github.com/medizininformatik-initiative/torch/pull/1107)
- Fix Reference Resolution Querying Wrong Resource Type For Polymorphic Linked References [#1121](https://github.com/medizininformatik-initiative/torch/pull/1121)
- Omit Empty FHIR Elements Left By Partial Attribute Copies [#1137](https://github.com/medizininformatik-initiative/torch/pull/1137)

### Documentation

- Improve TASK API Documentation [#1117](https://github.com/medizininformatik-initiative/torch/pull/1117)


## [v1.0.0-beta.6] - 2026-07-22

### Fixed

- Fix Shared FHIRPathEngine Race Under Concurrent parallelStream Evaluation [#1087](https://github.com/medizininformatik-initiative/torch/pull/1087)
- Fix Job.initBatches resetting version to 0, breaking optimistic concurrency [#1054](https://github.com/medizininformatik-initiative/torch/pull/1054)
- Fix CascadingDelete silently skipping must-have escalation for shared reference targets [#1047](https://github.com/medizininformatik-initiative/torch/pull/1047)
- Fix CascadingDelete retaining reference-only cycles with no live anchor [#1043](https://github.com/medizininformatik-initiative/torch/pull/1043)
- Log ConsentViolatedException message in ExtractDataService instead of silently swallowing it [#1030](https://github.com/medizininformatik-initiative/torch/pull/1030)


## [v1.0.0-beta.5] - 2026-06-26

### Fixed

- Extract parent field and reference [#1013](https://github.com/medizininformatik-initiative/torch/pull/1013)
- Fix Dead References of Dropped Resources in Provenance [#1027](https://github.com/medizininformatik-initiative/torch/pull/1027)
- Fix Insufficient Guard in Consent DateTime Evaluation [#1023](https://github.com/medizininformatik-initiative/torch/pull/1023)


## [v1.0.0-beta.4] - 2026-06-12

## Fixed

- Fix empty NDJSON links in job output [#994](https://github.com/medizininformatik-initiative/torch/pull/994)
- Fix certificate loading via /app/certs [#990](https://github.com/medizininformatik-initiative/torch/pull/990)


## [v1.0.0-beta.3] - 2026-06-05

### Added

- Provide extraction-exclusion list in TORCH output [#615](https://github.com/medizininformatik-initiative/torch/issues/615)
- Add CITATION.cff [#954](https://github.com/medizininformatik-initiative/torch/pull/954)

### Fixed

- `ConsentAdjuster` no longer extends encounter when consent is signed on the encounter end date [#973](https://github.com/medizininformatik-initiative/torch/pull/973)
- `cacheSearchResults` no longer throws NPE when patient bundle arrives with null patient resource [#975](https://github.com/medizininformatik-initiative/torch/pull/975)
- Reject non-`DomainResource` attribute groups in `CrtdlValidatorService` [#963](https://github.com/medizininformatik-initiative/torch/pull/963)
- Fix intermittent timing failures in integration tests [#952](https://github.com/medizininformatik-initiative/torch/pull/952) [#966](https://github.com/medizininformatik-initiative/torch/pull/966)

### Documentation

- Improve consent handling documentation with pipeline, encounter-adjustment, and retrospective-modifier diagrams [#911](https://github.com/medizininformatik-initiative/torch/issues/911)

## [v1.0.0-beta.2.1] - 2026-05-28

### Added

- Make truststore configurable via `TRUSTSTORE_FILE` env var [#930](https://github.com/medizininformatik-initiative/torch/pull/930)
- Test FHIR server connectivity at startup via `GET /metadata` [#929](https://github.com/medizininformatik-initiative/torch/pull/929)

### Fixed

- Fix: extract subfield of slice [#919](https://github.com/medizininformatik-initiative/torch/pull/919)
- Record exception as issue in `onBatchError` and `onCohortError` [#936](https://github.com/medizininformatik-initiative/torch/pull/936)
- Fix FHIR R5 Async Bulk conformance gaps [#915](https://github.com/medizininformatik-initiative/torch/pull/915)
- Fix error not logged in pipeline [#938](https://github.com/medizininformatik-initiative/torch/issues/938)

## [v1.0.0-beta.2] - 2026-05-15

### Fixed

- Extract resources if in consent period [#904](https://github.com/medizininformatik-initiative/torch/issues/904)

## [v1.0.0-beta.1] - 2026-05-11

### Added

- Add `POST /fhir/$translate-cql` debug endpoint [#748](https://github.com/medizininformatik-initiative/torch/issues/748)

### Changed

- Update Ontology to v4.1.0 [#901](https://github.com/medizininformatik-initiative/torch/issues/901)
- Consent: Specify consent resources for FDPG project data extraction [#851](https://github.com/medizininformatik-initiative/torch/issues/851)

### Removed

- Remove Standard Patient Identifier Inclusion [#879](https://github.com/medizininformatik-initiative/torch/issues/879)

### Fixed

- Enrich `Patient.meta.profile` from CRTDL `groupReference` if absent [#897](https://github.com/medizininformatik-initiative/torch/issues/897)
- Fix: Default `torch.output.file.server.url` lacks URL scheme [#884](https://github.com/medizininformatik-initiative/torch/issues/884)

### Security

- Fix CVE-2026-34361: pin `org.hl7.fhir.validation` to 6.9.7 [#882](https://github.com/medizininformatik-initiative/torch/issues/882)

### Breaking Changes

- **`Patient.identifier` removed from standard attributes** — add it explicitly to the CRTDL attribute group
  if needed; identifier enrichment is now expected to be handled externally.
- **Consent: only FDPG `.8` / `.6` codes are evaluated** — both must appear together in the CRTDL; `.45` /
  `.46` remain optional retrospective modifiers; all other MII codes are silently ignored.

## [v1.0.0-alpha.20] - 2026-04-30

### Fixed

- Fix Consistency Problem in Job Deletion [#792](https://github.com/medizininformatik-initiative/torch/issues/792)
- Consent: Handle Multiple Consent Blocks in CCDL [#864](https://github.com/medizininformatik-initiative/torch/issues/864)


- Fix Skipped Batches Point To Non Existing Files [#819](https://github.com/medizininformatik-initiative/torch/issues/819)

## [v1.0.0-alpha.19] - 2026-04-27

### Added

- Implement Job Handling Concept [#464](https://github.com/medizininformatik-initiative/torch/issues/464)
- Implement Task API [#703](https://github.com/medizininformatik-initiative/torch/issues/703)
- Implement Task Controller With FHIR Operations [#786](https://github.com/medizininformatik-initiative/torch/issues/786)
- Add Job Versioning [#777](https://github.com/medizininformatik-initiative/torch/issues/777)
- Add PAUSE CANCEL DELETE Operations in Persistence [#783](https://github.com/medizininformatik-initiative/torch/issues/783)
- Add No Op For Status Mismatch [#778](https://github.com/medizininformatik-initiative/torch/issues/778)
- Add TaskPatch To Persistence [#789](https://github.com/medizininformatik-initiative/torch/issues/789)
- Add Exception for Unknown JobId [#800](https://github.com/medizininformatik-initiative/torch/issues/800)
- Add Patient.identifier handling for traceability [#775](https://github.com/medizininformatik-initiative/torch/issues/775)

### Changed

- Re-Work Consent Calculation [#853](https://github.com/medizininformatik-initiative/torch/issues/853)
- Consent: Only handle consent for scientific use of mdat [#852](https://github.com/medizininformatik-initiative/torch/issues/852)
- Update HAPI FHIR Core to 6.9.0 [#846](https://github.com/medizininformatik-initiative/torch/issues/846)
- Update HAPI to 8.8.1 [#781](https://github.com/medizininformatik-initiative/torch/issues/781)

### Removed

- Remove Job Persistence Setting [#622](https://github.com/medizininformatik-initiative/torch/issues/622)

### Fixed

- Fix Skipped Batches Point To Non Existing Files [#819](https://github.com/medizininformatik-initiative/torch/issues/819)

### Breaking Changes

- **Job persistence setting removed** — deployments that previously configured this setting must remove it from
  their configuration.
- **Consent calculation results will differ** for patients with retrospective modifier provisions (`.46`).
  The effective data period is now correctly calculated per the MII V1 consent specification:
  - A `dataPeriodOffsetYears` (default: 25 years) is subtracted from the end of each permitted prospective
    provision to determine the actual data access window.
  - The retrospective modifier (`.46`) extends a prospective provision's start date by `lookbackYears`
    (default: 200 years) relative to the provision's own start date, not relative to today.
  - Retro-extended permits are immune to deny provisions — a retroactive grant supersedes prior revocations.
  - Provisions whose end date falls before their start date after offset application are discarded (with a
    warning in the logs). This can occur when a short provision is paired with a large offset.
- **Combined consent keys are no longer supported** in the CRTDL. Consent keys must reference individual MII
  OID provision codes directly (e.g. `2.16.840.1.113883.3.1937.777.24.5.3.8`). Combined keys such as
  `yes-yes-no-yes` from the `fdpg.consent.combined` system are no longer expanded.

## [v1.0.0-alpha.18] - 2026-03-18

### Added

- Add Patient Params To Transfer To Dup Script [#584](https://github.com/medizininformatik-initiative/torch/issues/584)
- Adding Diagnostic Monad for Collecting Operation Outcomes  [#666](https://github.com/medizininformatik-initiative/torch/issues/666)
- Add Patient.identifier handling for traceability  [#772](https://github.com/medizininformatik-initiative/torch/issues/772)

### Fixed

- Fix Filter Expansion Defaulting To Empty When Not Expandable [#769](https://github.com/medizininformatik-initiative/torch/issues/769)
- Fix: cascading delete not resolved correctly [#772](https://github.com/medizininformatik-initiative/torch/issues/772)

## [v1.0.0-alpha.17] - 2026-03-02

### Added

- Introduce a Reference Record [#751](https://github.com/medizininformatik-initiative/torch/issues/751)

### Changed

- Remove Torch Reference Restriction [#741](https://github.com/medizininformatik-initiative/torch/issues/741)
- Update sq2cql To 1.3.0 [#755](https://github.com/medizininformatik-initiative/torch/issues/755)
- Update Onto To v4.0.0 [#757](https://github.com/medizininformatik-initiative/torch/issues/757)

### Fixed

- Fix RuntimeException In Update Results In JobError [#743](https://github.com/medizininformatik-initiative/torch/issues/743)
- Fix do not suggest output if there is none [#742](https://github.com/medizininformatik-initiative/torch/issues/742)
- Ensure Unexpandable concept does not shut down torch [#749](https://github.com/medizininformatik-initiative/torch/issues/749)
- Large JSON files cause "create-parameters.sh" to fail [#675](https://github.com/medizininformatik-initiative/torch/issues/675)

## [v1.0.0-alpha.16] - 2026-02-16

### Fixed

- Fix slice with coding not resolved correctly [#737](https://github.com/medizininformatik-initiative/torch/pull/737)

## [v1.0.0-alpha.15] - 2026-02-11

### Fixed

- Fix Concurrency Issue In Batch Bundle Query Calls [#734](https://github.com/medizininformatik-initiative/torch/pull/734)

## [v1.0.0-alpha.14] - 2026-02-09

### Added

- Add FAQ and Error Numbers for Lookup [#594](https://github.com/medizininformatik-initiative/torch/issues/594)
- Implement Job Manager [#659](https://github.com/medizininformatik-initiative/torch/issues/659)

### Changed

- Update Ontology To 3.9.5 [#717](https://github.com/medizininformatik-initiative/torch/issues/717)
- Use Fhir Search instead of Code Filter [#296](https://github.com/medizininformatik-initiative/torch/issues/296)
- Improve Async $evaluate-measure Call [#691](https://github.com/medizininformatik-initiative/torch/issues/691)
- Improve Sync Retry Spec [#715](https://github.com/medizininformatik-initiative/torch/issues/715)

### Fixed

- Fix NPE in collectReferences [#726](https://github.com/medizininformatik-initiative/torch/issues/726)
- Fix NPE in DateTimeReading [#696](https://github.com/medizininformatik-initiative/torch/issues/696)
- Fix Torch Not Retrying On Prematurely Closed [#701](https://github.com/medizininformatik-initiative/torch/issues/701)
- Large JSON files cause "create-parameters.sh" to fail [#675](https://github.com/medizininformatik-initiative/torch/issues/675)

## [v1.0.0-alpha.13] - 2026-01-09

### Added

- Add metrics [#569](https://github.com/medizininformatik-initiative/torch/pull/569)

### Changed

- Improve Output File Documentation [#686](https://github.com/medizininformatik-initiative/torch/pull/686)

### Fixed

- Fix Unclear Message When Sliced Element Not Found in Defintion [#548](https://github.com/medizininformatik-initiative/torch/pull/619)
- Fix Trailing Slashes Handling in FHIR Server URL [#618](https://github.com/medizininformatik-initiative/torch/pull/620)
- Fix ResultFileManager Not Initialising Output Directory Not Critical Error [#642](https://github.com/medizininformatik-initiative/torch/pull/642)
- Abort Extraction on 429 Response [#272](https://github.com/medizininformatik-initiative/torch/pull/272)
- Fix unsupported FHIR time types in consent check [#645](https://github.com/medizininformatik-initiative/torch/pull/645)
- Set required recorded field on Provenance resource [#662](https://github.com/medizininformatik-initiative/torch/pull/662)
- Fix Missing Default For Base Url [#673](https://github.com/medizininformatik-initiative/torch/pull/673)
- Fix Resource Cache Not Filtered After Reference Handling [#678](https://github.com/medizininformatik-initiative/torch/pull/678)
- Fix NPE in Date Parsing Crashes Consent Extraction [#679](https://github.com/medizininformatik-initiative/torch/pull/679)

## [v1.0.0-alpha.12] - 2025-11-12

### Added

- Support nested Lists [#589](https://github.com/medizininformatik-initiative/torch/pull/589)
- Handle single consents [#478](https://github.com/medizininformatik-initiative/torch/pull/478)
- Add information about attributeGroup to resources [#525](https://github.com/medizininformatik-initiative/torch/pull/525)
- Support backbone reference resolve [#511](https://github.com/medizininformatik-initiative/torch/pull/511)

## [v1.0.0-alpha.11] - 2025-10-06

### Added

- Implement Conflict Handling in Consent [#513](https://github.com/medizininformatik-initiative/torch/pull/513)

### Fixed

- Do not write empty ndjson [#528](https://github.com/medizininformatik-initiative/torch/pull/528)
- Increase WebFlux Buffer Size [#514](https://github.com/medizininformatik-initiative/torch/pull/514)
- Fix Literal Quotes in Env Vars [#504](https://github.com/medizininformatik-initiative/torch/pull/504)

## [v1.0.0-alpha.10] - 2025-09-05

### Changed

- Update Shipped Structure Definitions [#481](https://github.com/medizininformatik-initiative/torch/pull/481)

## [v1.0.0-alpha.9] - 2025-09-05

### Added

- Add Security Policy [#471](https://github.com/medizininformatik-initiative/torch/pull/471)

## [v1.0.0-alpha.8] - 2025-08-25

### Added

- Sign Docker images with cosign [#444](https://github.com/medizininformatik-initiative/torch/pull/444)
- Add Permit Type and Consent Status in Consent
  Calculation [#408](https://github.com/medizininformatik-initiative/torch/pull/408)

### Fixed

- Fix NullPointer Exception oauth if no params provided and set default to no
  params [#423](https://github.com/medizininformatik-initiative/torch/pull/423)
- Fix Torch does not provide Base URL in Status
  Response [#436](https://github.com/medizininformatik-initiative/torch/pull/436)

## [v1.0.0-alpha.7] - 2025-08-04

### Added

- Transfer script to FHIR DUP Server [#394](https://github.com/medizininformatik-initiative/torch/pull/394)

### Fixed

- Fix Bundle PUT URL Not Set To Relative URL [#392](https://github.com/medizininformatik-initiative/torch/pull/392)
- Bug Fix ProfileMustHaveChecker Does Not Strip
  Versions [#397](https://github.com/medizininformatik-initiative/torch/pull/397)

## [v1.0.0-alpha.6] - 2025-07-23

### Added

- Multi FHIR Profile Handling in Redaction [#361](https://github.com/medizininformatik-initiative/torch/pull/361)
- Redact Primitive Extensions [#336](https://github.com/medizininformatik-initiative/torch/pull/336)
- Added Redaction Handling Fallback for Unknown
  Elements [#356](https://github.com/medizininformatik-initiative/torch/pull/356)

### Changed

- Precalculation of compiled StructureDefinition [#337](https://github.com/medizininformatik-initiative/torch/pull/337)
- CI: Split Build And Test phases For Better
  Parallelization [#349](https://github.com/medizininformatik-initiative/torch/pull/349)
- CI: Cancel PR Workflows on Update [351](https://github.com/medizininformatik-initiative/torch/pull/351)

### Fixed

- Disable Oauth when no params provided [#335](https://github.com/medizininformatik-initiative/torch/pull/335)
- Bundle URL [#345](https://github.com/medizininformatik-initiative/torch/pull/345)
- Missing :below Modifier In Profile Search [#340](https://github.com/medizininformatik-initiative/torch/pull/340)

## [v1.0.0-alpha.5] - 2025-06-19

### Added

- Performance integration tests
- Extract only reference String from references

### Changed

- Ontology Update to v.3.8.0
- Performance Improvements in Reference Resolve and Redaction
- Improved Env Vars
- CI move from Dependabot to Renovate

### Fixed

- Encounter Update in Consent Handling

### Removed

- Multi FHIR Profile Handling in Redaction

## [v1.0.0-test1] - 2024-04-23

### Added

- Rework of Batching with async writing operation to File
- Reference Resolve with Automatic Patient Group Linking
- Fetching resources by reference
- Support of core resources
- Filter Operation on Resources
- Validation of CRTDL

### Fixed

- Diverse Bug Fixes in extraction process and reactive chain

### Removed

- Dummy Patient and Encounter

## [v1.0.0-alpha.3] - 2024-11-15

### Added

- Update cql aliases

## [v1.0.0-alpha.2] - 2024-11-14

### Added

- Removing of Unknown Slices and Profiles

### Fixed

- Diverse Bug Fixes in extraction process and reactive chain
- Fixed Search Params in Queries

## [v1.0.0-alpha.1] - 2024-10-21

### Added

- Open Id Connect Authentication
- Filter Resources by Consent selected in CCDL
- Expand concept code filter
- CQL cohort execution
- Ontology integration

## [v1.0.0-alpha] - 2024-09-19

### Added

- **FHIR Server and Flare Server Integration**: Implemented interaction with a local FHIR server and Flare Server to
  extract patient resources using CRTDL and CDS profiles.
- **CRTDL Support**: Added support for parsing the Clinical Resource Transfer Definition Language (CRTDL) in JSON
  format, allowing specification of attributes and filters.
- **$Extract-Data Endpoint**: Introduced the `$extract-data` operation, allowing bulk data extraction via FHIR
  Parameters resources.
- **Async Bulk Pattern**: Implemented the async bulk pattern with a kick-off request and polling location for data
  extraction results.
- **Batch Processing**: Implemented NDJSON format for batched transformation results, including links to the generated
  data bundles.
- **Multi FHIR Profile Handling**: Added the ability to handle multiple FHIR profiles per resource, selecting the first
  known profile greedily.
- **Resource Redaction and Copying**: Introduced basic functionality for redacting and copying patient resources.
