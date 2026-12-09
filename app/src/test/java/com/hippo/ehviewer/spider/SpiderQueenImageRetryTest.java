/*
 * Copyright 2016 Hippo Seven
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

package com.hippo.ehviewer.spider;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class SpiderQueenImageRetryTest {

    @Test
    public void normalFailureRetriesSameUrl() {
        assertEquals(SpiderQueen.ImageByteNext.RETRY_SAME,
                SpiderQueen.nextAfterImageByteFailure(0, false, "nl", false));
        assertEquals(SpiderQueen.ImageByteNext.RETRY_SAME,
                SpiderQueen.nextAfterImageByteFailure(1, false, "nl", false));
    }

    @Test
    public void normalFailureReloadsSourceAfterSameUrlLimit() {
        assertEquals(SpiderQueen.ImageByteNext.RELOAD_SOURCE,
                SpiderQueen.nextAfterImageByteFailure(2, false, "nl", false));
    }

    @Test
    public void idleTimeoutReloadsSourceImmediately() {
        assertEquals(SpiderQueen.ImageByteNext.RELOAD_SOURCE,
                SpiderQueen.nextAfterImageByteFailure(0, false, "nl", true));
    }

    @Test
    public void failureAfterReloadStopsThePage() {
        assertEquals(SpiderQueen.ImageByteNext.FAIL,
                SpiderQueen.nextAfterImageByteFailure(0, true, "nl", false));
        assertEquals(SpiderQueen.ImageByteNext.FAIL,
                SpiderQueen.nextAfterImageByteFailure(0, true, "nl", true));
    }

    @Test
    public void idleTimeoutWithoutSkipKeyFails() {
        assertEquals(SpiderQueen.ImageByteNext.FAIL,
                SpiderQueen.nextAfterImageByteFailure(0, false, null, true));
        assertEquals(SpiderQueen.ImageByteNext.FAIL,
                SpiderQueen.nextAfterImageByteFailure(0, false, "", true));
    }
}
