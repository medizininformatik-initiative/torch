package de.medizininformatikinitiative.torch.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.medizininformatikinitiative.torch.diagnostics.exclusions.PatientExclusionStage;
import de.medizininformatikinitiative.torch.exceptions.DataStoreException;
import de.medizininformatikinitiative.torch.exceptions.ValidationException;
import de.medizininformatikinitiative.torch.management.PatientLinkResolver;
import de.medizininformatikinitiative.torch.model.consent.ConsentSearchParams;
import de.medizininformatikinitiative.torch.model.consent.PatientBatchWithConsent;
import de.medizininformatikinitiative.torch.model.consent.Period;
import de.medizininformatikinitiative.torch.model.fhir.Query;
import de.medizininformatikinitiative.torch.model.fhir.QueryMerger;
import de.medizininformatikinitiative.torch.model.fhir.QueryParams;
import de.medizininformatikinitiative.torch.model.management.PatientBatch;
import de.medizininformatikinitiative.torch.model.mapping.MappingException;
import de.medizininformatikinitiative.torch.model.sq.Criterion;
import org.hl7.fhir.r4.model.CapabilityStatement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static de.medizininformatikinitiative.torch.model.fhir.QueryParams.stringValue;
import static java.util.Objects.requireNonNull;

/**
 * Removes patients from a batch whose inclusion criteria are only fulfilled by resources outside their consent window.
 *
 * <p>The inclusion criteria of the cohort definition are a list of OR-groups combined with AND; the criteria inside an
 * OR-group are combined with OR. Each criterion is translated into the FHIR search queries Flare would use for it; the
 * queries of an OR-group that differ only in one code are OR-joined. Per patient, one batch bundle counts the matches
 * of every query, restricted to the patient and, for resource types with a consent date, to each of the patient's
 * consent periods. A patient is kept if every OR-group has a query with a match.
 *
 * <p>Consent criteria ({@code context.code = Einwilligung}) define the window and are not checked: OR-groups of consent
 * criteria only are dropped, and OR-groups that mix consent and clinical criteria are rejected.
 * Exclusion criteria are ignored, since they can only remove patients. Criteria with reference attribute filters are
 * checked as chained searches: the consent periods apply to the referencing resource only, which consents to its
 * references as well.
 * Resource types without a consent mapping and search params the FHIR server does not support are rejected. The search
 * params the FHIR server supports are read from its CapabilityStatement, which is refreshed once per
 * {@code capabilityStatementRefresh}.
 */
public class InclusionConsentChecker {

    private static final Logger logger = LoggerFactory.getLogger(InclusionConsentChecker.class);
    private static final String CONSENT_CONTEXT_CODE = "Einwilligung";
    private static final LocalDate LAST_FHIR_DATE = LocalDate.of(9999, 12, 31);

    private final CriterionQueryTranslator translator;
    private final DataStore dataStore;
    private final ConsentSearchParams consentSearchParams;
    private final PatientLinkResolver patientLinkResolver;
    private final ObjectMapper mapper;
    private final int concurrency;
    private final Duration capabilityStatementRefresh;
    private final Clock clock;
    private final AtomicReference<FetchedSearchParams> lastFetched = new AtomicReference<>();
    private final AtomicReference<Mono<Map<String, Set<String>>>> refreshInFlight = new AtomicReference<>();

    public InclusionConsentChecker(CriterionQueryTranslator translator, DataStore dataStore,
                                   ConsentSearchParams consentSearchParams,
                                   PatientLinkResolver patientLinkResolver,
                                   ObjectMapper mapper, int concurrency, Duration capabilityStatementRefresh, Clock clock) {
        this.translator = requireNonNull(translator);
        this.dataStore = requireNonNull(dataStore);
        this.consentSearchParams = requireNonNull(consentSearchParams);
        this.patientLinkResolver = requireNonNull(patientLinkResolver);
        this.mapper = requireNonNull(mapper);
        this.concurrency = concurrency;
        this.capabilityStatementRefresh = requireNonNull(capabilityStatementRefresh);
        this.clock = requireNonNull(clock);
    }

    /**
     * The search params the FHIR server declares per resource type, and when they were fetched.
     */
    private record FetchedSearchParams(Map<String, Set<String>> byType, Instant fetchedAt) {
    }

    /**
     * Keeps only the patients of {@code batch} with a consented resource for every inclusion criterion OR-group.
     *
     * <p>Sends one count batch bundle per patient, at most {@code concurrency} at a time, since Blaze processes
     * the entries of a batch bundle sequentially. Removed patients are recorded as
     * {@link PatientExclusionStage#INCLUSION_CONSENT} exclusions.
     *
     * @param orGroups the inclusion criteria as {@linkplain #translate translated} for the job
     * @param batch    the batch with resolved consent windows
     * @return the filtered batch, the unchanged batch if no criterion is checkable, empty if no patient remains, or an
     * error if the FHIR server does not support a search param, its CapabilityStatement was never fetched successfully
     * or the response has no body, or a count fails. On an error, no patient is recorded as excluded.
     */
    public Mono<PatientBatchWithConsent> filter(List<List<OrQuery>> orGroups, PatientBatchWithConsent batch) {
        if (orGroups.isEmpty()) {
            return Mono.just(batch);
        }
        return supportedSearchParams()
                // without the search params no patient can be checked, which must not look like failed criteria
                .switchIfEmpty(Mono.error(() -> new DataStoreException("No CapabilityStatement of the FHIR server")))
                .flatMap(supported -> unsupportedParam(orGroups, supported)
                        .<Mono<Map<String, Set<String>>>>map(param -> Mono.error(new MappingException(
                                "The FHIR server does not support the search param " + param)))
                        .orElseGet(() -> Mono.just(supported)))
                .flatMapMany(supported -> Flux.fromIterable(batch.patientIds())
                        .flatMap(id -> fulfillsAllOrGroups(orGroups, id, batch)
                                .filter(Boolean::booleanValue)
                                .map(fulfilled -> id), concurrency))
                .collect(Collectors.toSet())
                .flatMap(kept -> {
                    batch.patientIds().stream()
                            .filter(id -> !kept.contains(id))
                            .forEach(id -> batch.batchExclusions().addPatientExclusion(PatientExclusionStage.INCLUSION_CONSENT, id));
                    logger.debug("Batch {}: {} of {} patients have consented inclusion criteria",
                            batch.id(), kept.size(), batch.patientIds().size());
                    return kept.isEmpty() ? Mono.empty() : Mono.just(batch.keep(kept));
                });
    }

    /**
     * Checks that the FHIR server supports the search params of the {@linkplain #translate translated} inclusion
     * criteria, if its CapabilityStatement was fetched within {@code capabilityStatementRefresh}.
     *
     * <p>Does not fetch the CapabilityStatement, so it does not block. While no CapabilityStatement was fetched or the
     * last one is expired, the search params are only checked per batch, which fetches a current one.
     *
     * @param orGroups the inclusion criteria as {@linkplain #translate translated} for the job
     * @throws ValidationException if a query uses a search param the current CapabilityStatement does not declare
     */
    public void validate(List<List<OrQuery>> orGroups) throws ValidationException {
        var fetched = lastFetched.get();
        if (!isFresh(fetched)) {
            return;
        }
        var unsupported = unsupportedParam(orGroups, fetched.byType());
        if (unsupported.isPresent()) {
            throw new ValidationException("Inclusion criterion cannot be checked against consent: "
                    + "The FHIR server does not support the search param " + unsupported.get());
        }
    }

    /**
     * Translates the inclusion criteria that have to be checked into OR-joined queries.
     *
     * <p>The CCDL {@code inclusionCriteria} is a list of OR-groups that are combined with AND; the criteria inside an
     * OR-group are combined with OR. OR-groups of consent criteria only are dropped, since the consent calculation
     * decides them.
     *
     * <p>Expands concepts with the ontology's mappings, which is costly for large concept trees, so a job translates
     * its criteria once and passes the result to every {@link #filter} call.
     *
     * @param cohortDefinition the CCDL cohort definition of the CRTDL
     * @return the OR-groups (combined with AND), each holding its queries (combined with OR)
     * @throws MappingException if an OR-group is empty or mixes consent and clinical criteria, a criterion cannot be
     *                          translated, or its resource type has no consent date mapping or is not in the Patient
     *                          compartment
     */
    public List<List<OrQuery>> translate(JsonNode cohortDefinition)
            throws JsonProcessingException, MappingException {
        var orGroups = new ArrayList<List<OrQuery>>();
        for (JsonNode orGroupNode : cohortDefinition.path("inclusionCriteria")) {
            if (isConsentOnly(orGroupNode)) {
                continue;
            }
            var criterionQueries = new ArrayList<Query>();
            for (JsonNode criterionNode : orGroupNode) {
                criterionQueries.addAll(translator.toQuery(mapper.treeToValue(criterionNode, Criterion.class)));
            }
            // dropping an OR-group without queries would weaken the AND of the OR-groups
            if (criterionQueries.isEmpty()) {
                throw new MappingException("Inclusion criterion OR-group " + orGroupNode + " is empty");
            }
            var orQueries = new ArrayList<OrQuery>();
            for (Query query : QueryMerger.mergeIntoOrQueries(criterionQueries)) {
                requirePatientCompartment(query.type());
                orQueries.add(OrQuery.of(query, consentSearchParams.dateSearchParam(query.type())));
            }
            orGroups.add(orQueries);
        }
        return orGroups;
    }

    /**
     * @param type the resource type of a translated query
     * @throws MappingException if the type is not in the Patient compartment, so the query cannot be restricted to a
     *                          patient
     */
    private void requirePatientCompartment(String type) throws MappingException {
        try {
            patientLinkResolver.searchParam(type);
        } catch (IllegalArgumentException e) {
            throw new MappingException(e.getMessage());
        }
    }

    /**
     * Classifies an OR-group as consent-only, which is not checked, or clinical-only, which is checked.
     *
     * <p>This check introduces one rule: an OR-group with a consent criterion must consist of consent criteria only. A
     * consented extraction is a binary gate, not cohort logic. The consent calculation decides per patient whether
     * the requested consent is given, independent of the Boolean structure of the criteria
     * ({@link CrtdlConsentValidator#extractConsentCodes} collects the consent codes of all OR-groups). A consent
     * criterion ORed with a clinical one has no meaning under that gate, so such a request is malformed and rejected.
     *
     * <p>A consent-only OR-group involves no clinical resource that could lie outside the consent window, so there is
     * nothing to check; the consent calculation decides it.
     *
     * @param orGroupNode an OR-group of the CCDL inclusion criteria
     * @return {@code true} if the OR-group consists of consent criteria only, {@code false} if it has none
     * @throws MappingException if the OR-group mixes consent and clinical criteria
     */
    private static boolean isConsentOnly(JsonNode orGroupNode) throws MappingException {
        var hasConsentCriterion = false;
        var hasClinicalCriterion = false;
        for (JsonNode criterionNode : orGroupNode) {
            if (CONSENT_CONTEXT_CODE.equals(criterionNode.path("context").path("code").asText())) {
                hasConsentCriterion = true;
            } else {
                hasClinicalCriterion = true;
            }
        }
        if (hasConsentCriterion && hasClinicalCriterion) {
            throw new MappingException("Inclusion OR-group " + orGroupNode + " mixes consent and clinical criteria. "
                    + "Put consent criteria into their own OR-group. To request the retrospective modifiers .45/.46 "
                    + "optionally, OR them with .6: [.6 OR .46 OR .45].");
        }
        return hasConsentCriterion;
    }

    /**
     * Returns the search params the FHIR server declares, fetching its CapabilityStatement if the last fetch is older
     * than {@code capabilityStatementRefresh}.
     *
     * <p>Concurrent callers share one fetch. If a fetch fails, the last fetched params are returned while they are
     * younger than twice {@code capabilityStatementRefresh}, and the next call fetches again.
     *
     * @return the search params per resource type, or an error if no CapabilityStatement was fetched successfully
     * within twice {@code capabilityStatementRefresh}
     */
    private Mono<Map<String, Set<String>>> supportedSearchParams() {
        return Mono.defer(() -> {
            var fetched = lastFetched.get();
            return isFresh(fetched) ? Mono.just(fetched.byType()) : sharedRefresh();
        });
    }

    /**
     * @param fetched the last fetched search params, or {@code null} if none were fetched yet
     * @return whether {@code fetched} is younger than {@code capabilityStatementRefresh}
     */
    private boolean isFresh(FetchedSearchParams fetched) {
        return fetched != null && clock.instant().isBefore(fetched.fetchedAt().plus(capabilityStatementRefresh));
    }

    /**
     * @return the refresh in flight, or a new one that later callers join until it terminates
     */
    private Mono<Map<String, Set<String>>> sharedRefresh() {
        var self = new AtomicReference<Mono<Map<String, Set<String>>>>();
        Mono<Map<String, Set<String>>> refresh = Mono.defer(() -> {
                    var fetched = lastFetched.get();
                    return isFresh(fetched) ? Mono.just(fetched.byType()) : fetchSearchParams();
                })
                .doFinally(signal -> refreshInFlight.compareAndSet(self.get(), null))
                .cache();
        self.set(refresh);
        var inFlight = refreshInFlight.compareAndExchange(null, refresh);
        return inFlight != null ? inFlight : refresh;
    }

    /**
     * Fetches the CapabilityStatement and stores its search params as the last fetched ones.
     *
     * @return the fetched search params, the last fetched ones if the fetch fails and they are younger than twice
     * {@code capabilityStatementRefresh}, or the fetch error otherwise
     */
    private Mono<Map<String, Set<String>>> fetchSearchParams() {
        return dataStore.capabilityStatement()
                .switchIfEmpty(Mono.error(() -> new DataStoreException("CapabilityStatement response has no body")))
                .map(InclusionConsentChecker::searchParamsByType)
                .doOnNext(byType -> lastFetched.set(new FetchedSearchParams(byType, clock.instant())))
                .onErrorResume(e -> {
                    var fetched = lastFetched.get();
                    // an outdated CapabilityStatement may miss a removed param, which Blaze would ignore
                    if (fetched == null || !clock.instant().isBefore(
                            fetched.fetchedAt().plus(capabilityStatementRefresh.multipliedBy(2)))) {
                        return Mono.error(e);
                    }
                    logger.warn("INCLUSION_CONSENT_CHECKER_01 Failed to refresh the CapabilityStatement of the FHIR " +
                            "server, using the one fetched at {}: {}", fetched.fetchedAt(), e.getMessage());
                    return Mono.just(fetched.byType());
                });
    }

    /**
     * @param capabilityStatement the CapabilityStatement of the FHIR server
     * @return the names of the declared search params per resource type
     */
    private static Map<String, Set<String>> searchParamsByType(CapabilityStatement capabilityStatement) {
        var params = new HashMap<String, Set<String>>();
        capabilityStatement.getRest().forEach(rest -> rest.getResource().forEach(resource ->
                params.computeIfAbsent(resource.getType(), type -> new HashSet<>()).addAll(resource.getSearchParam().stream()
                        .map(CapabilityStatement.CapabilityStatementRestResourceSearchParamComponent::getName)
                        .toList())));
        return params;
    }

    /**
     * Counts the consented matches of every OR-alternative for one patient in a single batch bundle.
     *
     * @param orGroups  the OR-groups (combined with AND), each holding its queries (combined with OR)
     * @param patientId the patient to check
     * @param batch     the batch holding the patient's consent periods
     * @return whether every OR-group has at least one query with a match, or an error if the count fails
     */
    private Mono<Boolean> fulfillsAllOrGroups(List<List<OrQuery>> orGroups, String patientId,
                                              PatientBatchWithConsent batch) {
        var patient = PatientBatch.of(patientId);
        var periods = batch.bundles().get(patientId).consentPeriods().periods();
        var countQueries = new ArrayList<Query>();
        var orGroupIndexOfCountQuery = new ArrayList<Integer>();
        for (int orGroupIndex = 0; orGroupIndex < orGroups.size(); orGroupIndex++) {
            for (OrQuery orQuery : orGroups.get(orGroupIndex)) {
                for (Query countQuery : patientQueries(orQuery, patient, periods)) {
                    countQueries.add(countQuery);
                    orGroupIndexOfCountQuery.add(orGroupIndex);
                }
            }
        }
        return dataStore.countBatch(countQueries).map(counts -> {
            var fulfilledOrGroups = new HashSet<Integer>();
            for (int i = 0; i < counts.size(); i++) {
                if (counts.get(i) > 0) {
                    fulfilledOrGroups.add(orGroupIndexOfCountQuery.get(i));
                }
            }
            return fulfilledOrGroups.size() == orGroups.size();
        });
    }

    /**
     * Builds the count queries of {@code orQuery} for one patient by putting these params before its own params:
     * <ul>
     *     <li>the patient reference, e.g. {@code patient=Patient/p1}, with the Patient compartment search param of the
     *     type ({@link PatientLinkResolver#searchParam}),</li>
     *     <li>if the type has a consent date, per consent period {@code <dateParam>=sa<start - 1 day>} and
     *     {@code <dateParam>=eb<end + 1 day>}, e.g. {@code recorded-date=sa2019-12-31&recorded-date=eb2021-01-01} for
     *     2020-01-01 to 2020-12-31. A period ending on the last FHIR date ({@code 9999-12-31}) is open-ended and gets
     *     no {@code eb}.</li>
     * </ul>
     *
     * <p>{@code sa}/{@code eb} solve a real problem. They match only dates lying completely inside the period, like
     * {@link de.medizininformatikinitiative.torch.consent.ConsentValidator#checkConsent}, which later drops every
     * other resource. {@code ge}/{@code le} would match dates that only overlap the period: a Procedure performed from
     * 2020-05-20 to 2020-06-10 matches {@code date=ge2020-06-01} for a consent from 2020-06-01, so the patient would be
     * kept although the extraction drops the Procedure. One difference remains: the FHIR server compares against UTC
     * days, so dates within the UTC offset of a period boundary may be judged differently.
     *
     * @param orQuery the query to build the count queries of
     * @param patient the batch of the single patient to check
     * @param periods the patient's consent periods
     * @return one query per consent period, or a single query with only the patient reference if the type has no
     * consent date
     */
    private List<Query> patientQueries(OrQuery orQuery, PatientBatch patient, List<Period> periods) {
        var query = orQuery.query();
        var restriction = patient.compartmentSearchParam(patientLinkResolver.searchParam(orQuery.type()));
        return orQuery.dateParam()
                .map(dateParam -> periods.stream()
                        .map(period -> Query.of(query.type(), periodRestriction(restriction, dateParam, period)
                                .appendParams(query.params())))
                        .toList())
                .orElse(List.of(Query.of(query.type(), restriction.appendParams(query.params()))));
    }

    /**
     * @param restriction the patient restriction to extend
     * @param dateParam   the search param of the consent date
     * @param period      the consent period
     * @return {@code restriction} with the consent date restricted to {@code period}
     */
    private static QueryParams periodRestriction(QueryParams restriction, String dateParam, Period period) {
        var startRestriction = restriction.appendParam(dateParam, stringValue("sa" + period.start().minusDays(1)));
        return period.end().isBefore(LAST_FHIR_DATE)
                ? startRestriction.appendParam(dateParam, stringValue("eb" + period.end().plusDays(1)))
                : startRestriction;
    }

    /**
     * @param orGroups  the inclusion criteria as {@linkplain #translate translated} for the job
     * @param supported the search params the FHIR server declares per resource type
     * @return the first param of the patient-restricted count queries the server does not declare, as
     * {@code <type>.<param>}
     */
    private Optional<String> unsupportedParam(List<List<OrQuery>> orGroups, Map<String, Set<String>> supported) {
        return orGroups.stream().flatMap(List::stream)
                .flatMap(orQuery -> unsupportedParams(orQuery.type(), Stream.of(
                                Stream.of(patientLinkResolver.searchParam(orQuery.type())), orQuery.dateParam().stream(),
                                orQuery.params().stream().map(OrQuery.Param::name)).flatMap(names -> names),
                        supported))
                .findFirst();
    }

    /**
     * Blaze silently ignores unknown search params in batch bundle entries, which would make every patient fulfil
     * the criterion, so params the FHIR server does not declare are reported. Of chained params
     * ({@code medication.code}) only the reference param is checked; modifiers and special params ({@code _id}, ...)
     * are not checked.
     *
     * @param type       the resource type of the query
     * @param paramNames the names of the query's params
     * @param supported  the search params the FHIR server declares per resource type
     * @return the unsupported params as {@code <type>.<param>}
     */
    private static Stream<String> unsupportedParams(String type, Stream<String> paramNames,
                                                    Map<String, Set<String>> supported) {
        var supportedByType = supported.getOrDefault(type, Set.of());
        return paramNames
                .map(name -> name.split("[.:]")[0])
                .filter(name -> !name.startsWith("_") && !supportedByType.contains(name))
                .map(name -> type + "." + name);
    }
}
