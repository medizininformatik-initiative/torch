package de.medizininformatikinitiative.torch.model.sq;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import de.medizininformatikinitiative.torch.model.mapping.Mapping;
import de.medizininformatikinitiative.torch.model.mapping.MappingContext;
import de.medizininformatikinitiative.torch.model.mapping.MappingException;
import de.medizininformatikinitiative.torch.model.sq.expanded.ExpandedDateComparatorFilter;
import de.medizininformatikinitiative.torch.model.sq.expanded.ExpandedDateRangeFilter;
import de.medizininformatikinitiative.torch.model.sq.expanded.ExpandedFilter;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

import static de.medizininformatikinitiative.torch.model.sq.Comparator.GREATER_EQUAL;
import static de.medizininformatikinitiative.torch.model.sq.Comparator.LESS_EQUAL;
import static java.util.Objects.requireNonNull;

public interface TimeRestriction extends Filter {

    @JsonCreator
    static TimeRestriction fromJson(@JsonProperty("afterDate") String afterDate,
                                    @JsonProperty("beforeDate") String beforeDate) {
        if (afterDate == null && beforeDate == null) {
            throw new IllegalArgumentException("Missing properties expect at least one of `afterDate` or `beforeDate`.");
        } else if (afterDate == null) {
            return new OpenStart(parseLocalDate("beforeDate", beforeDate));
        } else if (beforeDate == null) {
            return new OpenEnd(parseLocalDate("afterDate", afterDate));
        } else {
            return new Interval(parseLocalDate("afterDate", afterDate), parseLocalDate("beforeDate", beforeDate));
        }
    }

    /**
     * @param mapping the mapping of the restricted criterion
     * @return the search parameter of the mapping's time restriction
     * @throws MappingException if the mapping has no time restriction parameter, so the criterion cannot be restricted
     */
    private static String searchParameter(Mapping mapping) throws MappingException {
        if (mapping.timeRestrictionParameter() == null) {
            throw new MappingException("Time restriction mapping for mapping with key `%s` was not found."
                    .formatted(mapping.key()));
        }
        return mapping.timeRestrictionParameter();
    }

    private static LocalDate parseLocalDate(String name, String s) {
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid value `%s` in time restriction property `%s`.".formatted(s, name));
        }
    }

    record OpenStart(LocalDate end) implements TimeRestriction {

        public OpenStart {
            requireNonNull(end);
        }

        @Override
        public List<ExpandedFilter> expand(MappingContext mappingContext, Mapping mapping) throws MappingException {
            return List.of(new ExpandedDateComparatorFilter(searchParameter(mapping), LESS_EQUAL, end));
        }
    }

    record OpenEnd(LocalDate start) implements TimeRestriction {

        public OpenEnd {
            requireNonNull(start);
        }

        @Override
        public List<ExpandedFilter> expand(MappingContext mappingContext, Mapping mapping) throws MappingException {
            return List.of(new ExpandedDateComparatorFilter(searchParameter(mapping), GREATER_EQUAL, start));
        }
    }

    record Interval(LocalDate start, LocalDate end) implements TimeRestriction {

        public Interval {
            requireNonNull(start);
            requireNonNull(end);
        }

        @Override
        public List<ExpandedFilter> expand(MappingContext mappingContext, Mapping mapping) throws MappingException {
            return List.of(new ExpandedDateRangeFilter(searchParameter(mapping), start, end));
        }
    }
}
