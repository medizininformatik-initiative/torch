package de.medizininformatikinitiative.torch.model.fhir;

import de.medizininformatikinitiative.torch.model.fhir.QueryParams.Param;
import de.medizininformatikinitiative.torch.model.fhir.QueryParams.Value;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;

/**
 * Merges the queries of an OR-group into fewer queries, so that checking the group needs fewer FHIR search requests.
 *
 * <p>For example,
 * <pre>
 * Condition?code=icd10|C50&amp;clinical-status=active
 * Condition?code=icd10|C51&amp;clinical-status=active
 * Observation?code=loinc|1234
 * </pre>
 * become
 * <pre>
 * Condition?code=icd10|C50,icd10|C51&amp;clinical-status=active
 * Observation?code=loinc|1234
 * </pre>
 *
 * <p>The merged queries match exactly the same resources as the original queries together. Merging relies on
 * {@code (R & p=x) OR (R & p=y) = R & p=x,y}, where {@code R} are the other params of the queries.
 *
 * <p>Merging works in two steps:
 * <ol>
 *     <li>Queries that differ only in the order of their params are dropped as duplicates.</li>
 *     <li>For each param name, in alphabetical order, queries that differ only in the value of that param are merged
 *     into one query with the OR of their values. A later param merges the already merged queries again, so a
 *     cartesian product of values, such as {@code code} in {@code a,b} times {@code value-concept} in {@code x,y},
 *     becomes a single query.</li>
 * </ol>
 *
 * <p>The set of merged queries, ignoring the order of their params, does not depend on the order of the input queries
 * or of their params; only the order of the returned list follows the first occurrence. The result is not necessarily
 * the smallest possible one: {@code code=a&status=x}, {@code code=a&status=y}, {@code code=b&status=x} and
 * {@code code=b&status=z} become the three queries {@code code=a,b&status=x}, {@code code=a&status=y} and
 * {@code code=b&status=z}, although {@code code=a&status=x,y} and {@code code=b&status=x,z} would be enough.
 *
 * <p>Not merged on a param are queries in which
 * <ul>
 *     <li>the param value is not a token value ({@link QueryParams#isToken}), such as a date, because only token
 *     values can be ORed with a comma, or</li>
 *     <li>the param occurs more than once, such as {@code code=a&code=b}. Merging one of the occurrences would be
 *     correct, but it is not unique which one: of {@code code=a&code=b}, {@code code=a&code=c} and
 *     {@code code=b&code=c}, each pair can be merged on a different occurrence, so a simple greedy merge would depend
 *     on the input order; merging them is left out for simplicity.</li>
 * </ul>
 * Other params of such queries are still merged.
 */
public final class QueryMerger {

    private QueryMerger() {
    }

    /**
     * @param queries queries whose matches are combined by union
     * @return queries with the same union of matches, in the order of their first occurrence
     */
    public static List<Query> mergeIntoOrQueries(List<Query> queries) {
        Function<List<Query>, List<Query>> dropDuplicates = QueryMerger::withoutDuplicates;
        var mergePasses = paramNamesAlphabetically(queries).stream().map(QueryMerger::mergeOnParam);
        return Stream.concat(Stream.of(dropDuplicates), mergePasses)
                .reduce(Function.identity(), Function::andThen)
                .apply(queries);
    }

    /**
     * @return {@code queries} without queries that differ from an earlier query only in the order of their params
     */
    private static List<Query> withoutDuplicates(List<Query> queries) {
        return List.copyOf(queries.stream()
                .collect(toMap(QueryKey::of, Function.identity(), (first, duplicate) -> first, LinkedHashMap::new))
                .values());
    }

    /**
     * @return the distinct param names of {@code queries} in alphabetical order
     */
    private static SortedSet<String> paramNamesAlphabetically(List<Query> queries) {
        return queries.stream()
                .flatMap(query -> query.params().params().stream())
                .map(Param::name)
                .collect(toCollection(TreeSet::new));
    }

    /**
     * Returns a pass that merges the queries that are equal in everything except the value of the param
     * {@code name}.
     *
     * <p>One pass per param name is needed because the queries of a criterion are a cartesian product of its
     * alternatives. For example, 2 codes times 3 value concepts give 6 queries: the pass on {@code code} merges them
     * into 3 queries with {@code code=a,b}, one per value concept, and only then can the pass on
     * {@code value-concept} merge these 3 into 1 query.
     *
     * <p>A pass returns a new list and never changes the resources matched by the queries together, so the passes can
     * be applied one after another.
     *
     * @return a function that takes queries without duplicates, which {@link #mergeKey} relies on, and returns the
     * merged queries in the order of their first occurrence; they contain no duplicates either, since each comes from
     * a group with a different key
     */
    private static Function<List<Query>, List<Query>> mergeOnParam(String name) {
        return queries -> queries.stream()
                .collect(groupingBy(query -> mergeKey(query, name), LinkedHashMap::new, toList()))
                .values().stream()
                .map(group -> group.size() == 1 ? group.getFirst() : mergeValues(group, name))
                .toList();
    }

    /**
     * @return a key equal for all queries that can be merged on the param {@code name}, or the query itself if it
     * cannot be merged on it, because the param is missing, repeated or not a token; as the queries contain no
     * duplicates, such a query forms a group of its own
     */
    private static Object mergeKey(Query query, String name) {
        var params = query.params().params();
        var named = params.stream().filter(param -> param.name().equals(name)).toList();
        if (named.size() != 1 || !QueryParams.isToken(named.getFirst().value())) {
            return query;
        }
        return QueryKey.of(query.type(), params.stream().filter(param -> !param.name().equals(name)).toList());
    }

    /**
     * @param group queries with equal merge keys for the param {@code name}, so each contains that param exactly once
     * @return the first query of the group with the value of the param {@code name} replaced by the OR of all values
     * of the group, sorted so that equal sets of values give equal params
     */
    private static Query mergeValues(List<Query> group, String name) {
        var values = group.stream()
                .flatMap(query -> query.params().params().stream())
                .filter(param -> param.name().equals(name))
                .map(Param::value)
                .sorted(Comparator.comparing(Value::toString))
                .toList();
        var merged = new Param(name, QueryParams.orValue(values));
        var params = group.getFirst().params().params().stream()
                .map(param -> param.name().equals(name) ? merged : param)
                .toList();
        return Query.of(group.getFirst().type(), new QueryParams(params));
    }

    /**
     * A query with its params in a fixed order, so that queries differing only in the order of their params are
     * equal.
     */
    private record QueryKey(String type, List<Param> params) {

        static QueryKey of(Query query) {
            return of(query.type(), query.params().params());
        }

        static QueryKey of(String type, List<Param> params) {
            return new QueryKey(type, params.stream().sorted(Comparator.comparing(Param::toString)).toList());
        }
    }
}
