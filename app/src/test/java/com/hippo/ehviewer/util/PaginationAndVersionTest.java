package com.hippo.ehviewer.util;

import static org.junit.Assert.assertEquals;

import com.hippo.ehviewer.ui.scene.download.part.DownloadPaginationController;
import com.hippo.util.AppHelper;

import org.junit.Test;

public class PaginationAndVersionTest {

    @Test
    public void testCompareVersionWithSuffix() {
        assertEquals(0, AppHelper.compareVersion("2.0.2.11-rc.2", "2.0.2.11.2"));
        assertEquals(1, AppHelper.compareVersion("2.0.2.11-rc.2", "2.0.2.11"));
        assertEquals(-1, AppHelper.compareVersion("2.0.2.11-rc.2", "2.0.2.12"));
        assertEquals(0, AppHelper.compareVersion("v2.0.2.11", "2.0.2.11"));
    }

    @Test
    public void testDownloadPaginationHelpers() {
        int[] choices = new int[]{50, 100, 200, 300, 500};
        assertEquals(50, DownloadPaginationController.sanitizePageSize(1, choices));
        assertEquals(500, DownloadPaginationController.sanitizePageSize(500, choices));
        assertEquals(50, DownloadPaginationController.sanitizePageSize(-10, choices));

        assertEquals(1, DownloadPaginationController.totalPageCount(0, 500));
        assertEquals(1, DownloadPaginationController.totalPageCount(500, 500));
        assertEquals(2, DownloadPaginationController.totalPageCount(501, 500));
        assertEquals(3, DownloadPaginationController.totalPageCount(1200, 500));

        assertEquals(1, DownloadPaginationController.clampPage(0, 1200, 500));
        assertEquals(2, DownloadPaginationController.clampPage(2, 1200, 500));
        assertEquals(2, DownloadPaginationController.clampPage(5, 700, 500));
        assertEquals(1, DownloadPaginationController.clampPage(4, 500, 500));
    }
}
