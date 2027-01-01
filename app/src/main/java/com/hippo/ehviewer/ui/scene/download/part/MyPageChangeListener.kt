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

import android.view.View
import com.sxj.paginationlib.PaginationIndicator

/** View references live only for the current binding. The controller owns the page state. */
class MyPageChangeListener(private val controller: DownloadPaginationController) :
    PaginationIndicator.OnChangedListener {

    private var indicator: PaginationIndicator? = null

    fun bind(view: PaginationIndicator) {
        unbind()
        indicator = view
        controller.updatePaginationIndicator()
    }

    fun unbind() {
        indicator?.setListener(null)
        indicator = null
    }

    internal fun show(page: DownloadPaginationController.Page) {
        val view = indicator ?: return
        // Both init and skip synchronously replay callbacks.
        view.setListener(null)
        view.visibility = if (page.paginated) View.VISIBLE else View.GONE
        if (!page.paginated) return
        view.initPaginationIndicator(
            controller.pageSize, controller.perPageCountChoices, page.total, page.index
        )
        view.skip2Pos(page.index)
        view.setListener(this)
    }

    override fun onPerPageCountChanged(perPageCount: Int) {
        val size = DownloadPaginationController.sanitizePageSize(
            perPageCount, controller.perPageCountChoices
        )
        if (controller.pageSize == size) return
        controller.pageSize = size
        controller.indexPage = controller.currentPage.index
        controller.refreshPage()
    }

    override fun onPageSelectedChanged(
        currentPagePos: Int,
        lastPagePos: Int,
        totalPageCount: Int,
        total: Int
    ) {
        val page = controller.currentPage
        if (!page.paginated || currentPagePos == page.index) return

        // After a size change the widget recounts, then replays page 1 with lastPagePos=0.
        // Only a move from the model's current page is a user navigation.
        if (lastPagePos != page.index || total != page.total ||
            totalPageCount != DownloadPaginationController.totalPageCount(page.total, controller.pageSize) ||
            currentPagePos !in 1..totalPageCount
        ) {
            indicator?.skip2Pos(page.index)
            return
        }
        controller.indexPage = currentPagePos
        controller.refreshPage()
    }
}
