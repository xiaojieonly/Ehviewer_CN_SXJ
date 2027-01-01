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
package com.hippo.ehviewer.ui.scene.download.part

import android.annotation.SuppressLint
import androidx.activity.result.ActivityResult
import androidx.recyclerview.widget.RecyclerView
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.spider.SpiderInfo
import com.hippo.ehviewer.sync.DownloadSpiderInfoExecutor
import com.hippo.ehviewer.ui.scene.download.DownloadsScene
import com.hippo.ehviewer.widget.MyEasyRecyclerView

/**
 * 下载列表分页与阅读进度。
 */
class DownloadPaginationController(private val mHost: Host) {
    interface Host {
        val list: MutableList<DownloadInfo>?

        val notifyAdapter: RecyclerView.Adapter<*>?

        val recyclerView: MyEasyRecyclerView?
    }

    @JvmField
    var indexPage: Int = 1
    @JvmField
    var pageSize: Int = 50
    var isCanPagination: Boolean = true
    @JvmField
    val perPageCountChoices: IntArray = intArrayOf(50, 100, 200, 300, 500)

    val pageChangeListener = MyPageChangeListener(this)
    val spiderInfoMap: MutableMap<Long?, SpiderInfo?> = HashMap<Long?, SpiderInfo?>()

    /** One set of bounds for the indicator, adapter and progress notifications. */
    class Page(val total: Int, requestedPage: Int, pageSize: Int, enabled: Boolean) {
        val paginated = enabled && total > PAGINATION_THRESHOLD && pageSize > 0
        val index = if (paginated) clampPage(requestedPage, total, pageSize) else 1
        val start = (index - 1) * pageSize
        val count = if (paginated) minOf(pageSize, total - start) else total

        fun localIndex(position: Int): Int =
            if (position in start until start + count) position - start else RecyclerView.NO_POSITION
    }

    val currentPage: Page
        get() = Page(mHost.list?.size ?: 0, indexPage, pageSize, isCanPagination)

    fun positionInList(position: Int): Int = currentPage.start + position

    @JvmOverloads
    fun updatePaginationIndicator(targetPosition: Int = -1) {
        pageSize = sanitizePageSize(pageSize, perPageCountChoices)
        val page = currentPage
        indexPage = if (page.paginated && targetPosition in 0 until page.total) {
            targetPosition / pageSize + 1
        } else {
            page.index
        }
        pageChangeListener.show(currentPage)
    }

    @SuppressLint("NotifyDataSetChanged")
    internal fun refreshPage() {
        val adapter = mHost.notifyAdapter ?: return
        adapter.notifyDataSetChanged()
        mHost.recyclerView?.scrollToPosition(0)
        queryUnreadSpiderInfo()
    }

    fun updateReadProcess(result: ActivityResult) {
        if (result.resultCode != DownloadsScene.LOCAL_GALLERY_INFO_CHANGE) return
        val list = mHost.list ?: return
        val adapter = mHost.notifyAdapter ?: return
        val info = result.data?.getParcelableExtra<GalleryInfo>("info") ?: return
        val position = currentPage.localIndex(list.indexOfFirst { it.gid == info.gid })
        if (position == RecyclerView.NO_POSITION) return

        if (info !is DownloadInfo || info.archiveUri?.startsWith("content://") != true) {
            spiderInfoMap.remove(info.gid)
            SpiderInfo.getSpiderInfo(info)?.let { spiderInfoMap[info.gid] = it }
        }
        adapter.notifyItemChanged(position)
    }

    @SuppressLint("NotifyDataSetChanged")
    fun resetReadingProgressInUi() {
        for (spiderInfo in spiderInfoMap.values) {
            if (spiderInfo != null) {
                spiderInfo.startPage = 0
            }
        }
        val adapter = mHost.notifyAdapter
        adapter?.notifyDataSetChanged()
    }

    val currentPageList: MutableList<DownloadInfo>
        get() {
            val list = mHost.list ?: return mutableListOf()
            val page = currentPage
            return if (page.paginated) list.subList(page.start, page.start + page.count) else list
        }

    fun trimSpiderInfoMapToCurrentPage() {
        val pageList = this.currentPageList
        val keep: MutableSet<Long?> = HashSet<Long?>(pageList.size)
        for (info in pageList) {
            keep.add(info.gid)
        }
        spiderInfoMap.keys.retainAll(keep)
    }

    fun queryUnreadSpiderInfo() {
        trimSpiderInfoMapToCurrentPage()
        val pageList = this.currentPageList
        val requestList: MutableList<DownloadInfo> = ArrayList<DownloadInfo>()
        for (info in pageList) {
            if (spiderInfoMap[info.gid] == null) {
                requestList.add(info)
            }
        }
        if (requestList.isEmpty()) {
            return
        }
        fetchSpiderInfo(requestList)
    }

    fun fetchSpiderInfo(infos: MutableList<DownloadInfo>) {
        val executor = DownloadSpiderInfoExecutor(
            infos
        ) { resultMap: MutableMap<Long?, SpiderInfo?>? ->
            this.spiderInfoResultCallBack(
                resultMap!!
            )
        }
        executor.execute()
    }

    @SuppressLint("NotifyDataSetChanged")
    fun spiderInfoResultCallBack(resultMap: MutableMap<Long?, SpiderInfo?>) {
        if (currentPageList.none { it.gid in resultMap }) return
        spiderInfoMap.putAll(resultMap)
        trimSpiderInfoMapToCurrentPage()
        val adapter = mHost.notifyAdapter
        if (adapter != null) {
            adapter.notifyDataSetChanged()
        }
    }

    companion object {
        private const val PAGINATION_THRESHOLD = 500

        @JvmStatic
        fun sanitizePageSize(pageSize: Int, choices: IntArray): Int {
            if (choices.isEmpty()) {
                return 50
            }
            for (c in choices) {
                if (c == pageSize) {
                    return pageSize
                }
            }
            return choices[0]
        }

        @JvmStatic
        fun totalPageCount(totalCount: Int, pageSize: Int): Int {
            if (totalCount <= 0 || pageSize <= 0) {
                return 1
            }
            return 1 + (totalCount - 1) / pageSize
        }

        @JvmStatic
        fun clampPage(page: Int, totalCount: Int, pageSize: Int): Int {
            val maxPage = totalPageCount(totalCount, pageSize)
            return page.coerceIn(1, maxPage)
        }
    }
}
