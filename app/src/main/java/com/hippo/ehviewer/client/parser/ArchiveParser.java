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

import android.util.Pair;

import com.hippo.ehviewer.client.data.ArchiverData;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ArchiveParser {

    private static final Pattern PATTERN_FORM = Pattern.compile("<form id=\"hathdl_form\" action=\"[^\"]*?or=([^=\"]*?)\" method=\"post\">");
    private static final Pattern PATTERN_ARCHIVE = Pattern.compile("<a href=\"[^\"]*\" onclick=\"return do_hathdl\\('([0-9]+|org)'\\)\">([^<]+)</a>");
    private static final Pattern PATTERN_ARCHIVER_DOWNLOAD_URL = Pattern.compile("href=\"(.*)\">Click Here To Start Downloading");

    @SuppressWarnings("unchecked")
    public static Pair<String, Pair<String, String>[]> parse(String body) {
        Matcher m = PATTERN_FORM.matcher(body);
        String paramOr = "";
        if (m.find()) {
            paramOr = m.group(1);
        }

        List<Pair<String, String>> archiveList = new ArrayList<>();
        m = PATTERN_ARCHIVE.matcher(body);
        while (m.find()) {
            String res = ParserUtils.trim(m.group(1));
            String name = ParserUtils.trim(m.group(2));
            Pair<String, String> item = new Pair<>(res, name);
            archiveList.add(item);
        }
        return new Pair<>(paramOr, archiveList.toArray(new Pair[0]));
    }

    public static ArchiverData parseArchiver(String body) {
        ArchiverData data = new ArchiverData();
        if (body == null || body.isEmpty()) {
            return data;
        }
        Document document = Jsoup.parse(body);
        Element db = document.getElementById("db");
        if (db == null) {
            return data;
        }

        Element title = db.selectFirst("h1");
        if (title != null) {
            data.galleryName = title.text();
        }
        Elements paragraphs = db.select("p");
        for (int i = 0; i < paragraphs.size(); i++) {
            String text = paragraphs.get(i).text();
            if (text.contains("GP")) {
                data.funds = text;
                break;
            }
        }
        Elements forms = db.select("form");
        for (int i = 0; i < forms.size(); i++) {
            Element form = forms.get(i);
            Element typeInput = form.selectFirst("input[name=dltype]");
            if (typeInput == null) {
                continue;
            }
            fillDownloadOption(data, form, typeInput.attr("value"));
        }
        return data;
    }

    /**
     * 从原档或重采样列读取费用、大小和提交地址。费用与大小只保留 strong 中的文字。
     */
    private static void fillDownloadOption(ArchiverData data, Element form, String dltype) {
        Element column = form.parent();
        if (column == null) {
            return;
        }
        String cost = strongText(column.selectFirst("div"));
        String size = strongText(column.selectFirst("p"));
        String url = form.attr("action");
        if ("org".equals(dltype)) {
            data.originalCost = cost;
            data.originalSize = size;
            data.originalUrl = url;
        } else if ("res".equals(dltype)) {
            data.resampleCost = cost;
            data.resampleSize = size;
            data.resampleUrl = url;
        }
    }

    /**
     * 读取容器里第一个 strong 的文字。容器不存在或没有 strong 时返回 null。
     */
    private static String strongText(Element container) {
        if (container == null) {
            return null;
        }
        Element strong = container.selectFirst("strong");
        if (strong == null) {
            return null;
        }
        return strong.text();
    }

    public static String parseArchiverDownloadUrl(String body) {
        Matcher m = PATTERN_ARCHIVER_DOWNLOAD_URL.matcher(body);
        if (!m.find()) {
            return null;
        }
        return m.group(1);
    }
}
