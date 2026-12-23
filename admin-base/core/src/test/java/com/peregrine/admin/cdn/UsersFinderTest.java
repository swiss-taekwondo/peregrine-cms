package com.peregrine.admin.cdn;

import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceResolver;
import org.apache.sling.api.wrappers.ValueMapDecorator;
import org.junit.Test;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Matchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class UsersFinderTest {

    private static final String PHOTO = "/content/stkd/assets/news/2026/cadet-em/photo1.jpg";

    private final List<String> queries = new ArrayList<>();

    private static Resource node(final String path, final String primaryType, final Resource parent, final String property, final Object value) {
        final Resource resource = mock(Resource.class);
        final Map<String, Object> properties = new HashMap<>();
        properties.put("jcr:primaryType", primaryType);
        if (property != null) {
            properties.put(property, value);
        }
        when(resource.getPath()).thenReturn(path);
        when(resource.getParent()).thenReturn(parent);
        when(resource.getValueMap()).thenReturn(new ValueMapDecorator(properties));
        return resource;
    }

    /** A resolver whose full-text query returns every node under the queried root (the finder checks the match). */
    private ResourceResolver resolverWith(final List<Resource> nodes) {
        final ResourceResolver resolver = mock(ResourceResolver.class);
        when(resolver.findResources(anyString(), anyString())).thenAnswer(new Answer<Iterator<Resource>>() {
            @Override
            public Iterator<Resource> answer(final InvocationOnMock invocation) {
                final String query = (String) invocation.getArguments()[0];
                queries.add(query);
                final String root = query.replaceAll(".*isdescendantnode\\('([^']+)'\\).*", "$1");
                final List<Resource> found = new ArrayList<>();
                for (final Resource node : nodes) {
                    if (node.getPath().startsWith(root + "/")) {
                        found.add(node);
                    }
                }
                return found.iterator();
            }
        });
        return resolver;
    }

    private static List<String> paths(final List<Resource> resources) {
        return resources.stream().map(Resource::getPath).collect(Collectors.toList());
    }

    @Test
    public void listsThePathsThatNameAnItem() {
        assertEquals(
                List.of("/content/stkd/objects/news/2026/cup", "/content/stkd/objects/news/2026", "/content/stkd/objects/news"),
                UsersFinder.pathsOf("/content/stkd/objects/news/2026/cup", "stkd")
        );
        assertEquals(
                List.of(PHOTO, "/content/stkd/assets/news/2026/cadet-em", "/content/stkd/assets/news/2026", "/content/stkd/assets/news"),
                UsersFinder.pathsOf(PHOTO, "stkd")
        );
        assertEquals(List.of("/content/stkd/pages/home"), UsersFinder.pathsOf("/content/stkd/pages/home", "stkd"));
    }

    @Test
    public void findsThePageOfANode() {
        assertEquals("/content/stkd/pages/sport/club-finder", UsersFinder.pageOf("/content/stkd/pages/sport/club-finder/jcr:content/n1/n2", "stkd"));
        assertEquals("/content/stkd/templates/base", UsersFinder.pageOf("/content/stkd/templates/base/jcr:content/n1", "stkd"));
        assertNull(UsersFinder.pageOf("/content/stkd/objects/clubs/a", "stkd"));
    }

    @Test
    public void findsWhatNamesAnObjectOrOneOfItsFolders() {
        final UsersFinder finder = new UsersFinder(resolverWith(List.of(
                node("/content/stkd/pages/clubs/jcr:content/cards", "nt:unstructured", null, "objects", "/content/stkd/objects/clubs"),
                node("/content/stkd/pages/sport/club-finder/jcr:content/cards", "nt:unstructured", null, "objects", "/content/stkd/objects/clubs/"),
                // any object type, any property: an event that names the club
                node("/content/stkd/objects/events/2026/open-day", "per:Object", null, "host", "/content/stkd/objects/clubs/club-a"),
                // another club, and a folder whose name starts the same
                node("/content/stkd/pages/about/jcr:content/text", "nt:unstructured", null, "link", "/content/stkd/objects/clubs/other"),
                node("/content/stkd/pages/archive/jcr:content/cards", "nt:unstructured", null, "objects", "/content/stkd/objects/clubsarchive"),
                node("/content/stkd/templates/base/jcr:content/footer", "nt:unstructured", null, "objects", new String[]{"/content/stkd/objects/clubs"})
        )), "stkd");

        final UsersFinder.Users users = finder.of("/content/stkd/objects/clubs/club-a");

        assertEquals(List.of("/content/stkd/objects/events/2026/open-day"), paths(users.objects));
        assertEquals(
                List.of("/content/stkd/pages/clubs", "/content/stkd/pages/sport/club-finder", "/content/stkd/templates/base"),
                users.pages
        );
    }

    @Test
    public void findsWhatNamesAnImageOrItsFolder() {
        final Resource club = node("/content/stkd/objects/clubs/club-a", "per:Object", null, null, null);
        final UsersFinder finder = new UsersFinder(resolverWith(List.of(
                // the gallery is the photo's folder
                node("/content/stkd/objects/news/2026/cadet-em", "per:Object", null, "gallery", "/content/stkd/assets/news/2026/cadet-em/"),
                // a property of a node inside an object
                node("/content/stkd/objects/clubs/club-a/slides", "nt:unstructured", club, "images", new String[]{PHOTO}),
                node("/content/stkd/pages/about/jcr:content/n1", "nt:unstructured", null, "imagesrc", PHOTO),
                // not the photo: another image, a sub-folder, the photo inside rich text
                node("/content/stkd/objects/news/2026/third", "per:Object", null, "image", "/content/stkd/assets/news/2026/cadet-em/photo10.jpg"),
                node("/content/stkd/objects/news/2026/fourth", "per:Object", null, "gallery", "/content/stkd/assets/news/2026/cadet-em/finals"),
                node("/content/stkd/pages/home/jcr:content/text", "nt:unstructured", null, "text", "<img src=\"" + PHOTO + "\">")
        )), "stkd");

        final UsersFinder.Users users = finder.of(PHOTO);

        assertEquals(List.of("/content/stkd/objects/clubs/club-a", "/content/stkd/objects/news/2026/cadet-em"), paths(users.objects));
        assertEquals(List.of("/content/stkd/pages/about"), users.pages);
    }

    @Test
    public void neverListsTheItemItself() {
        final UsersFinder finder = new UsersFinder(resolverWith(List.of(
                node("/content/stkd/objects/news/2026/cadet-em", "per:Object", null, "related", "/content/stkd/objects/news/2026")
        )), "stkd");

        assertTrue(finder.of("/content/stkd/objects/news/2026/cadet-em").objects.isEmpty());
    }

    @Test
    public void looksUpEachPathOnce() {
        final UsersFinder finder = new UsersFinder(resolverWith(List.of()), "stkd");
        finder.of("/content/stkd/objects/clubs/club-a");
        final int first = queries.size();
        finder.of("/content/stkd/objects/clubs/club-b");

        // club-b itself under objects, pages and templates; the clubs folder was looked up with club-a
        assertEquals(first + 3, queries.size());
    }

    @Test
    public void keepsGoingWhenTheQueryFails() {
        final ResourceResolver resolver = mock(ResourceResolver.class);
        when(resolver.findResources(anyString(), anyString())).thenThrow(new IllegalStateException("index missing"));
        final UsersFinder.Users users = new UsersFinder(resolver, "stkd").of("/content/stkd/objects/clubs/a");
        assertTrue(users.objects.isEmpty());
        assertTrue(users.pages.isEmpty());
    }

    @Test
    public void matchesOnlyAWholePath() {
        final Map<String, Object> list = new HashMap<>();
        list.put("objects", new String[]{"/content/stkd/objects/videos", "/content/stkd/objects/clubs"});
        final Map<String, Object> longer = new HashMap<>();
        longer.put("objects", "/content/stkd/objects/clubs/a");

        assertTrue(UsersFinder.names(list, List.of("/content/stkd/objects/clubs")));
        assertFalse(UsersFinder.names(longer, List.of("/content/stkd/objects/clubs")));
    }

    @Test
    public void ignoresPeregrinesPathBookkeeping() {
        // a club copied from alpha-academy keeps the original's path: it doesn't show alpha-academy
        final UsersFinder finder = new UsersFinder(resolverWith(List.of(
                node("/content/stkd/objects/clubs/jura-fight-academy", "per:Object", null, "path", "/content/stkd/objects/clubs/alpha-academy"),
                node("/content/stkd/objects/clubs/pzo", "per:Object", null, "path", "/content/stkd/objects/clubs")
        )), "stkd");

        assertTrue(finder.of("/content/stkd/objects/clubs/alpha-academy").objects.isEmpty());
    }
}
