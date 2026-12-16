package de.medizininformatikinitiative.torch.service;

import de.medizininformatikinitiative.torch.management.CompartmentManager;
import de.medizininformatikinitiative.torch.model.extraction.ExtractionResourceBundle;
import de.medizininformatikinitiative.torch.model.extraction.ResourceExtractionInfo;
import org.springframework.stereotype.Component;

@Component
public class PatientBatchToCoreBundleWriter {

    private final CompartmentManager compartmentManager;

    public PatientBatchToCoreBundleWriter(CompartmentManager compartmentManager) {
        this.compartmentManager = compartmentManager;
    }

    /**
     * Merges a single patient's bundle into the given {@code coreBundle}. Only resources whose keys are *not* part
     * of the compartment (as defined by {@link CompartmentManager}) are merged.
     * <p>
     * Rules:
     * <ul>
     *   <li>Merge {@code extractionInfoMap} keys only if outside the compartment</li>
     *   <li>Deep-merge {@link ResourceExtractionInfo} using {@code ResourceExtractionInfo::merge}</li>
     *   <li>Put cache entries only when key is outside compartment</li>
     * </ul>
     *
     * @param coreBundle    core bundle to merge into
     * @param patientBundle the patient's bundle
     */
    public void mergePatientBundle(ExtractionResourceBundle coreBundle, ExtractionResourceBundle patientBundle) {
        patientBundle.extractionInfoMap().forEach((key, info) -> {
            if (!compartmentManager.isInCompartment(key)) {
                coreBundle.extractionInfoMap().merge(
                        key,
                        info,
                        ResourceExtractionInfo::merge
                );
            }
        });
        patientBundle.cache().forEach((key, value) -> {
            if (!compartmentManager.isInCompartment(key)) {
                coreBundle.cache().put(key, value);
            }
        });
    }


    /**
     * Merges the batch’s own core bundle (which is already compartment-filtered)
     * into the given {@code coreBundle}.
     * <p>
     * Rules:
     * <ul>
     *   <li>Deep-merge extraction info using {@code ResourceExtractionInfo::merge}</li>
     *   <li>Put all cache entries, including unresolved ones</li>
     *   <li>Assumes all keys are safe because the batch-level core bundle already
     *       excludes compartment resources</li>
     * </ul>
     *
     * @param coreBundle       core bundle to merge into
     * @param sourceCoreBundle the batch’s compartment-filtered core bundle
     */
    public void mergeSourceCoreBundle(
            ExtractionResourceBundle coreBundle,
            ExtractionResourceBundle sourceCoreBundle
    ) {

        // extractionInfoMap
        sourceCoreBundle.extractionInfoMap().forEach((key, info) ->
                coreBundle.extractionInfoMap().merge(
                        key,
                        info,
                        ResourceExtractionInfo::merge
                )
        );

        // cache
        sourceCoreBundle.cache().forEach((key, value) -> {
            coreBundle.cache().put(key, value);
        });
    }
}
