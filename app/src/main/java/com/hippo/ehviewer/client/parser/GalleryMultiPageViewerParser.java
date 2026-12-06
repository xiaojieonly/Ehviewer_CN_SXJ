/*
 * Copyright 2022 Tarsin Norbin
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

import com.hippo.ehviewer.client.exception.ParseException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

public final class GalleryMultiPageViewerParser {

    private static final String IMAGE_LIST_STRING = "var imagelist = ";

    private GalleryMultiPageViewerParser() {
    }

    public static List<String> parsePToken(String body) throws ParseException {
        try {
            int index = body.indexOf(IMAGE_LIST_STRING);
            if (index < 0) {
                throw new ParseException("Parse pToken from MPV error", body);
            }
            int start = index + IMAGE_LIST_STRING.length();
            int end = body.indexOf(';', start);
            if (end < 0) {
                throw new ParseException("Parse pToken from MPV error", body);
            }
            JSONArray ja = new JSONArray(body.substring(start, end));
            List<String> result = new ArrayList<>(ja.length());
            for (int i = 0; i < ja.length(); i++) {
                JSONObject jo = ja.getJSONObject(i);
                result.add(jo.getString("k"));
            }
            return result;
        } catch (ParseException e) {
            throw e;
        } catch (Throwable e) {
            throw new ParseException("Parse pToken from MPV error", body, e);
        }
    }
}
