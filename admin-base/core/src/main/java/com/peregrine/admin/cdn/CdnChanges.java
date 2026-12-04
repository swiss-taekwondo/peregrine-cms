package com.peregrine.admin.cdn;

import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.RepositoryException;
import javax.jcr.version.VersionHistory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

import static com.peregrine.commons.util.PerConstants.ASSETS;
import static com.peregrine.commons.util.PerConstants.ASSET_PRIMARY_TYPE;
import static com.peregrine.commons.util.PerConstants.CONTENT;
import static com.peregrine.commons.util.PerConstants.JCR_CONTENT;
import static com.peregrine.commons.util.PerConstants.OBJECTS;
import static com.peregrine.commons.util.PerConstants.OBJECT_PRIMARY_TYPE;
import static com.peregrine.commons.util.PerConstants.PAGES;
import static com.peregrine.commons.util.PerConstants.PAGE_PRIMARY_TYPE;
import static com.peregrine.commons.util.PerConstants.PUBLISHED_LABEL;
import static com.peregrine.commons.util.PerConstants.TEMPLATES;
import static java.util.Objects.isNull;

/**
 * What one publish or unpublish changed, in the form the CDN publish endpoint takes:
 * {"purge": ["pages", "objects"], "write": [...], "remove": [...]}.
 *
 * <ul>
 *     <li>Page: purge pages; write (or remove) its .html and .data.json.</li>
 *     <li>Template: purge pages; write the shared pages.</li>
 *     <li>Object: purge pages and objects; write (or remove) its .infinity.json; write the shared pages.</li>
 *     <li>Asset that pages read while rendering (under a page asset path): as an asset,
 *     plus purge pages and write the shared pages.</li>
 *     <li>Asset (per:Asset, or a plain nt:file under assets): write (or remove) the file and write its folder's gallery listing (.dir.json). When its alt text,
 *     width or height differ from its previous Published version (or it is unpublished), also purge pages and
 *     objects, since news JSON and news cards embed those values.</li>
 * </ul>
 * Anything else (folders, object definitions, other tenants) is ignored.
 */
public final class CdnChanges {

    public static final String PURGE_PAGES = "pages";
    public static final String PURGE_OBJECTS = "objects";

    /** Plain files under assets (e.g. assets/nav/links.json, installed with a package rather than uploaded). */
    private static final String NT_FILE = "nt:file";

    private static final Logger LOGGER = LoggerFactory.getLogger(CdnChanges.class);

    private final String tenantRoot;
    private final List<String> sharedPaths;
    private final List<String> pageAssetPaths;
    private final Set<String> purge = new LinkedHashSet<>();
    private final Set<String> write = new LinkedHashSet<>();
    private final Set<String> remove = new LinkedHashSet<>();
    private boolean writeShared;

    public CdnChanges(final String tenant, final Collection<String> sharedPaths, final Collection<String> pageAssetPaths) {
        tenantRoot = "/" + CONTENT + "/" + tenant + "/";
        this.sharedPaths = new ArrayList<>(sharedPaths);
        this.pageAssetPaths = new ArrayList<>(pageAssetPaths);
    }

    public CdnChanges(final CdnPublisher publisher) {
        this(publisher.getTenant(), publisher.getSharedPaths(), publisher.getPageAssetPaths());
    }

    /** A published resource (the replicable's main resource: a page's or asset's jcr:content, or an object). */
    public void published(final Resource resource, final boolean assetMetadataChanged) {
        add(resource, false, assetMetadataChanged);
    }

    /** An unpublished resource. */
    public void unpublished(final Resource resource) {
        add(resource, true, true);
    }

    private void add(final Resource resource, final boolean removed, final boolean assetMetadataChanged) {
        final Resource item = JCR_CONTENT.equals(resource.getName()) ? resource.getParent() : resource;
        if (isNull(item) || !item.getPath().startsWith(tenantRoot)) {
            return;
        }

        final String path = item.getPath();
        final String section = path.substring(tenantRoot.length()).split("/", 2)[0];
        final String type = item.getValueMap().get("jcr:primaryType", String.class);
        final Set<String> target = removed ? remove : write;
        if (PAGE_PRIMARY_TYPE.equals(type) && PAGES.equals(section)) {
            purge.add(PURGE_PAGES);
            target.add(path + ".html");
            target.add(path + ".data.json");
        } else if (PAGE_PRIMARY_TYPE.equals(type) && TEMPLATES.equals(section)) {
            purge.add(PURGE_PAGES);
            writeShared = true;
        } else if (OBJECT_PRIMARY_TYPE.equals(type) && OBJECTS.equals(section)) {
            purge.add(PURGE_PAGES);
            purge.add(PURGE_OBJECTS);
            target.add(path + ".infinity.json");
            writeShared = true;
        } else if ((ASSET_PRIMARY_TYPE.equals(type) || NT_FILE.equals(type)) && ASSETS.equals(section)) {
            target.add(path);
            write.add(ResourceUtil.getParent(path) + ".dir.json");
            if (assetMetadataChanged) {
                purge.add(PURGE_PAGES);
                purge.add(PURGE_OBJECTS);
            }
            if (pageAssetPaths.stream().anyMatch(root -> path.equals(root) || path.startsWith(root + "/"))) {
                purge.add(PURGE_PAGES);
                writeShared = true;
            }
        }
    }

    /** The theme (components, CSS) changed: every page renders differently, so refresh them all. */
    public void allPagesChanged() {
        purge.add(PURGE_PAGES);
        writeShared = true;
    }

    public boolean isEmpty() {
        return purge.isEmpty() && write.isEmpty() && remove.isEmpty();
    }

    public List<String> getPurge() {
        return new ArrayList<>(purge);
    }

    /** Paths to write, shared pages included; never a path that is also removed. */
    public List<String> getWrite() {
        final Set<String> result = new LinkedHashSet<>(write);
        if (writeShared) {
            for (final String page : sharedPaths) {
                result.add(page + ".html");
                result.add(page + ".data.json");
            }
        }

        result.removeAll(remove);
        return new ArrayList<>(result);
    }

    public List<String> getRemove() {
        return new ArrayList<>(remove);
    }

    /** True for an asset's jcr:content (the main resource of an asset). */
    public static boolean isAssetContent(final Resource resource) {
        final Resource parent = resource.getParent();
        return JCR_CONTENT.equals(resource.getName()) && parent != null
                && ASSET_PRIMARY_TYPE.equals(parent.getValueMap().get("jcr:primaryType", String.class));
    }

    /**
     * Compares the alt text (with its translations), width and height of an asset's jcr:content with its current
     * Published version. Call it before the new version is created. No Published version yet, or any error, counts as
     * changed: the purge is then simply wider than needed.
     */
    public static boolean assetMetadataChanged(final Resource assetContent) {
        final Node node = assetContent.adaptTo(Node.class);
        if (isNull(node)) {
            return true;
        }

        try {
            if (!node.isNodeType("mix:versionable")) {
                return true;
            }

            final VersionHistory history = node.getSession().getWorkspace().getVersionManager().getVersionHistory(node.getPath());
            if (!history.hasVersionLabel(PUBLISHED_LABEL)) {
                return true;
            }

            final Node published = history.getVersionByLabel(PUBLISHED_LABEL).getFrozenNode();
            return !metadata(node).equals(metadata(published));
        } catch (final RepositoryException e) {
            LOGGER.warn("Could not compare {} with its Published version, treating its metadata as changed", assetContent.getPath(), e);
            return true;
        }
    }

    /** alt, width, height and each translation's alt, the values CDN object JSON and news cards embed. */
    private static String metadata(final Node content) throws RepositoryException {
        final StringBuilder result = new StringBuilder(property(content, "alt"));
        if (content.hasNode("metadata/per-data")) {
            final Node data = content.getNode("metadata/per-data");
            result.append('|').append(property(data, "width")).append('|').append(property(data, "height"));
        }

        if (content.hasNode("experiences")) {
            final TreeMap<String, String> translations = new TreeMap<>();
            for (final NodeIterator languages = content.getNode("experiences").getNodes(); languages.hasNext(); ) {
                final Node language = languages.nextNode();
                translations.put(language.getName(), property(language, "alt"));
            }

            result.append('|').append(translations);
        }

        return result.toString();
    }

    private static String property(final Node node, final String name) throws RepositoryException {
        return node.hasProperty(name) ? node.getProperty(name).getString() : "";
    }
}
