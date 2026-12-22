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
import static de.medizininformatikinitiative.torch.model.fhir.QueryParams.stringValue;
import static org.assertj.core.api.Assertions.assertThat;

class QueryOrJoinerTest {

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

    static List<String> joined(Query... queries) {
        return QueryOrJoiner.join(List.of(queries)).stream().map(Query::toString).toList();
    }

    @Test
    void joinsQueriesDifferingInOneTokenValue() {
        assertThat(joined(condition("a"), condition("b"), condition("c")))
                .containsExactly("Condition?code=s|a,s|b,s|c");
    }

    @Test
    void dropsDuplicates() {
        assertThat(joined(condition("a"), condition("a"))).containsExactly("Condition?code=s|a");
    }

    @Test
    void doesNotJoinAcrossResourceTypes() {
        assertThat(joined(condition("a"), Query.of("Procedure", QueryParams.of("code", concept("b")))))
                .containsExactly("Condition?code=s|a", "Procedure?code=s|b");
    }

    @Test
    void joinsACartesianProductIntoOneQuery() {
        assertThat(joined(observation("a", "x"), observation("a", "y"), observation("b", "x"), observation("b", "y")))
                .containsExactly("Observation?code=s|a,s|b&value-concept=s|x,s|y");
    }

    @Test
    void doesNotJoinQueriesDifferingInMoreThanOneParam() {
        assertThat(joined(observation("a", "x"), observation("b", "y")))
                .containsExactly("Observation?code=s|a&value-concept=s|x", "Observation?code=s|b&value-concept=s|y");
    }

    @Test
    void doesNotJoinNonTokenValues() {
        var before = Query.of("Condition", QueryParams.of("code", concept("a"))
                .appendParam("recorded-date", dateValue(Comparator.LESS_EQUAL, LocalDate.parse("2020-01-01"))));
        var after = Query.of("Condition", QueryParams.of("code", concept("a"))
                .appendParam("recorded-date", dateValue(Comparator.GREATER_EQUAL, LocalDate.parse("2021-01-01"))));

        assertThat(joined(before, after))
                .containsExactly("Condition?code=s|a&recorded-date=le2020-01-01", "Condition?code=s|a&recorded-date=ge2021-01-01");
    }

    @Test
    void joinsOnlyQueriesWithEqualOtherParams() {
        var restricted = Query.of("Condition", QueryParams.of("code", concept("b"))
                .appendParam("recorded-date", dateValue(Comparator.GREATER_EQUAL, LocalDate.parse("2021-01-01"))));

        assertThat(joined(condition("a"), restricted))
                .containsExactly("Condition?code=s|a", "Condition?code=s|b&recorded-date=ge2021-01-01");
    }

    @Test
    void joinsACartesianProductIndependentOfQueryOrder() {
        assertThat(joined(observation("a", "x"), observation("b", "x"), observation("b", "y"), observation("a", "y")))
                .containsExactly("Observation?code=s|a,s|b&value-concept=s|x,s|y");
    }

    @Test
    void joinsRepeatedParamsIndependentOfTheirOrder() {
        assertThat(joined(condition("a", "b"), condition("a", "c")))
                .containsExactly("Condition?code=s|a&code=s|b", "Condition?code=s|a&code=s|c");
        assertThat(joined(condition("a", "b"), condition("c", "a")))
                .containsExactly("Condition?code=s|a&code=s|b", "Condition?code=s|c&code=s|a");
    }

    @Test
    void joinsOtherParamsOfQueriesWithARepeatedParam() {
        var x = Query.of("Encounter", QueryParams.of("type", concept("a")).appendParam("type", concept("b"))
                .appendParam("class", concept("x")));
        var y = Query.of("Encounter", QueryParams.of("type", concept("a")).appendParam("type", concept("b"))
                .appendParam("class", concept("y")));

        assertThat(joined(x, y)).containsExactly("Encounter?type=s|a&type=s|b&class=s|x,s|y");
    }

    @Test
    void joinsParamsIndependentOfTheirOrder() {
        var swapped = Query.of("Observation", QueryParams.of("value-concept", concept("x")).appendParam("code", concept("b")));

        assertThat(joined(observation("a", "x"), swapped))
                .containsExactly("Observation?code=s|a,s|b&value-concept=s|x");
    }

    @Test
    void dropsDuplicatesWithParamsInAnotherOrder() {
        assertThat(joined(condition("a", "b"), condition("b", "a"))).containsExactly("Condition?code=s|a&code=s|b");
    }

    @Test
    void doesNotJoinRepeatedParamsDifferingInMoreThanOneValue() {
        assertThat(joined(condition("a", "b"), condition("c", "d")))
                .containsExactly("Condition?code=s|a&code=s|b", "Condition?code=s|c&code=s|d");
    }

    @Test
    void joinsQueriesInAnyOrderIntoTheSameQueriesMatchingExactlyTheInputQueries() {
        var queries = List.of(observation("a", "x"), observation("a", "y"), observation("b", "x"), observation("c", "z"),
                condition("a"), condition("b"), condition("a", "b"), condition("a", "c"));
        var expected = queries.stream().map(Query::toString).map(QueryOrJoinerTest::canonical).collect(Collectors.toSet());
        var firstJoined = canonicalJoined(queries);
        var random = new Random(42);

        for (int i = 0; i < 20; i++) {
            var shuffled = new ArrayList<>(queries.stream().map(query -> shuffledParams(query, random)).toList());
            Collections.shuffle(shuffled, random);
            var joined = QueryOrJoiner.join(shuffled).stream().map(Query::toString).toList();

            assertThat(joined.stream().flatMap(QueryOrJoinerTest::expand).collect(Collectors.toSet())).isEqualTo(expected);
            assertThat(canonicalJoined(shuffled)).hasSameSizeAs(joined).isEqualTo(firstJoined);
        }
    }

    @Test
    void tempTest() {
        //.appendParam("status", stringValue("active"))
        var result = QueryOrJoiner.join(List.of(Query.of("Condition", QueryParams.of("code", concept("a")).appendParam("code", concept("x"))), Query.of("Condition", QueryParams.of("code", concept("b")).appendParam("code", concept("x")))));
        System.out.println(result);
    }

    static Query shuffledParams(Query query, Random random) {
        var params = new ArrayList<>(query.params().params());
        Collections.shuffle(params, random);
        return Query.of(query.type(), new QueryParams(params));
    }

    static Set<String> canonicalJoined(List<Query> queries) {
        return QueryOrJoiner.join(queries).stream().map(Query::toString).map(QueryOrJoinerTest::canonical)
                .collect(Collectors.toSet());
    }

    /**
     * Expands a joined query string into the query strings it combines: one for each combination of OR values.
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
