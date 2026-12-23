package com.peregrine.admin.cdn;

import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceResolver;
import org.apache.sling.api.resource.ResourceUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.RepositoryException;
import javax.jcr.version.VersionHistory;
import java.util.ArrayList;
import java.util.HashSet;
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
 *     <li>Template: purge pages; write the pages built from it (see below).</li>
 *     <li>Object: purge pages and objects; write (or remove) its .infinity.json; write what uses it.</li>
 *     <li>Asset (per:Asset, or a plain nt:file under assets): write (or remove) the file and write its folder's
 *     gallery listing (.dir.json). When its alt text, width or height differ from its previous Published version (or
 *     it is unpublished), also purge pages and objects and write what uses it: object copies and page models embed
 *     those values.</li>
 * </ul>
 * What uses an item is found by path (see {@link UsersFinder}): the objects, pages and templates with a property that
 * is its path or one of its folders. An object found is written with the pages that use it in turn (one level). A
 * template stands for the pages built from it (their "template" property names it), and for the templates built from
 * it in turn. Everything is written from its Published version, so unpublished edits stay unpublished.
 * Anything else (folders, object definitions, other tenants) is ignored.
 */
public final class CdnChanges {

    public static final String PURGE_PAGES = "pages";
    public static final String PURGE_OBJECTS = "objects";

    /** Plain files under assets (e.g. assets/nav/links.json, installed with a package rather than uploaded). */
    private static final String NT_FILE = "nt:file";

    private static final Logger LOGGER = LoggerFactory.getLogger(CdnChanges.class);

    private final String tenantRoot;
    private final Users users;
    private final Set<String> purge = new LinkedHashSet<>();
    private final Set<String> write = new LinkedHashSet<>();
    private final Set<String> remove = new LinkedHashSet<>();
    private final Set<String> expandedTemplates = new HashSet<>();

    /** What uses an item (an object, an asset or a template) at a path, see {@link UsersFinder}. */
    @FunctionalInterface
    public interface Users {
        UsersFinder.Users of(ResourceResolver resolver, String path);
    }

    private static final Users NO_USERS = (resolver, path) -> new UsersFinder.Users(List.of(), List.of());

    public CdnChanges(final String tenant) {
        this(tenant, NO_USERS);
    }

    public CdnChanges(final String tenant, final Users users) {
        tenantRoot = "/" + CONTENT + "/" + tenant + "/";
        this.users = users;
    }

    /** The publisher's tenant; each path's users are looked up once per publish. */
    public CdnChanges(final CdnPublisher publisher) {
        this(publisher.getTenant(), users(publisher.getTenant()));
    }

    /** For a tenant, looking up what uses each item like a publish does (the publish dialog's Shown on). */
    public static CdnChanges forTenant(final String tenant) {
        return new CdnChanges(tenant, users(tenant));
    }

    private static Users users(final String tenant) {
        final UsersFinder[] finder = new UsersFinder[1];
        return (resolver, path) -> {
            if (finder[0] == null) {
                finder[0] = new UsersFinder(resolver, tenant);
            }
            return finder[0].of(path);
        };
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
        final ResourceResolver resolver = item.getResourceResolver();
        final String section = path.substring(tenantRoot.length()).split("/", 2)[0];
        final String type = item.getValueMap().get("jcr:primaryType", String.class);
        final Set<String> target = removed ? remove : write;
        if (PAGE_PRIMARY_TYPE.equals(type) && PAGES.equals(section)) {
            purge.add(PURGE_PAGES);
            target.add(path + ".html");
            target.add(path + ".data.json");
        } else if (PAGE_PRIMARY_TYPE.equals(type) && TEMPLATES.equals(section)) {
            purge.add(PURGE_PAGES);
            writePages(resolver, List.of(path));
        } else if (OBJECT_PRIMARY_TYPE.equals(type) && OBJECTS.equals(section)) {
            purge.add(PURGE_PAGES);
            purge.add(PURGE_OBJECTS);
            target.add(path + ".infinity.json");
            // What uses this object, whether it was published or removed
            writeUsers(resolver, path);
        } else if ((ASSET_PRIMARY_TYPE.equals(type) || NT_FILE.equals(type)) && ASSETS.equals(section)) {
            target.add(path);
            write.add(ResourceUtil.getParent(path) + ".dir.json");
            if (assetMetadataChanged) {
                purge.add(PURGE_PAGES);
                purge.add(PURGE_OBJECTS);
                writeUsers(resolver, path);
            }
        }
    }

    /**
     * Writes what uses an item: the pages, and the objects with what uses them in turn (a page listing the news
     * items shows the image of each). Not further: an object's copy only embeds what it names itself.
     */
    private void writeUsers(final ResourceResolver resolver, final String path) {
        final UsersFinder.Users direct = users.of(resolver, path);
        writePages(resolver, direct.pages);
        for (final Resource object : direct.objects) {
            write.add(object.getPath() + ".infinity.json");
            writePages(resolver, users.of(resolver, object.getPath()).pages);
        }
    }

    /** Writes pages; a template stands for the pages and templates built from it, each template expanded once. */
    private void writePages(final ResourceResolver resolver, final List<String> pages) {
        for (final String page : pages) {
            if (!page.startsWith(tenantRoot + TEMPLATES + "/")) {
                write.add(page + ".html");
                write.add(page + ".data.json");
            } else if (expandedTemplates.add(page)) {
                writePages(resolver, users.of(resolver, page).pages);
            }
        }
    }

    public boolean isEmpty() {
        return purge.isEmpty() && write.isEmpty() && remove.isEmpty();
    }

    public List<String> getPurge() {
        return new ArrayList<>(purge);
    }

    /** Paths to write; never a path that is also removed. */
    public List<String> getWrite() {
        final Set<String> result = new LinkedHashSet<>(write);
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
