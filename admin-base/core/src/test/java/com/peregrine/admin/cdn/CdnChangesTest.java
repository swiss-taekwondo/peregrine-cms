package com.peregrine.admin.cdn;

import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.wrappers.ValueMapDecorator;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class CdnChangesTest {

    private static final String NEWS = "/content/stkd/objects/news/2026/cadet-em";
    private static final String CLUB = "/content/stkd/objects/clubs/club-a";
    private static final String HERO = "/content/stkd/assets/clubs/club-a/hero.jpg";
    private static final String GALLERY_PHOTO = "/content/stkd/assets/news/2026/cadet-em/photo1.jpg";

    private final List<String> lookups = new ArrayList<>();

    /**
     * What UsersFinder would find: two pages list the clubs, a template lists the videos, the news page lists the
     * news, the club names its hero image, the news item's gallery is the photo's folder, an event names the club,
     * home and about are built from the base template, and the footer template from the base one.
     */
    private final CdnChanges.Users users = (resolver, path) -> {
        lookups.add(path);
        if (path.startsWith("/content/stkd/objects/clubs/")) {
            return users(List.of(object("/content/stkd/objects/events/2026/open-day")),
                    "/content/stkd/pages/clubs", "/content/stkd/pages/sport/club-finder");
        }
        if (path.startsWith("/content/stkd/objects/videos/")) {
            return users(List.of(), "/content/stkd/templates/base");
        }
        if (path.startsWith("/content/stkd/objects/news/")) {
            return users(List.of(), "/content/stkd/pages/news");
        }
        if (path.startsWith("/content/stkd/objects/events/")) {
            return users(List.of(), "/content/stkd/pages/events");
        }
        if (path.equals(HERO)) {
            return users(List.of(object(CLUB)));
        }
        if (path.equals(GALLERY_PHOTO)) {
            return users(List.of(object(NEWS)), "/content/stkd/pages/about");
        }
        if (path.equals("/content/stkd/templates/base")) {
            return users(List.of(), "/content/stkd/pages/home", "/content/stkd/templates/base/footer");
        }
        if (path.equals("/content/stkd/templates/base/footer")) {
            // a loop back to base is followed once
            return users(List.of(), "/content/stkd/pages/clubs", "/content/stkd/templates/base");
        }
        return users(List.of());
    };

    private static UsersFinder.Users users(final List<Resource> objects, final String... pages) {
        return new UsersFinder.Users(objects, List.of(pages));
    }

    private static Resource object(final String path) {
        return resource(path, "per:Object");
    }

    private static Resource resource(final String path, final String primaryType) {
        final Resource resource = mock(Resource.class);
        final Map<String, Object> properties = new HashMap<>();
        properties.put("jcr:primaryType", primaryType);
        when(resource.getPath()).thenReturn(path);
        when(resource.getName()).thenReturn(path.substring(path.lastIndexOf('/') + 1));
        when(resource.getValueMap()).thenReturn(new ValueMapDecorator(properties));
        return resource;
    }

    private CdnChanges changes() {
        return new CdnChanges("stkd", users);
    }

    @Test
    public void publishingAClubWritesWhatUsesIt() {
        final CdnChanges changes = changes();
        changes.published(object(CLUB), false);

        assertEquals(
                List.of(
                        CLUB + ".infinity.json",
                        "/content/stkd/pages/clubs.html",
                        "/content/stkd/pages/clubs.data.json",
                        "/content/stkd/pages/sport/club-finder.html",
                        "/content/stkd/pages/sport/club-finder.data.json",
                        // an object that names the club, and what uses that object
                        "/content/stkd/objects/events/2026/open-day.infinity.json",
                        "/content/stkd/pages/events.html",
                        "/content/stkd/pages/events.data.json"
                ),
                changes.getWrite()
        );
        assertFalse(changes.getWrite().contains("/content/stkd/pages/home.html"));
    }

    @Test
    public void unpublishingAClubRemovesItAndStillWritesWhatUsesIt() {
        final CdnChanges changes = changes();
        changes.unpublished(object(CLUB));

        assertEquals(List.of(CLUB + ".infinity.json"), changes.getRemove());
        assertTrue(changes.getWrite().contains("/content/stkd/pages/clubs.data.json"));
    }

    @Test
    public void anObjectNobodyUsesWritesOnlyItself() {
        final CdnChanges changes = changes();
        changes.published(object("/content/stkd/objects/clubsarchive/old"), false);

        assertEquals(List.of("/content/stkd/objects/clubsarchive/old.infinity.json"), changes.getWrite());
        assertEquals(List.of("pages", "objects"), changes.getPurge());
    }

    @Test
    public void aTemplateWritesThePagesBuiltFromItAndFromTheTemplatesBuiltFromIt() {
        final CdnChanges changes = changes();
        changes.published(resource("/content/stkd/templates/base", "per:Page"), false);

        assertEquals(
                List.of(
                        "/content/stkd/pages/home.html",
                        "/content/stkd/pages/home.data.json",
                        "/content/stkd/pages/clubs.html",
                        "/content/stkd/pages/clubs.data.json"
                ),
                changes.getWrite()
        );
        assertEquals(List.of("pages"), changes.getPurge());
    }

    @Test
    public void anObjectUsedByATemplateWritesThePagesBuiltFromIt() {
        final CdnChanges changes = changes();
        changes.published(object("/content/stkd/objects/videos/intro"), false);

        assertTrue(changes.getWrite().contains("/content/stkd/pages/home.html"));
        assertTrue(changes.getWrite().contains("/content/stkd/pages/clubs.html"));
        assertFalse(changes.getWrite().contains("/content/stkd/templates/base.html"));
    }

    @Test
    public void aHeroImageWithANewAltTextWritesTheObjectAndWhatUsesIt() {
        final CdnChanges changes = changes();
        changes.published(resource(HERO, "per:Asset"), true);

        assertEquals(
                List.of(
                        HERO,
                        "/content/stkd/assets/clubs/club-a.dir.json",
                        CLUB + ".infinity.json",
                        "/content/stkd/pages/clubs.html",
                        "/content/stkd/pages/clubs.data.json",
                        "/content/stkd/pages/sport/club-finder.html",
                        "/content/stkd/pages/sport/club-finder.data.json"
                ),
                changes.getWrite()
        );
        assertEquals(List.of("pages", "objects"), changes.getPurge());
    }

    @Test
    public void aGalleryPhotoWithANewAltTextWritesTheNewsItemAndThePagesThatUseIt() {
        final CdnChanges changes = changes();
        changes.published(resource(GALLERY_PHOTO, "per:Asset"), true);

        assertEquals(
                List.of(
                        GALLERY_PHOTO,
                        "/content/stkd/assets/news/2026/cadet-em.dir.json",
                        "/content/stkd/pages/about.html",
                        "/content/stkd/pages/about.data.json",
                        NEWS + ".infinity.json",
                        "/content/stkd/pages/news.html",
                        "/content/stkd/pages/news.data.json"
                ),
                changes.getWrite()
        );
    }

    @Test
    public void anUnpublishedImageStillWritesWhatUsesIt() {
        final CdnChanges changes = changes();
        changes.unpublished(resource(HERO, "per:Asset"));

        assertEquals(List.of(HERO), changes.getRemove());
        assertTrue(changes.getWrite().contains(CLUB + ".infinity.json"));
    }

    @Test
    public void anAssetWithTheSameMetadataLooksNothingUp() {
        final CdnChanges changes = changes();
        changes.published(resource(HERO, "per:Asset"), false);

        assertTrue(lookups.isEmpty());
        assertEquals(List.of(HERO, "/content/stkd/assets/clubs/club-a.dir.json"), changes.getWrite());
    }
}
