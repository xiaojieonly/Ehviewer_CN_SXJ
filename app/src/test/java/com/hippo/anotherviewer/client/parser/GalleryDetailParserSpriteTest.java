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

import com.hippo.anotherviewer.client.data.GalleryPreview;
import com.hippo.anotherviewer.client.data.NormalPreviewSet;
import com.hippo.anotherviewer.client.data.PreviewSet;
import java.io.InputStream;
import java.lang.reflect.Field;
import okio.BufferedSource;
import okio.Okio;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/**
 * 纯 JVM 单测：画廊详情页雪碧图（sprite）预览解析。
 *
 * <p>回归点：新版缩略图把多张拼成一张 webp，CSS 位移从单坐标 {@code "-200px"} 变成双坐标
 * {@code "-200px 0"} / {@code "-0px -292px"}。旧正则只认最后一个 {@code -Npx}，从第二行
 * 开始会把纵向位移当成横向，裁切越界。{@code parserNewPreview} 现在分别取 group(6)、
 * group(7) 的绝对值作为 offsetX、offsetY。
 */
@RunWith(RobolectricTestRunner.class)
public class GalleryDetailParserSpriteTest {

  private static final String FIXTURE = "GalleryDetailNew.html";

  private static final int SPRITE_WIDTH = 200;
  private static final int SPRITE_HEIGHT = 292;

  private static String readResource(String name) throws Exception {
    InputStream resource = GalleryDetailParser.class.getResourceAsStream(name);
    assertNotNull("缺少 fixture：" + name, resource);
    BufferedSource source = Okio.buffer(Okio.source(resource));
    return source.readUtf8();
  }

  /*
   * GalleryPreview 的 offset/clip/imageUrl 字段是包内可见，测试位于 client.parser 包，
   * 没有公开读取路径，只能反射读被测输出。
   */
  private static Object previewField(GalleryPreview preview, String name) throws Exception {
    Field field = GalleryPreview.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(preview);
  }

  private static int previewInt(GalleryPreview preview, String name) throws Exception {
    return (Integer) previewField(preview, name);
  }

  private static String previewString(GalleryPreview preview, String name) throws Exception {
    return (String) previewField(preview, name);
  }

  @Test
  public void parseNewGalleryDetailSpritePreviews() throws Exception {
    PreviewSet previewSet = GalleryDetailParser.parsePreviewSet(readResource(FIXTURE));

    assertEquals(20, previewSet.size());
    assertTrue(previewSet instanceof NormalPreviewSet);

    String sharedUrl = previewString(previewSet.getGalleryPreview(0, 0), "imageUrl");
    assertTrue(sharedUrl.contains("hath.network"));
    assertTrue(sharedUrl.endsWith(".webp"));

    for (int i = 0; i < previewSet.size(); i++) {
      GalleryPreview preview = previewSet.getGalleryPreview(0, i);
      assertEquals("position@" + i, i, preview.getPosition());
      assertEquals("offsetX@" + i, i * SPRITE_WIDTH, previewInt(preview, "offsetX"));
      assertEquals("offsetY@" + i, 0, previewInt(preview, "offsetY"));
      assertEquals("clipWidth@" + i, SPRITE_WIDTH, previewInt(preview, "clipWidth"));
      // 第 17 张（下标 16）是半格，fixture 里 height:137px。
      int expectedHeight = i == 16 ? 137 : SPRITE_HEIGHT;
      assertEquals("clipHeight@" + i, expectedHeight, previewInt(preview, "clipHeight"));
      assertEquals("imageUrl@" + i, sharedUrl, previewString(preview, "imageUrl"));
    }
  }

  @Test
  public void parseSecondRowSpriteUsesVerticalOffset() throws Exception {
    String body = "<div id=\"gdt\" class=\"gt200\">"
        + "<a href=\"https://e-hentai.org/s/sprite-21\">"
        + "<div title=\"Page 21: Hina21.png\" style=\"width:200px;height:292px;"
        + "background:transparent url(https://example.hath.network/sprite.webp) "
        + "-0px -292px no-repeat\"></div>"
        + "</a>"
        + "<a href=\"https://e-hentai.org/s/sprite-22\">"
        + "<div title=\"Page 22: Hina22.png\" style=\"width:200px;height:292px;"
        + "background:transparent url(https://example.hath.network/sprite.webp) "
        + "-200px -292px no-repeat\"></div>"
        + "</a>"
        + "</div>";

    PreviewSet previewSet = GalleryDetailParser.parsePreviewSet(body);

    assertEquals(2, previewSet.size());
    GalleryPreview first = previewSet.getGalleryPreview(0, 0);
    assertEquals(0, previewInt(first, "offsetX"));
    assertEquals(292, previewInt(first, "offsetY"));
    GalleryPreview second = previewSet.getGalleryPreview(0, 1);
    assertEquals(200, previewInt(second, "offsetX"));
    assertEquals(292, previewInt(second, "offsetY"));
  }

  @Test
  public void parseSpriteWithLabelUsesVerticalOffset() throws Exception {
    String body = "<div class=\"gt200\">"
        + "<a href=\"https://e-hentai.org/s/sprite-41\">"
        + "<div><div title=\"Page 41: Hina41.png\" style=\"width:200px;height:292px;"
        + "background:transparent url(https://example.hath.network/sprite.webp) "
        + "-0px -584px no-repeat\"></div></div>"
        + "</a>"
        + "</div>";

    PreviewSet previewSet = GalleryDetailParser.parsePreviewSet(body);

    assertEquals(1, previewSet.size());
    GalleryPreview preview = previewSet.getGalleryPreview(0, 0);
    assertEquals(40, preview.getPosition()); // title "Page 41" -> position 40，与真实页面一致
    assertEquals(0, previewInt(preview, "offsetX"));
    assertEquals(584, previewInt(preview, "offsetY"));
    assertEquals(SPRITE_WIDTH, previewInt(preview, "clipWidth"));
    assertEquals(SPRITE_HEIGHT, previewInt(preview, "clipHeight"));
  }
}
