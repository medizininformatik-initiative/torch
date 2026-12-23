# Configuration

Torch is configured using environment variables that control its behavior and integration with a FHIR server. This allows
for flexible deployment and customization based on the specific requirements of your environment.

## Configuration Overview

This document provides an overview of the environment variables used to configure TORCH, including their default values
and descriptions.
These variables can be set in the application.yml file during development or as system environment variables when running the application.

When running TORCH as a container, it is recommended to set these variables or pass them as environment variables during container startup.
## Backend

### Environment Variables

#### `SERVER_PORT` <Badge type="warning" text="Since 1.0.0-alpha"/>

The port on which TORCH server listens for incoming connections.
If running a container it is the port inside the container.

**Default:** `8080`

#### `TORCH_BASE_URL` <Badge type="warning" text="Since 1.0.0-alpha"/>

Base server URL before any proxy, used for accessing TORCH directly.

**Default:** – `http://localhost:8080`


---

#### `TORCH_PROFILE_DIR` <Badge type="warning" text="Since 1.0.0-alpha"/>

The directory path where profile definitions are stored.

**Default:** `structureDefinitions`

---

#### `TORCH_MAPPING_CONSENT` <Badge type="warning" text="Since 1.0.0-alpha.19"/> <Badge type="danger" text="Removed"/>

> **Removed:**
> Combined consents are no longer supported. Previously, this file was used to map combined consent keys (e.g.
`yes-yes-yes-yes`) to their individual MII provision codes. Callers must now provide individual MII consent codes directly in the CRTDL.

**Default:** `mappings/consent-mappings_fhir.json`

---

#### `TORCH_MAPPING_TYPE_TO_CONSENT` <Badge type="warning" text="Since 1.0.0-alpha"/>

File that maps FHIR Resource Types to their associated time fields used to check consent validity.

**Default:** `mappings/type_to_consent.json`

---

#### `TORCH_FHIR_USER` <Badge type="warning" text="Since 1.0.0-alpha"/>

The username used for authentication with the FHIR server.

**Default:** – (none)

---

#### `TORCH_FHIR_PASSWORD` <Badge type="warning" text="Since 1.0.0-alpha"/>

The password used for authentication with the FHIR server.

**Default:** – (none)

---

#### `TORCH_FHIR_OAUTH_ISSUER_URI` <Badge type="warning" text="Since 1.0.0-alpha"/>

The URI of the OAuth issuer used for OAuth authentication.

**Default:** – (none)

---

#### `TORCH_FHIR_OAUTH_CLIENT_ID` <Badge type="warning" text="Since 1.0.0-alpha"/>

Client ID used for OAuth authentication.

**Default:** – (none)

---

#### `TORCH_FHIR_OAUTH_CLIENT_SECRET` <Badge type="warning" text="Since 1.0.0-alpha"/>

Client secret used for OAuth authentication.

**Default:** – (none)

---

#### `TORCH_FHIR_URL` <Badge type="warning" text="Since 1.0.0-alpha"/>

Base URL of the FHIR server that TORCH connects to.

**Default:** – (none)

---

#### `TORCH_FHIR_MAX_CONNECTIONS` <Badge type="warning" text="Since 1.0.0-alpha"/>

Maximum number of concurrent connections allowed to the FHIR server. Must be at least `TORCH_MAXCONCURRENCY + 1`.

**Default:** `5`

---

#### `TORCH_FHIR_MAX_IDLE_TIME_SECONDS` <Badge type="warning" text="Since 1.0.0-beta.7"/>

Maximum time a pooled connection to the FHIR server may sit idle before it is evicted instead of reused. Keep this below the idle/keepalive timeout of any reverse proxy in front of the FHIR server to avoid `PrematureCloseException` from reusing a connection the proxy has already closed.

**Default:** `30`

---

#### `TORCH_FHIR_PAGE_COUNT` <Badge type="warning" text="Since 1.0.0-alpha"/>

Number of entries per page in FHIR search responses.

**Default:** `500`

---

#### `TORCH_FHIR_DISABLE_ASYNC` <Badge type="warning" text="Since 1.0.0-alpha"/>

Set to `true` to disable the use of the Asynchronous Interaction Request Pattern for FHIR operations.

**Default:** `false`

---

#### `TORCH_FLARE_URL` <Badge type="warning" text="Since 1.0.0-alpha"/>

Base URL of the FLARE server used in the pipeline.

**Default:** – (none)

---

#### `TORCH_FLARE_MAX_IDLE_TIME_SECONDS` <Badge type="warning" text="Since 1.0.0-beta.7"/>

Maximum time a pooled connection to the FLARE server may sit idle before it is evicted instead of reused. Keep this below the idle/keepalive timeout of any reverse proxy in front of the FLARE server to avoid `PrematureCloseException` from reusing a connection the proxy has already closed.

**Default:** `30`

---

#### `TORCH_RESULTS_DIR` <Badge type="warning" text="Since 1.0.0-alpha"/>

Directory path where results are stored.

**Default:** `output/`

---

#### `TORCH_RESULTS_PERSISTENCE` <Badge type="danger" text="Removed iSince 1.0.0-alpha.19"/>

This setting is no longer supported and will be ignored.

Use TASK API instead to delete jobs.

---

#### `TORCH_GC_JOB_DELETION_DELAY_MS` <Badge type="warning" text="Since 1.0.0-alpha.20"/>

Delay in milliseconds between two runs of the cleanup that removes the result directories of deleted jobs. A
deleted job's files are normally removed right after the `DELETE` request; this cleanup retries removals that
failed and runs once at startup. Each run reads the `job.json` of every job in `TORCH_RESULTS_DIR`.

**Default:** `300000` (5 minutes; was `86400000` before 1.1.2)

---

#### `TORCH_BATCHSIZE` <Badge type="warning" text="Since 1.0.0-alpha"/>

Size of data batches processed at once.

**Default:** `500`

---

#### `TORCH_MAXCONCURRENCY` <Badge type="warning" text="Since 1.0.0-alpha"/>

Maximum level of concurrency for data processing operations.

**Default:** `4`

---

#### `TORCH_MAPPINGS_FILE` <Badge type="warning" text="Since 1.0.0-alpha"/>

Path to the file containing ontology mappings defined using Clinical Quality Language (CQL).

**Default:** `ontology/mapping_cql.json`

---

#### `TORCH_BUFFERSIZE` <Badge type="warning" text="Since 1.0.0-alpha"/>

Size (in MB) of the buffer used by the web client interacting with the FHIR server.

**Default:** `100`

---

#### `TORCH_CONCEPT_TREE_FILE` <Badge type="warning" text="Since 1.0.0-alpha"/>

File containing the concept tree mapping used for resource classification.

**Default:** `ontology/mapping_tree.json`

---

#### `TORCH_DSE_MAPPING_TREE_FILE` <Badge type="warning" text="Since 1.0.0-alpha"/>

File containing the concept tree mapping specifically for DSE (Data Set Extensions).

**Default:** `ontology/dse_mapping_tree.json`

---

#### `TORCH_USE_CQL` <Badge type="warning" text="Since 1.0.0-alpha"/>

Flag indicating whether to enable Clinical Quality Language (CQL) for processing.

**Default:** `true`

---

#### `TORCH_ENABLE_ENCOUNTER_SHIFT` <Badge type="warning" text="Since 1.0.1"/>

Flag indicating whether data-period consent provisions are shifted to the start of an earlier overlapping
Encounter (see [Encounter Adjustment](./implementation/consent.md#encounter-adjustment)). When disabled, consent
provisions are used as fetched and no Encounter search is performed.

**Default:** `true`

---

#### `TORCH_ENCOUNTER_SHIFT_MAX_DAYS` <Badge type="warning" text="Since 1.0.3"/>

Maximum number of days the encounter shift may move a data-period consent provision start back. If the earliest
overlapping inpatient Encounter starts further back than this, the provision is not shifted at all (see
[Encounter Adjustment](./implementation/consent.md#encounter-adjustment)). Guards against long-running or
mis-modelled Encounters.

**Default:** `7`

---

#### `TORCH_RESOURCE_STORAGE` <Badge type="warning" text="Experimental"/>

How loaded resources are held in memory between loading and the final copy and redaction of a batch.
`live` keeps them as parsed objects. `bytes` keeps them as JSON and needs less memory, but parses each resource
again before it is copied and redacted. `compressed` additionally compresses the JSON: it needs the least memory and
the most CPU. The setting does not change the extracted data.

**Default:** `live`

---

#### `TORCH_INCLUSIONCONSENTCHECK_ENABLED` <Badge type="warning" text="Experimental"/>

Flag indicating whether patients are removed from a batch when none of the resources fulfilling an inclusion
criterion group of the cohort definition lies inside their consent window. The criteria are translated into FHIR
search queries the same way FLARE does, using `TORCH_INCLUSIONCONSENTCHECK_FHIRMAPPINGSFILE` and
`TORCH_CONCEPT_TREE_FILE`. Per patient, one batch bundle counts the matches of each query inside each consent
period, using the search parameter of `TORCH_INCLUSIONCONSENTCHECK_CONSENTSEARCHPARAMSFILE`; up to `TORCH_INCLUSIONCONSENTCHECK_CONCURRENCY`
of these bundles run in parallel per batch. Exclusion criteria are not checked. OR-groups of consent criteria only are
not checked, and OR-groups that mix consent and clinical criteria are rejected on submission; see [Inclusion Criteria Check](./implementation/consent.md#inclusion-criteria-check) for the rules and
examples. For criteria with reference
attribute filters (e.g. a Procedure with a reason Condition), only the referencing resource has to lie inside the
consent window, since its consent covers its references. Only applies when the cohort
definition contains consent codes, the request gives no patient ids (which bypass the cohort selection) and `DISABLE_CONSENT_CALCULATION` is not set (then the check is inactive and its
mapping is not loaded); batches in which no patient remains are skipped with a warning; such CRTDLs are rejected on submission if an inclusion criterion cannot be
translated, queries a resource type missing from `TORCH_MAPPING_TYPE_TO_CONSENT` or expands into more than 1000 FHIR
searches (one per descendant code of the selected concepts). They are also rejected if a translated query, restricted to the patient
and the consent period, uses a search parameter that the FHIR server's CapabilityStatement does not declare, provided TORCH has fetched it within
`TORCH_INCLUSIONCONSENTCHECK_CAPABILITYSTATEMENTREFRESH`, which happens with the first batch checked; otherwise, only
the batches fail. The criteria are translated once per job, when the job is
created, and stored as `inclusion-queries.json` in the job directory. All batches use this translation, also after a
restart, even if the ontology has changed in between.

The FHIR server compares the dates itself, which differs from the extraction's consent filter in two ways:

* Dates are compared as UTC days, so a resource timestamped within its UTC offset of a consent boundary may be judged
  differently (e.g. `2022-01-01T00:00+01:00` lies on 2021-12-31).
* Dates with only year or month precision count as consented if the consent covers the whole year or month, while
  the extraction ignores them. A patient may therefore be kept although the extraction drops the resource that
  fulfils the criterion.
* For a consent period without end (`9999-12-31`), resource periods without end count as consented if they start
  inside the consent period, while the extraction ignores them. Here, too, a patient may be kept although the
  extraction drops the resource that fulfils the criterion.

**Default:** `false`

---

#### `TORCH_INCLUSIONCONSENTCHECK_FHIRMAPPINGSFILE` <Badge type="warning" text="Experimental"/>

Path to the ontology file mapping cohort criteria to FHIR search parameters (FLARE's mapping). It is only loaded at
startup if `TORCH_INCLUSIONCONSENTCHECK_ENABLED` is set and needs several hundred megabytes of heap.

**Default:** `ontology/mapping_fhir.json`

---

#### `TORCH_INCLUSIONCONSENTCHECK_CONSENTSEARCHPARAMSFILE` <Badge type="warning" text="Experimental"/>

File that maps each resource type with a date field in `TORCH_MAPPING_TYPE_TO_CONSENT` to the FHIR search parameter
that searches this date field. The FHIR server uses it to count the resources of an inclusion criterion inside the
consent window.

```json
{
  "Condition": "recorded-date",
  "Observation": "date"
}
```

It is only loaded at startup if `TORCH_INCLUSIONCONSENTCHECK_ENABLED` is set. TORCH fails to start if a resource type
with a date field in `TORCH_MAPPING_TYPE_TO_CONSENT` has no search parameter, or a resource type without date field
has one.

**Default:** `mappings/type_to_consent_search_param.json`

---

#### `TORCH_INCLUSIONCONSENTCHECK_CONCURRENCY` <Badge type="warning" text="Experimental"/>

Number of patients per batch whose inclusion criteria are counted in parallel, each with one batch bundle. Blaze
processes the entries of a batch bundle sequentially, so parallel bundles speed up the check. Since up to
`TORCH_MAXCONCURRENCY` batches run at the same time, `TORCH_FHIR_MAX_CONNECTIONS` must be at least
`TORCH_MAXCONCURRENCY × TORCH_INCLUSIONCONSENTCHECK_CONCURRENCY + 1`.

**Default:** `1`

---

#### `TORCH_INCLUSIONCONSENTCHECK_CAPABILITYSTATEMENTREFRESH` <Badge type="warning" text="Experimental"/>

How long the FHIR server's CapabilityStatement is reused before it is fetched again, as an ISO-8601 duration. TORCH
uses it to check that the FHIR server supports the search parameters of the translated queries. Blaze ignores unknown
search parameters, which would count every patient as matching. If a refresh fails or the response has no body, TORCH logs
`INCLUSION_CONSENT_CHECKER_01`, keeps using the last fetched CapabilityStatement and tries again with the next batch.
Once the last fetched CapabilityStatement is twice this duration old, a failed refresh fails the batch instead.
Must be positive.

**Default:** `PT24H`

---

---

#### `TORCH_OUTPUT_FILE_SERVER_URL` <Badge type="warning" text="Since 1.0.0-alpha"/>

URL used to access the result files in `TORCH_RESULTS_DIR` via a proxy or file server.
Must include an explicit scheme (`http://` or `https://`). TORCH will fail at startup if the scheme is missing.

**Default:** `http://localhost:8080/output`

---

#### `TORCH_JVM_METRICS_LOGGER_INTERVAL` <Badge type="warning" text="Since 1.0.0"/>

The interval at which JVM heap, non-heap, and GC metrics are logged at `DEBUG` level when heap usage is
below `TORCH_JVM_METRICS_LOGGER_WARN_THRESHOLD`. Must be an ISO-8601 duration string.
Note that the `DEBUG` line is only visible when `LOG_LEVEL_DE_MEDIZININFORMATIKINITIATIVE_TORCH` is set to `debug` or lower.

**Default:** `PT5M`

---

#### `TORCH_JVM_METRICS_LOGGER_WARN_FACTOR` <Badge type="warning" text="Since 1.0.0"/>

How many times more frequently metrics are logged at `WARN` level compared to `TORCH_JVM_METRICS_LOGGER_INTERVAL`
when heap usage is at or above `TORCH_JVM_METRICS_LOGGER_WARN_THRESHOLD`. Must be a positive integer.

**Default:** `5`

---

#### `TORCH_JVM_METRICS_LOGGER_WARN_THRESHOLD` <Badge type="warning" text="Since 1.0.0"/>

The heap usage percentage (1-99) at or above which metrics are logged at `WARN` level and at the shorter warn interval.

**Default:** `80`

---

#### `LOG_LEVEL_DE_MEDIZININFORMATIKINITIATIVE_TORCH` <Badge type="warning" text="Since 1.0.0-alpha"/>

Logging level for core TORCH functionality (`error`/ `warn`/ `info`/ `debug`/ `trace`).

**Default:** `info`

---

#### `LOG_LEVEL_CA_UHN_FHIR` <Badge type="warning" text="Since 1.0.0-alpha"/>

Logging level for the HAPI FHIR library (`error`/ `warn`/ `info`/ `debug`/ `trace`, `fatal`, `off`).

**Default:** `error`

---

#### `SPRING_PROFILES_ACTIVE` <Badge type="warning" text="Since 1.0.0-alpha"/>

Active Spring profile used to configure the application context (only needed for development).

**Default:** `active`

---

#### `SPRING_CODEC_MAX_IN_MEMORY_SIZE` <Badge type="warning" text="Since 1.0.0-alpha"/>

Maximum allowed in-memory size for Spring codecs when processing data.

**Default:** `100MB`

## Monitoring <Badge type="warning" text="Since 1.0.0-alpha.13"/>

Torch exposes a Prometheus-compatible metrics endpoint at `/actuator/prometheus`, on the same port as
the application (`SERVER_PORT`, default `8080`; `8086` in the bundled `docker-compose.yml` stack). It is
backed by the Spring Boot actuator; see the
[Spring documentation](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html) for the
underlying mechanism and available JVM/HTTP metrics. Custom Torch-specific metrics (job/batch timings) may
be added over time.

A minimal Prometheus scrape config:

```yaml
scrape_configs:
- job_name: 'torch'
  metrics_path: '/actuator/prometheus'
  static_configs:
  - targets: [ 'localhost:8086' ]
```

**Note:** the endpoint has no authentication in front of it — restrict access at the network or
infrastructure layer (e.g. bind the port to an internal network only). Never expose it directly on a
public interface.

## Setting up SSL Certificates

Torch supports custom SSL Certificate Authorities (CAs) to connect to services like FHIR Servers or Flare.
At startup the container entrypoint chooses one of three modes, evaluated in order:

1. **Pre-configured truststore** — set `TRUSTSTORE_FILE` to the path of an existing `.jks` or `.p12` truststore mounted into the container. Torch starts immediately with that truststore; no certificate import is performed.
2. **PEM certificates** — mount one or more `*.pem` CA files into `/app/certs`. Torch builds a temporary Java truststore from those files and starts with it enabled.
3. **Default JVM truststore** — if neither of the above is configured, Torch uses the default JVM truststore.

### Environment Variables

#### `TRUSTSTORE_FILE` <Badge type="warning" text="Since 4.0.6"/>

Path to an existing Java truststore file (`.jks` or `.p12`) inside the container.
When set, Torch skips the PEM import step and uses this truststore directly.

**Default:** – (none)

---

#### `TRUSTSTORE_PASS` <Badge type="warning" text="Since 1.0.0-alpha"/>

Password for the truststore — used both when Torch builds a truststore from PEM files and when it opens a pre-configured truststore supplied via `TRUSTSTORE_FILE`.

**Default:** `changeit`

---

#### `KEY_PASS` <Badge type="warning" text="Since 1.0.0-alpha"/>

Key password used when generating the intermediate key pair during the PEM-to-truststore conversion.
Not relevant when `TRUSTSTORE_FILE` is set.

**Default:** `changeit`

---

### Docker Compose examples

**Using a pre-configured truststore:**

```yaml
services:
  torch:
    image: ghcr.io/medizininformatik-initiative/torch:latest
    environment:
      TRUSTSTORE_FILE: /app/truststore/my-truststore.jks
      TRUSTSTORE_PASS: changeit
    volumes:
      - torch-data-store:/app/output
      - ./my-truststore.jks:/app/truststore/my-truststore.jks:ro
```

**Using PEM certificates (previous behaviour, unchanged):**

```yaml
services:
  torch:
    image: ghcr.io/medizininformatik-initiative/torch:latest
    volumes:
      - torch-data-store:/app/output
      - ./certs:/app/certs    # Optional: custom CA certificates (*.pem)
```

All `*.pem` files placed in `./certs` will be picked up automatically at container startup.

See the container [entrypoint script](https://github.com/medizininformatik-initiative/torch/blob/main/docker-entrypoint.sh) for implementation details.

[5]: https://www.hl7.org/fhir/http.html#async "FHIR Asynchronous Interaction Request Pattern"
