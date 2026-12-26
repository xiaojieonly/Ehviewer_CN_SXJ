package com.hippo.ehviewer.client.data;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FavListUrlBuilderTest {

    private static final String BASE_URL = "https://e-hentai.org/favorites.php";

    @Test
    public void testAllAndSlots() {
        FavListUrlBuilder builder = new FavListUrlBuilder();
        builder.setFavCat(FavListUrlBuilder.FAV_CAT_ALL);
        String allUrl = builder.build(BASE_URL);
        assertTrue(allUrl.contains("favcat=all"));

        builder.setFavCat(3);
        builder.setKeyword("test query");
        builder.setIndex(2);
        String slotUrl = builder.build(BASE_URL);
        assertTrue(slotUrl.contains("favcat=3"));
        assertTrue(slotUrl.contains("f_search="));
        assertTrue(slotUrl.contains("page=2"));
    }

    @Test
    public void testResolvePostUrlAndJump() {
        String fallback = "https://e-hentai.org/favorites.php?favcat=1";
        assertEquals(fallback, FavListUrlBuilder.resolvePostUrl(null, fallback));
        assertEquals(fallback, FavListUrlBuilder.resolvePostUrl("", fallback));
        assertEquals(fallback, FavListUrlBuilder.resolvePostUrl("https://example.com/other", fallback));
        assertEquals(
                "https://e-hentai.org/favorites.php?favcat=1&next=12345",
                FavListUrlBuilder.resolvePostUrl("/favorites.php?favcat=1&next=12345#frag", fallback)
        );

        FavListUrlBuilder builder = new FavListUrlBuilder();
        String jumped = builder.jumpHrefBuild(
                "https://e-hentai.org/favorites.php?favcat=0&seek=2024-01-01",
                "jump=1m"
        );
        assertFalse(jumped.contains("seek="));
        assertTrue(jumped.contains("jump=1m"));
        assertTrue(jumped.contains("favcat=0"));
    }
}
