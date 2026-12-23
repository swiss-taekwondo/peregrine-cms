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

import static com.peregrine.admin.servlets.AdminPaths.RESOURCE_TYPE_REF_BY;
import static com.peregrine.admin.servlets.ReferenceServletUtils.addBasicProps;
import static com.peregrine.admin.servlets.ReferenceServletUtils.addBasicSourceProps;
import static com.peregrine.admin.servlets.ReferenceServletUtils.addReplicationProps;
import static com.peregrine.admin.servlets.ReferenceServletUtils.badRequest;
import static com.peregrine.admin.servlets.ReferenceServletUtils.getChecker;
import static com.peregrine.commons.util.PerConstants.ASSET_PRIMARY_TYPE;
import static com.peregrine.commons.util.PerConstants.JCR_CONTENT;
import static com.peregrine.commons.util.PerConstants.JSON;
import static com.peregrine.commons.util.PerConstants.OBJECT_PRIMARY_TYPE;
import static com.peregrine.commons.util.PerConstants.PATH;
import static com.peregrine.commons.util.PerUtil.EQUALS;
import static com.peregrine.commons.util.PerUtil.GET;
import static com.peregrine.commons.util.PerUtil.PER_PREFIX;
import static com.peregrine.commons.util.PerUtil.PER_VENDOR;
import static java.util.Objects.isNull;
import static org.apache.sling.api.servlets.ServletResolverConstants.SLING_SERVLET_METHODS;
import static org.apache.sling.api.servlets.ServletResolverConstants.SLING_SERVLET_RESOURCE_TYPES;
import static org.apache.sling.api.servlets.ServletResolverConstants.SLING_SERVLET_SELECTORS;
import static org.osgi.framework.Constants.SERVICE_DESCRIPTION;
import static org.osgi.framework.Constants.SERVICE_VENDOR;

import com.peregrine.admin.cdn.CdnChanges;
import com.peregrine.admin.cdn.UsersFinder;
import com.peregrine.commons.servlets.AbstractBaseServlet;
import com.peregrine.reference.ReferenceLister;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.servlet.Servlet;
import org.apache.sling.api.resource.Resource;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

/**
 * Provides a list of references that have a reference to the
 * given resource (which resources point to the given resources)
 *
 * The API Definition can be found in the Swagger Editor configuration:
 *    ui.apps/src/main/content/jcr_root/perapi/definitions/admin.yaml
 */
@Component(
    service = Servlet.class,
    property = {
        SERVICE_DESCRIPTION + EQUALS + PER_PREFIX + "Referenced By Lister Servlet",
        SERVICE_VENDOR + EQUALS + PER_VENDOR,
        SLING_SERVLET_METHODS + EQUALS + GET,
        SLING_SERVLET_RESOURCE_TYPES + EQUALS + RESOURCE_TYPE_REF_BY,
        SLING_SERVLET_SELECTORS + EQUALS + JSON
    }
)
@SuppressWarnings("serial")
public class ReferencedByListerServlet extends AbstractBaseServlet {

    public static final String REFERENCED_BY = "referencedBy";
    public static final String PROPERTY_NAME = "propertyName";
    public static final String PROPERTY_PATH = "propertyPath";
    /**
     * Updated on the site when the source is published (an object, or an asset whose alt text, width or height
     * changed): what names it or one of its folders, and what uses the objects among them.
     */
    public static final String SHOWN_ON = "shownOn";

    @Reference
    private ReferenceLister referenceLister;

    @Override
    protected Response handleRequest(Request request) throws IOException {
        final String sourcePath = request.getParameter(PATH);
        final Resource source = request.getResourceResolver().getResource(sourcePath);
        if (isNull(source)) {
            return badRequest(sourcePath);
        }

        final JsonResponse answer = new JsonResponse();
        addBasicSourceProps(source, answer);
        addReplicationProps(source, answer);
        final List<com.peregrine.reference.Reference> references = referenceLister.getReferencedByList(source, getChecker(request));
        final Set<String> listed = new HashSet<>();
        answer.writeArray(REFERENCED_BY);
        for (final com.peregrine.reference.Reference reference : references) {
            final Resource refResource = reference.getResource();
            // An object's "path" is Peregrine's bookkeeping (where it was created or copied from), not a use
            final boolean bookkeeping = "path".equals(reference.getPropertyName())
                    && OBJECT_PRIMARY_TYPE.equals(refResource.getValueMap().get("jcr:primaryType", String.class));
            if (bookkeeping || isSelf(source, refResource) || !listed.add(refResource.getPath())) {
                continue;
            }

            answer.writeObject();
            addBasicProps(refResource, answer);
            addReplicationProps(refResource, answer);
            answer.writeAttribute(PROPERTY_NAME, reference.getPropertyName());
            answer.writeAttribute(PROPERTY_PATH, reference.getPropertyResource().getPath());
            answer.writeClose();
        }

        // An asset or object is also used by what names one of its folders (a news item's gallery, a page listing the
        // clubs), found by path like the CDN publish does (see UsersFinder). Only here: moving an item rewrites the
        // references the lister returns, and a folder reference must not be rewritten.
        final String type = source.getValueMap().get("jcr:primaryType", String.class);
        if (ASSET_PRIMARY_TYPE.equals(type) || OBJECT_PRIMARY_TYPE.equals(type)) {
            final UsersFinder.Users users = new UsersFinder(source.getResourceResolver(), tenantOf(source)).of(source.getPath());
            final List<Resource> using = new ArrayList<>(users.objects);
            for (final String page : users.pages) {
                final Resource pageResource = source.getResourceResolver().getResource(page);
                if (pageResource != null) {
                    using.add(pageResource);
                }
            }

            for (final Resource user : using) {
                if (isSelf(source, user) || !listed.add(user.getPath())) {
                    continue;
                }

                answer.writeObject();
                addBasicProps(user, answer);
                addReplicationProps(user, answer);
                answer.writeClose();
            }
        }
        answer.writeClose();

        // Rewritten by the CDN publish with the source, not published (see UsersFinder and CdnChanges)
        answer.writeArray(SHOWN_ON);
        for (final String path : shownOn(source)) {
            final Resource shown = source.getResourceResolver().getResource(path);
            answer.writeObject();
            if (shown != null) {
                addBasicProps(shown, answer);
            } else {
                answer.writeAttribute(PATH, path);
            }
            answer.writeClose();
        }
        answer.writeClose();

        return answer;
    }

    /** The source itself or something inside it (its own content naming one of its folders doesn't use it). */
    private static boolean isSelf(final Resource source, final Resource resource) {
        return resource.getPath().equals(source.getPath()) || resource.getPath().startsWith(source.getPath() + "/");
    }

    private static String tenantOf(final Resource source) {
        final String[] segments = source.getPath().split("/");
        return segments.length > 2 ? segments[2] : "";
    }

    /**
     * What the CDN publish writes with the source besides the source itself (see CdnChanges): exactly what publishing it
     * would write, as content paths (a template: the pages built from it; an object, or an asset whose alt text, width
     * or height changed: what uses it). Its own copy and its folder's gallery listing aren't listed.
     */
    private static Set<String> shownOn(final Resource source) {
        final String type = source.getValueMap().get("jcr:primaryType", String.class);
        final Resource content = source.getChild(JCR_CONTENT);
        final boolean changedAsset = ASSET_PRIMARY_TYPE.equals(type) && content != null && CdnChanges.assetMetadataChanged(content);
        final CdnChanges changes = CdnChanges.forTenant(tenantOf(source));
        changes.published(source, changedAsset);

        final Set<String> paths = new LinkedHashSet<>();
        for (final String path : changes.getWrite()) {
            if (path.endsWith(".dir.json")) {
                continue;
            }

            final String item = path.replaceAll("\\.(html|data\\.json|infinity\\.json)$", "");
            if (!item.equals(source.getPath())) {
                paths.add(item);
            }
        }

        return paths;
    }

}
