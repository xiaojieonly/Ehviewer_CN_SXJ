/*
 * Copyright 2026 Ehviewer Contributors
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

package com.hippo.ehviewer.ui.fragment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.hippo.ehviewer.R;
import com.hippo.ehviewer.Settings;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * 纯 JVM 单元测试：验证下载设置联动状态解析、Preference Key 与 XML 布局定义。
 * （项目使用 Robolectric 4.2.1，无法在 JDK 21+ 环境下反射修改 static final Shadow 字段，故联动状态逻辑抽为纯 JVM 测试）
 */
public class DownloadFragmentTest {

    @Test
    public void resolveSaveOriginPreferenceStateSwitchesEnabledAndSummary() {
        DownloadFragment.SaveOriginPreferenceState whenGlobalOff =
                DownloadFragment.resolveSaveOriginPreferenceState(false);
        assertTrue(whenGlobalOff.enabled);
        assertEquals(R.string.settings_download_save_origin_image_on_long_press_summary,
                whenGlobalOff.summaryResId);

        DownloadFragment.SaveOriginPreferenceState whenGlobalOn =
                DownloadFragment.resolveSaveOriginPreferenceState(true);
        assertFalse(whenGlobalOn.enabled);
        assertEquals(R.string.settings_download_save_origin_image_on_long_press_summary_disabled,
                whenGlobalOn.summaryResId);
    }

    @Test
    public void preferenceKeysMatchExpectedContract() {
        assertEquals("download_origin_image", Settings.KEY_DOWNLOAD_ORIGIN_IMAGE);
        assertEquals("save_origin_image_on_long_press", Settings.KEY_SAVE_ORIGIN_IMAGE_ON_LONG_PRESS);
    }

    @Test
    public void downloadSettingsXmlPlacesNewSwitchDirectlyBelowDownloadOriginImage() throws Exception {
        File xmlFile = new File("src/main/res/xml/download_settings.xml");
        if (!xmlFile.exists()) {
            xmlFile = new File("app/src/main/res/xml/download_settings.xml");
        }
        assertTrue("download_settings.xml should exist", xmlFile.exists());

        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile);
        NodeList switches = doc.getElementsByTagName("com.hippo.preference.SwitchPreference");
        int downloadOriginIdx = -1;
        int saveOriginIdx = -1;
        Element saveOriginEl = null;

        for (int i = 0; i < switches.getLength(); i++) {
            Element el = (Element) switches.item(i);
            String key = el.getAttribute("android:key");
            if (Settings.KEY_DOWNLOAD_ORIGIN_IMAGE.equals(key)) {
                downloadOriginIdx = i;
            } else if (Settings.KEY_SAVE_ORIGIN_IMAGE_ON_LONG_PRESS.equals(key)) {
                saveOriginIdx = i;
                saveOriginEl = el;
            }
        }

        assertTrue(downloadOriginIdx >= 0);
        assertEquals(downloadOriginIdx + 1, saveOriginIdx);
        assertNotNull(saveOriginEl);
        assertEquals("false", saveOriginEl.getAttribute("android:defaultValue"));
        assertEquals("@string/settings_download_save_origin_image_on_long_press",
                saveOriginEl.getAttribute("android:title"));
        assertEquals("@string/settings_download_save_origin_image_on_long_press_summary",
                saveOriginEl.getAttribute("android:summary"));
    }
}
