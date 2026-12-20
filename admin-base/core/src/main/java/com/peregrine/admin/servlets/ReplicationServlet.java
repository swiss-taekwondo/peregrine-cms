package com.peregrine.admin.servlets;

/*-
 * #%L
 * admin base - Core
 * %%
 * Copyright (C) 2017 headwire inc.
 * %%
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 * #L%
 */

import com.peregrine.admin.cdn.CdnChanges;
import com.peregrine.admin.cdn.CdnPublisher;
import com.peregrine.admin.resource.AdminResourceHandler;
import com.peregrine.admin.resource.GeminiGeneration;
import com.peregrine.commons.util.PerConstants;
import com.peregrine.commons.util.PerUtil;
import com.peregrine.replication.Replication;
import com.peregrine.replication.Replication.ReplicationException;
import com.peregrine.replication.ReplicationUtil;
import com.peregrine.replication.ReplicationsContainerWithDefault;
import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceResolver;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.jcr.Node;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.servlet.Servlet;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import static com.peregrine.admin.servlets.AdminPaths.RESOURCE_TYPE_DO_REPLICATION;
import static com.peregrine.commons.util.PerConstants.*;
import static com.peregrine.commons.util.PerUtil.*;
import static java.lang.Boolean.parseBoolean;
import static javax.servlet.http.HttpServletResponse.SC_SERVICE_UNAVAILABLE;
import static org.apache.sling.api.servlets.ServletResolverConstants.SLING_SERVLET_METHODS;
import static org.apache.sling.api.servlets.ServletResolverConstants.SLING_SERVLET_RESOURCE_TYPES;
import static org.osgi.framework.Constants.SERVICE_DESCRIPTION;
import static org.osgi.framework.Constants.SERVICE_VENDOR;

/**
 * This servlet replicates the given resource with its JCR Content
 * and any references
 *
 * The API Definition can be found in the Swagger Editor configuration:
 *    ui.apps/src/main/content/jcr_root/perapi/definitions/admin.yaml
 *
 * It is invoked like this:
 *      curl -X POST "http://localhost:8080/perapi/admin/repl.json/content/themeclean" -H  "accept: application/json" -H  "content-type: application/x-www-form-urlencoded" -d "name=defaultRepl&quot;deep=false"
 *
 * Every publish runs synchronously, one at a time, and answers once it is done. Publishing labels each replicated
 * resource's current content as Published. When the tenant has an enabled CDN publishing config ({@link CdnPublisher})
 * the CDN is then told what changed; the response carries "cdn": true and, when that call failed, "cdnWarning".
 */
@Component(
    service = Servlet.class,
    property = {
        SERVICE_DESCRIPTION + EQUALS + PER_PREFIX + "Replication Servlet",
        SERVICE_VENDOR + EQUALS + PER_VENDOR,
        SLING_SERVLET_METHODS + EQUALS + POST,
        SLING_SERVLET_RESOURCE_TYPES + EQUALS + RESOURCE_TYPE_DO_REPLICATION
    }
)
@SuppressWarnings("serial")
public final class ReplicationServlet extends ReplicationServletBase {
    public static final String DEACTIVATE = "deactivate";
    public static final String RESOURCES = "resources";
    // The site wasn't updated (stkd-author failed or couldn't be reached): the old copies stay until the next publish
    public static final String CDN_WARNING = "The website was not updated. Publish it again in a few minutes, or ask an admin if this keeps happening";

    private static final long LOCK_TIMEOUT_SECONDS = 120;

    /** Publishes run one at a time: each one checks in versions and moves the Published labels. */
    private final ReentrantLock publishLock = new ReentrantLock(true);

    private final Logger logger = LoggerFactory.getLogger(getClass());

    @Reference
    private ReplicationsContainerWithDefault replications;

    @Reference
    private AdminResourceHandler resourceManagement;

    @Reference
    private GeminiGeneration geminiGeneration;

    @Reference(cardinality = ReferenceCardinality.MULTIPLE, policy = ReferencePolicy.DYNAMIC)
    private volatile List<CdnPublisher> cdnPublishers;

    protected ReplicationsContainerWithDefault getReplications() {
        return replications;
    }

    @Override
    protected Response performReplication(
            final Replication replication,
            final Request request,
            final Resource resource,
            final ResourceResolver resourceResolver
    ) throws IOException, ReplicationException, RepositoryException {
        final boolean deep = parseBoolean(request.getParameter("deep"));
        final boolean deactivate = parseBoolean(request.getParameter(DEACTIVATE));
        final String[] resources = Optional.ofNullable(request.getParameterValues(RESOURCES)).orElse(new String[0]);

        final String tenant = getTenantNameFromResource(resource);
        final CdnPublisher cdn = getCdnPublisher(tenant);
        if (cdn == null) {
            logger.info("No enabled 'Peregrine: CDN Publishing' config for tenant {}: the CDN is not notified", tenant);
        }
        final CdnChanges changes = cdn == null ? null : new CdnChanges(cdn);

        if (!lock()) {
            return new ErrorResponse()
                    .setHttpErrorCode(SC_SERVICE_UNAVAILABLE)
                    .setErrorMessage("Another publish is still running. Try again in a few minutes.");
        }
        final List<Resource> replicated;
        try {
            replicated = deactivate
                    ? deactivate(replication, resource, changes)
                    : publish(replication, resourceResolver, resource, deep, resources, changes);
        } finally {
            publishLock.unlock();
        }

        // Outside the lock: the CDN fetches the Published versions back from Peregrine
        return cdn == null
                ? prepareResponse(resource, replicated)
                : prepareCdnResponse(resource, replicated, cdn.publish(changes), cdn.isDryRun() ? changes : null);
    }

    private List<Resource> publish(
            final Replication replication,
            final ResourceResolver resourceResolver,
            final Resource resource,
            final boolean deep,
            final String[] resources,
            final CdnChanges cdnChanges
    ) throws IOException, ReplicationException, RepositoryException {
        List<Resource> toBeReplicated = new LinkedList<>();
        final PerUtil.ResourceChecker tenantChecker = new ReplicationUtil.TenantOwnedResourceChecker(resource);
        listMissingResources(resource, tenantChecker, deep, toBeReplicated);
        for (final Resource r : Arrays.stream(resources)
                .map(resourceResolver::getResource)
                .filter(Objects::nonNull)
                .collect(Collectors.toList())) {
            listMissingResources(r, tenantChecker, deep, toBeReplicated);
        }

        // Remove source from the list if it's an assets folder
        if (resourceManagement.isAssetsFolder(resource)) {
            toBeReplicated.remove(resource);
        }

        toBeReplicated = replication.prepare(toBeReplicated);

        // Sort the list to prioritize per:Asset resources
        toBeReplicated.sort((r1, r2) -> {
            boolean isAsset1 = isAsset(r1);
            boolean isAsset2 = isAsset(r2);
            if (isAsset1 && !isAsset2) return -1;
            if (!isAsset1 && isAsset2) return 1;
            return 0;
        });

        logger.info("Replication triggered. Preparing {} resources for processing.", toBeReplicated.size());

        // Generate AI content for assets before versioning
        for (Resource r : toBeReplicated) {
            if (isAsset(r)) {
                try {
                    logger.info("Triggering AI metadata generation for asset: {}", r.getPath());
                    final long started = System.currentTimeMillis();
                    geminiGeneration.generateAndApplyAltTextAndTranslations(r.adaptTo(Node.class), resourceResolver);
                    logger.info("AI metadata generation for {} took {} ms", r.getPath(), System.currentTimeMillis() - started);
                } catch (Exception e) {
                    logger.error("Failed to generate AI alt text/translations for asset: {}", r.getPath(), e);
                }
            }
        }

        // Save the session to persist new AI-generated properties
        resourceResolver.adaptTo(Session.class).save();

        streamReplicableResources(toBeReplicated)
                .forEach(r -> {
                    final String p = r.getPath();
                    // Compared before the new Published version replaces the previous one
                    final boolean assetMetadataChanged = cdnChanges != null && CdnChanges.isAssetContent(r)
                            && CdnChanges.assetMetadataChanged(r);
                    try {
                        resourceManagement.createVersion(resourceResolver, p, PerConstants.PUBLISHED_LABEL);
                    } catch (final AdminResourceHandler.ManagementException e) {
                        logger.trace("Unable to create a version for path: {} ", p, e);
                    }
                    if (cdnChanges != null) {
                        cdnChanges.published(r, assetMetadataChanged);
                    }
                });

        return replication.replicate(toBeReplicated);
    }

    private List<Resource> deactivate(
            final Replication replication,
            final Resource resource,
            final CdnChanges cdnChanges
    ) throws ReplicationException {
        final List<Resource> deactivated = replication.deactivate(resource);
        for (final Resource r : streamReplicableResources(deactivated).collect(Collectors.toList())) {
            resourceManagement.deleteVersionLabel(r, PerConstants.PUBLISHED_LABEL);
            if (cdnChanges != null) {
                cdnChanges.unpublished(r);
            }
        }

        return deactivated;
    }

    private boolean lock() {
        try {
            return publishLock.tryLock(LOCK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The enabled CDN publishing config of the tenant, or null: the tenant then isn't published to the CDN. */
    private CdnPublisher getCdnPublisher(final String tenant) {
        final List<CdnPublisher> publishers = cdnPublishers;
        if (publishers == null || tenant == null) {
            return null;
        }

        return publishers.stream()
                .filter(CdnPublisher::isEnabled)
                .filter(p -> tenant.equals(p.getTenant()))
                .findFirst()
                .orElse(null);
    }

    /** dryRunChanges, when not null, are reported as "cdnChanges" (dry run only, for testing). */
    private static Response prepareCdnResponse(
            final Resource resource,
            final List<Resource> replicatedStuff,
            final boolean cdnOk,
            final CdnChanges dryRunChanges
    ) throws IOException {
        final JsonResponse answer = new JsonResponse();
        answer.writeAttribute("sourceName", resource.getName());
        answer.writeAttribute("sourcePath", resource.getPath());
        answer.writeAttribute("cdn", true);
        if (!cdnOk) {
            answer.writeAttribute("cdnWarning", CDN_WARNING);
        }
        if (dryRunChanges != null) {
            answer.writeObject("cdnChanges");
            writeStrings(answer, "purge", dryRunChanges.getPurge());
            writeStrings(answer, "write", dryRunChanges.getWrite());
            writeStrings(answer, "remove", dryRunChanges.getRemove());
            answer.writeClose();
        }
        answer.writeArray(REPLICATES);
        for (final Resource r : replicatedStuff) {
            answer.writeObject();
            answer.writeAttribute(NAME, r.getName());
            answer.writeAttribute(PATH, r.getPath());
            answer.writeClose();
        }

        answer.writeClose();
        return answer;
    }

    private static void writeStrings(final JsonResponse answer, final String name, final List<String> values) throws IOException {
        answer.writeArray(name);
        for (final String value : values) {
            answer.writeString(value);
        }
        answer.writeClose();
    }

    private boolean isAsset(Resource resource) {
        if (resource != null) {
            Node node = resource.adaptTo(Node.class);
            try {
                return node != null && node.isNodeType("per:Asset");
            } catch (RepositoryException e) {
                logger.warn("Failed to check node type", e);
            }
        }
        return false;
    }

}
