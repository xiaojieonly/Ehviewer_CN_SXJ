package com.hippo.anotherviewer.client.parser;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.hippo.anotherviewer.client.data.GalleryInfo;
import com.hippo.anotherviewer.client.data.ListUrlBuilder;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Scanner;

/**
 * 列表行标签回填（`simpleTags`）的回归测试。
 *
 * 这条链路曾经整体失效：`simpleTags` 只在 `if (tbody != null)` 分支里填，而 EH
 * 列表页没有 `<tbody>`，于是所有列表行的 `simpleTags` 恒为 null。后果是
 * [SiteFilter#filterTag] 看到 null 直接放行——**标签拉黑在列表视图里完全不生效**。
 *
 * 这里用真实 fixture 跑，因为在手写 HTML 上测没有意义：缺陷恰恰来自真实页面
 * 的结构与解析器假设不符。
 *
 * 注意：`app` 与 `anotherviewer-core` 各有一份 `GalleryListParser` 独立副本，
 * 两处都必须有这个回填。本测试锁定 Android 这份的行为。
 */
@RunWith(RobolectricTestRunner.class)
public class SimpleTagsBackfillTest {

    private static final String FIXTURE_COMPAT =
            "/com/hippo/anotherviewer/client/parser/GalleryListParserTestECompat.html";
    private static final String FIXTURE_EXTENDED =
            "/com/hippo/anotherviewer/client/parser/GalleryListParserTestEExtended.html";

    private String readFixture(String name) throws Exception {
        InputStream in = getClass().getResourceAsStream(name);
        assertNotNull("fixture not found: " + name, in);
        try (Scanner s = new Scanner(in, StandardCharsets.UTF_8.name()).useDelimiter("\\A")) {
            return s.hasNext() ? s.next() : "";
        }
    }

    private List<GalleryInfo> parse(String fixtureName) throws Exception {
        GalleryListParser.Result result =
                GalleryListParser.parse(readFixture(fixtureName), ListUrlBuilder.MODE_NORMAL);
        assertNotNull(result.galleryInfoList);
        assertTrue("fixture 应解析出列表行：" + fixtureName, result.galleryInfoList.size() > 0);
        return result.galleryInfoList;
    }

    @Test
    public void listRowsCarryNamespacedTags() throws Exception {
        // ECompat 是带完整标签的真实列表页（24/25 行有标签）；EMinimal 等精简页
        // 本来就没有标签，拿来断言「有标签」只会误报解析器回归。
        List<GalleryInfo> rows = parse(FIXTURE_COMPAT);

        int withTags = 0;
        for (GalleryInfo gi : rows) {
            if (gi.simpleTags == null || gi.simpleTags.length == 0) {
                continue;
            }
            withTags++;
            assertTrue(
                    "标签应是 namespace:tag 形态，实际=" + Arrays.toString(gi.simpleTags),
                    Arrays.stream(gi.simpleTags).anyMatch(t -> t != null && t.contains(":")));
        }
        // fixture 中 25 行有 24 行带 .gt/.gtl 标题；回填失效时这里会是 0。
        assertEquals("ECompat 带标签行数", 24, withTags);
    }

    @Test
    public void extendedListRowsCarryNamespacedTags() throws Exception {
        List<GalleryInfo> rows = parse(FIXTURE_EXTENDED);
        int withTags = 0;
        for (GalleryInfo gi : rows) {
            if (gi.simpleTags == null || gi.simpleTags.length == 0) {
                continue;
            }
            withTags++;
            assertTrue(
                    "标签应是 namespace:tag 形态，实际=" + Arrays.toString(gi.simpleTags),
                    Arrays.stream(gi.simpleTags).anyMatch(t -> t != null && t.contains(":")));
        }
        assertEquals("EExtended 带标签行数", 24, withTags);
    }

    /**
     * 端到端语义：回填后的标签必须是 [SiteFilter] 能匹配的形态。
     *
     * 这里不直接调 `SiteFilter`（它依赖 `dao.Filter` + GreenDAO 的 `SiteDB`，
     * 纯 JVM 单测里构造不起来），而是复刻它的匹配规则，验证「回填的标签确实
     * 可被 `namespace:tag` 或裸名命中」——这是拉黑生效的前提条件。
     */
    @Test
    public void backfilledTagsAreMatchableByBlockRules() throws Exception {
        List<GalleryInfo> rows = parse(FIXTURE_COMPAT);

        GalleryInfo withTags = null;
        for (GalleryInfo gi : rows) {
            if (gi.simpleTags != null && gi.simpleTags.length > 0) {
                withTags = gi;
                break;
            }
        }
        assertNotNull("至少应有一行带标签", withTags);

        // 取第一个带命名空间的标签，验证两种匹配形态都能命中。
        String namespaced = null;
        for (String t : withTags.simpleTags) {
            if (t != null && t.contains(":")) {
                namespaced = t;
                break;
            }
        }
        assertNotNull("应有 namespace:tag 形态的标签", namespaced);
        int colon = namespaced.indexOf(':');
        String bare = namespaced.substring(colon + 1);

        assertTrue(
                "完整命名空间应可精确命中：" + namespaced,
                Arrays.asList(withTags.simpleTags).contains(namespaced));
        assertTrue(
                "裸名应能命中带命名空间的标签：" + bare,
                Arrays.stream(withTags.simpleTags)
                        .anyMatch(t -> t != null && t.substring(t.indexOf(':') + 1).equals(bare)));
    }
}
