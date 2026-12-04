/*
 * Copyright 2019 Hippo Seven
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.hippo.ehviewer.client.data.ArchiverData;

import java.io.IOException;
import java.io.InputStream;

import okio.BufferedSource;
import okio.Okio;

import org.junit.Test;

public class ArchiveParserTest {

    @Test
    public void testParseEhArchiver() throws IOException {
        ArchiverData data = ArchiveParser.parseArchiver(readResource("ArchiveDownloadDialogEh.html"));

        assertEquals("[UnBaLanCE] Satisfied By a Frail Old Geezer 2 [Uncensored]", data.galleryName);
        assertTrue(data.funds.contains("6,982,528 GP"));
        assertTrue(data.funds.contains("7,902,714 Credits"));
        assertEquals("Free!", data.originalCost);
        assertEquals("145.5 MiB", data.originalSize);
        assertEquals("https://e-hentai.org/archiver.php?gid=4373431&token=4b7c0cab85", data.originalUrl);
        assertEquals("Free!", data.resampleCost);
        assertEquals("28.49 MiB", data.resampleSize);
        assertEquals("https://e-hentai.org/archiver.php?gid=4373431&token=4b7c0cab85", data.resampleUrl);
    }

    @Test
    public void testParseExArchiver() throws IOException {
        ArchiverData data = ArchiveParser.parseArchiver(readResource("ArchiveDownloadDialogEx.html"));

        assertEquals("[Super Melons] My buddy Krilin’s girlfriend 2(Ongoing) 我的兄弟克林的女朋友 2 (龙珠Z)(更新中)[狄更斯翻译]", data.galleryName);
        assertNull(data.funds);
        assertEquals("Free!", data.originalCost);
        assertEquals("23.94 MiB", data.originalSize);
        assertEquals("https://exhentai.org/archiver.php?gid=4373279&token=c558524c89", data.originalUrl);
        assertEquals("Free!", data.resampleCost);
        assertEquals("14.37 MiB", data.resampleSize);
        assertEquals("https://exhentai.org/archiver.php?gid=4373279&token=c558524c89", data.resampleUrl);
    }

    private static String readResource(String name) throws IOException {
        InputStream resource = ArchiveParserTest.class.getResourceAsStream(name);
        BufferedSource source = Okio.buffer(Okio.source(resource));
        return source.readUtf8();
    }
}
