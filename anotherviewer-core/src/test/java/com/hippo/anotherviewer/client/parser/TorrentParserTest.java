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
 * 纯 JVM 单测（服务端 anotherviewer-core 副本）：TorrentParser 对「格式化过」HTML 的容错。
 *
 * <p>fixture 与 app 侧 TorrentParserTest 共用：{@code <td} 与 {@code colspan="5"}、
 * {@code <a} 与 {@code href="..."} 之间被换行缩进。旧正则要求字面单个空格，内层匹配失败后
 * 整个 {@code <form>} 块被 continue 跳过；而 anotherviewer-web 的 TorrentService 按序号把
 * 解析结果与另抽的 .torrent href 配对，跳过会让后续条目错位、下载指向别的种子。
 *
 * <p>本用例锁住 app ff894f77 的空白容错修复在 core 副本上同样生效。
 *
 * <p>core 的 {@link TorrentInfo} 只有 title/posted（url、name 字段在数据层缺失，属另一处
 * 漂移，另行跟踪），因此这里断言条目数、posted 与承载条目名的 title，不断言 url。
 */
public class TorrentParserTest {

    private static final String FIXTURE = "torrentList.html";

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
    }
}
