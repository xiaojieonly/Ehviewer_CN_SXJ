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

package com.hippo.ehviewer.client.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.hippo.ehviewer.client.parser.GalleryDetailParser;
import java.io.InputStream;
import okio.BufferedSource;
import okio.Okio;
import org.junit.Test;

public class GalleryDetailPreviewSetTest {

    private static String readResource(String name) throws Exception {
        InputStream resource = GalleryDetailParser.class.getResourceAsStream(name);
        BufferedSource source = Okio.buffer(Okio.source(resource));
        return source.readUtf8();
    }

    @Test
    public void parseOldGalleryDetailPreviews() throws Exception {
        PreviewSet previewSet = GalleryDetailParser.parsePreviewSet(readResource("GalleryDetail.html"));

        assertEquals(20, previewSet.size());
        assertTrue(previewSet instanceof NormalPreviewSet);

        String firstUrl = null;
        for (int i = 0; i < previewSet.size(); i++) {
            GalleryPreview preview = previewSet.getGalleryPreview(0, i);
            assertEquals(i, preview.position);
            assertEquals(0, preview.offsetX);
            assertEquals(0, preview.offsetY);
            assertTrue(preview.clipWidth > 0);
            assertTrue(preview.clipHeight > 0);
            assertTrue(preview.imageUrl.contains("exhentai.org") || preview.imageUrl.contains("ehgt.org"));
            if (firstUrl == null) {
                firstUrl = preview.imageUrl;
            } else {
                assertNotEquals(firstUrl, preview.imageUrl);
            }
        }
    }

    @Test
    public void parseNewGalleryDetailSpritePreviews() throws Exception {
        PreviewSet previewSet = GalleryDetailParser.parsePreviewSet(readResource("GalleryDetailNew.html"));

        assertEquals(20, previewSet.size());
        assertTrue(previewSet instanceof NormalPreviewSet);

        String sharedUrl = previewSet.getGalleryPreview(0, 0).imageUrl;
        assertTrue(sharedUrl.contains("hath.network"));
        assertTrue(sharedUrl.endsWith(".webp"));

        for (int i = 0; i < previewSet.size(); i++) {
            GalleryPreview preview = previewSet.getGalleryPreview(0, i);
            assertEquals(i, preview.position);
            assertEquals(i * 200, preview.offsetX);
            assertEquals(0, preview.offsetY);
            assertEquals(200, preview.clipWidth);
            assertEquals(sharedUrl, preview.imageUrl);
            if (i == 16) {
                assertEquals(137, preview.clipHeight);
            } else {
                assertEquals(292, preview.clipHeight);
            }
        }
    }
}
