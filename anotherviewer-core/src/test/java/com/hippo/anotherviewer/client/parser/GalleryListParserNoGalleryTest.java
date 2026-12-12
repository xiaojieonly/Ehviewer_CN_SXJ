/*
 * Copyright 2026 Hippo Seven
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

import static com.hippo.anotherviewer.client.data.ListUrlBuilder.MODE_NORMAL;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import com.hippo.anotherviewer.client.exception.ParseException;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.Test;

/**
 * 纯 JVM 单测（服务端 anotherviewer-core 副本）：GalleryListParser 的「没有画廊」错误分支。
 *
 * <p>列表页在未登录、封禁、改版或搜索无命中时可能没有 {@code .itg} 表格。旧代码用
 * {@code assert itg != null} 占位（断言默认关闭），随后 {@code itg.tagName()} 会抛
 * NPE；现在显式抛 {@link ParseException}，让「页面不是画廊列表」成为一个明确的失败。
 *
 * <p>必须调用三参重载 {@code parse(Document, String, int)}：两参的
 * {@code parse(body, mode)} 会把 Throwable 吞掉并返回空 Result，异常在那条路径上不可观测，
 * 也就无法断言。
 *
 * <p>另需注意：{@code throw new ParseException("No gallery", body)} 位于包住它的
 * {@code catch (Throwable)} 内部，最终对外抛出的消息会被改写成
 * "Can't parse gallery list"，因此这里断言异常类型与其携带的原始 body，而不是内层消息。
 */
public class GalleryListParserNoGalleryTest {

    @Test
    public void missingItgThrowsParseException() {
        String body = "<html><body>"
                + "<div class=\"searchnav\"></div>"
                + "<p>This page is not a gallery list.</p>"
                + "</body></html>";
        Document d = Jsoup.parse(body);

        ParseException e = assertThrows(ParseException.class,
                () -> GalleryListParser.parse(d, body, MODE_NORMAL));

        assertEquals(body, e.getBody());
    }

    @Test
    public void itgWithoutGalleryRowsThrowsParseException() {
        // 页头导航存在、.itg 存在但没有数据行：走「列表为空且无 gltc 提示」分支。
        String body = "<html><body>"
                + "<div class=\"searchnav\"></div>"
                + "<div class=\"itg\"></div>"
                + "</body></html>";
        Document d = Jsoup.parse(body);

        ParseException e = assertThrows(ParseException.class,
                () -> GalleryListParser.parse(d, body, MODE_NORMAL));

        assertEquals(body, e.getBody());
    }
}
