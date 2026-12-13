package de.medizininformatikinitiative.torch.service;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.DataFormatException;
import de.medizininformatikinitiative.torch.exceptions.DataStoreException;
import de.medizininformatikinitiative.torch.jobhandling.failure.RetryabilityUtil;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.fhir.Query;
import de.medizininformatikinitiative.torch.util.TimeUtils;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.CapabilityStatement;
import org.hl7.fhir.r4.model.MeasureReport;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Resource;
import org.hl7.fhir.r4.model.ResourceType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import reactor.util.retry.RetryBackoffSpec;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static de.medizininformatikinitiative.torch.model.fhir.QueryParams.stringValue;
import static java.util.Objects.requireNonNull;
import static org.springframework.http.HttpStatus.ACCEPTED;
import static org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED;

@Component
public class DataStore {

    private static final Logger logger = LoggerFactory.getLogger(DataStore.class);

    /**
     * 6 attempts at exponential delays ~63 seconds.
     * 600 should yield around 5hrs.
     */
    private static final RetryBackoffSpec ASYNC_POLL_SPEC = Retry.backoff(600, Duration.ofSeconds(1))
            .maxBackoff(Duration.ofSeconds(30))
            .filter(AsyncRetryException.class::isInstance);
    /**
     * Retries:
     * - HTTP status based (5xx, 404, 429) via WebClientResponseException
     * - Transport problems like "prematurely closed connection" via WebClientRequestException causes
     * Does try for ~1h max at max 5min intervals (9 calls around 8min, then capped at 5min each)
     */
    private static final int MAX_RETRY_ATTEMPTS = 20;
    private static final RetryBackoffSpec RETRY_SPEC = Retry.backoff(MAX_RETRY_ATTEMPTS, Duration.ofSeconds(1))
            .maxBackoff(Duration.ofMinutes(5))
            .filter(RetryabilityUtil::isRetryable)
            .doBeforeRetry(rs -> logger.warn(
                    "Retrying DataStore call (attempt {} of {}) due to: {}",
                    rs.totalRetries() + 1,
                    MAX_RETRY_ATTEMPTS,
                    RetryabilityUtil.rootCauseMessage(rs.failure())
            ));
    /**
     * Search page links expire on the server (e.g. Blaze PAGE_STORE_EXPIRE or a Blaze restart) and then answer 404.
     * The page request is retried briefly; if it stays 404, the whole query is restarted to obtain fresh page links.
     */
    private static final int MAX_PAGE_NOT_FOUND_RETRIES = 2;
    private static final RetryBackoffSpec PAGE_NOT_FOUND_RETRY_SPEC = Retry.fixedDelay(MAX_PAGE_NOT_FOUND_RETRIES, Duration.ofSeconds(1))
            .filter(WebClientResponseException.NotFound.class::isInstance)
            .onRetryExhaustedThrow((spec, rs) -> rs.failure());
    private static final int MAX_SEARCH_RESTARTS = 3;
    public static final String APPLICATION_FHIR_JSON = "application/fhir+json";
    public static final String CONTENT_TYPE = "Content-Type";

    private final WebClient client;
    private final FhirContext fhirContext;
    private final int pageCount;
    private final Consumer<HttpHeaders> preferHeaderSetter;

    @Autowired
    public DataStore(@Qualifier("fhirClient") WebClient client, FhirContext fhirContext,
                     @Value("${torch.fhir.page.count}") int pageCount,
                     @Value("${torch.fhir.disable.async}") boolean disableAsync) {

        logger.info("Init DataStore with pageCount = {}, disableAsync = {}", pageCount, disableAsync);
        this.client = requireNonNull(client);
        this.fhirContext = requireNonNull(fhirContext);
        this.pageCount = pageCount;
        preferHeaderSetter = disableAsync ? headers -> {
        } : headers -> headers.add("Prefer", "respond-async,return=representation");
    }

    private static Exception handleAcceptedResponse(ClientResponse response) {
        List<String> locations = response.headers().header("Content-Location");
        return locations.isEmpty() ? new MissingContentLocationException() : new AsyncException(locations.getFirst());
    }

    /**
     * Used for logging as logging all resource-IDs would bloat the log.
     *
     * @param query the query string to remove the IDs from
     * @return the same query but without the resource-IDs ({@code _id=<RESOURCE-IDs>} as placeholder)
     */
    private String removeIDsFromQuery(String query) {
        var splits = query.split("\\?");
        if (splits.length > 1) {
            var paramSplits = splits[1].split("&");
            for (int i = 0; i < paramSplits.length; i++) {
                if (paramSplits[i].contains("_id")) {
                    paramSplits[i] = "_id=<RESOURCE-IDs>";
                }
            }
            splits[1] = String.join("&", paramSplits);
        }

        return String.join("?", splits);
    }

    public Mono<List<Resource>> executeBundle(Bundle bundle) {
        var start = System.nanoTime();
        var queries = bundle.getEntry().stream().map(e -> removeIDsFromQuery(e.getRequest().getUrl())).toList();
        logger.debug("Executing queries for referenced resources: {}", queries);
        return client.post()
                .uri("") // Target endpoint already set up in WebClient
                .header(HttpHeaders.CONTENT_TYPE, APPLICATION_FHIR_JSON)
                .bodyValue(fhirContext.newJsonParser().encodeResourceToString(bundle))
                .retrieve()
                .bodyToMono(String.class)
                .retryWhen(RETRY_SPEC)
                .publishOn(Schedulers.boundedElastic())
                .map(body -> fhirContext.newJsonParser().parseResource(Bundle.class, body))
                .map(this::extractResourcesFromBundle)
                .defaultIfEmpty(List.of())
                .doOnNext(resources ->
                        logger.trace(
                                "Finished reference batch bundle in {} seconds fetching {} resources successfully.",
                                "%.1f".formatted(TimeUtils.durationSecondsSince(start)),
                                resources.size()
                        ))
                .flatMap(resources -> resources.isEmpty() ? Mono.empty() : Mono.just(resources))
                .doOnError(e -> logger.error(
                        "DATASTORE_05 Error while executing batch bundle query: {}", e.getMessage()));
    }


    /**
     * Counts the matches of each query in a single batch bundle.
     *
     * <p>Unlike plain searches, the entries of a batch bundle are not checked strictly by Blaze: unknown search
     * params are silently ignored. Callers have to make sure the server supports every param, e.g. via
     * {@link #capabilityStatement()}.
     *
     * <p>The bundle is sent again, like a failed request, if the request or an entry fails with a retryable status.
     *
     * @param queries the queries to count, without {@code _summary}
     * @return the number of matches of each query, in the order of {@code queries}, or an error if the request or
     * any entry fails
     */
    public Mono<List<Integer>> countBatch(List<Query> queries) {
        if (queries.isEmpty()) {
            return Mono.just(List.of());
        }
        var bundle = new Bundle().setType(Bundle.BundleType.BATCH);
        queries.forEach(query -> bundle.addEntry().getRequest()
                .setMethod(Bundle.HTTPVerb.GET)
                .setUrl(Query.of(query.type(), query.params().appendParam("_summary", stringValue("count"))).encodedUrl()));
        return client.post()
                .uri("")
                .header(HttpHeaders.CONTENT_TYPE, APPLICATION_FHIR_JSON)
                .bodyValue(fhirContext.newJsonParser().encodeResourceToString(bundle))
                .retrieve()
                .bodyToMono(String.class)
                .switchIfEmpty(Mono.error(() -> new DataStoreException("Count batch bundle response has no body")))
                .flatMap(body -> {
                    try {
                        return Mono.just(totals(fhirContext.newJsonParser().parseResource(Bundle.class, body), queries.size()));
                    } catch (DataStoreException e) {
                        return Mono.error(e);
                    }
                })
                .retryWhen(RETRY_SPEC)
                .doOnError(e -> logger.error("DATASTORE_12 Error while executing count batch bundle: {}", e.getMessage()));
    }

    /**
     * @param response   the batch-response bundle of a count batch bundle
     * @param queryCount the number of counted queries
     * @return the total of each entry, in entry order
     * @throws DataStoreException          if the entry count differs from {@code queryCount} or an entry has failed
     *                                     permanently or has no total
     * @throws WebClientResponseException if an entry has failed with a {@linkplain RetryabilityUtil#shouldRetry
     *                                     retryable} status, so that the bundle is retried like a failed request
     */
    private static List<Integer> totals(Bundle response, int queryCount) throws DataStoreException {
        if (response.getEntry().size() != queryCount) {
            throw new DataStoreException("Count batch bundle response has %d entries for %d queries"
                    .formatted(response.getEntry().size(), queryCount));
        }
        var totals = new ArrayList<Integer>();
        for (Bundle.BundleEntryComponent entry : response.getEntry()) {
            retryableStatus(entry.getResponse().getStatus()).ifPresent(status -> {
                throw WebClientResponseException.create(status, "Count batch bundle entry failed with status "
                        + entry.getResponse().getStatus(), null, null, null);
            });
            if (!entry.getResponse().hasStatus() || !entry.getResponse().getStatus().startsWith("2") || !(entry.getResource() instanceof Bundle result)
                    || !result.hasTotal()) {
                throw new DataStoreException("Count batch bundle entry failed with status " + entry.getResponse().getStatus());
            }
            totals.add(result.getTotal());
        }
        return totals;
    }

    /**
     * @param status the status of a batch-response entry, like {@code 503 Service Unavailable}, or {@code null}
     * @return the status code, if it is one that {@link RetryabilityUtil#shouldRetry} retries
     */
    private static Optional<Integer> retryableStatus(String status) {
        if (status == null) {
            return Optional.empty();
        }
        try {
            var statusCode = HttpStatusCode.valueOf(Integer.parseInt(status.split(" ", 2)[0]));
            return RetryabilityUtil.shouldRetry(statusCode) ? Optional.of(statusCode.value()) : Optional.empty();
        } catch (IllegalArgumentException e) {
            // not a number (NumberFormatException) or not a 3-digit status code; fails as a permanent entry error
            return Optional.empty();
        }
    }

    /**
     * @return the CapabilityStatement of the FHIR server, or an error if the response has no body
     */
    public Mono<CapabilityStatement> capabilityStatement() {
        return client.get()
                .uri("/metadata")
                .retrieve()
                .bodyToMono(String.class)
                .switchIfEmpty(Mono.error(() -> new DataStoreException("CapabilityStatement response has no body")))
                .retryWhen(RETRY_SPEC)
                .map(body -> fhirContext.newJsonParser().parseResource(CapabilityStatement.class, body));
    }

    private List<Resource> extractResourcesFromBundle(Bundle bundle) {
        return bundle.getEntry().stream()
                .map(Bundle.BundleEntryComponent::getResource)
                .flatMap(resource -> {
                    if (resource instanceof Bundle nestedBundle) {
                        return nestedBundle.getEntry().stream()
                                .map(Bundle.BundleEntryComponent::getResource);
                    } else {
                        logger.warn("Found unexpected resource type {} in batch-response",
                                resource.getClass().getSimpleName());
                        return Stream.empty();
                    }
                })
                .toList();
    }


    /**
     * Executes {@code query} and returns all resources found.
     *
     * <p> All bundles that don't correspond to the given {@code resourceType} are ignored
     * and a warning about that event is logged.
     *
     * <p> If a next-page link still answers 404 after {@value #MAX_PAGE_NOT_FOUND_RETRIES} retries, it is considered
     * expired and the query is restarted up to {@value #MAX_SEARCH_RESTARTS} times;
     * resources already emitted before the restart are not emitted again. If the link still expires afterward, the
     * original retryable {@code NotFound} is propagated.
     *
     * @param query        the fhir search query defined by the attribute group
     * @param resourceType the Type of the Bundle entries queried
     * @return the resources found
     */
    public <T extends Resource> Flux<T> search(Query query, Class<T> resourceType) {
        return Flux.defer(() -> {
            var start = System.nanoTime();
            var queryId = UUID.randomUUID();
            var counter = new AtomicInteger();
            Set<String> emittedIds = new HashSet<>();

            return Flux.defer(() -> fetchAllPages(query))
                    .retryWhen(Retry.max(MAX_SEARCH_RESTARTS)
                            .filter(ExpiredPageLinkException.class::isInstance)
                            .doBeforeRetry(rs -> logger.warn(
                                    "Restarting query `{}` (restart {} of {}) due to: {}",
                                    queryId,
                                    rs.totalRetries() + 1,
                                    MAX_SEARCH_RESTARTS,
                                    rs.failure().getMessage()
                            ))
                            .onRetryExhaustedThrow((spec, rs) -> rs.failure().getCause()))
                    .filter(resource -> emittedIds.add(resource.fhirType() + "/" + resource.getIdPart()))
                    .flatMap(resource -> {
                        if (resourceType.isInstance(resource)) {
                            counter.incrementAndGet();
                            return Mono.just(resourceType.cast(resource));
                        }
                        return Mono.empty();
                    })
                    .doOnComplete(() ->
                            logger.debug(
                                    "Finished query `{}` in {} seconds with {} resources.",
                                    queryId,
                                    "%.1f".formatted(TimeUtils.durationSecondsSince(start)),
                                    counter.get()
                            )
                    ).doOnError(e -> logger.error("DATASTORE_02 Error while executing resource query `{}`: {}", query, e.getMessage()));
        });
    }

    private Flux<Resource> fetchAllPages(Query query) {
        return client.post()
                .uri("/" + query.type() + "/_search")
                .header("Prefer", "handling=strict")
                .contentType(APPLICATION_FORM_URLENCODED)
                .bodyValue(query.params()
                        .appendParam("_count", stringValue(Integer.toString(pageCount)))
                        .toString())
                .retrieve()
                .bodyToMono(String.class)
                .retryWhen(RETRY_SPEC) // retry first page
                .publishOn(Schedulers.boundedElastic())
                .map(body -> fhirContext.newJsonParser().parseResource(body))
                .flatMap(resource -> {
                    if (resource instanceof Bundle bundle) {
                        return Mono.just(bundle);
                    }
                    if (resource instanceof OperationOutcome outcome) {
                        logger.error("DATASTORE_01 FHIR server returned OperationOutcome: {}", fhirContext.newJsonParser().encodeResourceToString(outcome));
                        return Mono.error(new DataStoreException(
                                "OperationOutcome returned: " + outcome.getIssue()));
                    }
                    return Mono.error(new DataStoreException(
                            "Unexpected resource type: " + resource.getClass()));
                })
                .expand(bundle ->
                        Optional.ofNullable(bundle.getLink("next"))
                                .map(link -> fetchPage(link.getUrl()))
                                .orElse(Mono.empty())
                )
                .flatMap(bundle ->
                        Flux.fromStream(
                                bundle.getEntry()
                                        .stream()
                                        .map(Bundle.BundleEntryComponent::getResource)
                        )
                );
    }

    private Mono<Bundle> fetchPage(String url) {
        logger.trace("Fetch page {}", url);

        return client.get()
                .uri(url)
                .retrieve()
                .bodyToMono(String.class)
                .retryWhen(PAGE_NOT_FOUND_RETRY_SPEC)
                .onErrorMap(WebClientResponseException.NotFound.class, e -> new ExpiredPageLinkException(url, e))
                .retryWhen(RETRY_SPEC) // retry this page only
                .publishOn(Schedulers.boundedElastic())
                .map(body ->
                        fhirContext.newJsonParser().parseResource(Bundle.class, body)
                );
    }

    public Mono<Void> transact(Bundle bundle) {
        logger.debug("Execute transaction...");
        return client.post()
                .uri("")
                .header(CONTENT_TYPE, APPLICATION_FHIR_JSON)
                .bodyValue(fhirContext.newJsonParser().encodeResourceToString(bundle))
                .retrieve()
                .toEntity(String.class)
                .retryWhen(RETRY_SPEC)
                .doOnError(error -> logger.error("DATASTORE_03 Error occurred executing a transaction: {}", error.getMessage()))
                .flatMap(this::validateTransactionResponse)
                .doOnError(DataStoreException.class, error -> logger.error("DATASTORE_11 Invalid transaction response: {}", error.getMessage()))
                .doOnSuccess(response -> logger.debug("Successfully executed a transaction."))
                .then();
    }

    /**
     * Validates that {@code response} is a FHIR {@code transaction-response} {@link Bundle} with only successful
     * entry statuses.
     *
     * <p> A non-error HTTP status alone does not guarantee the transaction was actually processed by the FHIR
     * server, e.g. an authentication proxy may return HTTP 200 with an unrelated JSON body instead of forwarding
     * the request.
     *
     * <p> Completes with a {@link DataStoreException} if the body isn't a valid {@code transaction-response}
     * {@link Bundle} with only successful entries.
     */
    private Mono<Bundle> validateTransactionResponse(ResponseEntity<String> response) {
        String body = Optional.ofNullable(response.getBody()).orElse("");
        IBaseResource resource;
        try {
            resource = fhirContext.newJsonParser().parseResource(body);
        } catch (DataFormatException e) {
            return Mono.error(new DataStoreException(unexpectedTransactionResponseMessage(response, "response is not a FHIR resource: " + e.getMessage())));
        }

        if (!(resource instanceof Bundle responseBundle) || responseBundle.getType() != Bundle.BundleType.TRANSACTIONRESPONSE) {
            return Mono.error(new DataStoreException(unexpectedTransactionResponseMessage(response, "expected a Bundle of type 'transaction-response'")));
        }

        if (!responseBundle.hasEntry()) {
            return Mono.error(new DataStoreException(unexpectedTransactionResponseMessage(response, "transaction-response Bundle has no entries")));
        }

        var failedEntry = responseBundle.getEntry().stream().filter(entry -> !hasSuccessStatus(entry)).findFirst();
        if (failedEntry.isPresent()) {
            var status = failedEntry.get().hasResponse() ? failedEntry.get().getResponse().getStatus() : "missing";
            return Mono.error(new DataStoreException(unexpectedTransactionResponseMessage(response, "transaction entry failed with status " + status)));
        }

        return Mono.just(responseBundle);
    }

    private static boolean hasSuccessStatus(Bundle.BundleEntryComponent entry) {
        if (!entry.hasResponse() || !entry.getResponse().hasStatus()) {
            return false;
        }
        try {
            int code = Integer.parseInt(entry.getResponse().getStatus().split(" ")[0]);
            return code >= 200 && code < 300;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String unexpectedTransactionResponseMessage(ResponseEntity<String> response, String reason) {
        String contentType = Optional.ofNullable(response.getHeaders().getContentType()).map(Object::toString).orElse("unknown");
        String body = Optional.ofNullable(response.getBody()).orElse("");
        String shortenedBody = body.length() > 500 ? body.substring(0, 500) + "..." : body;
        return "Unexpected transaction response (%s): HTTP status %s, content type %s, body: %s"
                .formatted(reason, response.getStatusCode(), contentType, shortenedBody);
    }

    /**
     * Evaluate a previously transmitted {@code Measure}.
     *
     * <p> In case this {@code DataStore} isn't initialized with {@code disableAsync} set to {@code true},
     *
     * @param params the parameters have to contain at least the {@code measure} parameter
     * @return the result of the {@code Measure} evaluation as {@link MeasureReport}
     */
    public Mono<MeasureReport> evaluateMeasure(Parameters params) {
        var start = System.nanoTime();
        var measureUrn = params.getParameter("measure").getValue().toString();
        logger.info("Evaluate Measure with URN {}...", measureUrn);

        return client.post()
                .uri("/Measure/$evaluate-measure")
                .headers(preferHeaderSetter)
                .header(CONTENT_TYPE, APPLICATION_FHIR_JSON)
                .bodyValue(fhirContext.newJsonParser().encodeResourceToString(params))
                .retrieve()
                .onStatus(status -> status.isSameCodeAs(ACCEPTED), response -> Mono.error(handleAcceptedResponse(response)))
                .bodyToMono(String.class)
                .publishOn(Schedulers.boundedElastic())
                .flatMap(body -> parseResource(MeasureReport.class, body))
                .onErrorResume(AsyncException.class, e -> pollStatus(e.getStatusUrl(), measureUrn, start))
                .doOnSuccess(measureReport -> logger.info("Successfully evaluated Measure with URN {} in {} seconds.",
                        measureUrn, "%.1f".formatted(TimeUtils.durationSecondsSince(start))))
                .doOnError(error -> logger.error("DATASTORE_04 Error occurred while evaluating Measure with URN {}: {}", measureUrn, error.getMessage()));
    }

    private <T extends Resource> Mono<T> parseResource(Class<T> resourceType, String body) {
        try {
            return Mono.just(fhirContext.newJsonParser().parseResource(resourceType, body));
        } catch (DataFormatException e) {
            return Mono.error(e);
        }
    }

    private Mono<MeasureReport> pollStatus(String statusUrl, String measureUrn, long start) {
        return client.get().uri(statusUrl)
                .retrieve()
                .onStatus(status -> status.isSameCodeAs(ACCEPTED) || RetryabilityUtil.shouldRetry(status), response -> {
                    logger.info("Evaluation of measure with URN {} is still in progress for {} seconds.",
                            measureUrn, "%.1f".formatted(TimeUtils.durationSecondsSince(start)));
                    return Mono.error(new AsyncRetryException());
                })
                .bodyToMono(String.class)
                .retryWhen(ASYNC_POLL_SPEC)
                .publishOn(Schedulers.boundedElastic())
                .flatMap(body -> parseResource(Bundle.class, body))
                .flatMap(bundle -> {
                    var entry = bundle.getEntryFirstRep();
                    if (entry.hasResponse()) {
                        var response = entry.getResponse();
                        if ("201".equals(response.getStatus())) {
                            if (entry.hasResource()) {
                                return entry.getResource().getResourceType() == ResourceType.MeasureReport
                                        ? Mono.just((MeasureReport) entry.getResource())
                                        : Mono.error(new RuntimeException("unknown resource type"));
                            } else {
                                return Mono.error(new RuntimeException("missing resource"));
                            }
                        } else {
                            if (response.hasOutcome()) {
                                return response.getOutcome().getResourceType() == ResourceType.OperationOutcome
                                        ? Mono.error(new OutcomeException((OperationOutcome) response.getOutcome()))
                                        : Mono.error(new RuntimeException("unknown resource type"));
                            } else {
                                return Mono.error(new RuntimeException("missing outcome"));
                            }
                        }
                    } else {
                        return Mono.error(new RuntimeException("missing response"));
                    }
                });
    }

    /**
     * Groups references into chunks limited by pagecount size of the fhir server webclient.
     *
     * @param references reference strings to be chunked
     * @return list of chunks containing the References grouped by Type.
     */
    public List<Map<String, Set<String>>> groupReferencesByTypeInChunks(Set<ExtractionId> references) {
        List<String> absoluteRefs = new ArrayList<>();
        List<String> malformedRefs = new ArrayList<>();

        List<Map<String, Set<String>>> chunks = new ArrayList<>();
        Map<String, Set<String>> currentChunk = new LinkedHashMap<>();


        int currentCount = 0;

        for (String ref : references.stream().map(ExtractionId::toRelativeUrl).sorted().toList()) {
            if (ref.startsWith("http")) {
                absoluteRefs.add(ref);
                continue;
            }
            String[] parts = ref.split("/");
            if (parts.length != 2) {
                malformedRefs.add(ref);
                continue;
            }

            String resourceType = parts[0];
            String id = parts[1];

            currentChunk.computeIfAbsent(resourceType, k -> new LinkedHashSet<>()).add(id);
            currentCount++;

            if (currentCount == pageCount) {
                chunks.add(currentChunk);
                currentChunk = new LinkedHashMap<>();
                currentCount = 0;
            }
        }

        if (!currentChunk.isEmpty()) {
            chunks.add(currentChunk);
        }

        if (!absoluteRefs.isEmpty()) {
            logger.warn("Ignoring absolute references (not supported): {}", absoluteRefs);
        }

        if (!malformedRefs.isEmpty()) {
            logger.warn("Ignoring malformed references: {}", malformedRefs);
        }

        return chunks;
    }

    private static class AsyncException extends Exception {

        private final String statusUrl;

        private AsyncException(String statusUrl) {
            this.statusUrl = requireNonNull(statusUrl);
        }

        public String getStatusUrl() {
            return statusUrl;
        }
    }

    private static class MissingContentLocationException extends Exception {

    }

    private static class AsyncRetryException extends Exception {

    }

    private static class ExpiredPageLinkException extends Exception {

        private ExpiredPageLinkException(String url, Throwable cause) {
            super("Search page link expired: " + url, cause);
        }
    }
}
