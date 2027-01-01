package com.hippo.ehviewer.client.parser;

import com.hippo.ehviewer.FavouriteStatusRouter;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.EhEngine;
import com.hippo.ehviewer.client.data.GalleryDetail;
import com.hippo.ehviewer.client.exception.EhException;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.Test;

import java.io.InputStream;
import java.util.Arrays;

import okhttp3.FormBody;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

public class FavoritesEnhancementTest {

    @Test
    public void testFavoritesParserCategoriesAndOrder() {
        StringBuilder html = new StringBuilder("<html><body><div class=\"ido\">");
        for (int i = 0; i < 10; i++) {
            html.append("<div class=\"fp\" onclick=\"document.location='https://e-hentai.org/favorites.php?favcat=")
                    .append(i)
                    .append("'\">")
                    .append("<div>").append(i == 0 ? "1,234" : String.valueOf(i)).append("</div>")
                    .append("<div class=\"i\"></div>")
                    .append("<div>Slot ").append(i).append("</div>")
                    .append("</div>");
        }
        html.append("<div class=\"fp fps\"><div>Show All Favorites</div></div>");
        html.append("<div class=\"searchnav\"><select>")
                .append("<option value=\"p\">Published</option>")
                .append("<option value=\"f\" selected=\"selected\">Favorited</option>")
                .append("</select></div></div></body></html>");

        Document doc = Jsoup.parse(html.toString());
        FavoritesParser.Result result = FavoritesParser.parseCategories(doc);
        assertEquals(1234, result.countArray[0]);
        assertEquals("Slot 0", result.catArray[0]);
        assertEquals(5, result.countArray[5]);
        assertEquals("Slot 5", result.catArray[5]);
        assertEquals("f", result.favOrder);
    }

    @Test
    public void testGalleryDetailParserFavoriteSlot() {
        GalleryDetail detail = new GalleryDetail();
        Document notFav = Jsoup.parse("<div id=\"gdf\"><a href=\"#\">Add to Favorites</a></div>");
        GalleryDetailParser.parseFavorite(detail, notFav.getElementById("gdf"));
        assertFalse(detail.isFavorited);
        assertEquals(-2, detail.favoriteSlot);
        assertNull(detail.favoriteName);

        Document favByColor = Jsoup.parse(
                "<div id=\"gdf\"><div class=\"i\" style=\"background-color:rgba(64,176,240,1)\"></div>Slot Six</div>"
        );
        GalleryDetailParser.parseFavorite(detail, favByColor.getElementById("gdf"));
        assertTrue(detail.isFavorited);
        assertEquals(6, detail.favoriteSlot);
        assertEquals("Slot Six", detail.favoriteName);

        Document favBySprite = Jsoup.parse(
                "<div id=\"gdf\"><div class=\"i\" style=\"background-image:url(https://ehgt.org/g/fav.png); background-position:0px -21px\"></div>Favorites 1</div>"
        );
        GalleryDetailParser.parseFavorite(detail, favBySprite.getElementById("gdf"));
        assertTrue(detail.isFavorited);
        assertEquals(1, detail.favoriteSlot);
        assertEquals("Favorites 1", detail.favoriteName);
    }

    @Test
    public void testNormalizeFavoriteNoteClamp() {
        assertEquals("", EhEngine.normalizeFavoriteNote(null));
        assertEquals("hello", EhEngine.normalizeFavoriteNote("  hello  "));
        StringBuilder longNote = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            longNote.append('a');
        }
        assertEquals(EhEngine.MAX_FAV_NOTE_LENGTH, EhEngine.normalizeFavoriteNote(longNote.toString()).length());
    }


    @Test
    public void testFavSlotOrderSanitizeAndSerialize() {
        assertArrayEquals(
                new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9},
                Settings.sanitizeFavSlotOrder(null)
        );
        assertArrayEquals(
                new int[]{3, 1, 0, 2, 4, 5, 6, 7, 8, 9},
                Settings.sanitizeFavSlotOrder("3, 1, 1, bad, 99, -1, 0, 2")
        );
        assertEquals(
                "9,2,0,1,3,4,5,6,7,8",
                Settings.serializeFavSlotOrder(new int[]{9, 2, 2, 42, -5})
        );
    }

    @Test
    public void testResolveFavDisplayNames() {
        String[] cloud = new String[]{"Cloud 0", "Cloud 1", "", null, "C4", "C5", "C6", "C7", "C8", "C9"};
        String[] alias = new String[]{"  Main  ", "", "   ", "Custom 3", null, "", "", "", "", ""};
        String[] resolved = Settings.resolveFavDisplayNames(cloud, alias);
        assertEquals("Main", resolved[0]);
        assertEquals("Cloud 1", resolved[1]);
        assertEquals("Favorites 2", resolved[2]);
        assertEquals("Custom 3", resolved[3]);
        assertEquals("C4", resolved[4]);
    }


    @Test
    public void testSanitizeDefaultFavSlot() {
        assertEquals(-2, Settings.sanitizeDefaultFavSlot(-99));
        assertEquals(-2, Settings.sanitizeDefaultFavSlot(-2));
        assertEquals(-1, Settings.sanitizeDefaultFavSlot(-1));
        assertEquals(0, Settings.sanitizeDefaultFavSlot(0));
        assertEquals(9, Settings.sanitizeDefaultFavSlot(9));
        assertEquals(-2, Settings.sanitizeDefaultFavSlot(10));
    }

    @Test
    public void testFavoriteUpdateConfirmed() {
        for (String response : new String[]{
                "<script>window.close();</script>",
                "<html><body onload='window.close ( );'></body></html>",
                "<script>if (window.opener) window.opener.location.reload(true);</script>",
                "<script>opener.location.href = opener.location.href;</script>",
                "<script>self.close()</script>",
                "This gallery has been removed from your favorites.",
                "Favorite settings updated."
        }) {
            assertTrue(response, EhEngine.isFavoriteUpdateResponseConfirmed(200, response));
        }
        assertTrue(EhEngine.isFavoriteUpdateResponseConfirmed(302, ""));
        assertTrue(EhEngine.isFavoriteUpdateResponseConfirmed(303, null));
    }

    @Test
    public void testFavoriteUpdateRejectsAmbiguousAndErrorPages() {
        String close = "<script>window.close()</script>";
        for (String response : new String[]{
                null, "", "  \n  ", "OK", "<html>Favorites</html>",
                "<a onclick='window.close()'>Close Window</a>",
                "<script>if (window.opener) window.focus()</script>",
                "<script>alert('An error occurred'); window.close();</script>",
                "<form><textarea name=favnote>Favorite settings updated</textarea></form>" + close,
                "<form><input name=favcat type=radio></form><script>window.opener.location.reload()</script>",
                "<input type=password>" + close, "<title>Login</title>" + close,
                "<p>This page requires you to LOG ON.</p>" + close,
                "Please select a favorite category" + close,
                "An error occurred" + close, "Key missing, or incorrect key provided." + close,
                "<div class=error>Something went wrong</div>" + close
        }) {
            assertFalse(response, EhEngine.isFavoriteUpdateResponseConfirmed(200, response));
        }
        assertFalse(EhEngine.isFavoriteUpdateResponseConfirmed(302, "Please log in"));
        assertFalse(EhEngine.isFavoriteUpdateResponseConfirmed(304, close));
        assertFalse(EhEngine.isFavoriteUpdateResponseConfirmed(500, close));
    }

    @Test
    public void testFavoriteRedirectsBeforeAndAfterOkHttpFollowsThem() {
        for (String host : new String[]{"e-hentai.org", "exhentai.org"}) {
            String base = "https://" + host;
            Request post = new Request.Builder().url(base + "/gallerypopups.php?gid=42&t=abc&act=addfav")
                    .post(new FormBody.Builder().build()).build();
            Response redirect = new Response.Builder().request(post).protocol(Protocol.HTTP_1_1)
                    .code(302).message("Found").header("Location", "/g/42/abc/").build();
            assertTrue(EhEngine.isFavoriteUpdateResponseConfirmed(redirect, ""));
            for (String location : new String[]{"/login", "/g/43/abc/", "https://example.org/favorites.php"}) {
                assertFalse(EhEngine.isFavoriteUpdateResponseConfirmed(
                        redirect.newBuilder().header("Location", location).build(), ""));
            }
            Request get = new Request.Builder().url(base + "/g/42/abc/").build();
            Response followed = new Response.Builder().request(get).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").priorResponse(redirect).build();
            assertTrue(EhEngine.isFavoriteUpdateResponseConfirmed(followed, "<div id=gdf>Slot</div>"));
            assertFalse(EhEngine.isFavoriteUpdateResponseConfirmed(followed, "<form><input type=password></form>"));
            assertFalse(EhEngine.isFavoriteUpdateResponseConfirmed(followed, "<div id=gdf></div><div class=error>Error</div>"));
        }
    }

    @Test
    public void testFavoriteNoteFromForm() {
        assertNull(EhEngine.parseFavoriteNoteFromForm(null));
        assertNull(EhEngine.parseFavoriteNoteFromForm("<form><input name=favcat></form>"));
        assertNull(EhEngine.parseFavoriteNoteFromForm("<input type=password><textarea name=favnote></textarea>"));
        assertNull(EhEngine.parseFavoriteNoteFromForm("<p>Please log in</p><input name=favnote>"));
        assertNull(EhEngine.parseFavoriteNoteFromForm("<input name=favnote><textarea name=favnote>ambiguous</textarea>"));
        assertEquals("", EhEngine.parseFavoriteNoteFromForm("<textarea name=favnote></textarea>"));
        assertEquals("  A & B\nline 2  ", EhEngine.parseFavoriteNoteFromForm(
                "<form><textarea name='favnote'>  A &amp; B\nline 2  </textarea></form>"));
        assertEquals("a \"quote\" & b", EhEngine.parseFavoriteNoteFromForm(
                "<input name='favnote' value='a &quot;quote&quot; &amp; b'>"));
    }

    @Test
    public void testBatchRejectsDeleteAndOutOfRangeSlotsEvenWhenEmpty() {
        for (int slot : new int[]{-2, -1, 10}) {
            assertThrows(EhException.class, () ->
                    EhEngine.addFavoritesRange(null, null, new long[0], new String[0], slot));
        }
    }

    @Test
    public void testSavedFavoritesPageCategories() throws Exception {
        try (InputStream input = getClass().getResourceAsStream("FavoritesListParser.html")) {
            Document page = Jsoup.parse(input, "UTF-8", "");
            FavoritesParser.Result parsed = FavoritesParser.parseCategories(page);
            assertEquals(67, parsed.countArray[0]);
            for (int slot = 0; slot < 10; slot++) {
                assertTrue(parsed.catPresent[slot]);
                assertEquals("Favorites " + slot, parsed.catArray[slot]);
            }
            assertFalse(EhEngine.isFavoriteUpdateResponseConfirmed(200, page.outerHtml()));
        }
    }

    @Test
    public void testMissingCategoryAndPartialFieldsDoNotEraseCache() {
        FavoritesParser.Result result = FavoritesParser.parseCategories(Jsoup.parse(
                "<div class=ido>"
                        + "<div class=fp data-favcat=0><span class=count>0</span>Zero</div>"
                        + "<div class=fp><a href='?favcat=2'>Two</a></div>"
                        + "<div class=fp data-favcat=3><span class=count>12</span></div>"
                        + "<div class=fp data-favcat=4><span class=count>?</span>Four</div>"
                        + "<div class=fp><span>55</span> Show All Favorites</div></div>"));
        assertFalse(result.catPresent[1]);
        assertTrue(result.catPresent[2]);
        assertEquals("Two", result.catArray[2]);
        String[] names = new String[10];
        int[] counts = new int[10];
        Arrays.fill(names, "cached");
        Arrays.fill(counts, 42);
        result.mergeCategories(names, counts);
        assertEquals("Zero", names[0]);
        assertEquals("cached", names[1]);
        assertEquals("cached", names[3]);
        assertEquals("Four", names[4]);
        assertArrayEquals(new int[]{0, 42, 42, 12, 42, 42, 42, 42, 42, 42}, counts);
    }

    @Test
    public void testExplicitSlotsReservedBeforeLegacyRowsAndAggregatesIgnored() {
        FavoritesParser.Result result = FavoritesParser.parseCategories(Jsoup.parse(
                "<div class=ido><div class=fp>First legacy</div>"
                        + "<div class=fp data-favcat=0>Explicit zero</div>"
                        + "<div class=fp><a href='?favcat=all'>All</a></div>"
                        + "<div class=fp><a href='?favcat=-1'>All</a></div>"
                        + "<div class=fp>Show All Favorites</div>"
                        + "<div class=fp>Second legacy</div>"
                        + "<div class=fp data-favcat=2>Explicit two</div></div>"));
        assertEquals("Explicit zero", result.catArray[0]);
        assertEquals("First legacy", result.catArray[1]);
        assertEquals("Explicit two", result.catArray[2]);
        assertEquals("Second legacy", result.catArray[3]);
        assertFalse(result.catPresent[4]);
        assertNull(FavoritesParser.parseCategories(Jsoup.parse(
                "<div class=ido><div class=fp>Show All Favorites</div></div>")));
    }

    @Test
    public void testGalleryFavoriteIdSpriteAndTransparentColorPrecedence() {
        GalleryDetail detail = new GalleryDetail();
        GalleryDetailParser.parseFavorite(detail, Jsoup.parse(
                "<div id=gdf data-favcat=7><a href='?favcat=3'>Add to Favorites</a></div>").getElementById("gdf"));
        assertTrue(detail.isFavorited);
        assertEquals(7, detail.favoriteSlot);
        assertNull(detail.favoriteName);
        for (String color : new String[]{"rgba(0,0,0,0)", "rgb(64,176,240)"}) {
            GalleryDetailParser.parseFavorite(detail, Jsoup.parse(
                    "<div id=gdf><i style='background-color:" + color + "'></i>"
                            + "<i style='background-position:0px -21px'></i>One</div>").getElementById("gdf"));
            assertEquals(1, detail.favoriteSlot);
        }
        GalleryDetailParser.parseFavorite(detail, Jsoup.parse(
                "<div id=gdf style='background-color:rgba(0,0,0,0)'>Unknown</div>").getElementById("gdf"));
        assertEquals(-2, detail.favoriteSlot);
        assertTrue(detail.isFavorited);
    }

    @Test
    public void testFavoriteStatusTransitionsClearCloudMetadata() {
        GalleryDetail detail = new GalleryDetail();
        FavouriteStatusRouter.applyStatus(detail, 8, "Eight");
        assertTrue(detail.isFavorited);
        assertEquals("Eight", detail.favoriteName);
        assertEquals(8, detail.favoriteSlot);
        for (int slot : new int[]{-1, -2}) {
            FavouriteStatusRouter.applyStatus(detail, slot, "stale");
            assertFalse(detail.isFavorited);
            assertNull(detail.favoriteName);
            assertEquals(slot, detail.favoriteSlot);
        }
    }

    @Test
    public void testAliasLimitsAndSlotBoundaries() {
        assertEquals("", Settings.sanitizeFavAlias(null));
        assertEquals("Main", Settings.sanitizeFavAlias("  Main  "));
        String limit = "a".repeat(Settings.MAX_FAV_ALIAS_LENGTH);
        assertEquals(limit, Settings.sanitizeFavAlias(limit + "b"));
        String prefix = limit.substring(1);
        assertEquals(prefix, Settings.sanitizeFavAlias(prefix + "\uD83D\uDC99"));
        assertEquals(limit, Settings.resolveFavDisplayNames(null, new String[]{limit + "b"})[0]);
        assertEquals("Favorites 9", Settings.resolveFavDisplayNames(null, null)[9]);
        assertEquals("0,1,2,3,4,5,6,7,8,9", Settings.serializeFavSlotOrder(null));
        assertEquals(-2, Settings.sanitizeDefaultFavSlot(Integer.MIN_VALUE));
        assertEquals(-2, Settings.sanitizeDefaultFavSlot(Integer.MAX_VALUE));
    }

    @Test
    public void testFavoriteUpdateResponseConfirmedWithGalpopForm() {
        String realExSuccess = "<!DOCTYPE html><html lang=\"en\"><head><title>ExHentai.org</title></head><body>"
                + "<div class=\"stuffbox\">"
                + "<div>Error 404 Love Story [AI Generated]</div>"
                + "<form id=\"galpop\" action=\"\" method=\"post\">"
                + "<p>[<a href=\"https://exhentai.org/g/1/abc/\" onclick=\"window.close(); return false\">Close Window</a>]</p>"
                + "<noscript><p>The requested action has been performed.</p></noscript>"
                + "<script type=\"text/javascript\">"
                + "if(window.opener.document.getElementById(\"favoritelink\") != undefined) {"
                + "window.opener.document.getElementById(\"fav\").innerHTML='<div></div>';"
                + "}</script></form></div></body></html>";
        assertTrue(EhEngine.isFavoriteUpdateResponseConfirmed(200, realExSuccess));

        String noscriptOnly = "<html><body><form id=\"galpop\"><noscript><p>The requested action has been performed.</p></noscript></form></body></html>";
        assertTrue(EhEngine.isFavoriteUpdateResponseConfirmed(200, noscriptOnly));

        String reRenderedForm = "<html><body><form id=\"galpop\"><input name=\"favcat\" value=\"0\"><textarea name=\"favnote\"></textarea></form></body></html>";
        assertFalse(EhEngine.isFavoriteUpdateResponseConfirmed(200, reRenderedForm));
    }
}
