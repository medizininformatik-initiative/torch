package de.medizininformatikinitiative.torch.model.fhir;

import de.medizininformatikinitiative.torch.model.sq.Comparator;
import de.medizininformatikinitiative.torch.model.sq.TermCode;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static de.medizininformatikinitiative.torch.model.fhir.QueryParams.conceptValue;
import static de.medizininformatikinitiative.torch.model.fhir.QueryParams.dateValue;
import static org.assertj.core.api.Assertions.assertThat;

class QueryMergerTest {

    static QueryParams.Value concept(String code) {
        return conceptValue(TermCode.of("s", code, code));
    }

    static Query condition(String code) {
        return Query.of("Condition", QueryParams.of("code", concept(code)));
    }

    static Query observation(String code, String value) {
        return Query.of("Observation", QueryParams.of("code", concept(code)).appendParam("value-concept", concept(value)));
    }

    static Query condition(String code1, String code2) {
        return Query.of("Condition", QueryParams.of("code", concept(code1)).appendParam("code", concept(code2)));
    }

    static Query conditionWithStatus(String code, String status) {
        return Query.of("Condition", QueryParams.of("code", concept(code)).appendParam("status", concept(status)));
    }

    static List<String> merged(Query... queries) {
        return QueryMerger.mergeIntoOrQueries(List.of(queries)).stream().map(Query::toString).toList();
    }

    @Test
    void mergesQueriesDifferingInOneTokenValue() {
        assertThat(merged(condition("a"), condition("b"), condition("c")))
                .containsExactly("Condition?code=s|a,s|b,s|c");
    }

    @Test
    void dropsDuplicates() {
        assertThat(merged(condition("a"), condition("a"))).containsExactly("Condition?code=s|a");
    }

    @Test
    void doesNotMergeAcrossResourceTypes() {
        assertThat(merged(condition("a"), Query.of("Procedure", QueryParams.of("code", concept("b")))))
                .containsExactly("Condition?code=s|a", "Procedure?code=s|b");
    }

    @Test
    void mergesACartesianProductIntoOneQuery() {
        assertThat(merged(observation("a", "x"), observation("a", "y"), observation("b", "x"), observation("b", "y")))
                .containsExactly("Observation?code=s|a,s|b&value-concept=s|x,s|y");
    }

    @Test
    void doesNotMergeQueriesDifferingInMoreThanOneParam() {
        assertThat(merged(observation("a", "x"), observation("b", "y")))
                .containsExactly("Observation?code=s|a&value-concept=s|x", "Observation?code=s|b&value-concept=s|y");
    }

    @Test
    void doesNotMergeNonTokenValues() {
        var before = Query.of("Condition", QueryParams.of("code", concept("a"))
                .appendParam("recorded-date", dateValue(Comparator.LESS_EQUAL, LocalDate.parse("2020-01-01"))));
        var after = Query.of("Condition", QueryParams.of("code", concept("a"))
                .appendParam("recorded-date", dateValue(Comparator.GREATER_EQUAL, LocalDate.parse("2021-01-01"))));

        assertThat(merged(before, after))
                .containsExactly("Condition?code=s|a&recorded-date=le2020-01-01", "Condition?code=s|a&recorded-date=ge2021-01-01");
    }

    @Test
    void mergesOnlyQueriesWithEqualOtherParams() {
        var restricted = Query.of("Condition", QueryParams.of("code", concept("b"))
                .appendParam("recorded-date", dateValue(Comparator.GREATER_EQUAL, LocalDate.parse("2021-01-01"))));

        assertThat(merged(condition("a"), restricted))
                .containsExactly("Condition?code=s|a", "Condition?code=s|b&recorded-date=ge2021-01-01");
    }

    @Test
    void mergesACartesianProductIndependentOfQueryOrder() {
        assertThat(merged(observation("a", "x"), observation("b", "x"), observation("b", "y"), observation("a", "y")))
                .containsExactly("Observation?code=s|a,s|b&value-concept=s|x,s|y");
    }

    @Test
    void doesNotMergeOnRepeatedParams() {
        assertThat(merged(condition("a", "b"), condition("a", "c")))
                .containsExactly("Condition?code=s|a&code=s|b", "Condition?code=s|a&code=s|c");
        assertThat(merged(condition("a", "b"), condition("c", "a")))
                .containsExactly("Condition?code=s|a&code=s|b", "Condition?code=s|c&code=s|a");
    }

    @Test
    void mergesOtherParamsOfQueriesWithARepeatedParam() {
        var x = Query.of("Encounter", QueryParams.of("type", concept("a")).appendParam("type", concept("b"))
                .appendParam("class", concept("x")));
        var y = Query.of("Encounter", QueryParams.of("type", concept("a")).appendParam("type", concept("b"))
                .appendParam("class", concept("y")));

        assertThat(merged(x, y)).containsExactly("Encounter?type=s|a&type=s|b&class=s|x,s|y");
    }

    @Test
    void mergesParamsIndependentOfTheirOrder() {
        var swapped = Query.of("Observation", QueryParams.of("value-concept", concept("x")).appendParam("code", concept("b")));

        assertThat(merged(observation("a", "x"), swapped))
                .containsExactly("Observation?code=s|a,s|b&value-concept=s|x");
    }

    @Test
    void dropsDuplicatesWithParamsInAnotherOrder() {
        assertThat(merged(condition("a", "b"), condition("b", "a"))).containsExactly("Condition?code=s|a&code=s|b");
    }

    @Test
    void doesNotMergeRepeatedParamsDifferingInMoreThanOneValue() {
        assertThat(merged(condition("a", "b"), condition("c", "d")))
                .containsExactly("Condition?code=s|a&code=s|b", "Condition?code=s|c&code=s|d");
    }

    @Test
    void doesNotMergeAmbiguousRepeatedParams() {
        assertThat(merged(condition("a", "b"), condition("a", "c"), condition("b", "c")))
                .containsExactly("Condition?code=s|a&code=s|b", "Condition?code=s|a&code=s|c", "Condition?code=s|b&code=s|c");
    }

    @Test
    void mergesACartesianProductOfTwoTimesThreeIntoOneQuery() {
        assertThat(merged(observation("a", "x"), observation("a", "y"), observation("a", "z"),
                observation("b", "x"), observation("b", "y"), observation("b", "z")))
                .containsExactly("Observation?code=s|a,s|b&value-concept=s|x,s|y,s|z");
    }

    @Test
    void isNotNecessarilyMinimal() {
        assertThat(merged(conditionWithStatus("a", "x"), conditionWithStatus("a", "y"), conditionWithStatus("b", "x"),
                conditionWithStatus("b", "z")))
                .containsExactly("Condition?code=s|a,s|b&status=s|x", "Condition?code=s|a&status=s|y",
                        "Condition?code=s|b&status=s|z");
    }

    static final List<Query> MIXED_QUERIES = List.of(observation("a", "x"), observation("a", "y"),
            observation("b", "x"), observation("c", "z"), condition("a"), condition("b"), condition("a", "b"),
            condition("a", "c"));

    @Test
    void resultMatchesExactlyTheInputQueries() {
        var expected = MIXED_QUERIES.stream().map(Query::toString).map(QueryMergerTest::canonical)
                .collect(Collectors.toSet());

        for (List<Query> shuffled : shuffledInputs(MIXED_QUERIES)) {
            var merged = QueryMerger.mergeIntoOrQueries(shuffled).stream().map(Query::toString).toList();

            assertThat(merged.stream().flatMap(QueryMergerTest::expand).collect(Collectors.toSet())).isEqualTo(expected);
        }
    }

    @Test
    void resultIsIndependentOfInputOrder() {
        var firstMerged = canonicalMerged(MIXED_QUERIES);

        for (List<Query> shuffled : shuffledInputs(MIXED_QUERIES)) {
            var merged = QueryMerger.mergeIntoOrQueries(shuffled);

            assertThat(canonicalMerged(shuffled)).hasSameSizeAs(merged).isEqualTo(firstMerged);
        }
    }

    /**
     * @return 20 copies of {@code queries}, each with the queries and their params in another random order
     */
    static List<List<Query>> shuffledInputs(List<Query> queries) {
        var random = new Random(42);
        var inputs = new ArrayList<List<Query>>();
        for (int i = 0; i < 20; i++) {
            var shuffled = new ArrayList<>(queries.stream().map(query -> shuffledParams(query, random)).toList());
            Collections.shuffle(shuffled, random);
            inputs.add(shuffled);
        }
        return inputs;
    }

    static Query shuffledParams(Query query, Random random) {
        var params = new ArrayList<>(query.params().params());
        Collections.shuffle(params, random);
        return Query.of(query.type(), new QueryParams(params));
    }

    static Set<String> canonicalMerged(List<Query> queries) {
        return QueryMerger.mergeIntoOrQueries(queries).stream().map(Query::toString).map(QueryMergerTest::canonical)
                .collect(Collectors.toSet());
    }

    /**
     * Expands a merged query string into the query strings it combines: one for each combination of OR values.
     */
    static Stream<String> expand(String query) {
        var type = query.substring(0, query.indexOf('?'));
        List<String> combinations = List.of("");
        for (String param : query.substring(query.indexOf('?') + 1).split("&")) {
            var name = param.substring(0, param.indexOf('='));
            var values = param.substring(param.indexOf('=') + 1).split(",");
            combinations = combinations.stream()
                    .flatMap(params -> Arrays.stream(values).map(value -> params + "&" + name + "=" + value))
                    .toList();
        }
        return combinations.stream().map(params -> canonical(type + "?" + params.substring(1)));
    }

    static String canonical(String query) {
        var type = query.substring(0, query.indexOf('?'));
        return type + "?" + Arrays.stream(query.substring(query.indexOf('?') + 1).split("&")).sorted()
                .collect(Collectors.joining("&"));
    }
}
