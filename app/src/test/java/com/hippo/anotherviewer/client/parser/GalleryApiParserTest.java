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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.hippo.anotherviewer.client.SiteConfig;
import com.hippo.anotherviewer.client.SiteUtils;
import com.hippo.anotherviewer.client.data.GalleryInfo;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import okio.BufferedSource;
import okio.Okio;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Regression test for the gallery metadata API batch parser.
 *
 * <p>The API answers per-gid: a gallery that is unavailable (unknown, reverted
 * version, stale token) comes back as {@code {"gid":N,"error":"..."}} with every
 * other key absent. The parser must skip such an entry instead of calling
 * {@code getString()} on it, so that one bad gid cannot poison the other 24.
 * Missing optional keys on a healthy entry must fall back to defaults too.
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner.class)
public class GalleryApiParserTest {

  private static final String FIXTURE = "GalleryApiParserTest.json";

  private static String readFixture() throws Exception {
    InputStream in = GalleryApiParserTest.class.getResourceAsStream(FIXTURE);
    assertNotNull("fixture missing: " + FIXTURE, in);
    BufferedSource source = Okio.buffer(Okio.source(in));
    return source.readUtf8();
  }

  private static List<GalleryInfo> newGalleryInfoList(long... gids) {
    List<GalleryInfo> list = new ArrayList<>();
    for (long gid : gids) {
      GalleryInfo info = new GalleryInfo();
      info.gid = gid;
      list.add(info);
    }
    return list;
  }

  @Test
  public void errorEntryIsSkippedAndNeighboursStillParse() throws Exception {
    List<GalleryInfo> list = newGalleryInfoList(100L, 200L, 300L);

    GalleryApiParser.parse(readFixture(), list);

    assertEquals(3, list.size());

    // Healthy entry before the bad one is fully parsed.
    GalleryInfo valid = list.get(0);
    assertEquals(100L, valid.gid);
    assertEquals("Valid Gallery", valid.title);
    assertEquals("有効なギャラリー", valid.titleJpn);
    assertEquals(SiteConfig.MANGA, valid.category);
    assertEquals("https://example.com/thumb/100.jpg", valid.thumb);
    assertEquals("uploader1", valid.uploader);
    assertEquals(ParserUtils.formatDate(1700000000L * 1000), valid.posted);
    assertEquals(4.5f, valid.rating, 0.0f);
    assertArrayEquals(new String[]{"language:english", "parody:test"}, valid.simpleTags);
    assertEquals("EN", valid.simpleLanguage);
    assertEquals(42, valid.pages);

    // {"gid":200,"error":"..."} is skipped before any field access, so it stays
    // pristine; the previous getString("title") threw here and discarded the batch.
    GalleryInfo broken = list.get(1);
    assertEquals(200L, broken.gid);
    assertNull(broken.title);
    assertNull(broken.titleJpn);
    assertNull(broken.thumb);
    assertNull(broken.uploader);
    assertNull(broken.posted);
    assertNull(broken.simpleTags);
    assertNull(broken.simpleLanguage);
    assertEquals(0, broken.category);
    assertEquals(0.0f, broken.rating, 0.0f);
    assertEquals(0, broken.pages);
  }

  @Test
  public void missingOptionalFieldsFallBackToDefaults() throws Exception {
    List<GalleryInfo> list = newGalleryInfoList(300L);

    // Payload also carries gid 999, which the caller did not request; it must be
    // ignored rather than appended to the caller's list.
    GalleryApiParser.parse(readFixture(), list);

    assertEquals(1, list.size());

    GalleryInfo minimal = list.get(0);
    assertEquals(300L, minimal.gid);
    assertEquals("", minimal.title);
    assertEquals("", minimal.titleJpn);
    assertEquals(SiteUtils.UNKNOWN, minimal.category);
    assertEquals("", minimal.thumb);
    assertEquals("", minimal.uploader);
    assertEquals(ParserUtils.formatDate(0), minimal.posted);
    assertEquals(0.0f, minimal.rating, 0.0f);
    assertNotNull(minimal.simpleTags);
    assertEquals(0, minimal.simpleTags.length);
    assertNull(minimal.simpleLanguage);
    assertEquals(0, minimal.pages);
  }
}
