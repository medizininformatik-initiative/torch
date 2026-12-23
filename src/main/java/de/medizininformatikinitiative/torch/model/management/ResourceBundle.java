package de.medizininformatikinitiative.torch.model.management;

import de.medizininformatikinitiative.torch.model.extraction.ExtractionId;
import de.medizininformatikinitiative.torch.util.ResourceUtils;
import org.hl7.fhir.r4.model.DomainResource;
import org.hl7.fhir.r4.model.Resource;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Generic bundle that handles Resources
 *
 * @param resourceAttributeToParentResourceGroup     Bundle level map managing a resource group combination pointing to a ReferenceGroup calling it i.e. which context created this reference
 * @param resourceAttributeToChildResourceGroup      Bundle level map managing a resource group combination pointing to a ReferenceGroup it calls i.e. which resources are called because of that reference
 * @param resourceGroupValidity                      Is this reference valid i.e. has this reference
 * @param resourceAttributeValidity                  Manages the references pointing to a unique resource e.g. loaded by absolute url and pointing at something.
 * @param parentResourceGroupToResourceAttributesMap
 * @param childResourceGroupToResourceAttributesMap
 * @param cache
 * @param classifications                            classification per resource ID, see {@link ResourceClassification}
 */
public record ResourceBundle(
        ConcurrentHashMap<ResourceAttribute, Set<ResourceGroup>> resourceAttributeToParentResourceGroup,
        ConcurrentHashMap<ResourceAttribute, Set<ResourceGroup>> resourceAttributeToChildResourceGroup,
        ConcurrentHashMap<ResourceGroup, Boolean> resourceGroupValidity,
        ConcurrentHashMap<ResourceAttribute, Boolean> resourceAttributeValidity,
        ConcurrentHashMap<ResourceGroup, Set<ResourceAttribute>> parentResourceGroupToResourceAttributesMap,
        ConcurrentHashMap<ResourceGroup, Set<ResourceAttribute>> childResourceGroupToResourceAttributesMap,
        ConcurrentHashMap<ExtractionId, Optional<StoredResource>> cache,
        ConcurrentHashMap<ExtractionId, ResourceClassification> classifications) {

    public ResourceBundle() {
        this(new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    }

    /**
     * Gets the resource from cache.
     *
     * @param reference reference of the cached fhir resource
     * @return resource when in cache, optional.empty() when fetch was attempted but not successful
     * or null when reference is not known to cache.
     */
    public Optional<StoredResource> get(ExtractionId reference) {
        return cache.get(reference);
    }

    public void addAttributeToChild(ResourceAttribute attribute, ResourceGroup child) {
        // Link the child to the attribute in resourceAttributeToChildResourceGroup
        resourceAttributeToChildResourceGroup
                .computeIfAbsent(attribute, k -> ConcurrentHashMap.newKeySet())
                .add(child);

        // Ensure child-to-attribute mapping is updated
        childResourceGroupToResourceAttributesMap
                .computeIfAbsent(child, k -> ConcurrentHashMap.newKeySet())
                .add(attribute);
    }


    public void addAttributeToParent(ResourceAttribute attribute, ResourceGroup parent) {
        // Link the parent to the attribute in resourceAttributeToParentResourceGroup
        resourceAttributeToParentResourceGroup
                .computeIfAbsent(attribute, k -> ConcurrentHashMap.newKeySet())
                .add(parent);

        // Ensure parent-to-attribute mapping is updated
        parentResourceGroupToResourceAttributesMap
                .computeIfAbsent(parent, k -> ConcurrentHashMap.newKeySet())
                .add(attribute);
    }

    /**
     * Removes a parent resourceGroup for the given attribute.
     * If the resourceGroup is the last one in the set, the entire group is removed from the map.
     *
     * @param group     The resource group from which the attribute should be removed.
     * @param attribute The attribute to remove from the group.
     * @return true if the attribute was removed and the group became empty (or was absent); false otherwise.
     */
    public boolean removeParentRGFromAttribute(ResourceGroup group, ResourceAttribute attribute) {
        AtomicBoolean isEmpty = new AtomicBoolean(false);

        resourceAttributeToParentResourceGroup.computeIfPresent(attribute, (key, set) -> {
            set.remove(group);
            if (set.isEmpty()) {
                isEmpty.set(true);
                return null; // Remove key if set is empty
            }
            return set;
        });

        return isEmpty.get();
    }

    /**
     * Removes a attribute for the given parent resourceGroup.
     * If the resourceGroup is the last one in the set, the entire group is removed from the map.
     *
     * @param group     The resource group from which the attribute should be removed.
     * @param attribute The attribute to remove from the group.
     * @return true if the attribute was removed and the group became empty (or was absent); false otherwise.
     */
    public boolean removeAttributefromParentRG(ResourceGroup group, ResourceAttribute attribute) {
        return removeFromMap(group, attribute, parentResourceGroupToResourceAttributesMap);
    }

    public Boolean setResourceAttributeValid(ResourceAttribute attribute) {
        return resourceAttributeValidity.put(attribute, true);
    }

    public Boolean setResourceAttributeInValid(ResourceAttribute attribute) {
        return resourceAttributeValidity.put(attribute, false);
    }

    public boolean resourceAttributeValid(ResourceAttribute attribute) {
        return resourceAttributeValidity.getOrDefault(attribute, false);
    }

    /**
     * Removes a parent attribute for the given resource group.
     * If the attribute is the last one in the set, the entire group is removed from the map.
     *
     * @param group     The resource group from which the attribute should be removed.
     * @param attribute The attribute to remove from the group.
     * @return true if the attribute was removed and the group became empty (or was absent); false otherwise.
     */
    public boolean removeParentAttributeFromChildRG(ResourceGroup group, ResourceAttribute attribute) {
        return removeFromMap(group, attribute, childResourceGroupToResourceAttributesMap);
    }

    private boolean removeFromMap(ResourceGroup group, ResourceAttribute attribute, ConcurrentHashMap<ResourceGroup, Set<ResourceAttribute>> childResourceGroupToResourceAttributesMap) {
        AtomicBoolean isEmpty = new AtomicBoolean(false);


        childResourceGroupToResourceAttributesMap.computeIfPresent(group, (key, set) -> {
            set.remove(attribute);
            if (set.isEmpty()) {
                isEmpty.set(true);
                return null; // Remove key if set is empty
            }
            return set;
        });

        return isEmpty.get();
    }

    /**
     * Removes a child resourceGroup for an attribute calling it.
     * If the child resourceGroup is the last one in the set, the entire group is removed from the map.
     * An attribute without children is automatically invalid.
     *
     * @param group     The resource group from which the attribute should be removed.
     * @param attribute The attribute to remove from the group.
     * @return true if the attribute was removed and the group became empty (or was absent); false otherwise.
     */
    public boolean removeChildRGFromAttribute(ResourceGroup group, ResourceAttribute attribute) {
        AtomicBoolean isEmpty = new AtomicBoolean(false);

        resourceAttributeToChildResourceGroup.computeIfPresent(attribute, (key, set) -> {
            set.remove(group);
            if (set.isEmpty()) {
                setResourceAttributeInValid(attribute);
                isEmpty.set(true);
                return null; // Remove key if set is empty
            }
            return set;
        });

        return isEmpty.get();
    }

    public boolean put(Resource resource, String groupId, boolean valid) {
        return put(resource, ResourceStorage.LIVE, groupId, valid);
    }

    /**
     * Puts the resource, stored as {@code storage} says, unless a resource with its ID is already present, and records
     * the validity of the resource for the attribute group.
     *
     * @return whether no resource with the ID was present
     */
    public boolean put(Resource resource, ResourceStorage storage, String groupId, boolean valid) {
        ExtractionId resourceUrl;
        try {
            resourceUrl = ResourceUtils.getRelativeURL(resource);
            boolean isNew = !cache.containsKey(resourceUrl);
            ResourceGroup group = new ResourceGroup(resourceUrl, groupId);
            addResourceGroupValidity(group, valid);
            cache.computeIfAbsent(resourceUrl, id -> Optional.of(storage.store(resource)));
            return isNew;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Adds the wrapper into the underlying concurrent hashmap.
     * Generates from IDPart and ResourceType of the resource the relative url as key for the cache
     *
     * @param wrapper wrapper to be added to the resourcebundle
     * @return boolean containing info if the wrapper is new or updated.
     */
    public boolean put(ResourceGroupWrapper wrapper) {
        if (wrapper == null) {
            return false;
        }
        //set Cache Key to relative URL
        DomainResource resource = wrapper.resource();

        try {
            ExtractionId resourceUrl = ResourceUtils.getRelativeURL(resource);
            wrapper.groupSet().forEach(group -> addResourceGroupValidity(new ResourceGroup(resourceUrl, group), true));
            cache.put(resourceUrl, Optional.of(new StoredResource.Live(resource)));

            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public ConcurrentMap<ResourceGroup, Boolean> getInvalid() {
        ConcurrentHashMap<ResourceGroup, Boolean> invalidEntries = new ConcurrentHashMap<>();

        resourceGroupValidity.forEach((key, value) -> {
            if (Boolean.FALSE.equals(value)) { // If value is false, add to the new map
                invalidEntries.put(key, false);
            }
        });

        return invalidEntries;
    }

    public Boolean isValidResourceGroup(ResourceGroup group) {
        return resourceGroupValidity.get(group);
    }

    public Boolean addResourceGroupValidity(ResourceGroup group, boolean valid) {
        return resourceGroupValidity.put(group, valid);
    }

    public void remove(ExtractionId id) {
        cache.remove(id);
        classifications.remove(id);
    }

    public Boolean isEmpty() {
        return cache.isEmpty();
    }

    public boolean contains(ResourceGroup ref) {
        return resourceGroupValidity.containsKey(ref);
    }

    public boolean contains(ExtractionId ref) {
        return cache.containsKey(ref);
    }

    public boolean put(Resource resource) {
        return put(resource, ResourceStorage.LIVE);
    }

    /**
     * Puts the resource, stored as {@code storage} says, replacing a resource with the same ID and dropping its
     * classification.
     *
     * @return whether the resource has a usable ID and was put
     */
    public boolean put(Resource resource, ResourceStorage storage) {
        if (resource == null) {
            return false;
        }
        ExtractionId id;
        try {
            id = ResourceUtils.getRelativeURL(resource);
            cache.put(id, Optional.of(storage.store(resource)));
            classifications.remove(id);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }


    public void put(ExtractionId resourceReference) {
        cache.put(resourceReference, Optional.empty());
    }

    public Set<ResourceGroup> getValidResourceGroups() {
        return resourceGroupValidity().entrySet().stream()
                .filter(entry -> Boolean.TRUE.equals(entry.getValue()))
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
    }
}
