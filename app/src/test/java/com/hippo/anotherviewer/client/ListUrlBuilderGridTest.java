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

package com.hippo.anotherviewer.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.hippo.anotherviewer.AppConfig;
import com.hippo.anotherviewer.Settings;
import com.hippo.anotherviewer.client.data.ListUrlBuilder;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Regression for the page-range advance-search filters (f_sp/f_spf/f_spt).
 * The site drops the whole filter when a bound is sent empty, so an absent
 * bound must not be emitted at all ("缺的一边不发"), while the present bound
 * and the sibling search parameters stay unchanged.
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner.class)
public class ListUrlBuilderGridTest {

    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.application;
        AppConfig.initialize(context);
        Settings.initialize(context);
    }

    private static ListUrlBuilder advanceSearchBuilder() {
        ListUrlBuilder builder = new ListUrlBuilder();
        builder.setKeyword("test");
        builder.setAdvanceSearch(ListUrlBuilder.DEFAULT_ADVANCE);
        return builder;
    }

    @Test
    public void testBothPageBoundsAreEmitted() {
        ListUrlBuilder builder = advanceSearchBuilder();
        builder.setPageFrom(3);
        builder.setPageTo(7);

        String url = builder.build();

        assertTrue(url, url.contains("f_search=test"));
        assertTrue(url, url.contains("advsearch=1"));
        assertTrue(url, url.contains("f_sp=on"));
        assertTrue(url, url.contains("f_spf=3"));
        assertTrue(url, url.contains("f_spt=7"));
    }

    @Test
    public void testMissingPageFromOmitsFSpf() {
        ListUrlBuilder builder = advanceSearchBuilder();
        builder.setPageTo(7);

        String url = builder.build();

        assertTrue(url, url.contains("f_sp=on"));
        assertTrue(url, url.contains("f_spt=7"));
        assertFalse(url, url.contains("f_spf"));
        // The other search parameters are untouched by the fix.
        assertTrue(url, url.contains("f_search=test"));
        assertTrue(url, url.contains("advsearch=1"));
        assertTrue(url, url.contains("f_sname=on"));
    }

    @Test
    public void testMissingPageToOmitsFSpt() {
        ListUrlBuilder builder = advanceSearchBuilder();
        builder.setPageFrom(3);

        String url = builder.build();

        assertTrue(url, url.contains("f_sp=on"));
        assertTrue(url, url.contains("f_spf=3"));
        assertFalse(url, url.contains("f_spt"));
        assertTrue(url, url.contains("f_search=test"));
        assertTrue(url, url.contains("advsearch=1"));
    }

    @Test
    public void testEmptyBoundFromQueryRoundTripIsOmitted() {
        // A URL saved by the old builder carried `f_spf=`. Parsing it back
        // must not re-emit an empty bound.
        ListUrlBuilder builder = new ListUrlBuilder();
        builder.setQuery("f_search=test&advsearch=1&f_sname=on&f_sp=on&f_spf=&f_spt=7");

        assertEquals(-1, builder.getPageFrom());
        assertEquals(7, builder.getPageTo());

        String url = builder.build();

        assertTrue(url, url.contains("f_sp=on"));
        assertTrue(url, url.contains("f_spt=7"));
        assertFalse(url, url.contains("f_spf"));
        assertTrue(url, url.contains("f_search=test"));
    }

    @Test
    public void testNoPageBoundsEmitNoPageFilters() {
        ListUrlBuilder builder = advanceSearchBuilder();

        String url = builder.build();

        assertFalse(url, url.contains("f_sp"));
        assertTrue(url, url.contains("f_search=test"));
        assertTrue(url, url.contains("advsearch=1"));
    }
}
