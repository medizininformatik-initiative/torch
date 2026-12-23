package de.medizininformatikinitiative.torch.model.management;

import de.medizininformatikinitiative.torch.diagnostics.MustHaveEvaluation;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/**
 * What reference resolution needs to know about a loaded resource, evaluated once while it is parsed so that later
 * stages do not read its content.
 *
 * @param groups the outcome per ID of every attribute group the resource is in scope of
 */
public record ResourceClassification(Map<String, Group> groups) {

    private static final Group NOT_APPLICABLE =
            new Group(new MustHaveEvaluation.NotApplicable(), List.of(), Optional.empty());

    public ResourceClassification {
        groups = Map.copyOf(groups);
    }

    /**
     * Returns the outcome for the attribute group with the given ID, which is not applicable if the resource is not
     * in scope of that group.
     */
    public Group group(String groupId) {
        return groups.getOrDefault(groupId, NOT_APPLICABLE);
    }

    /**
     * The outcome of evaluating one attribute group on the resource.
     *
     * @param mustHave                   the must-have outcome
     * @param references                 the references per reference attribute; only extracted if the must-have is
     *                                   fulfilled, and empty if {@code violatedReferenceAttribute} is present
     * @param violatedReferenceAttribute the first must-have reference attribute without any reference
     */
    public record Group(MustHaveEvaluation mustHave,
                        List<ReferenceWrapper> references,
                        Optional<String> violatedReferenceAttribute) {

        public Group {
            requireNonNull(mustHave);
            references = List.copyOf(references);
            requireNonNull(violatedReferenceAttribute);
        }
    }
}
