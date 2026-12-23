package de.medizininformatikinitiative.torch.util;

import de.medizininformatikinitiative.torch.diagnostics.MustHaveEvaluation;
import de.medizininformatikinitiative.torch.exceptions.MustHaveViolatedException;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttributeGroup;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.management.ResourceBundle;
import de.medizininformatikinitiative.torch.model.management.ResourceClassification;
import de.medizininformatikinitiative.torch.model.management.ResourceClassification.Group;
import de.medizininformatikinitiative.torch.model.management.StoredResource;
import org.hl7.fhir.r4.model.Resource;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Classifies loaded resources against the attribute groups of a job: must-have outcome and extracted references per
 * group the resource is in scope of.
 */
@Component
public class ResourceClassifier {

    private final ProfileMustHaveChecker mustHaveChecker;
    private final ReferenceExtractor referenceExtractor;

    public ResourceClassifier(ProfileMustHaveChecker mustHaveChecker, ReferenceExtractor referenceExtractor) {
        this.mustHaveChecker = requireNonNull(mustHaveChecker);
        this.referenceExtractor = requireNonNull(referenceExtractor);
    }

    /**
     * Returns the classification of {@code resource}, which {@code holder} holds, classifying it on the first call
     * for its ID and keeping the result in {@code holder}.
     *
     * <p>Call this when the resource is put into {@code holder}, while it is parsed anyway, so that later stages read
     * the classification instead of the resource.
     */
    public ResourceClassification classification(ResourceBundle holder, Resource resource,
                                                 Map<String, AnnotatedAttributeGroup> groupMap) {
        return classification(holder, ResourceUtils.getRelativeURL(resource), new StoredResource.Live(resource), groupMap);
    }

    /**
     * Returns the classification of the resource {@code holder} holds under {@code id}, parsing {@code stored} only if
     * the resource was not classified when it was put.
     */
    public ResourceClassification classification(ResourceBundle holder, ExtractionId id, StoredResource stored,
                                                 Map<String, AnnotatedAttributeGroup> groupMap) {
        return holder.classifications().computeIfAbsent(id, k -> classify(stored.resource(), groupMap));
    }

    private ResourceClassification classify(Resource resource, Map<String, AnnotatedAttributeGroup> groupMap) {
        Map<String, Group> groups = new HashMap<>();
        Set<String> profiles = ProfileMustHaveChecker.profiles(resource);
        groupMap.forEach((groupId, group) -> {
            MustHaveEvaluation mustHave = mustHaveChecker.evaluateFirst(resource, group, profiles);
            if (mustHave.fulfilled()) {
                groups.put(groupId, withReferences(resource, groupMap, groupId));
            } else if (mustHave.applicable()) {
                groups.put(groupId, new Group(mustHave, List.of(), Optional.empty()));
            }
        });
        return new ResourceClassification(groups);
    }

    private Group withReferences(Resource resource, Map<String, AnnotatedAttributeGroup> groupMap, String groupId) {
        MustHaveEvaluation fulfilled = new MustHaveEvaluation.Fulfilled();
        try {
            return new Group(fulfilled, referenceExtractor.extract(resource, groupMap, groupId), Optional.empty());
        } catch (MustHaveViolatedException.AttributeViolated e) {
            return new Group(fulfilled, List.of(), Optional.of(e.getAttributeRef()));
        }
    }
}
