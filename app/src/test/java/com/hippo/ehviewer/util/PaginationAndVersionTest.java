package com.hippo.ehviewer.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.recyclerview.widget.RecyclerView;

import com.alibaba.fastjson.JSONObject;
import com.hippo.ehviewer.BuildConfig;
import com.hippo.ehviewer.dao.DownloadInfo;
import com.hippo.ehviewer.ui.scene.download.part.DownloadPaginationController;
import com.hippo.ehviewer.ui.scene.download.part.DownloadPaginationController.Page;
import com.hippo.ehviewer.ui.scene.download.part.MyPageChangeListener;
import com.hippo.ehviewer.updater.AppUpdater;
import com.hippo.ehviewer.widget.MyEasyRecyclerView;
import com.hippo.util.AppHelper;

import org.joor.Reflect;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class PaginationAndVersionTest {

    @Test
    public void thresholdAndDisabledPaginationShowTheWholeList() {
        Page exact = new Page(500, 8, 50, true);
        assertFalse(exact.getPaginated());
        assertEquals(1, exact.getIndex());
        assertEquals(500, exact.getCount());
        assertEquals(499, exact.localIndex(499));
        assertEquals(-1, exact.localIndex(500));

        Page added = new Page(501, 1, 50, true);
        assertTrue(added.getPaginated());
        assertEquals(50, added.getCount());
        assertEquals(501, new Page(501, 11, 50, false).getCount());
        assertEquals(0, new Page(0, 20, 50, true).getCount());
    }

    @Test
    public void onlyIndicesInTheCurrentPageMapToAdapterPositions() {
        Page middle = new Page(701, 3, 100, true);
        assertEquals(-1, middle.localIndex(-1));
        assertEquals(-1, middle.localIndex(199));
        assertEquals(0, middle.localIndex(200));
        assertEquals(99, middle.localIndex(299));
        assertEquals(-1, middle.localIndex(300));
        Page last = new Page(701, 8, 100, true);
        assertEquals(0, last.localIndex(700));
        assertEquals(-1, last.localIndex(701));
    }

    @Test
    public void removingLastItemAndReplacingListClampBeforeBinding() {
        ListHost host = new ListHost(601);
        DownloadPaginationController controller = new DownloadPaginationController(host);
        controller.updatePaginationIndicator(600);
        assertEquals(13, controller.indexPage);
        assertEquals(1, controller.getCurrentPage().getCount());
        host.list.remove(600);
        controller.updatePaginationIndicator();
        assertEquals(12, controller.indexPage);
        assertEquals(550, controller.positionInList(0));
        assertEquals(50, controller.getCurrentPageList().size());

        host.list = host.list.subList(0, 501);
        controller.updatePaginationIndicator();
        assertEquals(11, controller.indexPage);
        host.list.remove(500);
        controller.updatePaginationIndicator();
        assertEquals(1, controller.indexPage);
        assertEquals(500, controller.getCurrentPageList().size());

        host.list.add(0, new DownloadInfo(601));
        controller.updatePaginationIndicator();
        assertEquals(50, controller.getCurrentPage().getCount());
        assertEquals(601, controller.getCurrentPageList().get(0).gid);

        host.list = null;
        controller.updatePaginationIndicator();
        assertEquals(0, controller.getCurrentPage().getCount());
    }

    @Test
    public void sizeChangeIgnoresRecountAndStalePageCallbacksButAllowsNavigation() {
        DownloadPaginationController controller = new DownloadPaginationController(new ListHost(1200));
        controller.indexPage = 23;
        MyPageChangeListener listener = controller.getPageChangeListener();
        listener.onPerPageCountChanged(500);
        assertEquals(3, controller.indexPage);
        assertEquals(200, controller.getCurrentPage().getCount());

        // The spinner repeats the size, then reports a reset with no previous page.
        listener.onPerPageCountChanged(500);
        listener.onPageSelectedChanged(1, 0, 3, 1200);
        listener.onPageSelectedChanged(23, 3, 24, 1200);
        assertEquals(3, controller.indexPage);
        listener.onPageSelectedChanged(2, 3, 3, 1200);
        assertEquals(2, controller.indexPage);
        listener.onPerPageCountChanged(100);
        listener.onPageSelectedChanged(1, 0, 12, 1200);
        assertEquals(2, controller.indexPage);
        assertEquals(100, controller.positionInList(0));
    }

    @Test
    public void pageCountAndBoundsAreOverflowSafe() {
        int[] choices = {50, 100, 200, 300, 500};
        assertEquals(50, DownloadPaginationController.sanitizePageSize(1, choices));
        assertEquals(500, DownloadPaginationController.sanitizePageSize(500, choices));
        assertEquals(50, DownloadPaginationController.sanitizePageSize(-10, choices));
        assertEquals(1, DownloadPaginationController.totalPageCount(0, 500));
        assertEquals(1, DownloadPaginationController.totalPageCount(500, 500));
        assertEquals(2, DownloadPaginationController.totalPageCount(501, 500));
        assertEquals(3, DownloadPaginationController.totalPageCount(1200, 500));
        assertEquals(4294968, DownloadPaginationController.totalPageCount(Integer.MAX_VALUE, 500));
        assertEquals(1, DownloadPaginationController.clampPage(0, 1200, 500));
        assertEquals(2, DownloadPaginationController.clampPage(2, 1200, 500));
        assertEquals(2, DownloadPaginationController.clampPage(5, 700, 500));
        assertEquals(1, DownloadPaginationController.clampPage(4, 500, 500));

        Page last = new Page(Integer.MAX_VALUE, Integer.MAX_VALUE, 500, true);
        assertEquals(147, last.getCount());
        assertEquals(146, last.localIndex(Integer.MAX_VALUE - 1));
    }

    @Test
    public void prereleaseIdentifiersAreSeparateFromTheNumericCore() {
        assertEquals(-1, AppHelper.compareVersion("2.0.2.11-rc.2", "2.0.2.11"));
        assertEquals(1, AppHelper.compareVersion("2.0.2.11", "2.0.2.11-rc.2"));
        assertEquals(-1, AppHelper.compareVersion("2.0.2.11-rc.2", "2.0.2.11.2"));
        assertEquals(-1, AppHelper.compareVersion("2.0.2.11-rc.2", "2.0.2.12"));
        assertEquals(-1, AppHelper.compareVersion("V2-rc.2", "v2-rc.10"));
        assertEquals(-1, AppHelper.compareVersion("2-alpha", "2-alpha.1"));
        assertEquals(-1, AppHelper.compareVersion("2-beta", "2-rc"));
        assertEquals(-1, AppHelper.compareVersion("2-2", "2-alpha"));
        assertEquals(0, AppHelper.compareVersion(" v2.0.2.11+build.4 ", "V2.0.2.11.0"));
    }

    @Test
    public void malformedAndOversizedSegmentsDoNotBecomeZero() {
        assertEquals(-1, AppHelper.compareVersion("", "0"));
        assertEquals(-1, AppHelper.compareVersion("v2..5", "0"));
        assertEquals(1, AppHelper.compareVersion("2.2147483648", "2.2147483647"));
        assertEquals(1, AppHelper.compareVersion("2.100000000000000000000", "2.99999999999999999999"));
        assertEquals(-1, AppHelper.compareVersion("2-rc.9", "2-rc.9223372036854775808"));
    }

    @Test
    public void updaterRejectsMalformedRemoteAndCachedData() {
        JSONObject newer = release("999.1", 200);
        assertFalse(checkData(null, null, true));
        for (String bad : new String[]{null, "", "   ", "v", "vV2", "abc", ".2", "2..3",
                "9.x", "9.1rc", "9.1-", "9.1-rc..1", "9.1+"}) {
            assertFalse(checkData(null, release(bad, Integer.MAX_VALUE), true));
            assertFalse(checkData(release(bad, 1), newer, false));
        }
        assertFalse(checkData(null, release("999.1", null), true));
        assertFalse(checkData(release("999", 1), release("999.1", null), false));
        assertFalse(checkData(release("999", null), newer, false));
        assertFalse(checkData(null, release("999.1", "4294967297"), true));
    }

    @Test
    public void updaterOnlyUsesCodeToBreakTiesAndHonorsManualChecks() {
        String installed = BuildConfig.VERSION_NAME;
        int code = BuildConfig.VERSION_CODE;
        assertFalse(checkData(null, release(installed + "-rc.2", code + 1), true));
        assertFalse(checkData(release("1.0", 1), release(installed, code), false));
        assertTrue(checkData(null, release(installed, code + 1), false));
        JSONObject newer = release("V999.1", 200);
        assertTrue(checkData(release("999.1-rc.2", 201), newer, false));
        assertFalse(checkData(newer, newer, false));
        assertTrue(checkData(newer, newer, true));
    }

    private static JSONObject release(String version, Object code) {
        JSONObject data = new JSONObject();
        data.put(AppUpdater.VERSION, version);
        data.put(AppUpdater.VERSION_CODE, code);
        return data;
    }

    private static boolean checkData(JSONObject cached, JSONObject remote, boolean manual) {
        return Reflect.on(AppUpdater.Companion).call("checkData", cached, remote, manual).get();
    }

    private static class ListHost implements DownloadPaginationController.Host {
        List<DownloadInfo> list = new ArrayList<>();

        ListHost(int size) {
            for (int i = 0; i < size; i++) {
                list.add(new DownloadInfo(i));
            }
        }

        @Override public List<DownloadInfo> getList() { return list; }
        @Override public RecyclerView.Adapter<?> getNotifyAdapter() { return null; }
        @Override public MyEasyRecyclerView getRecyclerView() { return null; }
    }
}
