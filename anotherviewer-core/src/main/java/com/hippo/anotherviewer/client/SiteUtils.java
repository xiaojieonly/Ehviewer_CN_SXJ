package com.hippo.anotherviewer.client;

import com.hippo.anotherviewer.dao.QuickSearch;

public class SiteUtils {
    public static final int NONE = 0;
    public static final int UNKNOWN = -1;

    /**
     * Site category label → bit value (mirrors the Android app's SiteUtils):
     * parsers read the `.cn` / `.cs` element text and land here, so an
     * unimplemented mapping silently zeroes every gallery's category. Matching
     * is case-insensitive and accepts both the compact and the spelled-out
     * labels the site emits ("Artist CG Sets" / "Artist CG").
     */
    private static final int[] CATEGORY_VALUES = {
        SiteConfig.MISC,
        SiteConfig.DOUJINSHI,
        SiteConfig.MANGA,
        SiteConfig.ARTIST_CG,
        SiteConfig.GAME_CG,
        SiteConfig.IMAGE_SET,
        SiteConfig.COSPLAY,
        SiteConfig.ASIAN_PORN,
        SiteConfig.NON_H,
        SiteConfig.WESTERN,
        UNKNOWN,
    };

    private static final String[][] CATEGORY_STRINGS = {
        {"misc"},
        {"doujinshi"},
        {"manga"},
        {"artistcg", "Artist CG Sets", "Artist CG"},
        {"gamecg", "Game CG Sets", "Game CG"},
        {"imageset", "Image Sets", "Image Set"},
        {"cosplay"},
        {"asianporn", "Asian Porn"},
        {"non-h"},
        {"western"},
        {"unknown"},
    };

    public static int getCategory(String category) {
        if (category == null) {
            return UNKNOWN;
        }
        for (int i = 0; i < CATEGORY_STRINGS.length; i++) {
            for (String label : CATEGORY_STRINGS[i]) {
                if (label.equalsIgnoreCase(category)) {
                    return CATEGORY_VALUES[i];
                }
            }
        }
        return UNKNOWN;
    }

    /** Bit value → representative label (first match wins; UNKNOWN yields ""). */
    public static String getCategory(int category) {
        for (int i = 0; i < CATEGORY_VALUES.length; i++) {
            if (CATEGORY_VALUES[i] == category) {
                return CATEGORY_STRINGS[i][0];
            }
        }
        return "";
    }

    public static boolean contains(int category, int target) { return (category & target) == target; }
    public static String getDefaultGalleryDetailUrl(long gid, String token) { return ""; }

    public static String handleThumbUrlResolution(String url) {
        if (url == null) return null;
        return url.replace("ehgt.org", "ehgt.org");
    }
}
