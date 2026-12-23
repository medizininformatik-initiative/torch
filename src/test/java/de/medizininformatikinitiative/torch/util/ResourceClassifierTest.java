package de.medizininformatikinitiative.torch.util;

import ca.uhn.fhir.context.FhirContext;
import de.medizininformatikinitiative.torch.diagnostics.MustHaveEvaluation;
import de.medizininformatikinitiative.torch.exceptions.MustHaveViolatedException;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttribute;
import de.medizininformatikinitiative.torch.model.crtdl.annotated.AnnotatedAttributeGroup;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.model.management.ResourceBundle;
import de.medizininformatikinitiative.torch.model.management.ResourceClassification;
import org.hl7.fhir.r4.model.Condition;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourceClassifierTest {

    private static final FhirContext CTX = FhirContext.forR4();
    private static final String DIAGNOSIS = "http://example.org/Diagnosis";
    private static final String OTHER = "http://example.org/Other";

    private static final AnnotatedAttribute SUBJECT =
            new AnnotatedAttribute("Condition.subject", "Condition.subject", true, List.of("patients"));
    private static final AnnotatedAttribute ASSERTER =
            new AnnotatedAttribute("Condition.asserter", "Condition.asserter", true, List.of("patients"));
    private static final AnnotatedAttribute ONSET =
            new AnnotatedAttribute("Condition.onset", "Condition.onset", true);
    private static final AnnotatedAttribute CODE =
            new AnnotatedAttribute("Condition.code", "Condition.code", true);

    private final ProfileMustHaveChecker checker = new ProfileMustHaveChecker(CTX);
    private final ReferenceExtractor extractor = new ReferenceExtractor(CTX);
    private final ResourceClassifier classifier = new ResourceClassifier(checker, extractor);

    private static AnnotatedAttributeGroup group(String id, String resourceType, String profile,
                                                 AnnotatedAttribute... attributes) {
        return new AnnotatedAttributeGroup(id, resourceType, profile, List.of(attributes), List.of());
    }

    private static Condition condition(String profile) {
        Condition condition = new Condition();
        condition.setId("c1");
        condition.getMeta().addProfile(profile);
        condition.setSubject(new Reference("Patient/p1"));
        return condition;
    }

    private ResourceClassification classify(org.hl7.fhir.r4.model.Resource resource,
                                            Map<String, AnnotatedAttributeGroup> groupMap) {
        return classifier.classification(new ResourceBundle(), resource, groupMap);
    }

    @Test
    void groupOfMatchingProfile_hasReferencesAsExtracted() throws Exception {
        var diagnoses = group("diagnoses", "Condition", DIAGNOSIS, SUBJECT);
        var groupMap = Map.of("diagnoses", diagnoses);
        var condition = condition(DIAGNOSIS);

        var classified = classify(condition, groupMap).group("diagnoses");

        assertThat(classified.mustHave()).isEqualTo(new MustHaveEvaluation.Fulfilled());
        assertThat(classified.references()).isEqualTo(extractor.extract(condition, groupMap, "diagnoses"));
        assertThat(classified.references().getFirst().references())
                .containsExactly(ExtractionId.fromRelativeUrl("Patient/p1"));
        assertThat(classified.violatedReferenceAttribute()).isEmpty();
    }

    @Test
    void versionedProfile_matchesGroupWithoutVersion() {
        var diagnoses = group("diagnoses", "Condition", DIAGNOSIS, SUBJECT);
        var condition = condition(DIAGNOSIS + "|2025.0.0");

        assertThat(classify(condition, Map.of("diagnoses", diagnoses)).group("diagnoses").mustHave())
                .isEqualTo(new MustHaveEvaluation.Fulfilled());
    }

    @Test
    void groupOfOtherProfile_isNotApplicable() {
        var other = group("other", "Condition", OTHER, SUBJECT);
        var condition = condition(DIAGNOSIS);

        var classified = classify(condition, Map.of("other", other)).group("other");

        assertThat(classified.mustHave()).isEqualTo(checker.evaluateFirst(condition, other))
                .isEqualTo(new MustHaveEvaluation.NotApplicable());
        assertThat(classified.references()).isEmpty();
    }

    @Test
    void unknownGroup_isNotApplicable() {
        var classified = classify(condition(DIAGNOSIS), Map.of()).group("unknown");

        assertThat(classified.mustHave()).isEqualTo(new MustHaveEvaluation.NotApplicable());
        assertThat(classified.references()).isEmpty();
    }

    @Test
    void mustHaveViolation_isFirstViolatedAttributeInGroupOrder() {
        var diagnoses = group("diagnoses", "Condition", DIAGNOSIS, SUBJECT, ONSET, CODE);
        var condition = condition(DIAGNOSIS);

        var classified = classify(condition, Map.of("diagnoses", diagnoses)).group("diagnoses");

        assertThat(classified.mustHave()).isEqualTo(checker.evaluateFirst(condition, diagnoses))
                .isEqualTo(new MustHaveEvaluation.Violated(ONSET));
        assertThat(classified.references()).isEmpty();
    }

    @Test
    void mustHaveReferenceWithoutReference_isViolatedReferenceAttribute() {
        var diagnoses = group("diagnoses", "Condition", DIAGNOSIS, SUBJECT, ASSERTER);
        var groupMap = Map.of("diagnoses", diagnoses);
        var condition = condition(DIAGNOSIS);
        condition.setAsserter(new Reference().setDisplay("Dr. Who"));

        var classified = classify(condition, groupMap).group("diagnoses");

        assertThat(classified.mustHave()).isEqualTo(new MustHaveEvaluation.Fulfilled());
        assertThatThrownBy(() -> extractor.extract(condition, groupMap, "diagnoses"))
                .isInstanceOf(MustHaveViolatedException.AttributeViolated.class);
        assertThat(classified.violatedReferenceAttribute()).contains("Condition.asserter");
        assertThat(classified.references()).isEmpty();
    }

    @Test
    void patient_isInScopeOfGroupsOfAnyType() throws Exception {
        var patients = group("patients", "Patient", "http://example.org/Patient");
        var diagnoses = group("diagnoses", "Condition", DIAGNOSIS, CODE);
        var groupMap = Map.of("patients", patients, "diagnoses", diagnoses);
        var patient = new Patient();
        patient.setId("p1");

        var classification = classify(patient, groupMap);

        assertThat(classification.group("patients").mustHave()).isEqualTo(new MustHaveEvaluation.Fulfilled());
        assertThat(classification.group("patients").references()).isEqualTo(extractor.extract(patient, groupMap, "patients"));
        assertThat(classification.group("diagnoses").mustHave()).isEqualTo(checker.evaluateFirst(patient, diagnoses))
                .isEqualTo(new MustHaveEvaluation.Violated(CODE));
    }

    @Test
    void resourceIsClassifiedOncePerIdInHolder() {
        var diagnoses = group("diagnoses", "Condition", DIAGNOSIS, SUBJECT);
        var groupMap = Map.of("diagnoses", diagnoses);
        var holder = new ResourceBundle();

        var first = classifier.classification(holder, condition(DIAGNOSIS), groupMap);
        var second = classifier.classification(holder, condition(OTHER), groupMap);

        assertThat(second).isSameAs(first);
        assertThat(holder.classifications()).containsOnlyKeys(ExtractionId.fromRelativeUrl("Condition/c1"));
    }

    @Test
    void removingResourceRemovesItsClassification() {
        var holder = new ResourceBundle();
        var condition = condition(DIAGNOSIS);
        holder.put(condition);
        classifier.classification(holder, condition, Map.of());

        holder.remove(ExtractionId.fromRelativeUrl("Condition/c1"));

        assertThat(holder.classifications()).isEmpty();
    }

    @Test
    void groupWithoutViolation_hasNoViolatedReferenceAttribute() {
        var classified = classify(condition(DIAGNOSIS), Map.of("diagnoses", group("diagnoses", "Condition", DIAGNOSIS)))
                .group("diagnoses");

        assertThat(classified.violatedReferenceAttribute()).isEqualTo(Optional.empty());
    }
}
