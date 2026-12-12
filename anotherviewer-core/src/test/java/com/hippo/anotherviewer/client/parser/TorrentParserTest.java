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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.hippo.anotherviewer.client.data.TorrentInfo;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

/**
 * 纯 JVM 单测（服务端 anotherviewer-core 副本）：TorrentParser 对「格式化过」HTML 的容错，
 * 以及把捕获的 .torrent href 原样存进 {@link TorrentInfo#url}。
 *
 * <p>fixture 与 app 侧 TorrentParserTest 共用：{@code <td} 与 {@code colspan="5"}、
 * {@code <a} 与 {@code href="..."} 之间被换行缩进。旧正则要求字面单个空格，内层匹配失败后
 * 整个 {@code <form>} 块被 continue 跳过；而 anotherviewer-web 的 TorrentService 曾按序号把
 * 解析结果与另抽的 .torrent href 配对，跳过会让后续条目错位、下载指向别的种子。core 的
 * {@link TorrentInfo} 当时没有 url 字段，href 在构造器里被丢弃，这个 bug 因此只能由 web
 * 侧兜住；现在 url 随条目一起返回。
 *
 * <p>本用例锁住 app ff894f77 的空白容错修复在 core 副本上同样生效，并按 app 测试的做法断言
 * 每条目的 url 各自来自其所在 form 块。
 */
public class TorrentParserTest {

    private static final String FIXTURE = "torrentList.html";
    private static final String PART2_URL =
            "https://ehtracker.org/get/3905209/96d5199ddac01181000340a59bb84c218faf0b16.torrent";
    private static final String SMALL_URL =
            "https://ehtracker.org/get/3905209/713846c3ddf05826d4443790a5b6619eae734d71.torrent";

    private static String readResource(String name) throws Exception {
        InputStream resource = TorrentParser.class.getResourceAsStream(name);
        assertNotNull("缺少 fixture：" + name, resource);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = resource.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        resource.close();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    @Test
    public void parsesPrettyPrintedTorrentRows() throws Exception {
        TorrentInfo[] result = TorrentParser.parse(readResource(FIXTURE));

        assertEquals(2, result.length);
        assertEquals("2026-04-26 05:14", result[0].posted);
        assertEquals("2026-04-26 05:14", result[1].posted);
        assertTrue(result[0].title.contains("Part 2"));
        assertTrue(result[1].title.contains("1280x"));
        // url 来自各条目自己的 form 块，而不是按序号另配的 href 列表。
        assertEquals(PART2_URL, result[0].url);
        assertEquals(SMALL_URL, result[1].url);
    }

    /** href 存进同一条目的 url，且去掉 app 约定的 ?p= 个人令牌；被跳过的块不影响后续条目。 */
    @Test
    public void storesHrefInOwnUrlAndStripsPasskey() {
        String form = "<form method=\"post\" action=\"https://e-hentai.org/gallerytorrents.php?gid=1&amp;t=abc\">";
        String body = "<html><body>"
                + form
                + "<td colspan=\"5\"> &nbsp; <a href=\"https://ehtracker.org/get/1/bbb.torrent?p=secret\">bbb</a></td>"
                + "</form>"
                + form
                + "<td colspan=\"4\"> &nbsp; <a href=\"https://ehtracker.org/get/1/skipped.torrent\">skipped</a></td>"
                + "</form>"
                + form
                + "<td colspan=\"5\"> &nbsp; <a href=\"https://ehtracker.org/get/1/ccc.torrent\">ccc</a></td>"
                + "</form>"
                + "</body></html>";

        TorrentInfo[] result = TorrentParser.parse(body);

        assertEquals(2, result.length);
        assertEquals("bbb", result[0].title);
        assertEquals("https://ehtracker.org/get/1/bbb.torrent", result[0].url);
        assertEquals("ccc", result[1].title);
        assertEquals("https://ehtracker.org/get/1/ccc.torrent", result[1].url);
    }
}
