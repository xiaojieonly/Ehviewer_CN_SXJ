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

package com.hippo.anotherviewer.client.parser;

import static com.hippo.anotherviewer.client.data.ListUrlBuilder.MODE_NORMAL;
import static org.junit.Assert.assertEquals;
//import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import okio.BufferedSource;
import okio.Okio;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.ParameterizedRobolectricTestRunner;

@RunWith(ParameterizedRobolectricTestRunner.class)
public class GalleryListParserTest {

  private static final String E_MINIMAL = "GalleryListParserTestEMinimal.html";
  private static final String E_MINIMAL_PLUS = "GalleryListParserTestEMinimalPlus.html";
  private static final String E_COMPAT = "GalleryListParserTestECompat.html";
  private static final String E_EXTENDED = "GalleryListParserTestEExtended.html";
  private static final String E_THUMBNAIL = "GalleryListParserTestEThumbnail.html";

  private static final String EX_MINIMAL = "GalleryListParserTestExMinimal.html";
  private static final String EX_MINIMAL_PLUS = "GalleryListParserTestExMinimalPlus.html";
  private static final String EX_COMPAT = "GalleryListParserTestExCompat.html";
  private static final String EX_EXTENDED = "GalleryListParserTestExExtended.html";
  private static final String EX_THUMBNAIL = "GalleryListParserTestExThumbnail.html";

  @ParameterizedRobolectricTestRunner.Parameters(name = "{index}-{0}")
  public static List data() {
    return Arrays.asList(new Object[][] {
        { E_MINIMAL },
        { E_MINIMAL_PLUS },
        { E_COMPAT },
        { E_EXTENDED },
        { E_THUMBNAIL },
        { EX_MINIMAL },
        { EX_MINIMAL_PLUS },
        { EX_COMPAT },
        { EX_EXTENDED },
        { EX_THUMBNAIL },
    });
  }

  private String file;

  public GalleryListParserTest(String file) {
    this.file = file;
  }

  /**
   * fixture 中带 `.gt` / `.gtl` 标签的真实列表行数（按 HTML 统计）。
   * 精简页（EMinimal 等）本来就没有标签区，不能要求每一行都回填 simpleTags；
   * 只要求「HTML 里有标签的行，parserTag 必须回填」。
   */
  private static int expectedTaggedRows(String file) {
    switch (file) {
      case E_COMPAT:
      case E_EXTENDED:
      case EX_COMPAT:
      case EX_EXTENDED:
        return 24;
      case E_MINIMAL_PLUS:
      case E_THUMBNAIL:
      case EX_MINIMAL_PLUS:
      case EX_THUMBNAIL:
        return 5;
      default: // EMinimal / ExMinimal：列表行没有标签区
        return 0;
    }
  }

  @Test
  public void testParse() throws Exception {
    InputStream resource = GalleryPageApiParserTest.class.getResourceAsStream(file);
    BufferedSource source = Okio.buffer(Okio.source(resource));
    String body = source.readUtf8();

    GalleryListParser.Result result = GalleryListParser.parse(body, MODE_NORMAL);

    assertEquals(25, result.galleryInfoList.size());

    final int expectedWithTags = expectedTaggedRows(file);
    final int[] taggedRows = { 0 };

    result.galleryInfoList.forEach(gi -> {
//      assertNotEquals(0, gi.gid);
//      assertNotEquals(0, gi.token);
      assertNotNull(gi.title);

      // 标签回填：parserTag() 从 .gt/.gtl 的 title 属性读到 namespace:tag
      // 后写入 simpleTags。只有 HTML 里带标签的行才应有 simpleTags——原先
      // 「每行都必须带标签」的断言对无标签 fixture（EMinimal 等）不成立。
      if (gi.simpleTags != null && gi.simpleTags.length > 0) {
        taggedRows[0]++;
        // 完整形态是 namespace:tag，规则引擎按冒号切分命名空间。
        assertTrue(
            "至少应有带命名空间的标签：" + Arrays.toString(gi.simpleTags),
            Arrays.stream(gi.simpleTags).anyMatch(t -> t != null && t.contains(":")));
      }

//      assertNotEquals(0, gi.category);
//      assertNotEquals(SiteUtils.UNKNOWN, gi.category);
//      assertNotEquals(0, gi.thumbWidth);
//      assertNotEquals(0, gi.thumbHeight);
      assertNotNull(gi.thumb);
      assertNotNull(gi.posted);
//      assertNotEquals(0.0, gi.rating);
      if (E_MINIMAL.equals(file) ||
          E_MINIMAL_PLUS.equals(file) ||
          E_COMPAT.equals(file) ||
          E_EXTENDED.equals(file) ||
          EX_MINIMAL.equals(file) ||
          EX_MINIMAL_PLUS.equals(file) ||
          EX_COMPAT.equals(file) ||
          EX_EXTENDED.equals(file)) {
        assertNotNull(gi.uploader);
      } else {
        assertNull(gi.uploader);
      }
//      assertNotEquals(0, gi.pages);
    });
    assertEquals("带标签的列表行数应与 fixture 一致：" + file, expectedWithTags, taggedRows[0]);
  }
}
