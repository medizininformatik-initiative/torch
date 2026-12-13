package de.medizininformatikinitiative.torch.service;

import ca.uhn.fhir.context.FhirContext;
import ch.qos.logback.classic.Level;
import de.medizininformatikinitiative.torch.exceptions.DataStoreException;
import de.medizininformatikinitiative.torch.jobhandling.failure.RetryabilityUtil;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.fhir.Query;
import de.medizininformatikinitiative.torch.model.fhir.QueryParams;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.Observation;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Patient;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static de.medizininformatikinitiative.torch.model.fhir.QueryParams.stringValue;
import static de.medizininformatikinitiative.torch.service.DataStoreIT.createBundleFromQuery;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hl7.fhir.r4.model.ResourceType.MeasureReport;
import static org.hl7.fhir.r4.model.ResourceType.Patient;

class DataStoreTest {

    private static final String PATIENT_BUNDLE = """
            {
              "resourceType": "Bundle",
              "type": "searchset",
              "entry": [
                {
                  "resource": {
                    "resourceType": "Patient",
                    "id": "123"
                  }
                }
              ]
            }
            """;


    private static final String BATCH_RESPONSE = """
            {                "resourceType": "Bundle",
                             "type": "batch-response",
                             "entry": [
                               {
                                 "response": {
                                   "status": "200"
                                 },
                                 "resource": {
                                  "resourceType": "Bundle",
                                   "type": "searchset",
                                   "entry": [
                                     {
                                       "resource": {
                                         "resourceType": "Patient",
                                         "id": "1",
                                         "gender": "male"
                                       },
                                       "search": {
                                         "mode": "match"
                                       }
                                     }
                                   ]
                                 }
                               },
                               {
                                 "response": {
                                   "status": "200"
                                 },
                                 "resource": {
                                   "resourceType": "Bundle",
                                   "type": "searchset"
            
                                 }
                               }
                             ]
                           }
            """;


    private static final String OPERATION_OUTCOME = """
            {
                           "resourceType": "OperationOutcome",
                           "issue": [
                             {
                               "severity": "error",
                               "code": "not-found",
                               "diagnostics": "The search-param with code `test` and type `Observation` was not found."
                             }
                           ]
                         }
            """;

    private static final String UNSUPPORTED_RESOURCE_TYPE = """
            {
              "resourceType" : "Condition",
              "id" : "example",
              "text" : {
                "status" : "generated",
                "div" : "<div xmlns=\\"http://www.w3.org/1999/xhtml\\">Severe burn of left ear (Date: 24-May 2012)</div>"
              }
            }
            """;

    private static final String PATIENT_BUNDLE_WITH_NEXT = """
            {
              "resourceType": "Bundle",
              "type": "searchset",
              "link": [
                {
                  "relation": "next",
                  "url": "%s"
                }
              ],
              "entry": [
                {
                  "resource": {
                    "resourceType": "Patient",
                    "id": "p1"
                  }
                }
              ]
            }
            """;

    private static final String PATIENT_BUNDLE_LAST_PAGE = """
            {
              "resourceType": "Bundle",
              "type": "searchset",
              "entry": [
                {
                  "resource": {
                    "resourceType": "Patient",
                    "id": "p2"
                  }
                }
              ]
            }
            """;

    private MockWebServer mockStore;
    private String baseUrl;
    private WebClient client;
    private FhirContext ctx;
    private DataStore dataStore;

    private static String slurp(String name) throws IOException {
        try (InputStream stream = DataStoreTest.class.getResourceAsStream(name)) {
            return new String(requireNonNull(stream).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DataStore.class)).setLevel(Level.TRACE);
        mockStore = new MockWebServer();
        mockStore.start();
        ctx = FhirContext.forR4();
        baseUrl = "http://localhost:%d/fhir".formatted(mockStore.getPort());
        client = WebClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("Accept", "application/fhir+json")
                .build();
    }

    @AfterEach
    void tearDown() throws IOException {
        mockStore.shutdown();
    }

    @Nested
    class Search {

        @BeforeEach
        void setUp() {
            dataStore = new DataStore(client, ctx, 1000, false);
        }

        @Test
        @DisplayName("doesn't retry a 400")
        void errorNoRetry() {
            mockStore.enqueue(new MockResponse().setResponseCode(400));

            var result = dataStore.search(Query.ofType("Observation"), Observation.class);

            StepVerifier.create(result).verifyError(WebClientResponseException.BadRequest.class);
        }

        @Test
        void emptyResult() {
            mockStore.enqueue(new MockResponse().setResponseCode(200));

            var result = dataStore.search(Query.ofType("Observation"), Observation.class);

            StepVerifier.create(result).verifyComplete();
        }

        @Test
        void fullResult() {
            mockStore.enqueue(new MockResponse().setResponseCode(200).setBody(PATIENT_BUNDLE));

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result).expectNextMatches(resource -> resource.getResourceType() == Patient).verifyComplete();
        }

        @Test
        @DisplayName("parses first page off the Netty event-loop thread")
        void firstPageParsedOffEventLoopThread() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(PATIENT_BUNDLE));

            var threadName = new AtomicReference<String>();
            var result = dataStore.search(Query.ofType("Patient"), Patient.class)
                    .doOnNext(resource -> threadName.set(Thread.currentThread().getName()));

            StepVerifier.create(result).expectNextCount(1).verifyComplete();

            assertThat(threadName.get()).startsWith("boundedElastic-");
        }

        @Test
        @DisplayName("parses next page off the Netty event-loop thread")
        void nextPageParsedOffEventLoopThread() {
            String nextUrl = baseUrl + "/Patient?page=2";
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(PATIENT_BUNDLE_WITH_NEXT.formatted(nextUrl)));
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(PATIENT_BUNDLE_LAST_PAGE));

            var threadNames = new CopyOnWriteArrayList<String>();
            var result = dataStore.search(Query.ofType("Patient"), Patient.class)
                    .doOnNext(resource -> threadNames.add(Thread.currentThread().getName()));

            StepVerifier.create(result).expectNextCount(2).verifyComplete();

            assertThat(threadNames.get(1)).startsWith("boundedElastic-");
        }

        @Test
        void operationOutcomeReturnsError() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(OPERATION_OUTCOME));

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("OperationOutcome")).verify();
        }

        @Test
        void unsupportedResourceType() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(UNSUPPORTED_RESOURCE_TYPE));

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("Unexpected resource type")).verify();
        }

        @Test
        @DisplayName("retries on prematurely closed connection for the first page")
        void retriesOnPrematureClose_firstPage() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(PATIENT_BUNDLE)); // body won't fully arrive due to disconnect
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(PATIENT_BUNDLE));

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result)
                    .expectNextMatches(p -> p.getIdElement().getIdPart().equals("123"))
                    .verifyComplete();
        }

        @ParameterizedTest
        @ValueSource(ints = {404, 500})
        @DisplayName("retries at least 3 unsuccessful calls")
        void retrySuccess(int statusCode) {
            mockStore.enqueue(new MockResponse().setResponseCode(statusCode));
            mockStore.enqueue(new MockResponse().setResponseCode(statusCode));
            mockStore.enqueue(new MockResponse().setResponseCode(statusCode));
            mockStore.enqueue(new MockResponse().setResponseCode(200));

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result).verifyComplete();
        }

        @Test
        @DisplayName("paging: retries only the failing next-page request (does not redo first page)")
        void pagingRetriesOnlyNextPage() throws InterruptedException {
            // next-link must be an absolute URL because fetchPage(url) uses .uri(url)
            String nextUrl = baseUrl + "/Patient?page=2";

            String page1 = PATIENT_BUNDLE_WITH_NEXT.formatted(nextUrl);
            String page2 = PATIENT_BUNDLE_LAST_PAGE;

            var nextPageAttempts = new AtomicInteger(0);

            mockStore.setDispatcher(new Dispatcher() {
                @Override
                public @NonNull MockResponse dispatch(@NonNull RecordedRequest request) {
                    assert request.getPath() != null;

                    // First page: POST /fhir/Patient/_search

                    if ("POST".equals(request.getMethod()) && request.getPath().equals("/fhir/Patient/_search")) {
                        return new MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/fhir+json")
                                .setBody(page1);
                    }

                    // Next page: GET /fhir/Patient?page=2  (first attempt disconnects)
                    if ("GET".equals(request.getMethod()) && request.getPath().equals("/fhir/Patient?page=2")) {
                        if (nextPageAttempts.getAndIncrement() == 0) {
                            return new MockResponse()
                                    .setResponseCode(200)
                                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                                    .setHeader("Content-Type", "application/fhir+json")
                                    .setBody(page2);
                        }
                        return new MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/fhir+json")
                                .setBody(page2);
                    }

                    return new MockResponse().setResponseCode(404);
                }
            });

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result)
                    .expectNextMatches(p -> p.getIdElement().getIdPart().equals("p1"))
                    .expectNextMatches(p -> p.getIdElement().getIdPart().equals("p2"))
                    .verifyComplete();

            // Assert request pattern: 1x POST first page, 2x GET next page (disconnect + retry)
            assertThat(mockStore.getRequestCount()).isEqualTo(3);

            RecordedRequest r1 = mockStore.takeRequest();
            RecordedRequest r2 = mockStore.takeRequest();
            RecordedRequest r3 = mockStore.takeRequest();

            assertThat(r1.getMethod()).isEqualTo("POST");
            assertThat(r1.getPath()).isEqualTo("/fhir/Patient/_search");

            assertThat(r2.getMethod()).isEqualTo("GET");
            assertThat(r2.getPath()).isEqualTo("/fhir/Patient?page=2");

            assertThat(r3.getMethod()).isEqualTo("GET");
            assertThat(r3.getPath()).isEqualTo("/fhir/Patient?page=2");
        }

        @Test
        @DisplayName("skips resources that don't match the requested type")
        void skipsResourcesOfOtherType() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {
                              "resourceType": "Bundle",
                              "type": "searchset",
                              "entry": [
                                {"resource": {"resourceType": "Patient", "id": "p1"}},
                                {"resource": {"resourceType": "Observation", "id": "o1"}}
                              ]
                            }
                            """));

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result)
                    .expectNextMatches(p -> p.getIdElement().getIdPart().equals("p1"))
                    .verifyComplete();
        }

        @Test
        @DisplayName("paging: a next-page 404 that recovers on retry does not restart the query")
        void pagingNextPageNotFoundRecoversOnRetry() {
            var nextPageAttempts = new AtomicInteger(0);

            mockStore.setDispatcher(new Dispatcher() {
                @Override
                public @NonNull MockResponse dispatch(@NonNull RecordedRequest request) {
                    if ("POST".equals(request.getMethod())) {
                        return new MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/fhir+json")
                                .setBody(PATIENT_BUNDLE_WITH_NEXT.formatted(baseUrl + "/Patient?page=2"));
                    }
                    if (nextPageAttempts.getAndIncrement() == 0) {
                        return new MockResponse().setResponseCode(404);
                    }
                    return new MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/fhir+json")
                            .setBody(PATIENT_BUNDLE_LAST_PAGE);
                }
            });

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result)
                    .expectNextMatches(p -> p.getIdElement().getIdPart().equals("p1"))
                    .expectNextMatches(p -> p.getIdElement().getIdPart().equals("p2"))
                    .expectComplete()
                    .verify(Duration.ofSeconds(30));
            assertThat(mockStore.getRequestCount()).isEqualTo(3);
        }

        @Test
        @DisplayName("paging: an expired next-page link (404) restarts the query without re-emitting resources")
        void pagingExpiredNextPageRestartsQuery() {
            var searches = new AtomicInteger(0);

            mockStore.setDispatcher(new Dispatcher() {
                @Override
                public @NonNull MockResponse dispatch(@NonNull RecordedRequest request) {
                    if ("POST".equals(request.getMethod())) {
                        String nextUrl = baseUrl + "/Patient?page=" + searches.incrementAndGet();
                        return new MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/fhir+json")
                                .setBody(PATIENT_BUNDLE_WITH_NEXT.formatted(nextUrl));
                    }
                    if ("/fhir/Patient?page=2".equals(request.getPath())) {
                        return new MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/fhir+json")
                                .setBody(PATIENT_BUNDLE_LAST_PAGE);
                    }
                    return new MockResponse().setResponseCode(404);
                }
            });

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result)
                    .expectNextMatches(p -> p.getIdElement().getIdPart().equals("p1"))
                    .expectNextMatches(p -> p.getIdElement().getIdPart().equals("p2"))
                    .expectComplete()
                    .verify(Duration.ofSeconds(30));
            assertThat(searches.get()).isEqualTo(2);
            assertThat(mockStore.getRequestCount()).isEqualTo(6);
        }

        @Test
        @DisplayName("paging: a next-page link that stays expired fails with the retryable NotFound after a limited number of query restarts")
        void pagingExpiredNextPageGivesUp() {
            mockStore.setDispatcher(new Dispatcher() {
                @Override
                public @NonNull MockResponse dispatch(@NonNull RecordedRequest request) {
                    if ("POST".equals(request.getMethod())) {
                        return new MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/fhir+json")
                                .setBody(PATIENT_BUNDLE_WITH_NEXT.formatted(baseUrl + "/Patient?page=2"));
                    }
                    return new MockResponse().setResponseCode(404);
                }
            });

            var result = dataStore.search(Query.ofType("Patient"), Patient.class);

            StepVerifier.create(result)
                    .expectNextMatches(p -> p.getIdElement().getIdPart().equals("p1"))
                    .expectErrorSatisfies(e -> {
                        assertThat(e).isInstanceOf(WebClientResponseException.NotFound.class);
                        assertThat(RetryabilityUtil.isRetryable(e)).isTrue();
                    })
                    .verify(Duration.ofSeconds(30));
            assertThat(mockStore.getRequestCount()).isEqualTo(16);
        }

    }

    @Nested
    class FetchReferencesByBatch {

        @BeforeEach
        void setUp() {
            dataStore = new DataStore(client, ctx, 1000, false);
        }

        @Test
        @DisplayName("executeSearchBatch retries on prematurely closed connection")
        void batchRetriesOnPrematureClose() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(BATCH_RESPONSE)); // body won't fully arrive due to disconnect

            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(BATCH_RESPONSE));

            var result = dataStore.executeBundle(createBundleFromQuery("Patient?_id=1,2"));

            StepVerifier.create(result)
                    .expectNextMatches(resources ->
                            resources.size() == 1
                                    && resources.getFirst().getResourceType() == Patient
                                    && resources.getFirst().getIdElement().getIdPart().equals("1"))
                    .verifyComplete();
        }

        @ParameterizedTest
        @ValueSource(ints = {404, 500})
        @DisplayName("retries at least 3 unsuccessful calls")
        void retrySuccess(int statusCode) {
            mockStore.enqueue(new MockResponse().setResponseCode(statusCode));
            mockStore.enqueue(new MockResponse().setResponseCode(statusCode));
            mockStore.enqueue(new MockResponse().setResponseCode(statusCode));
            mockStore.enqueue(new MockResponse().setResponseCode(200));

            var result = dataStore.executeBundle(createBundleFromQuery("Patient?_id=1,2"));

            StepVerifier.create(result).verifyComplete();
        }

        @Test
        @DisplayName("doesn't retry a 400")
        void errorNoRetry() {
            mockStore.enqueue(new MockResponse().setResponseCode(400));

            var result = dataStore.executeBundle(createBundleFromQuery("Patient?_id=1,2"));

            StepVerifier.create(result).verifyError(WebClientResponseException.BadRequest.class);
        }

        @Test
        @DisplayName("parses batch bundle off the Netty event-loop thread")
        void parsedOffEventLoopThread() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody(BATCH_RESPONSE));

            var threadName = new AtomicReference<String>();
            var result = dataStore.executeBundle(createBundleFromQuery("Patient?_id=1,2"))
                    .doOnNext(resources -> threadName.set(Thread.currentThread().getName()));

            StepVerifier.create(result).expectNextCount(1).verifyComplete();

            assertThat(threadName.get()).startsWith("boundedElastic-");
        }

    }

    @Nested
    class CountBatch {

        static final Query DIABETES = Query.of("Condition", QueryParams.of("code", stringValue("icd10|E11")));
        static final Query FEMALE = Query.of("Patient", QueryParams.of("gender", stringValue("female")));

        @BeforeEach
        void setUp() {
            dataStore = new DataStore(client, ctx, 1000, false);
        }

        static String countEntry(String status, Integer total) {
            var resource = total == null
                    ? "{\"resourceType\": \"OperationOutcome\"}"
                    : "{\"resourceType\": \"Bundle\", \"type\": \"searchset\", \"total\": %d}".formatted(total);
            return "{\"resource\": %s, \"response\": {\"status\": \"%s\"}}".formatted(resource, status);
        }

        static MockResponse batchResponse(String... entries) {
            return new MockResponse()
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("{\"resourceType\": \"Bundle\", \"type\": \"batch-response\", \"entry\": [%s]}"
                            .formatted(String.join(",", entries)));
        }

        @Test
        void returnsTotalsInQueryOrderAndRequestsCounts() throws Exception {
            mockStore.enqueue(batchResponse(countEntry("200", 3), countEntry("200 OK", 0)));

            StepVerifier.create(dataStore.countBatch(List.of(DIABETES, FEMALE)))
                    .expectNext(List.of(3, 0))
                    .verifyComplete();

            var request = ctx.newJsonParser().parseResource(Bundle.class, mockStore.takeRequest().getBody().readUtf8());
            assertThat(request.getType()).isEqualTo(Bundle.BundleType.BATCH);
            assertThat(request.getEntry()).extracting(entry -> entry.getRequest().getUrl())
                    .containsExactly("Condition?code=icd10%7CE11&_summary=count", "Patient?gender=female&_summary=count");
        }

        @Test
        void percentEncodesParamValues() throws Exception {
            mockStore.enqueue(batchResponse(countEntry("200", 0)));
            var query = Query.of("Observation", QueryParams.of("value-quantity", stringValue("5|ucum|%"))
                    .appendParam("code", stringValue("a&b=c#d+e f,g")));

            StepVerifier.create(dataStore.countBatch(List.of(query)))
                    .expectNext(List.of(0))
                    .verifyComplete();

            var request = ctx.newJsonParser().parseResource(Bundle.class, mockStore.takeRequest().getBody().readUtf8());
            assertThat(request.getEntry()).extracting(entry -> entry.getRequest().getUrl()).containsExactly(
                    "Observation?value-quantity=5%7Cucum%7C%25&code=a%26b%3Dc%23d%2Be%20f%2Cg&_summary=count");
        }

        @ParameterizedTest
        @ValueSource(ints = {1, 3})
        void responseWithOtherEntryCountThanQueriesFails(int entries) {
            mockStore.enqueue(batchResponse(Collections.nCopies(entries, countEntry("200", 1)).toArray(String[]::new)));

            StepVerifier.create(dataStore.countBatch(List.of(DIABETES, FEMALE)))
                    .verifyErrorMessage("Count batch bundle response has %d entries for 2 queries".formatted(entries));
        }

        @Test
        void emptyResponseBodyFails() {
            mockStore.enqueue(new MockResponse().setResponseCode(200));

            StepVerifier.create(dataStore.countBatch(List.of(DIABETES)))
                    .expectError(DataStoreException.class)
                    .verify();
        }

        @Test
        void entryWithoutStatusFails() {
            mockStore.enqueue(batchResponse(
                    "{\"resource\": {\"resourceType\": \"Bundle\", \"type\": \"searchset\", \"total\": 1}}"));

            StepVerifier.create(dataStore.countBatch(List.of(DIABETES)))
                    .verifyErrorMessage("Count batch bundle entry failed with status null");
        }

        @ParameterizedTest
        @ValueSource(strings = {"429 Too Many Requests", "503"})
        void retriesTheBundleIfAnEntryFailedTransiently(String status) {
            mockStore.enqueue(batchResponse(countEntry("200", 3), countEntry(status, null)));
            mockStore.enqueue(batchResponse(countEntry("200", 3), countEntry("200", 1)));

            StepVerifier.create(dataStore.countBatch(List.of(DIABETES, FEMALE)))
                    .expectNext(List.of(3, 1))
                    .verifyComplete();

            assertThat(mockStore.getRequestCount()).isEqualTo(2);
        }

        @ParameterizedTest
        @ValueSource(strings = {"OK", "5xx", "-1", "99999 Too Large"})
        void entryWithMalformedStatusFailsWithoutRetry(String status) {
            mockStore.enqueue(batchResponse(countEntry(status, null)));

            StepVerifier.create(dataStore.countBatch(List.of(DIABETES)))
                    .verifyErrorMessage("Count batch bundle entry failed with status " + status);

            assertThat(mockStore.getRequestCount()).isEqualTo(1);
        }

        @Test
        void failedEntryFails() {
            mockStore.enqueue(batchResponse(countEntry("200", 3), countEntry("400", null)));

            StepVerifier.create(dataStore.countBatch(List.of(DIABETES, FEMALE)))
                    .verifyErrorMessage("Count batch bundle entry failed with status 400");
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "{\"resource\": {\"resourceType\": \"OperationOutcome\"}, \"response\": {\"status\": \"200\"}}",
                "{\"resource\": {\"resourceType\": \"Bundle\", \"type\": \"searchset\"}, \"response\": {\"status\": \"200\"}}"})
        void successfulEntryWithoutTotalFails(String entry) {
            mockStore.enqueue(batchResponse(entry));

            StepVerifier.create(dataStore.countBatch(List.of(DIABETES)))
                    .verifyErrorMessage("Count batch bundle entry failed with status 200");
        }

        @Test
        void noQueriesSendsNoRequest() {
            StepVerifier.create(dataStore.countBatch(List.of()))
                    .expectNext(List.of())
                    .verifyComplete();

            assertThat(mockStore.getRequestCount()).isZero();
        }
    }

    @Nested
    class CapabilityStatementFetch {

        @Test
        void fetchesMetadata() throws Exception {
            dataStore = new DataStore(client, ctx, 1000, false);
            mockStore.enqueue(new MockResponse()
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("{\"resourceType\": \"CapabilityStatement\", \"status\": \"active\"}"));

            StepVerifier.create(dataStore.capabilityStatement())
                    .assertNext(capabilityStatement -> assertThat(capabilityStatement.getStatus().toCode()).isEqualTo("active"))
                    .verifyComplete();

            assertThat(mockStore.takeRequest().getPath()).isEqualTo("/fhir/metadata");
        }

        @Test
        void emptyResponseBodyFails() {
            dataStore = new DataStore(client, ctx, 1000, false);
            mockStore.enqueue(new MockResponse().setResponseCode(200));

            StepVerifier.create(dataStore.capabilityStatement())
                    .expectError(DataStoreException.class)
                    .verify();
        }
    }

    @Nested
    class Transact {

        @BeforeEach
        void setUp() {
            dataStore = new DataStore(client, ctx, 1000, false);
        }

        private static Bundle transactionBundle() {
            var bundle = new Bundle();
            bundle.setType(Bundle.BundleType.TRANSACTION);
            return bundle;
        }

        @Test
        @DisplayName("doesn't retry a 400")
        void errorNoRetry() {
            mockStore.enqueue(new MockResponse().setResponseCode(400));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result).verifyError(WebClientResponseException.BadRequest.class);
        }

        @Test
        @DisplayName("shortens an overly long response body in the error message")
        void shortensLongResponseBody() {
            String longBody = "x".repeat(600);
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain")
                    .setBody(longBody));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> {
                        assertThat(e).isInstanceOf(DataStoreException.class);
                        assertThat(e.getMessage()).contains("...").doesNotContain(longBody);
                    })
                    .verify();
        }

        @Test
        @DisplayName("fails when an authenticating proxy returns a non-FHIR 200 response")
        void failsOnNonFhirResponse() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""
                            {"type":"redirect","status":307,"location":"/fhir/__sign-in?redirect=..."}
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("HTTP status 200")
                            .hasMessageContaining("application/json"))
                    .verify();
        }

        @Test
        @DisplayName("fails when an authenticating proxy returns an HTML sign-in page as a 200 response")
        void failsOnHtmlRedirectResponse() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html")
                    .setBody("<html><head><title>Sign in</title></head>"
                            + "<body>Please <a href=\"/fhir/__sign-in?redirect=...\">sign in</a></body></html>"));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("HTTP status 200")
                            .hasMessageContaining("text/html"))
                    .verify();
        }

        @Test
        @DisplayName("fails when the response body is empty")
        void failsOnEmptyResponse() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json"));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("HTTP status 200"))
                    .verify();
        }

        @Test
        @DisplayName("fails when the response bundle is not a transaction-response")
        void failsOnWrongBundleType() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {"resourceType":"Bundle","type":"searchset"}
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("transaction-response"))
                    .verify();
        }

        @Test
        @DisplayName("fails when the response body is a valid FHIR resource that is not a Bundle")
        void failsOnNonBundleResource() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {"resourceType":"Patient","id":"1"}
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("transaction-response"))
                    .verify();
        }

        @Test
        @DisplayName("fails when the transaction-response has no entries")
        void failsOnEmptyEntries() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {"resourceType":"Bundle","type":"transaction-response","entry":[]}
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("no entries"))
                    .verify();
        }

        @Test
        @DisplayName("fails when a transaction entry did not succeed")
        void failsOnFailedEntry() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {
                              "resourceType": "Bundle",
                              "type": "transaction-response",
                              "entry": [
                                { "response": { "status": "400 Bad Request" } }
                              ]
                            }
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("400"))
                    .verify();
        }

        @Test
        @DisplayName("fails when a transaction entry has no response element")
        void failsOnEntryMissingResponse() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {
                              "resourceType": "Bundle",
                              "type": "transaction-response",
                              "entry": [
                                { "resource": { "resourceType": "Library", "id": "1" } }
                              ]
                            }
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("missing"))
                    .verify();
        }

        @Test
        @DisplayName("fails when a transaction entry's response has no status")
        void failsOnEntryResponseMissingStatus() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {
                              "resourceType": "Bundle",
                              "type": "transaction-response",
                              "entry": [
                                { "response": { "location": "Library/1" } }
                              ]
                            }
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(DataStoreException.class))
                    .verify();
        }

        @Test
        @DisplayName("fails when a transaction entry status is below 200")
        void failsOnEntryStatusBelow200() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {
                              "resourceType": "Bundle",
                              "type": "transaction-response",
                              "entry": [
                                { "response": { "status": "100 Continue" } }
                              ]
                            }
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("100"))
                    .verify();
        }

        @Test
        @DisplayName("fails when a transaction entry status is not numeric")
        void failsOnNonNumericEntryStatus() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {
                              "resourceType": "Bundle",
                              "type": "transaction-response",
                              "entry": [
                                { "response": { "status": "unknown" } }
                              ]
                            }
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result)
                    .expectErrorSatisfies(e -> assertThat(e)
                            .isInstanceOf(DataStoreException.class)
                            .hasMessageContaining("unknown"))
                    .verify();
        }

        @Test
        @DisplayName("succeeds on a valid transaction-response with successful entries")
        void success() {
            mockStore.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/fhir+json")
                    .setBody("""
                            {
                              "resourceType": "Bundle",
                              "type": "transaction-response",
                              "entry": [
                                { "response": { "status": "201 Created" } },
                                { "response": { "status": "201 Created" } }
                              ]
                            }
                            """));

            var result = dataStore.transact(transactionBundle());

            StepVerifier.create(result).verifyComplete();
        }
    }

    @Nested
    class EvaluateMeasure {

        private String responseSuccess;
        private String batchResponseSuccess;
        private String batchResponseError;
        private String batchResponseErrorDiagnosis;

        private static Parameters params(String measureUri) {
            var parameters = new Parameters();
            parameters.setParameter("measure", measureUri);
            return parameters;
        }

        @BeforeEach
        void setUp() throws IOException {
            responseSuccess = slurp("evaluate-measure-response-success.json");
            batchResponseSuccess = slurp("evaluate-measure-batch-response-success.json");
            batchResponseError = slurp("evaluate-measure-batch-response-error.json");
            batchResponseErrorDiagnosis = slurp("evaluate-measure-batch-response-error-diagnosis.json");
        }

        private Dispatcher dispatcher(String response, String batchResponse) {
            return dispatcher(response, batchResponse, new AtomicInteger(0));
        }

        private Dispatcher dispatcher(String response, String batchResponse, AtomicInteger numRequiredAsyncPolls) {
            return new Dispatcher() {

                @Override
                public @NonNull MockResponse dispatch(@NonNull RecordedRequest request) {
                    assert request.getPath() != null;
                    return switch (request.getPath()) {
                        case "/fhir/Measure/$evaluate-measure" -> evaluateMeasureResponse(request, response);
                        case "/fhir/__async-status/152858" -> numRequiredAsyncPolls.getAndDecrement() == 0
                                ? new MockResponse().setResponseCode(200).setBody(batchResponse)
                                : new MockResponse().setResponseCode(202);
                        default -> new MockResponse().setResponseCode(404);
                    };
                }
            };
        }

        private Dispatcher statusEndpointGoneDispatcher(String response) {
            return new Dispatcher() {

                @Override
                public @NonNull MockResponse dispatch(@NonNull RecordedRequest request) {
                    return "/fhir/Measure/$evaluate-measure".equals(request.getPath())
                            ? evaluateMeasureResponse(request, response)
                            : new MockResponse().setResponseCode(410);
                }
            };
        }

        private Dispatcher statusEndpointOneInternalServerErrorDispatcher(String response, String batchResponse) {
            var asyncPollIndex = new AtomicInteger(0);
            return new Dispatcher() {

                @Override
                public @NonNull MockResponse dispatch(@NonNull RecordedRequest request) {
                    assert request.getPath() != null;
                    return switch (request.getPath()) {
                        case "/fhir/Measure/$evaluate-measure" -> evaluateMeasureResponse(request, response);
                        case "/fhir/__async-status/152858" -> switch (asyncPollIndex.getAndIncrement()) {
                            case 0, 2 -> new MockResponse().setResponseCode(202);
                            case 1 -> new MockResponse().setResponseCode(500);
                            default -> new MockResponse().setResponseCode(200).setBody(batchResponse);
                        };
                        default -> new MockResponse().setResponseCode(404);
                    };
                }
            };
        }

        private MockResponse evaluateMeasureResponse(RecordedRequest request, String response) {
            return "respond-async,return=representation".equals(request.getHeader("Prefer"))
                    ? new MockResponse().setResponseCode(202).setHeader("Content-Location", baseUrl + "/__async-status/152858")
                    : new MockResponse().setResponseCode(200).setBody(response);
        }

        @Nested
        @DisplayName("GroupReferencesByTypeInChunks")
        class GroupReferencesByTypeInChunks {

            private DataStore dataStore;

            @BeforeEach
            void setUp() {
                // fresh instance, owned by THIS nested class
                dataStore = new DataStore(
                        client,             // same MockWebServer client
                        ctx,                // same FhirContext
                        4,                  // pageCount under test
                        true                // disableAsync → stable, no Prefer header
                );
            }

            @Test
            void withoutChunking() {
                var chunks = dataStore.groupReferencesByTypeInChunks(ExtractionId.of(
                        "Observation/123",
                        "Patient/2",
                        "Patient/1",
                        "Medication/123"
                ));

                assertThat(chunks).containsExactly(
                        Map.of(
                                "Observation", Set.of("123"),
                                "Patient", Set.of("2", "1"),
                                "Medication", Set.of("123")
                        )
                );
            }

            @Test
            void withChunking() {
                var chunks = dataStore.groupReferencesByTypeInChunks(ExtractionId.of(
                        "Observation/123",
                        "Patient/2",
                        "Patient/1",
                        "Medication/123",
                        "MedicationAdministration/4"
                ));

                assertThat(chunks).containsExactly(
                        Map.of(
                                "Observation", Set.of("123"),
                                "MedicationAdministration", Set.of("4"),
                                "Medication", Set.of("123"),
                                "Patient", Set.of("1")
                        ),
                        Map.of(
                                "Patient", Set.of("2")
                        )
                );
            }
        }

        @Nested
        @DisplayName("with default enabled asynchronous requests")
        class Async {

            @BeforeEach
            void setUp() {
                dataStore = new DataStore(client, ctx, 1000, false);
            }

            @Test
            void failsOnOperationNotFound() {
                mockStore.enqueue(new MockResponse().setResponseCode(404));

                var result = dataStore.evaluateMeasure(params("uri-152349"));

                StepVerifier.create(result).expectError(WebClientResponseException.NotFound.class).verify();
            }

            @Test
            void failsOnStatusEndpointGone() {
                mockStore.setDispatcher(statusEndpointGoneDispatcher(responseSuccess));

                var result = dataStore.evaluateMeasure(params("uri-152349"));

                StepVerifier.create(result).expectError().verify();
            }

            @Test
            void failsOnErrorInResponseBundle() {
                mockStore.setDispatcher(dispatcher(responseSuccess, batchResponseError));

                var result = dataStore.evaluateMeasure(params("uri-152349"));

                StepVerifier.create(result)
                        .expectErrorSatisfies(e -> assertThat(e)
                                .isInstanceOf(OutcomeException.class)
                                .hasMessage("unknown error"))
                        .verify();
            }

            @Test
            void failsOnErrorInResponseBundleWithDiagnosis() {
                mockStore.setDispatcher(dispatcher(responseSuccess, batchResponseErrorDiagnosis));

                var result = dataStore.evaluateMeasure(params("uri-152349"));

                StepVerifier.create(result)
                        .expectErrorSatisfies(e -> assertThat(e)
                                .isInstanceOf(OutcomeException.class)
                                .hasMessage("msg-093723"))
                        .verify();
            }

            @Test
            void successOnStatusEndpointOneInternalServerError() {
                mockStore.setDispatcher(statusEndpointOneInternalServerErrorDispatcher(responseSuccess, batchResponseSuccess));

                var result = dataStore.evaluateMeasure(params("uri-152349"));

                StepVerifier.create(result)
                        .expectNextMatches(resource -> resource.getResourceType() == MeasureReport)
                        .verifyComplete();
            }

            @ParameterizedTest()
            @ValueSource(ints = {0, 1, 2, 5})
            void success(int numRequiredAsyncPolls) {
                mockStore.setDispatcher(dispatcher(responseSuccess, batchResponseSuccess, new AtomicInteger(numRequiredAsyncPolls)));

                var result = dataStore.evaluateMeasure(params("uri-152349"));

                StepVerifier.create(result)
                        .expectNextMatches(resource -> resource.getResourceType() == MeasureReport)
                        .verifyComplete();
            }

            @Test
            @DisplayName("parses polled status bundle off the Netty event-loop thread")
            void parsedOffEventLoopThread() {
                mockStore.setDispatcher(dispatcher(responseSuccess, batchResponseSuccess, new AtomicInteger(0)));

                var threadName = new AtomicReference<String>();
                var result = dataStore.evaluateMeasure(params("uri-152349"))
                        .doOnNext(resource -> threadName.set(Thread.currentThread().getName()));

                StepVerifier.create(result).expectNextCount(1).verifyComplete();

                assertThat(threadName.get()).startsWith("boundedElastic-");
            }
        }

        @Nested
        @DisplayName("with disabled asynchronous requests")
        class DisabledAsync {

            @BeforeEach
            void setUp() {
                dataStore = new DataStore(client, ctx, 1000, true);
            }

            @Test
            void failsOnOperationNotFound() {
                mockStore.enqueue(new MockResponse().setResponseCode(404));

                var result = dataStore.evaluateMeasure(params("uri-152349"));

                StepVerifier.create(result).expectError(WebClientResponseException.NotFound.class).verify();
            }

            @Test
            void failsOnOperationInternalServerError() {
                mockStore.enqueue(new MockResponse().setResponseCode(500));

                var result = dataStore.evaluateMeasure(params("uri-152349"));

                StepVerifier.create(result).expectError(WebClientResponseException.InternalServerError.class).verify();
            }

            @Test
            void success() {
                mockStore.setDispatcher(dispatcher(responseSuccess, batchResponseSuccess));

                var result = dataStore.evaluateMeasure(params("uri-152349"));

                StepVerifier.create(result)
                        .expectNextMatches(resource -> resource.getResourceType() == MeasureReport)
                        .verifyComplete();
            }

            @Test
            @DisplayName("parses measure report off the Netty event-loop thread")
            void parsedOffEventLoopThread() {
                mockStore.setDispatcher(dispatcher(responseSuccess, batchResponseSuccess));

                var threadName = new AtomicReference<String>();
                var result = dataStore.evaluateMeasure(params("uri-152349"))
                        .doOnNext(resource -> threadName.set(Thread.currentThread().getName()));

                StepVerifier.create(result).expectNextCount(1).verifyComplete();

                assertThat(threadName.get()).startsWith("boundedElastic-");
            }
        }
    }
}
