package com.peregrine.admin.cdn;

/**
 * Tells the CDN (the stkd-author Worker's publish endpoint) what a publish or unpublish changed, so it can copy the
 * Published versions to its storage and purge its caches before the publish reports success.
 *
 * One instance per tenant, configured in the Felix console ("Peregrine: CDN Publishing"). A tenant without an enabled
 * instance keeps publishing the way it did before.
 */
public interface CdnPublisher {

    String getTenant();

    boolean isEnabled();

    /** No publish endpoint: notifications are only logged (and reported in the publish response). */
    boolean isDryRun();

    /**
     * Sends the changes, in calls of at most 500 paths, with retries.
     *
     * @return true when the CDN confirmed every call; false when it still failed after the retries
     */
    boolean publish(CdnChanges changes);
}
