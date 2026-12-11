/*
 * Copyright 2016 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.hippo.anotherviewer.client.parser;

import com.hippo.anotherviewer.util.TextUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import com.hippo.anotherviewer.SiteDB;
import com.hippo.anotherviewer.client.SiteUtils;
import com.hippo.anotherviewer.client.data.GalleryInfo;
import com.hippo.anotherviewer.client.data.GalleryTagGroup;
import com.hippo.anotherviewer.client.exception.ParseException;
import com.hippo.anotherviewer.sync.GalleryListTagsSyncTask;
import com.hippo.util.ExceptionUtils;
import com.hippo.util.JsoupUtils;
import com.hippo.lib.yorozuya.NumberUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

public class GalleryListParser {
    private static final Logger logger = LoggerFactory.getLogger(GalleryListParser.class);

    private static final String TAG = GalleryListParser.class.getSimpleName();

    private static final Pattern PATTERN_RATING = Pattern.compile("\\d+px");
    private static final Pattern PATTERN_THUMB_SIZE = Pattern.compile("height:(\\d+)px;width:(\\d+)px");
    private static final Pattern PATTERN_FAVORITE_SLOT = Pattern.compile("background-color:rgba\\((\\d+),(\\d+),(\\d+),");
    private static final Pattern PATTERN_PAGES = Pattern.compile("(\\d+) page");
    private static final Pattern PATTERN_NEXT_PAGE = Pattern.compile("page=(\\d+)");
    private static final Pattern PATTERN_NEXT_EX_PAGE = Pattern.compile("next=(\\d+)");
    private static final Pattern PATTERN_RESULT_COUNT_PAGE = Pattern.compile("Found .* results");

    private static final String[][] FAVORITE_SLOT_RGB = new String[][]{
            new String[]{"0", "0", "0"},
            new String[]{"240", "0", "0"},
            new String[]{"240", "160", "0"},
            new String[]{"208", "208", "0"},
            new String[]{"0", "128", "0"},
            new String[]{"144", "240", "64"},
            new String[]{"64", "176", "240"},
            new String[]{"0", "0", "240"},
            new String[]{"80", "0", "128"},
            new String[]{"224", "128", "224"},
    };

    public static class Result {
        public int pages;
        public int nextPage;
        public String resultCount;
        public String firstHref;
        public String prevHref;
        public String nextHref;
        public String lastHref;
        public String customErrorString;
        public boolean noWatchedTags;
        public List<GalleryInfo> galleryInfoList = new ArrayList<>();
    }

    private static int parsePages(Document d, String body) throws ParseException {
        try {
            Elements es = d.getElementsByClass("ptt").first().child(0).child(0).children();
            return Integer.parseInt(es.get(es.size() - 2).text().trim());
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            throw new ParseException("Can't parse gallery list pages", body);
        }
    }

    public static Result parse(String body, int mode) throws Exception {
        Document d;
        try {
            d = Jsoup.parse(body);
            return parse(d, body, mode);
        } catch (Throwable ignored) {
            return new Result();
        }
    }

    public static Result parse(Document d,String body, int mode) throws Exception {
        Result result = new Result();
        try {
            Element ptt = d.getElementsByClass("ptt").first();
            if (ptt == null) {
                Element searchNav = d.getElementsByClass("searchnav").first();
                result.pages = -1;
                result.nextPage = -1;

                assert searchNav != null;
                Element element = searchNav.getElementById("uFirst");
                if (element != null) {
                    result.firstHref = element.attr("href");
                } else {
                    result.firstHref = "";
                }
                element = searchNav.getElementById("uprev");
                if (element != null) {
                    result.prevHref = element.attr("href");
                } else {
                    result.prevHref = "";
                }
                element = searchNav.getElementById("unext");
                if (element != null) {
                    result.nextHref = element.attr("href");
                } else {
                    result.nextHref = "";
                }
                element = searchNav.getElementById("ulast");
                if (element != null) {
                    result.lastHref = element.attr("href");
                } else {
                    result.lastHref = "";
                }

                element = d.getElementsByClass("searchtext").first();

                if (element != null) {
                    String text = element.text();
                    Matcher matcher = PATTERN_RESULT_COUNT_PAGE.matcher(text);
                    if (matcher.find()) {
                        String findString = matcher.group();
                        String[] resultArr = findString.split(" ");
                        if (resultArr.length > 3) {
                            switch (resultArr[1]) {
                                case "thousands":
                                    result.resultCount = "1,000+";
                                    break;
                                case "about":
                                    result.resultCount = resultArr[2] + "+";
                                    break;
                                default:
                                    StringBuilder buffer = new StringBuilder();
                                    for (int i = 1; i < resultArr.length - 1; i++) {
                                        buffer.append(resultArr[i]);
                                    }
                                    result.resultCount = buffer.toString();
                                    break;
                            }
                        } else if (resultArr.length == 3) {
                            result.resultCount = resultArr[1];
                        } else {
                            result.resultCount = "";
                        }
                    }
                } else {
                    result.resultCount = "";
                }

            } else {
                Elements es = ptt.child(0).child(0).children();
                result.pages = Integer.parseInt(es.get(es.size() - 2).text().trim());
                Element e = es.get(es.size() - 1);
                if (e != null) {
                    e = e.children().first();
                    if (e != null) {
                        String href = e.attr("href");
                        Matcher matcher = PATTERN_NEXT_PAGE.matcher(href);
                        if (matcher.find()) {
                            result.nextPage = NumberUtils.parseIntSafely(matcher.group(1), 0);
                        }
                    }
                }
            }
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            result.noWatchedTags = body.contains("<p>You do not have any watched tags");
            if (body.contains("No hits found</p>")) {
                result.pages = 0;
                //noinspection unchecked
                result.galleryInfoList = Collections.EMPTY_LIST;
                return result;
            } else if (d.getElementsByClass("ptt").isEmpty()) {
                result.pages = 1;
            } else {
                result.pages = Integer.MAX_VALUE;
            }
        }

        try {
            Element itg = d.getElementsByClass("itg").first();
            Elements es;
            if (itg == null) {
                throw new ParseException("No gallery", body);
            }
            if ("table".equalsIgnoreCase(itg.tagName())) {
                es = itg.child(0).children();
            } else {
                es = itg.children();
            }
            List<GalleryInfo> list = new ArrayList<>(es.size());
            // First one is table header, skip it
            for (int i = 0; i < es.size(); i++) {
                GalleryInfo gi = parseGalleryInfo(es.get(i));
                if (null != gi) {
                    list.add(gi);
                }
            }
            if (list.isEmpty()) {
                try {
                    String pageMessage = d.getElementsByClass("itg gltc").get(0).child(0).child(1).child(0).text();
                    if (pageMessage.isEmpty()) {
                        throw new ParseException("No gallery", body);
                    }
                } catch (IndexOutOfBoundsException e) {
                    throw new ParseException("No gallery", body);
                }
//                throw new ParseException("No gallery", body);
            }
            result.galleryInfoList = list;
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            e.printStackTrace();
            throw new ParseException("Can't parse gallery list", body);
        }

        new GalleryListTagsSyncTask(result.galleryInfoList).execute();

        return result;
    }

    private static String parseRating(String ratingStyle) {
        Matcher m = PATTERN_RATING.matcher(ratingStyle);
        int num1 = Integer.MIN_VALUE;
        int num2 = Integer.MIN_VALUE;
        int rate = 5;
        String re;
        if (m.find()) {
            num1 = ParserUtils.parseInt(m.group().replace("px", ""), Integer.MIN_VALUE);
        }
        if (m.find()) {
            num2 = ParserUtils.parseInt(m.group().replace("px", ""), Integer.MIN_VALUE);
        }
        if (num1 == Integer.MIN_VALUE || num2 == Integer.MIN_VALUE) {
            return null;
        }
        rate = rate - num1 / 16;
        if (num2 == 21) {
            rate--;
            re = Integer.toString(rate);
            re = re + ".5";
        } else
            re = Integer.toString(rate);
        return re;
    }

    private static int parseFavoriteSlot(String style) {
        Matcher m = PATTERN_FAVORITE_SLOT.matcher(style);
        if (m.find()) {
            String r = m.group(1);
            String g = m.group(2);
            String b = m.group(3);
            int slot = 0;
            for (String[] rgb : FAVORITE_SLOT_RGB) {
                if (r.equals(rgb[0]) && g.equals(rgb[1]) && b.equals(rgb[2])) {
                    return slot;
                }
                slot++;
            }
        }
        return -2;
    }

    private static GalleryInfo parseGalleryInfo(Element e) {
        GalleryInfo gi = new GalleryInfo();

        // Title, gid, token (required), tags
        Element glname = JsoupUtils.getElementByClass(e, "glname");
        if (glname != null) {
            Element a = JsoupUtils.getElementByTag(glname, "a");
            if (a == null) {
                Element parent = glname.parent();
                if (parent != null && "a".equals(parent.tagName())) {
                    a = parent;
                }
            }
            if (a != null) {
                GalleryDetailUrlParser.Result result = GalleryDetailUrlParser.parse(a.attr("href"));
                if (result != null) {
                    gi.gid = result.gid;
                    gi.token = result.token;
                }
            }

            Element child = glname;
            Elements children = glname.children();
            while (children.size() != 0) {
                child = children.get(0);
                children = child.children();
            }
            gi.title = child.text().trim();

            Element tbody = JsoupUtils.getElementByTag(glname, "tbody");
            if (tbody != null) {
                ArrayList<String> tags = new ArrayList<>();
                GalleryTagGroup[] groups = GalleryDetailParser.parseTagGroups(tbody.children());
                for (GalleryTagGroup group : groups) {
                    for (int j = 0; j < group.size(); j++) {
                        tags.add(group.groupName + ":" + group.getTagAt(j));
                    }
                }
                gi.simpleTags = tags.toArray(new String[tags.size()]);
            }
        }
        if (gi.title == null) {
            return null;
        }

        // Category
        gi.category = SiteUtils.UNKNOWN;
        Element ce = JsoupUtils.getElementByClass(e, "cn");
        if (ce == null) {
            ce = JsoupUtils.getElementByClass(e, "cs");
        }
        if (ce != null) {
            gi.category = SiteUtils.getCategory(ce.text());
        }

        // Thumb
        Element glThumb = JsoupUtils.getElementByClass(e, "glthumb");
        if (glThumb != null) {
            Element img = glThumb.select("div:nth-child(1)>img").first();
            if (img != null) {
                // Thumb size
                Matcher m = PATTERN_THUMB_SIZE.matcher(img.attr("style"));
                if (m.find()) {
                    gi.thumbWidth = NumberUtils.parseIntSafely(m.group(2), 0);
                    gi.thumbHeight = NumberUtils.parseIntSafely(m.group(1), 0);
                } else {
                    logger.warn( "Can't parse gallery info thumb size");
                    gi.thumbWidth = 0;
                    gi.thumbHeight = 0;
                }
                // Thumb url
                String url = img.attr("data-src");
                if (TextUtil.isEmpty(url)) {
                    url = img.attr("src");
                }
                if (TextUtil.isEmpty(url)) {
                    url = null;
                }
                gi.thumb = SiteUtils.handleThumbUrlResolution(url);
            }

            // Pages
            Element div = glThumb.select("div:nth-child(2)>div:nth-child(2)>div:nth-child(2)").first();
            if (div != null) {
                Matcher matcher = PATTERN_PAGES.matcher(div.text());
                if (matcher.find()) {
                    gi.pages = NumberUtils.parseIntSafely(matcher.group(1), 0);
                }
            }
        }
        // Try extended and thumbnail version
        if (gi.thumb == null) {
            Element gl = JsoupUtils.getElementByClass(e, "gl1e");
            if (gl == null) {
                gl = JsoupUtils.getElementByClass(e, "gl3t");
            }
            if (gl != null) {
                Element img = JsoupUtils.getElementByTag(gl, "img");
                if (img != null) {
                    // Thumb size
                    Matcher m = PATTERN_THUMB_SIZE.matcher(img.attr("style"));
                    if (m.find()) {
                        gi.thumbWidth = NumberUtils.parseIntSafely(m.group(2), 0);
                        gi.thumbHeight = NumberUtils.parseIntSafely(m.group(1), 0);
                    } else {
                        logger.warn( "Can't parse gallery info thumb size");
                        gi.thumbWidth = 0;
                        gi.thumbHeight = 0;
                    }
                    gi.thumb = SiteUtils.handleThumbUrlResolution(img.attr("src"));
                }
            }
        }

        // Posted
        gi.favoriteSlot = -2;
        Element posted = e.getElementById("posted_" + gi.gid);
        if (posted != null) {
            gi.posted = posted.text().trim();
            gi.favoriteSlot = parseFavoriteSlot(posted.attr("style"));
        }
        if (gi.favoriteSlot == -2) {
            gi.favoriteSlot = SiteDB.containLocalFavorites(gi.gid) ? -1 : -2;
        }

        parserTag(gi, e);

        // Rating
        Element ir = JsoupUtils.getElementByClass(e, "ir");
        if (ir != null) {
            gi.rating = NumberUtils.parseFloatSafely(parseRating(ir.attr("style")), -1.0f);
            // TODO The gallery may be rated even if it doesn't has one of these classes
            gi.rated = ir.hasClass("irr") || ir.hasClass("irg") || ir.hasClass("irb");
        }

        // Uploader and pages
        Element gl = JsoupUtils.getElementByClass(e, "glhide");
        int uploaderIndex = 0;
        int pagesIndex = 1;
        if (gl == null) {
            // For extended
            gl = JsoupUtils.getElementByClass(e, "gl3e");
            uploaderIndex = 3;
            pagesIndex = 4;
        }
        if (gl != null) {
            Elements children = gl.children();
            if (children.size() > uploaderIndex) {
                Element a = children.get(uploaderIndex).children().first();
                if (a != null) {
                    gi.uploader = a.text().trim();
                }
            }
            if (children.size() > pagesIndex) {
                Matcher matcher = PATTERN_PAGES.matcher(children.get(pagesIndex).text());
                if (matcher.find()) {
                    gi.pages = NumberUtils.parseIntSafely(matcher.group(1), 0);
                }
            }
        }
        // For thumbnail
        Element gl5t = JsoupUtils.getElementByClass(e, "gl5t");
        if (gl5t != null) {
            Element div = gl5t.select("div:nth-child(2)>div:nth-child(2)").first();
            if (div != null) {
                Matcher matcher = PATTERN_PAGES.matcher(div.text());
                if (matcher.find()) {
                    gi.pages = NumberUtils.parseIntSafely(matcher.group(1), 0);
                }
            }
        }

        gi.generateSLang();

        return gi;
    }

    /**
     * 从列表行解析标签，写入 [GalleryInfo#tgList]，并回填 [GalleryInfo#simpleTags]。
     *
     * `.gt` / `.gtl` 元素的 `title` 属性本身就是 `namespace:tag` 形式
     * （如 `title="female:milf"`），与 `SubscriptionRuleEngine.matchesTag` 期望的
     * 格式一致，所以可以直接回填 `simpleTags`。
     *
     * ## 为什么需要这个回填
     *
     * `simpleTags` 原先只在 `if (tbody != null)` 分支里填，而 EH 列表页的
     * `glname` 里根本没有 `<tbody>`——那个分支永远不成立，列表行的 `simpleTags`
     * 恒为 null。后果是规则引擎的标签谓词全部失明：`includeTags` 只能落到
     * AMBIGUOUS，`excludeTags` 则静默放行（fail-open），排除 NTR 之类的规则
     * 实际不生效。数据一直就在 `tgList` 里，只是没接上。
     *
     * ## 已知限制
     *
     * 列表页只渲染**标签预览子集**（实测 9–12 个），不是该画廊的全量标签。
     * 因此「有这些标签」可靠，「没有某个标签」不可靠——否定谓词的可靠性取决于
     * 调用方是否走过 API 补拉（`SiteEngine.fillGalleryListByApi` 用 `gdata`
     * 的完整 `tags` 覆盖 `simpleTags`）。
     */
    private static void parserTag(final GalleryInfo gi, final Element e) {
        Elements gts = JsoupUtils.getElementsByClass(e, "gt");
        if (gts != null) {
            gi.tgList = (ArrayList<String>) gts.eachAttr("title");
        }
        Elements gtl = JsoupUtils.getElementsByClass(e, "gtl");
        if (gtl != null) {
            if (gi.tgList == null) {
                gi.tgList = new ArrayList<>();
            }
            gi.tgList.addAll(gtl.eachAttr("title"));
        }
        // 回填 simpleTags：优先保留已由 API 补拉写入的全量集合（那是权威数据），
        // 只在仍为空时才用列表预览兜底。
        if (gi.simpleTags == null && gi.tgList != null && !gi.tgList.isEmpty()) {
            gi.simpleTags = gi.tgList.toArray(new String[0]);
        }
    }

}
