package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.FilterEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.FilterRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * [BlockedUploaderCleanupService]：拉黑上传者后，把名下已下载的作品找出来。
 *
 * 核心不变量是**匹配口径必须与执行侧一致**——上传者拉黑在
 * `SiteFilter.filterUploader` 里是精确且忽略大小写比较。这里若放宽成子串，
 * 会出现「拉黑 abc 却清掉了 abcd 的作品」；若收紧成区分大小写，会出现
 * 「明明拉黑了，清单里还留着」。
 */
class BlockedUploaderCleanupServiceTest {

    /** 与 `SiteFilter.MODE_*` 同值；本服务只关心上传者，其余类型用来验证被忽略。 */
    private companion object {
        const val MODE_TITLE = 0
        const val MODE_TAG = 2
    }

    private val filterRepository: FilterRepository = mock(FilterRepository::class.java)
    private val downloadRepository: DownloadInfoRepository = mock(DownloadInfoRepository::class.java)

    /** 记录处置调用的顺序，断言「哪些行被 cancel / delete」。 */
    private val cancelled = mutableListOf<Long>()
    private val deleted = mutableListOf<Long>()

    /** 基线水位：默认 0 = 所有行都在基线之后（等同「功能刚启用，全都要管」）。 */
    private val baseline = InMemoryBaseline()

    private class InMemoryBaseline(var value: Long = 0L) : CleanupBaselineStore {
        override fun read(): Long = value
        override fun write(timestamp: Long) {
            value = timestamp
        }
    }

    private fun service(
        onCancel: (Long) -> Boolean = { true },
        onDelete: (Long) -> Boolean = { true },
    ) = BlockedUploaderCleanupService(
        filterRepository,
        downloadRepository,
        cancelAction = { id -> cancelled += id; onCancel(id) },
        deleteAction = { id -> deleted += id; onDelete(id) },
        baselineStore = baseline,
    )

    private fun filter(type: Int, text: String, deleted: Boolean = false, enabled: Boolean = true) =
        FilterEntity().apply {
            this.id = ++filterId
            this.type = type
            this.text = text
            this.deleted = deleted
            this.enabled = enabled
        }

    private var filterId = 0L
    private var downloadId = 0L

    private fun download(
        uploader: String?,
        state: Int = 3,
        deleted: Boolean = false,
        time: Long = 1_000L,
    ) = DownloadInfoEntity().apply {
        this.id = ++downloadId
        this.gid = 1000L + downloadId
        this.title = "Gallery $downloadId"
        this.uploader = uploader
        this.state = state
        this.deleted = deleted
        this.time = time
    }

    private fun givenFilters(vararg rows: FilterEntity) {
        `when`(filterRepository.findAll()).thenReturn(rows.toList())
    }

    private fun givenDownloads(vararg rows: DownloadInfoEntity) {
        `when`(downloadRepository.findAllByDeletedFalseOrderById()).thenReturn(rows.toList())
    }

    // ── 匹配口径 ──

    @Test
    fun `matches uploader case-insensitively but exactly`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "BadArtist"))
        givenDownloads(
            download("badartist", state = 3),
            download("BADARTIST", state = 3),
            // 相似但不同的 ID：子串匹配会误伤，精确匹配不会。
            download("badartist2", state = 3),
        )

        val groups = service().pendingCleanups()

        assertEquals(1, groups.size, "只有精确命中的上传者成组")
        assertEquals("BadArtist", groups[0].uploader, "展示名用拉黑行里的原始写法")
        assertEquals(2, groups[0].total, "两个大小写变体都算命中，badartist2 不算")
    }

    @Test
    fun `ignores rows whose uploader is blank`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        givenDownloads(download(null, state = 3), download("", state = 3))

        assertTrue(service().pendingCleanups().isEmpty(), "没有归属信息的行不参与")
    }

    @Test
    fun `ignores tombstoned and disabled blocks`() {
        givenFilters(
            filter(BlockedUploaderCleanupService.MODE_UPLOADER, "gone", deleted = true),
            filter(BlockedUploaderCleanupService.MODE_UPLOADER, "off", enabled = false),
        )
        givenDownloads(download("gone"), download("off"))

        assertTrue(service().pendingCleanups().isEmpty(), "墓碑/停用的拉黑不算数")
    }

    @Test
    fun `ignores non-uploader block types`() {
        givenFilters(
            filter(MODE_TAG, "some-tag"),
            filter(MODE_TITLE, "some-title"),
        )
        givenDownloads(download("some-tag"), download("some-title"))

        assertTrue(service().pendingCleanups().isEmpty(), "只有上传者拉黑能归属到下载行")
    }

    @Test
    fun `excludes rows the cleanup will not act on`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        givenDownloads(
            download("someone", state = 1),
            download("someone", state = 3),
            // state 0（空闲/暂停）：既不会取消也不会删除 → 不能出现在清单里，
            // 否则横幅永远清不掉（点「全部处理」返回 0 项、清单原样回来）。
            download("someone", state = 0),
        )

        val group = service().pendingCleanups().single()

        assertEquals(2, group.total, "只统计会被处置的行")
        assertEquals(1, group.downloading)
        assertEquals(1, group.finished)
    }

    @Test
    fun `a group with only undone rows is not listed at all`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        givenDownloads(download("someone", state = 0), download("someone", state = 0))

        assertTrue(
            service().pendingCleanups().isEmpty(),
            "没有任何可处置行时不该提示清理",
        )
    }

    @Test
    fun `rows cancelled by this feature are not offered for deletion again`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        // 取消把行置为 state=4 + error=Cancelled（与「失败」同值）。这类行文件还在
        // 盘上，是用户明确选择「保留」的结果——再提议删除等于推翻他的决定。
        val cancelledRow = download("someone", state = 4).apply {
            error = DownloadService.ERROR_CANCELLED
        }
        val realFailure = download("someone", state = 4).apply { error = "network down" }
        givenDownloads(cancelledRow, realFailure)

        val group = service().pendingCleanups().single()

        assertEquals(1, group.total, "只保留真正的失败行")
        assertEquals(realFailure.id, group.downloads.single().id)
    }

    @Test
    fun `apply leaves cancelled rows untouched`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        val cancelledRow = download("someone", state = 4).apply {
            error = DownloadService.ERROR_CANCELLED
        }
        givenDownloads(cancelledRow)

        val result = service().apply()

        assertEquals(0, result.total)
        assertTrue(cancelled.isEmpty() && deleted.isEmpty(), "被取消过的行必须保持原样")
    }

    @Test
    fun `excludes tombstoned download rows`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        // 仓库方法本身已排除墓碑；这里通过返回值确认不会被算进去。
        givenDownloads(download("someone", state = 3))

        assertEquals(1, service().pendingCleanups().single().total)
    }

    // ── 分组计数 ──

    @Test
    fun `splits counts into downloading and finished`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        givenDownloads(
            download("someone", state = 1), // waiting
            download("someone", state = 2), // downloading
            download("someone", state = 3), // finished
            download("someone", state = 4), // failed
        )

        val group = service().pendingCleanups().single()

        assertEquals(4, group.total)
        assertEquals(2, group.downloading, "state 1/2 归为进行中")
        assertEquals(2, group.finished, "state 3/4 归为已结束")
    }

    @Test
    fun `returns one group per blocked uploader`() {
        givenFilters(
            filter(BlockedUploaderCleanupService.MODE_UPLOADER, "a"),
            filter(BlockedUploaderCleanupService.MODE_UPLOADER, "b"),
            filter(BlockedUploaderCleanupService.MODE_UPLOADER, "never-downloaded"),
        )
        givenDownloads(download("a"), download("a"), download("b"))

        val groups = service().pendingCleanups()

        assertEquals(2, groups.size, "没有命中的拉黑不出现在清单里")
        assertEquals(listOf(2, 1), groups.map { it.total })
    }

    // ── 处置语义 ──

    @Test
    fun `cancels in-flight rows and deletes finished ones`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        val waiting = download("someone", state = 1)
        val downloading = download("someone", state = 2)
        val finished = download("someone", state = 3)
        val failed = download("someone", state = 4)
        givenDownloads(waiting, downloading, finished, failed)

        val result = service().apply()

        assertEquals(listOf(waiting.id, downloading.id), cancelled, "进行中 → 取消（文件留盘）")
        assertEquals(listOf(finished.id, failed.id), deleted, "已结束 → 删除（移入回收站）")
        assertEquals(2, result.cancelled)
        assertEquals(2, result.deleted)
        assertEquals(4, result.total)
    }

    @Test
    fun `do-nothing rows do not trigger either action`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        val idle = download("someone", state = 0)
        givenDownloads(idle)

        service().apply()

        assertTrue(cancelled.isEmpty() && deleted.isEmpty(), "state 0 既不是取消也不是删除")
    }

    @Test
    fun `cleanup converges - a second check reports nothing`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        val inFlight = download("someone", state = 2)
        val done = download("someone", state = 3)
        givenDownloads(inFlight, done)

        // 第一次检查：两项都该处置。
        assertEquals(2, service().pendingCleanups().single().total)

        // 模拟真实处置效果：取消 → state=4 + Cancelled；删除 → 墓碑（仓库不再返回）。
        inFlight.state = 4
        inFlight.error = DownloadService.ERROR_CANCELLED
        givenDownloads(inFlight)

        val second = service().pendingCleanups()
        assertTrue(
            second.isEmpty(),
            "处置过的行不该再出现在清单里——否则横幅永远清不掉",
        )
    }

    @Test
    fun `treats an empty uploader list as all, matching the contract`() {
        givenFilters(
            filter(BlockedUploaderCleanupService.MODE_UPLOADER, "a"),
            filter(BlockedUploaderCleanupService.MODE_UPLOADER, "b"),
        )
        val a = download("a", state = 3)
        val b = download("b", state = 3)
        givenDownloads(a, b)

        val result = service().apply(uploaders = emptyList())

        assertEquals(2, result.deleted, "空列表按契约等同「全部」")
    }

    @Test
    fun `only limits the cleanup to the named uploaders`() {
        givenFilters(
            filter(BlockedUploaderCleanupService.MODE_UPLOADER, "a"),
            filter(BlockedUploaderCleanupService.MODE_UPLOADER, "b"),
        )
        val a = download("a", state = 3)
        val b = download("b", state = 3)
        givenDownloads(a, b)

        val result = service().apply(uploaders = listOf("A")) // 大小写不敏感

        assertEquals(listOf(a.id), deleted)
        assertEquals(1, result.uploaders)
    }

    @Test
    fun `applies to every matching row even beyond the display cap`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "prolific"))
        // 明细会被截断到 MAX_ROWS_PER_GROUP，但处置必须覆盖全量。
        val rows = (1..(BlockedUploaderCleanupService.MAX_ROWS_PER_GROUP + 10))
            .map { download("prolific", state = 3) }
        givenDownloads(*rows.toTypedArray())

        val group = service().pendingCleanups().single()
        assertEquals(rows.size, group.total, "计数是全量")
        assertEquals(
            BlockedUploaderCleanupService.MAX_ROWS_PER_GROUP,
            group.downloads.size,
            "明细按上限截断",
        )

        val result = service().apply()
        assertEquals(rows.size, result.deleted, "处置不受明细截断影响")
    }

    @Test
    fun `a failing row does not abort the rest`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "someone"))
        val first = download("someone", state = 3)
        val second = download("someone", state = 3)
        givenDownloads(first, second)

        val result = service(
            onDelete = { id -> if (id == first.id) throw IllegalStateException("disk full") else true },
        ).apply()

        assertEquals(1, result.deleted, "单行失败后其余仍被处理")
        assertTrue(deleted.contains(second.id))
    }

    @Test
    fun `nothing happens when there are no blocks`() {
        givenFilters()
        givenDownloads(download("someone", state = 3))

        assertTrue(service().pendingCleanups().isEmpty())
        val result = service().apply()
        assertEquals(0, result.total)
        assertTrue(cancelled.isEmpty() && deleted.isEmpty())
    }

    // ── 基线：只处理功能启用之后新增的下载 ──

    @Test
    fun `downloads older than the baseline are never offered`() {
        // 功能启用时刻 = 5000；之前下的（1000）属于历史数据，不归这套机制管。
        baseline.value = 5_000L
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "legacy-uploader"))
        val old = download("legacy-uploader", state = 3, time = 1_000L)
        val fresh = download("legacy-uploader", state = 3, time = 9_000L)
        givenDownloads(old, fresh)

        val group = service().pendingCleanups().single()

        assertEquals(1, group.total, "只有基线之后的那条")
        assertEquals(fresh.id, group.downloads.single().id)

        service().apply()
        assertEquals(listOf(fresh.id), deleted, "历史数据必须原样保留")
    }

    @Test
    fun `a row exactly at the baseline counts as new`() {
        baseline.value = 5_000L
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "u"))
        val atBaseline = download("u", state = 3, time = 5_000L)
        givenDownloads(atBaseline)

        assertEquals(1, service().pendingCleanups().single().total)
    }

    // ── 按条目处置（页面勾选的路径） ──

    @Test
    fun `applies only the selected download ids`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "u"))
        val picked = download("u", state = 3)
        val other = download("u", state = 3)
        givenDownloads(picked, other)

        val result = service().apply(downloadIds = listOf(picked.id))

        assertEquals(listOf(picked.id), deleted, "未勾选的同类条目不能被牵连")
        assertEquals(1, result.deleted)
        assertFalse(deleted.contains(other.id))
    }

    @Test
    fun `re-validates each selected id before acting`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "u"))
        val paused = download("u", state = 0)          // 不可处置
        val old = download("u", state = 3, time = 1L)  // 基线之前
        val notBlocked = download("other", state = 3)  // 上传者没被拉黑
        givenDownloads(paused, old, notBlocked)
        baseline.value = 5_000L

        val result = service().apply(downloadIds = listOf(paused.id, old.id, notBlocked.id))

        assertEquals(0, result.total, "页面停留期间状态变化的行必须被跳过")
        assertTrue(cancelled.isEmpty() && deleted.isEmpty())
    }

    @Test
    fun `an empty id list falls back to uploader-mode semantics`() {
        givenFilters(filter(BlockedUploaderCleanupService.MODE_UPLOADER, "u"))
        val row = download("u", state = 3)
        givenDownloads(row)

        val result = service().apply(downloadIds = emptyList())

        // 空 = 未指定目标 → 走「全部命中」，而不是什么都不做。
        assertEquals(1, result.deleted)
    }
}
