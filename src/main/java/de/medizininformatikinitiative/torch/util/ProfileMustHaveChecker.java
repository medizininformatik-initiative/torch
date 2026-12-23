package de.medizininformatikinitiative.torch.util;

import ca.uhn.fhir.context.FhirContext;
import de.medizininformatikinitiative.torch.diagnostics.MustHaveEvaluation;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttribute;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttributeGroup;
import org.hl7.fhir.r4.model.Base;
import org.hl7.fhir.r4.model.CanonicalType;
import org.hl7.fhir.r4.model.DomainResource;
import org.hl7.fhir.r4.model.Resource;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class ProfileMustHaveChecker {

    private final CachingFhirPath fhirPath;

    public ProfileMustHaveChecker(FhirContext ctx) {
        this.fhirPath = new CachingFhirPath(ctx);
    }

    public MustHaveEvaluation evaluateFirst(Resource src, AnnotatedAttributeGroup group) {
        if (src == null) return new MustHaveEvaluation.NotApplicable();
        return evaluateFirst(src, group, profiles(src));
    }

    /**
     * Like {@link #evaluateFirst(Resource, AnnotatedAttributeGroup)}, for evaluating one resource against many groups.
     *
     * @param profiles the {@link #profiles(Resource) profiles} of {@code src}
     */
    public MustHaveEvaluation evaluateFirst(Resource src, AnnotatedAttributeGroup group, Set<String> profiles) {
        if (group == null || src == null) return new MustHaveEvaluation.NotApplicable();
        if (!(src instanceof DomainResource resource)) return new MustHaveEvaluation.NotApplicable();

        boolean inScope =
                resource.getResourceType().toString().equals("Patient")
                        || profiles.contains(group.groupReference());

        if (!inScope) return new MustHaveEvaluation.NotApplicable();
        if (!group.hasMustHave()) return new MustHaveEvaluation.Fulfilled();

        for (AnnotatedAttribute attr : group.attributes()) {
            if (!attr.mustHave()) continue;

            if (!Boolean.TRUE.equals(fulfilled(resource, attr))) {
                return new MustHaveEvaluation.Violated(attr);
            }
        }

        return new MustHaveEvaluation.Fulfilled();
    }


    /**
     * Returns the {@code meta.profile} values of {@code src} without version, which decide the groups it is in scope of.
     */
    public static Set<String> profiles(Resource src) {
        return src.getMeta().getProfile().stream()
                .map(CanonicalType::getValue)
                .map(ResourceUtils::stripVersion)
                .collect(Collectors.toSet());
    }

    public Boolean fulfilled(DomainResource src, AnnotatedAttribute attribute) {
        List<Base> elements;
        elements = fhirPath.evaluate(src, attribute.fhirPath());
        return !elements.isEmpty();
    }
}
