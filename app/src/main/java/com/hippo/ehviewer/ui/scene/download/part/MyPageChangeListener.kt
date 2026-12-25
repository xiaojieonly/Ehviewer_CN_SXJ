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
import androidx.recyclerview.widget.RecyclerView
import com.sxj.paginationlib.PaginationIndicator

/**
 * 下载列表底部分页条的页码与每页条数监听。
 * 控件初始化时会回放当前页，这次同页回声不能当成用户翻页；真正换页才刷新列表并滚回顶部。
 */
class MyPageChangeListener(
    var indexPage: Int = 1,
    var pageSize: Int = 1,
    var isNeedInitPage: Boolean = false,
    var isDoNotScroll: Boolean = false,
    private var mAdapter: RecyclerView.Adapter<*>? = null,
    private var mRecyclerView: RecyclerView? = null
) : PaginationIndicator.OnChangedListener {

    var pageChangeCallback: PageChangeCallback? = null

    /**
     * 分页条页码变化。初始化回声只在页码未变时吞掉一次，换页必须更新列表。
     */
    override fun onPageSelectedChanged(
        currentPagePos: Int,
        lastPagePos: Int,
        totalPageCount: Int,
        total: Int
    ) {
        if (isNeedInitPage) {
            isNeedInitPage = false
            if (indexPage == currentPagePos) {
                return
            }
        }
        if (indexPage == currentPagePos) {
            return
        }
        indexPage = currentPagePos
        pageChangeCallback?.onPageChanged(indexPage)
        notifyAdapter()
    }

    /**
     * 每页条数变化。与当前条数相同的初始化回放直接忽略，避免把列表滚回顶部。
     */
    override fun onPerPageCountChanged(perPageCount: Int) {
        if (pageSize == perPageCount) {
            return
        }
        pageSize = perPageCount
        pageChangeCallback?.onPageSizeChanged(pageSize)
        notifyAdapter()
    }

    fun setAdapterAndRecyclerView(
        adapter: RecyclerView.Adapter<*>?,
        recyclerView: RecyclerView?
    ) {
        mAdapter = adapter
        mRecyclerView = recyclerView
    }

    /**
     * 刷新当前页列表。定位到某条下载后的第一次刷新不滚动，其余翻页滚回页首。
     */
    @SuppressLint("NotifyDataSetChanged")
    fun notifyAdapter() {
        mAdapter?.notifyDataSetChanged()
        val recyclerView = mRecyclerView ?: return
        if (isDoNotScroll) {
            isDoNotScroll = false
            return
        }
        recyclerView.scrollToPosition(0)
    }

    /**
     * 分页条页码或每页条数变化后，回写下载列表的当前页状态。
     * 只通知状态，列表刷新仍由监听器自己完成。
     */
    interface PageChangeCallback {
        fun onPageChanged(newIndexPage: Int)
        fun onPageSizeChanged(newPageSize: Int)
    }
}
