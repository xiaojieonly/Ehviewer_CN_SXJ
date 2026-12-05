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

import com.hippo.anotherviewer.client.SiteUtils;
import com.hippo.anotherviewer.client.data.GalleryInfo;

import com.hippo.lib.yorozuya.NumberUtils;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

public class GalleryApiParser {

    public static void parse(String body, List<GalleryInfo> galleryInfoList) throws JSONException {
        JSONObject jo = new JSONObject(body);
        JSONArray ja = jo.getJSONArray("gmetadata");

        for (int i = 0, length = ja.length(); i < length; i++) {
            JSONObject g = ja.getJSONObject(i);
            // A single bad entry must not poison the whole batch. The API answers
            // per-gid with {"gid":N,"error":"..."} for an unknown gallery, a
            // reverted version or a stale token, and every following key is then
            // absent — plain getString() throws and the caller loses all 25.
            if (g.has("error")) {
                continue;
            }
            long gid = g.getLong("gid");
            GalleryInfo gi = getGalleryInfoByGid(galleryInfoList, gid);
            if (gi == null) {
                continue;
            }
            gi.title = ParserUtils.trim(g.optString("title", ""));
            gi.titleJpn = ParserUtils.trim(g.optString("title_jpn", ""));
            gi.category = SiteUtils.getCategory(g.optString("category", ""));
            gi.thumb = SiteUtils.handleThumbUrlResolution(g.optString("thumb", ""));
            gi.uploader = g.optString("uploader", "");
            gi.posted = ParserUtils.formatDate(ParserUtils.parseLong(g.optString("posted", "0"), 0) * 1000);
            gi.rating = NumberUtils.parseFloatSafely(g.optString("rating", "0"), 0.0f);
            // tags
            JSONArray tagJa = g.optJSONArray("tags");
            int tagLength = tagJa != null ? tagJa.length() : 0;
            String[] tags = new String[tagLength];
            for (int j = 0; j < tagLength; j++) {
                tags[j] = tagJa.getString(j);
            }
            gi.simpleTags = tags;
            gi.pages = NumberUtils.parseIntSafely(g.optString("filecount", "0"), 0);
            gi.generateSLang();
        }
    }

    private static GalleryInfo getGalleryInfoByGid(List<GalleryInfo> galleryInfoList, long gid) {
        for (int i = 0, size = galleryInfoList.size(); i < size; i++) {
            GalleryInfo gi = galleryInfoList.get(i);
            if (gi.gid == gid) {
                return gi;
            }
        }
        return null;
    }
}
