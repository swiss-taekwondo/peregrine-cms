package com.peregrine.admin.cdn;

import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.jcr.query.Query;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.peregrine.commons.util.PerConstants.JCR_CONTENT;
import static com.peregrine.commons.util.PerConstants.OBJECT_PRIMARY_TYPE;

/**
 * Finds what uses an object or an asset, by path prefix: the objects, pages and templates with a property that is the
 * item's path or the path of one of its folders. So a page whose cards list /content/stkd/objects/clubs uses every
 * club, a news item whose gallery is an assets folder uses every image in it, a club whose hero is an image uses that
 * image, and an object that names another object uses it. Nothing is specific to an object type or a property name:
 * a new object type with an assets folder or a reference to other objects is found the same way.
 *
 * Used by the CDN publish (what uses an item is written with it, so visitors get it current at once) and by the
 * publish dialog (listed under Shown on; they are not published, so their unpublished edits stay).
 *
 * One finder per publish: each path's lookup is done once (publishing a folder of clubs looks up the clubs folder
 * once).
 */
public final class UsersFinder {

    // The same full-text lookup as Peregrine's referenced-by list; the exact match is checked on each result
    private static final String QUERY = "select * from [nt:base] as s where isdescendantnode('%s') and contains(s.*, '%s')";
    private static final List<String> SECTIONS = List.of("objects", "pages", "templates");
    /** The sections whose folders group what they hold (an assets folder, an objects folder). */
    private static final List<String> FOLDER_SECTIONS = List.of("assets", "objects");

    private static final Logger LOGGER = LoggerFactory.getLogger(UsersFinder.class);

    /** The objects, and the pages or templates (content paths without extension), that use an item. */
    public static final class Users {
        public final List<Resource> objects;
        public final List<String> pages;

        public Users(final List<Resource> objects, final List<String> pages) {
            this.objects = objects;
            this.pages = pages;
        }
    }

    private final ResourceResolver resolver;
    private final String tenant;
    private final Map<String, List<Resource>> naming = new HashMap<>();

    public UsersFinder(final ResourceResolver resolver, final String tenant) {
        this.resolver = resolver;
        this.tenant = tenant;
    }

    /** What uses the item at path (never the item itself or what is inside it). */
    public Users of(final String path) {
        final List<String> paths = pathsOf(path, tenant);
        final Map<String, Resource> objects = new LinkedHashMap<>();
        final Set<String> pages = new LinkedHashSet<>();
        for (final String section : SECTIONS) {
            final String root = "/content/" + tenant + "/" + section;
            for (final String named : paths) {
                for (final Resource node : naming(root, named)) {
                    if (node.getPath().equals(path) || node.getPath().startsWith(path + "/")) {
                        continue;
                    }

                    if ("objects".equals(section)) {
                        final Resource object = objectOf(node, root);
                        if (object != null && !object.getPath().equals(path)) {
                            objects.putIfAbsent(object.getPath(), object);
                        }
                    } else {
                        final String page = pageOf(node.getPath(), tenant);
                        if (page != null) {
                            pages.add(page);
                        }
                    }
                }
            }
        }

        return new Users(new ArrayList<>(objects.values()), new ArrayList<>(pages));
    }

    /** The nodes under root with a property that is exactly the path; looked up once per path. */
    private List<Resource> naming(final String root, final String path) {
        return naming.computeIfAbsent(root + "|" + path, key -> {
            final List<Resource> nodes = new ArrayList<>();
            try {
                final Iterator<Resource> found = resolver.findResources(String.format(QUERY, root, path.replace("'", "''")), Query.JCR_SQL2);
                while (found.hasNext()) {
                    final Resource node = found.next();
                    if (names(node.getValueMap(), List.of(path))) {
                        nodes.add(node);
                    }
                }
            } catch (final RuntimeException e) {
                LOGGER.warn("Could not look up what names {} under {}: {}", path, root, e.toString());
            }

            return nodes;
        });
    }

    /**
     * The paths that name an item: its own and, under assets or objects, those of its folders below the section root,
     * nearest first (/content/stkd/objects/news/2026/cup -> itself, news/2026, news).
     */
    public static List<String> pathsOf(final String path, final String tenant) {
        final List<String> paths = new ArrayList<>();
        paths.add(path);
        for (final String section : FOLDER_SECTIONS) {
            final String root = "/content/" + tenant + "/" + section;
            if (path.startsWith(root + "/")) {
                String folder = path.substring(0, path.lastIndexOf('/'));
                while (folder.length() > root.length()) {
                    paths.add(folder);
                    folder = folder.substring(0, folder.lastIndexOf('/'));
                }
            }
        }

        return paths;
    }

    /** The page or template a node belongs to (/content/stkd/pages/clubs/jcr:content/... -> /content/stkd/pages/clubs). */
    static String pageOf(final String nodePath, final String tenant) {
        for (final String section : List.of("pages", "templates")) {
            if (nodePath.startsWith("/content/" + tenant + "/" + section + "/")) {
                final int content = nodePath.indexOf("/" + JCR_CONTENT);
                return content < 0 ? null : nodePath.substring(0, content);
            }
        }

        return null;
    }

    /** The object a node belongs to: the node itself or its nearest per:Object ancestor under the objects root. */
    static Resource objectOf(final Resource node, final String objectsRoot) {
        for (Resource current = node; current != null && current.getPath().startsWith(objectsRoot + "/"); current = current.getParent()) {
            if (OBJECT_PRIMARY_TYPE.equals(current.getValueMap().get("jcr:primaryType", String.class))) {
                return current;
            }
        }

        return null;
    }

    /**
     * Peregrine's own bookkeeping on an object: "path" holds where it was created (its own path, or the object it
     * was copied from), not something it shows.
     */
    static final String BOOKKEEPING_PATH = "path";

    /**
     * True when one of the properties is exactly one of the paths (a trailing slash aside), Peregrine's "path"
     * bookkeeping aside.
     */
    static boolean names(final Map<String, Object> properties, final List<String> paths) {
        for (final Map.Entry<String, Object> property : properties.entrySet()) {
            if (BOOKKEEPING_PATH.equals(property.getKey())) {
                continue;
            }

            final Object value = property.getValue();
            final Object[] values = value instanceof Object[] ? (Object[]) value : new Object[]{value};
            for (final Object item : values) {
                if (item instanceof String && paths.contains(((String) item).trim().replaceAll("/+$", ""))) {
                    return true;
                }
            }
        }

        return false;
    }
}
