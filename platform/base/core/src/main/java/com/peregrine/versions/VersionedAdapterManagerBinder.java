package com.peregrine.versions;

import org.apache.sling.api.adapter.AdapterManager;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;

/**
 * Gives the versioning wrappers access to Sling's AdapterManager, so that adaptTo() on a VersionedResource or on the
 * VersioningResourceResolver adapts the wrapper itself (and Sling Models read the labelled version) instead of the
 * current (draft) resource it wraps. Same pattern Sling uses for SlingAdaptable.
 */
@Component(immediate = true)
public final class VersionedAdapterManagerBinder {

    private static volatile AdapterManager adapterManager;

    @Reference
    private AdapterManager manager;

    static AdapterManager getAdapterManager() {
        return adapterManager;
    }

    @Activate
    void activate() {
        adapterManager = manager;
    }

    @Deactivate
    void deactivate() {
        adapterManager = null;
    }

}
