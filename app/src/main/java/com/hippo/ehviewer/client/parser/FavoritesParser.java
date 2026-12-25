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

package com.hippo.ehviewer.client.parser;

import static com.hippo.ehviewer.client.data.ListUrlBuilder.MODE_NORMAL;

import com.hippo.ehviewer.GetText;
import com.hippo.ehviewer.client.EhConfig;
import com.hippo.ehviewer.R;
import com.hippo.ehviewer.client.data.GalleryInfo;
import com.hippo.ehviewer.client.exception.EhException;
import com.hippo.ehviewer.client.exception.ParseException;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

public class FavoritesParser {

    private static final int SLOT_COUNT = 10;
    private static final Pattern CATEGORY = Pattern.compile("[?&]favcat=(\\w+)");
    private static final Pattern COUNT = Pattern.compile("[0-9][0-9,]*");

    public static class Result {
        public String[] catArray; // Size 10
        public int[] countArray; // Size 10
        public int pages;
        public int nextPage;
        public String resultCount;
        public String firstHref;
        public String prevHref;
        public String nextHref;
        public String lastHref;
        public String favOrder;
        public List<GalleryInfo> galleryInfoList;
    }

    public static Result parse(String body) throws Exception {
        if (body.contains("This page requires you to log on.</p>")) {
            throw new EhException(GetText.getString(R.string.need_sign_in));
        }
        Document d = Jsoup.parse(body);
        Result re = parseCategories(d);
        if (re == null) {
            throw new ParseException("Missing favorite categories", body);
        }
        GalleryListParser.Result result = GalleryListParser.parse(d, body, MODE_NORMAL);
        re.pages = result.pages;
        re.nextPage = result.nextPage;
        re.resultCount = result.resultCount;
        re.firstHref = result.firstHref;
        re.nextHref = result.nextHref;
        re.prevHref = result.prevHref;
        re.lastHref = result.lastHref;
        re.galleryInfoList = result.galleryInfoList;

        return re;
    }

    static Result parseCategories(Document doc) {
        Result result = new Result();
        result.catArray = new String[SLOT_COUNT];
        result.countArray = new int[SLOT_COUNT];
        int position = 0;
        for (Element row : doc.select(".ido .fp")) {
            String category = categoryId(row);
            // Older pages list slots in order, followed by an aggregate row.
            int slot = category.isEmpty() ? position : ParserUtils.parseInt(category, -1);
            if (slot < 0 || slot >= SLOT_COUNT) {
                continue;
            }
            position++;
            parseCategory(row, slot, result);
        }
        if (position == 0) {
            return null;
        }
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            if (result.catArray[slot] == null) {
                result.catArray[slot] = "Favorites " + slot;
            }
        }
        for (Element option : doc.select(".searchnav select option[value]")) {
            String value = option.attr("value");
            if (EhConfig.ORDER_BY_FAV_TIME.equals(value) || EhConfig.ORDER_BY_PUB_TIME.equals(value)) {
                if (option.hasAttr("selected")) {
                    result.favOrder = value;
                    break;
                }
                if (result.favOrder == null) {
                    result.favOrder = value;
                }
            }
        }
        return result;
    }

    static String categoryId(Element row) {
        for (Element element : row.select("[data-favcat], [href], [onclick]")) {
            if (element.hasAttr("data-favcat")) {
                return element.attr("data-favcat").trim();
            }
            Matcher matcher = CATEGORY.matcher(element.attr("href") + " " + element.attr("onclick"));
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return "";
    }

    private static void parseCategory(Element row, int slot, Result result) {
        Element label = row.clone();
        Element count = label.selectFirst(".count");
        if (count == null) {
            for (Element part : label.getAllElements()) {
                if (part != label && part.childrenSize() == 0 && COUNT.matcher(part.text()).matches()) {
                    count = part;
                    break;
                }
            }
        }
        if (count != null) {
            result.countArray[slot] = Math.max(0, ParserUtils.parseInt(count.text(), 0));
            count.remove();
        }
        Element name = label.selectFirst(".name");
        String text = (name == null ? label : name).text().trim();
        if (!text.isEmpty()) {
            result.catArray[slot] = text;
        }
    }
}
