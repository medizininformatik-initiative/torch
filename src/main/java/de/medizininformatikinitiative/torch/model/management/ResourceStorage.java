package de.medizininformatikinitiative.torch.model.management;

import org.hl7.fhir.r4.model.Resource;

/**
 * How loaded resources are held in memory between loading and the final copy and redaction.
 */
public enum ResourceStorage {

    /**
     * As parsed objects: no encoding work, but the most memory.
     */
    LIVE {
        @Override
        public StoredResource store(Resource resource) {
            return new StoredResource.Live(resource);
        }
    },

    /**
     * As UTF-8 JSON, parsed again for the final copy and redaction.
     */
    BYTES {
        @Override
        public StoredResource store(Resource resource) {
            return StoredResource.Json.of(resource);
        }
    },

    /**
     * As deflated UTF-8 JSON: the least memory, at the cost of compressing and decompressing each resource.
     */
    COMPRESSED {
        @Override
        public StoredResource store(Resource resource) {
            return StoredResource.Compressed.of(resource);
        }
    };

    /**
     * Returns {@code resource} held in this form. An encoded form is a snapshot: later changes to {@code resource} are
     * not in it.
     */
    public abstract StoredResource store(Resource resource);
}
