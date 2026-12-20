package com.hippo.anotherviewer.web.processing

import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.DownloadProgress
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.processing.ep.CapabilityMapper
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.service.DownloadDirIndex
import com.hippo.anotherviewer.web.service.ServerConfigService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentCaptor
import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.captureK
import com.hippo.anotherviewer.web.eq
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * W2 C4 自动化编排单测（Mockito 风格，照 GalleryServiceTest 惯例）：
 * - listener 条件矩阵：开关（D7）/类型未映射/活跃跳过/total=0/正常提交（DOWNLOAD_AUTO）；
 * - scheduler：间隔未到不跑、到点跑且写 last_scan（D9）、每轮至多 3 个 gallery（防雪崩）；
 * - P2-a 输入守卫：逐页输入校验（全缺跳过/部分输入全区间提交）/ stale 索引自愈 /
 *   连续失败退避（窗口到期探测、输入变化提前放行、进展与中性终态不计）；
 * - 启动对账：@PostConstruct 调 store.markInterruptedAtStartup()，失败不阻断启动。
 */
class ProcessingAutomationTest {

    @TempDir
    lateinit var tempDir: Path

    // ------------------------------------------------------------------
    // 下载完成 listener（D7 条件矩阵）
    // ------------------------------------------------------------------

    @Test
    fun `listener ignores non-finished state`() {
        val service = mockService()
        val auto = automation(service = service)

        auto.onDownloadProgress(progress(gid = 1, state = 2, total = 10))

        verifyNoInteractions(service)
    }

    @Test
    fun `listener ignores zero-total events`() {
        val service = mockService()
        val auto = automation(service = service)

        auto.onDownloadProgress(progress(gid = 1, state = 3, total = 0))

        verifyNoInteractions(service)
    }

    @Test
    fun `listener skips when processing master switch is off`() {
        val service = mockService()
        val serverConfig = defaultServerConfig(enabled = false)
        val auto = automation(service = service, serverConfig = serverConfig)

        auto.onDownloadProgress(progress(gid = 1, state = 3, total = 10))

        verifyNoInteractions(service)
    }

    @Test
    fun `listener skips when automation switch is off`() {
        val service = mockService()
        val serverConfig = defaultServerConfig(automationEnabled = false)
        val auto = automation(service = service, serverConfig = serverConfig)

        auto.onDownloadProgress(progress(gid = 1, state = 3, total = 10))

        verifyNoInteractions(service)
    }

    @Test
    fun `listener skips unmapped default type`() {
        val service = mockService()
        val mapper = defaultMapper()
        `when`(mapper.resolve(ProcessingType.DENOISE)).thenReturn(null) // D5：无映射
        val serverConfig = defaultServerConfig(defaultType = "DENOISE")
        val auto = automation(service = service, serverConfig = serverConfig, mapper = mapper)

        auto.onDownloadProgress(progress(gid = 1, state = 3, total = 10))

        verifyNoInteractions(service)
    }

    @Test
    fun `listener skips unknown default type name`() {
        val service = mockService()
        val serverConfig = defaultServerConfig(defaultType = "WARP_DRIVE")
        val auto = automation(service = service, serverConfig = serverConfig)

        auto.onDownloadProgress(progress(gid = 1, state = 3, total = 10))

        verifyNoInteractions(service)
    }

    @Test
    fun `listener skips gallery with active task`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(listOf(taskStatus(galleryId = 99)))
        val auto = automation(service = service)

        auto.onDownloadProgress(progress(gid = 99, state = 3, total = 10))

        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `listener submits whole gallery with DOWNLOAD_AUTO trigger and serverConfig options`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean())).thenReturn("proc-auto0001")
        val auto = automation(service = service)

        auto.onDownloadProgress(progress(gid = 42, state = 3, total = 5))

        val pages = ArgumentCaptor.forClass(IntRange::class.java)
        verify(service).submitGallery(
            eq(42L),
            captureK<IntRange>(pages),
            eq(ProcessingOptions(ProcessingType.UPSCALE_2X, outputFormat = "png", quality = 90)),
            eq(ProcessingTrigger.DOWNLOAD_AUTO),
            eq(false),
        )
        assertEquals(0, pages.value.first)
        assertEquals(4, pages.value.last)
    }

    @Test
    fun `listener never throws when submit fails`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean()))
            .thenThrow(IllegalStateException("No pages to process for gallery 1: all 3 page(s) already processed"))
        val auto = automation(service = service)

        assertDoesNotThrow { auto.onDownloadProgress(progress(gid = 1, state = 3, total = 3)) }
    }

    // ------------------------------------------------------------------
    // 定期补跑 scheduler（D9 间隔 + 防雪崩）
    // ------------------------------------------------------------------

    @Test
    fun `scheduler skips when periodic switch is off`() {
        val service = mockService()
        val repo = mock(DownloadInfoRepository::class.java)
        val serverConfig = defaultServerConfig(periodicEnabled = false, lastScan = 0L)
        val auto = automation(service = service, repo = repo, serverConfig = serverConfig)

        auto.periodicScan()

        verifyNoInteractions(repo)
        verify(serverConfig, never()).set(anyString(), anyString())
    }

    @Test
    fun `scheduler skips when interval has not elapsed`() {
        val service = mockService()
        val repo = mock(DownloadInfoRepository::class.java)
        val serverConfig = defaultServerConfig(lastScan = System.currentTimeMillis() - 30_000)
        val auto = automation(service = service, repo = repo, serverConfig = serverConfig)

        auto.periodicScan()

        verifyNoInteractions(repo)
        verify(serverConfig, never()).set(anyString(), anyString())
    }

    @Test
    fun `scheduler runs when interval elapsed and records lastScan before submitting`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean())).thenReturn("proc-scan0001")
        val store = mock(ProcessingTaskStore::class.java)
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 7, pages = 10)))
        val serverConfig = defaultServerConfig(lastScan = 0L)
        val auto = automation(service = service, store = store, repo = repo, serverConfig = serverConfig)

        auto.periodicScan()

        // lastScan=now 先写（执行前），随后提交 SCHEDULED 任务
        verify(serverConfig).set(eq(ServerConfigService.KEY_AUTOMATION_LAST_SCAN), anyString())
        val pages = ArgumentCaptor.forClass(IntRange::class.java)
        verify(service).submitGallery(
            eq(7L),
            captureK<IntRange>(pages),
            eq(ProcessingOptions(ProcessingType.UPSCALE_2X, outputFormat = "png", quality = 90)),
            eq(ProcessingTrigger.SCHEDULED),
            eq(false),
        )
        assertEquals(0, pages.value.first)
        assertEquals(9, pages.value.last)
    }

    @Test
    fun `scheduler submits at most 3 galleries per scan`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean())).thenReturn("proc-scan0001")
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn((1L..5L).map { finishedRow(gid = it, pages = 2) })
        val auto = automation(service = service, repo = repo)

        auto.periodicScan()

        val gids = listOf(1L, 2L, 3L)
        verify(service, times(ProcessingAutomation.MAX_SUBMITS_PER_SCAN))
            .submitGallery(anyLong(), any(), any(), any(), anyBoolean())
        gids.forEach { gid ->
            verify(service).submitGallery(eq(gid), any(), any(), any(), anyBoolean())
        }
        // 防雪崩：第 4、5 个 gallery 本轮不得提交
        verify(service, never()).submitGallery(eq(4L), any(), any(), any(), anyBoolean())
        verify(service, never()).submitGallery(eq(5L), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler skips galleries with no missing pages`() {
        val service = mockService()
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(7L), eq(ProcessingType.UPSCALE_2X))).thenReturn(setOf(0, 1))
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 7, pages = 2)))
        val auto = automation(service = service, store = store, repo = repo)

        auto.periodicScan()

        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler skips gallery that already has an active task`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(listOf(taskStatus(galleryId = 7)))
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 7, pages = 2)))
        val auto = automation(service = service, repo = repo)

        auto.periodicScan()

        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler enhanced-artifact presence counts as processed`() {
        val service = mockService()
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(7L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 7, pages = 2)))
        val config = SiteCoreConfigProperties().apply { download.cachePath = tempDir.toString() }
        // enhanced 产物已在磁盘 → 两页都视为已处理
        val enhancedDir = Files.createDirectories(tempDir.resolve("enhanced").resolve("7"))
        Files.writeString(enhancedDir.resolve("0.png"), "e0")
        Files.writeString(enhancedDir.resolve("1.png"), "e1")
        val auto = automation(service = service, store = store, repo = repo, config = config)

        auto.periodicScan()

        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler never throws when a gallery submit fails`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean()))
            .thenThrow(IllegalStateException("No pages to process for gallery 7"))
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 7, pages = 2)))
        val auto = automation(service = service, repo = repo)

        assertDoesNotThrow { auto.periodicScan() }
    }

    @Test
    fun `scheduler estimates page count from download dir index when available`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean())).thenReturn("proc-scan0002")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(9L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 9, pages = 99)))
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(9L)).thenReturn(4)
        // P2-a 逐页输入校验：索引解析目录须真有区间内页文件（旧粗粒度门只看
        // pageCount>0）。造 4 个推送页文件并让 dirFor 指向它。
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("9"))
        (1..4).forEach { Files.writeString(downloads.resolve("%04d.jpg".format(it)), "page$it") }
        `when`(dirIndex.dirFor(9L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        // 磁盘索引页数（4）优先于下载行快照（99）
        val pages = ArgumentCaptor.forClass(IntRange::class.java)
        verify(service).submitGallery(eq(9L), captureK<IntRange>(pages), any(), any(), anyBoolean())
        assertEquals(0, pages.value.first)
        assertEquals(3, pages.value.last)
    }

    @Test
    fun `scheduler skips gallery when index has no pages and download dir is missing`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52001L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52001, pages = 2)))
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52001L)).thenReturn(0)
        `when`(dirIndex.dirFor(52001L))
            .thenReturn(File(tempDir.toFile(), "downloads/52001")) // 目录不存在
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        // 输入缺失：整轮不得提交，也不能落到 service 侧去抛 "No pages to process"
        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler skips gallery when download dir has no page-shaped files`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52002L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52002, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52002"))
        Files.writeString(downloads.resolve("cover.jpg"), "cover")
        Files.writeString(downloads.resolve("12.jpg"), "too-few-digits")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52002L)).thenReturn(0)
        `when`(dirIndex.dirFor(52002L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler submits gallery when download dir contains pushed page files`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean())).thenReturn("proc-scan5203")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52003L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52003, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52003"))
        Files.writeString(downloads.resolve("0001.jpg"), "page1")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52003L)).thenReturn(0) // 索引未刷新，靠目录扫描认出输入
        `when`(dirIndex.dirFor(52003L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        val pages = ArgumentCaptor.forClass(IntRange::class.java)
        verify(service).submitGallery(
            eq(52003L),
            captureK<IntRange>(pages),
            eq(ProcessingOptions(ProcessingType.UPSCALE_2X, outputFormat = "png", quality = 90)),
            eq(ProcessingTrigger.SCHEDULED),
            eq(false),
        )
        assertEquals(0, pages.value.first)
        assertEquals(1, pages.value.last)
    }

    @Test
    fun `scheduler submits gallery when only a cached original image exists`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean())).thenReturn("proc-scan5204")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52004L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52004, pages = 2)))
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52004L)).thenReturn(0)
        `when`(dirIndex.dirFor(52004L)).thenReturn(null) // 没有下载目录，只有缓存原图
        val cacheDir = Files.createDirectories(tempDir.resolve("52004"))
        Files.writeString(cacheDir.resolve("0.jpg"), "cached-original")
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        val pages = ArgumentCaptor.forClass(IntRange::class.java)
        verify(service).submitGallery(
            eq(52004L),
            captureK<IntRange>(pages),
            any(),
            eq(ProcessingTrigger.SCHEDULED),
            eq(false),
        )
        assertEquals(0, pages.value.first)
        assertEquals(1, pages.value.last)
    }

    @Test
    fun `scheduler skips missing-input gallery without consuming the submit quota`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean())).thenReturn("proc-scan5210")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52010L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        `when`(store.findCompletedPages(eq(52011L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52010, pages = 2), finishedRow(gid = 52011, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52011"))
        Files.writeString(downloads.resolve("0001.jpg"), "page1")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52010L)).thenReturn(0)
        `when`(dirIndex.dirFor(52010L)).thenReturn(File(tempDir.toFile(), "downloads/52010")) // 不存在
        `when`(dirIndex.pageCount(52011L)).thenReturn(0)
        `when`(dirIndex.dirFor(52011L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        // 缺少输入的 52010 被跳过但不占 MAX_SUBMITS_PER_SCAN 名额，后面的 52011 仍能提交。
        verify(service, never()).submitGallery(eq(52010L), any(), any(), any(), anyBoolean())
        verify(service).submitGallery(
            eq(52011L),
            any(),
            eq(ProcessingOptions(ProcessingType.UPSCALE_2X, outputFormat = "png", quality = 90)),
            eq(ProcessingTrigger.SCHEDULED),
            eq(false),
        )
    }

    @Test
    fun `scheduler ignores cached original pages outside the estimated range`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52012L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52012, pages = 2)))
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52012L)).thenReturn(0)
        `when`(dirIndex.dirFor(52012L)).thenReturn(null)
        val cacheDir = Files.createDirectories(tempDir.resolve("52012"))
        Files.writeString(cacheDir.resolve("5.jpg"), "out-of-range")
        Files.writeString(cacheDir.resolve("00.jpg"), "leading-zero-not-canonical")
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler ignores page-shaped directory entries in download dir`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52013L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52013, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52013"))
        Files.createDirectories(downloads.resolve("0001.jpg")) // 同名子目录不是页文件
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52013L)).thenReturn(0)
        `when`(dirIndex.dirFor(52013L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler ignores pushed page files outside the estimated range`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52015L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52015, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52015"))
        Files.writeString(downloads.resolve("0009.jpg"), "out-of-range page 9")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52015L)).thenReturn(0)
        `when`(dirIndex.dirFor(52015L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler accepts uppercase page extensions in download dir`() {
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean())).thenReturn("proc-scan5214")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52014L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52014, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52014"))
        Files.writeString(downloads.resolve("0001.PNG"), "page1")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52014L)).thenReturn(0)
        `when`(dirIndex.dirFor(52014L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        verify(service).submitGallery(
            eq(52014L),
            any(),
            any(),
            eq(ProcessingTrigger.SCHEDULED),
            eq(false),
        )
    }

    // ------------------------------------------------------------------
    // P2-a：逐页输入校验 / stale 索引自愈 / 连续失败退避
    // ------------------------------------------------------------------

    @Test
    fun `scheduler skips gallery when every missing page lacks input`() {
        // 线上形态（623947）：索引 pageCount>0 在旧粗粒度门下放行，但缺口页的输入
        // 全不在磁盘——逐页校验后不提交，也不浪费提交名额。
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52020L), eq(ProcessingType.UPSCALE_2X))).thenReturn(setOf(0))
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52020, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52020"))
        Files.writeString(downloads.resolve("0001.jpg"), "page1") // 只有第 0 页的输入（已处理）
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52020L)).thenReturn(2)
        `when`(dirIndex.dirFor(52020L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        // 缺口页 1 无输入（findPage 未命中、0002.jpg 不存在、无缓存原图）→ 不提交。
        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
        // 区间内仍有页文件（0001.jpg）→ 索引不 stale，不应摘除条目。
        verify(dirIndex, never()).invalidate(anyLong())
    }

    @Test
    fun `scheduler drops stale index entry when indexed dir has no page files in range`() {
        // 线上形态（623947/643346 的 stale 目录）：索引声称 2 页，解析目录只有
        // 区间外页文件（0003/0004）→ 摘除条目待重解析；摘除后仍无区间内输入 → 不提交。
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52021L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52021, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52021"))
        Files.writeString(downloads.resolve("0003.jpg"), "p3")
        Files.writeString(downloads.resolve("0004.jpg"), "p4")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52021L)).thenReturn(2)
        `when`(dirIndex.dirFor(52021L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        verify(dirIndex).invalidate(52021L)
        verify(service, never()).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler submits whole range when only some missing pages have input`() {
        // 定案口径：部分输入 → 仍提交全区间 0 until total——submitGallery 的 D8
        // 页级去重收窄到 pending 页，无输入页逐页失败（既有诚实行为），不让整
        // 画廊的提交决策依赖「每页都有输入」。
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean())).thenReturn("proc-part01")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52022L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52022, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52022"))
        Files.writeString(downloads.resolve("0001.jpg"), "page1") // 第 0 页有输入；第 1 页没有
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52022L)).thenReturn(2)
        `when`(dirIndex.dirFor(52022L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan()

        val pages = ArgumentCaptor.forClass(IntRange::class.java)
        verify(service).submitGallery(eq(52022L), captureK<IntRange>(pages), any(), any(), anyBoolean())
        assertEquals(0, pages.value.first)
        assertEquals(1, pages.value.last)
    }

    @Test
    fun `scheduler backs off after three no-progress rounds and probes after window expiry`() {
        // 3 轮扫描提交的任务全部 FAILED 且 pagesDone=0（同一无进展签名）→ 第 3 轮
        // 起进入退避（窗口 = 间隔 60min × 2^1 = 120min）；窗口内抑制、到期探测放行；
        // 探测再失败 → streak=4 → 窗口翻倍 240min（指数延长）。
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean()))
            .thenReturn("proc-bo1", "proc-bo2", "proc-bo3", "proc-bo4", "proc-bo5")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52030L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52030, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52030"))
        Files.writeString(downloads.resolve("0001.jpg"), "p1")
        Files.writeString(downloads.resolve("0002.jpg"), "p2")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52030L)).thenReturn(2)
        `when`(dirIndex.dirFor(52030L)).thenReturn(downloads.toFile())
        (1..4).forEach { i ->
            `when`(store.findByTaskId("proc-bo$i"))
                .thenReturn(taskRecord("proc-bo$i", 52030, TaskState.FAILED, errorCode = "EP_PROCESS_ERROR"))
        }
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)
        var clock = 1_000_000L
        auto.nowMillis = { clock }

        auto.periodicScan() // 第 1 轮：无待评估任务 → 提交 bo1
        verify(service, times(1)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())

        auto.periodicScan() // 第 2 轮：评估 bo1（streak=1）→ 提交 bo2
        auto.periodicScan() // 第 3 轮：评估 bo2（streak=2）→ 提交 bo3
        verify(service, times(3)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())

        auto.periodicScan() // 第 4 轮：评估 bo3（streak=3 ≥ K）→ 进入退避 → 抑制
        verify(service, times(3)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())

        clock += 119 * 60_000L // 窗口（120min）未到 → 仍抑制
        auto.periodicScan()
        verify(service, times(3)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())

        clock += 2 * 60_000L // 过 120min 窗口 → 探测放行
        auto.periodicScan()
        verify(service, times(4)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())

        auto.periodicScan() // 评估 bo4（streak=4）→ 窗口翻倍 240min → 抑制
        verify(service, times(4)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())

        clock += 239 * 60_000L // 240min 窗口未到 → 仍抑制
        auto.periodicScan()
        verify(service, times(4)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())

        clock += 2 * 60_000L // 过 240min 窗口 → 再探测
        auto.periodicScan()
        verify(service, times(5)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler releases backoff early when input pages change`() {
        // 退避窗口内缺口页新出现输入（0002.jpg 落盘）→「有输入的缺口页」集合变化 →
        // 提前放行并清零计数，恢复提交（不必等窗口到期）。时钟冻结保证放行只可能
        // 来自输入变化而非窗口到期。
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean()))
            .thenReturn("proc-ic1", "proc-ic2", "proc-ic3", "proc-ic4", "proc-ic5")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52040L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52040, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52040"))
        Files.writeString(downloads.resolve("0001.jpg"), "p1") // 初始只有第 0 页有输入
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52040L)).thenReturn(2)
        `when`(dirIndex.dirFor(52040L)).thenReturn(downloads.toFile())
        (1..4).forEach { i ->
            `when`(store.findByTaskId("proc-ic$i"))
                .thenReturn(taskRecord("proc-ic$i", 52040, TaskState.FAILED, errorCode = "EP_PROCESS_ERROR"))
        }
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)
        auto.nowMillis = { 1_000_000L }

        repeat(3) { auto.periodicScan() } // r1 提交 ic1；r2 streak=1 提交 ic2；r3 streak=2 提交 ic3
        auto.periodicScan() // r4：评估 ic3 → streak=3 → 进入退避（指纹={0}）→ 抑制
        verify(service, times(3)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())

        Files.writeString(downloads.resolve("0002.jpg"), "p2") // 输入恢复：第 1 页也有输入了

        auto.periodicScan() // r5：指纹 {0} ≠ {0,1} → 提前放行 + 清零 → 提交 ic4
        verify(service, times(4)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())

        auto.periodicScan() // r6：评估 ic4 → streak=1（已清零而非 4）→ 提交 ic5
        verify(service, times(5)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler resets the no-progress streak when a task makes progress`() {
        // ic1、ic2 无进展（streak=2）→ ic3 FAILED 但 pagesDone=1（有进展 → 清零）；
        // 若不清零，ic3 即第 3 击触发退避。清零后 ic4、ic5 无进展只到 streak=2，
        // 仍照常提交。
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean()))
            .thenReturn("proc-pr1", "proc-pr2", "proc-pr3", "proc-pr4", "proc-pr5")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52050L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52050, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52050"))
        Files.writeString(downloads.resolve("0001.jpg"), "p1")
        Files.writeString(downloads.resolve("0002.jpg"), "p2")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52050L)).thenReturn(2)
        `when`(dirIndex.dirFor(52050L)).thenReturn(downloads.toFile())
        `when`(store.findByTaskId("proc-pr1"))
            .thenReturn(taskRecord("proc-pr1", 52050, TaskState.FAILED, errorCode = "EP_PROCESS_ERROR"))
        `when`(store.findByTaskId("proc-pr2"))
            .thenReturn(taskRecord("proc-pr2", 52050, TaskState.FAILED, errorCode = "EP_PROCESS_ERROR"))
        `when`(store.findByTaskId("proc-pr3"))
            .thenReturn(taskRecord("proc-pr3", 52050, TaskState.FAILED, pagesDone = 1, errorCode = "EP_PROCESS_ERROR"))
        `when`(store.findByTaskId("proc-pr4"))
            .thenReturn(taskRecord("proc-pr4", 52050, TaskState.FAILED, errorCode = "EP_PROCESS_ERROR"))
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan() // r1 提交 pr1
        auto.periodicScan() // r2 评估 pr1（streak=1）→ 提交 pr2
        auto.periodicScan() // r3 评估 pr2（streak=2）→ 提交 pr3
        auto.periodicScan() // r4 评估 pr3（pagesDone=1 → 清零）→ 提交 pr4
        verify(service, times(4)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
        auto.periodicScan() // r5 评估 pr4（streak=1）→ 提交 pr5
        verify(service, times(5)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler ignores interrupted and cancelled records when counting no-progress streak`() {
        // ic1=EP_INTERRUPTED（启动对账）、ic2=EP_CANCELLED（用户取消）：pagesDone=0
        // 但不计入无进展签名；ic3..ic5 真无进展 → 评估 ic5 时 streak 才到 3 进入
        // 退避。若中性记录被误计，退避会提前两轮触发。
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean()))
            .thenReturn("proc-nt1", "proc-nt2", "proc-nt3", "proc-nt4", "proc-nt5")
        val store = mock(ProcessingTaskStore::class.java)
        `when`(store.findCompletedPages(eq(52060L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52060, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52060"))
        Files.writeString(downloads.resolve("0001.jpg"), "p1")
        Files.writeString(downloads.resolve("0002.jpg"), "p2")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52060L)).thenReturn(2)
        `when`(dirIndex.dirFor(52060L)).thenReturn(downloads.toFile())
        `when`(store.findByTaskId("proc-nt1"))
            .thenReturn(taskRecord("proc-nt1", 52060, TaskState.FAILED, errorCode = "EP_INTERRUPTED"))
        `when`(store.findByTaskId("proc-nt2"))
            .thenReturn(taskRecord("proc-nt2", 52060, TaskState.FAILED, errorCode = "EP_CANCELLED"))
        `when`(store.findByTaskId("proc-nt3"))
            .thenReturn(taskRecord("proc-nt3", 52060, TaskState.FAILED, errorCode = "EP_PROCESS_ERROR"))
        `when`(store.findByTaskId("proc-nt4"))
            .thenReturn(taskRecord("proc-nt4", 52060, TaskState.FAILED, errorCode = "EP_PROCESS_ERROR"))
        `when`(store.findByTaskId("proc-nt5"))
            .thenReturn(taskRecord("proc-nt5", 52060, TaskState.FAILED, errorCode = "EP_PROCESS_ERROR"))
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)
        auto.nowMillis = { 1_000_000L }

        auto.periodicScan() // r1 提交 nt1
        auto.periodicScan() // r2 评估 nt1（中性）→ 提交 nt2
        auto.periodicScan() // r3 评估 nt2（中性）→ 提交 nt3
        auto.periodicScan() // r4 评估 nt3（streak=1）→ 提交 nt4
        auto.periodicScan() // r5 评估 nt4（streak=2）→ 提交 nt5
        verify(service, times(5)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
        auto.periodicScan() // r6 评估 nt5（streak=3）→ 进入退避 → 抑制
        verify(service, times(5)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    @Test
    fun `scheduler fails open when the store has no record of the last task`() {
        // findByTaskId → null（写穿滞后/记录丢失）：无证据 → 不改计数、照常提交
        // （保持旧行为，不误伤进退避）。
        val service = mockService()
        `when`(service.getActiveTasks()).thenReturn(emptyList())
        `when`(service.submitGallery(anyLong(), any(), any(), any(), anyBoolean()))
            .thenReturn("proc-fo1", "proc-fo2")
        val store = mock(ProcessingTaskStore::class.java) // findByTaskId 默认 null
        `when`(store.findCompletedPages(eq(52070L), eq(ProcessingType.UPSCALE_2X))).thenReturn(emptySet())
        val repo = mock(DownloadInfoRepository::class.java)
        `when`(repo.findByStateAndDeletedFalse(ProcessingAutomation.DOWNLOAD_STATE_FINISHED))
            .thenReturn(listOf(finishedRow(gid = 52070, pages = 2)))
        val downloads = Files.createDirectories(tempDir.resolve("downloads").resolve("52070"))
        Files.writeString(downloads.resolve("0001.jpg"), "p1")
        val dirIndex = mock(DownloadDirIndex::class.java)
        `when`(dirIndex.pageCount(52070L)).thenReturn(2)
        `when`(dirIndex.dirFor(52070L)).thenReturn(downloads.toFile())
        val auto = automation(service = service, store = store, repo = repo, dirIndex = dirIndex)

        auto.periodicScan() // r1 提交 fo1
        auto.periodicScan() // r2 评估 fo1（无记录）→ 不改计数 → 提交 fo2
        verify(service, times(2)).submitGallery(anyLong(), any(), any(), any(), anyBoolean())
    }

    // ------------------------------------------------------------------
    // 启动对账（手册 §5.4）
    // ------------------------------------------------------------------

    @Test
    fun `startup reconciliation marks interrupted rows once`() {
        val store = mock(ProcessingTaskStore::class.java)
        val auto = automation(store = store)

        auto.reconcileAtStartup()

        verify(store).markInterruptedAtStartup()
    }

    @Test
    fun `startup reconciliation failure does not throw`() {
        val store = mock(ProcessingTaskStore::class.java)
        doThrow(RuntimeException("db locked")).`when`(store).markInterruptedAtStartup()
        val auto = automation(store = store)

        assertDoesNotThrow { auto.reconcileAtStartup() }
    }

    // ------------------------------------------------------------------
    // 桩与夹具
    // ------------------------------------------------------------------

    private fun automation(
        service: ImageProcessingService = mockService(),
        store: ProcessingTaskStore = mock(ProcessingTaskStore::class.java),
        serverConfig: ServerConfigService = defaultServerConfig(),
        repo: DownloadInfoRepository = mock(DownloadInfoRepository::class.java),
        config: SiteCoreConfigProperties = SiteCoreConfigProperties()
            .apply { download.cachePath = tempDir.toString() },
        mapper: CapabilityMapper = defaultMapper(),
        dirIndex: DownloadDirIndex? = null,
    ): ProcessingAutomation =
        ProcessingAutomation(service, store, serverConfig, repo, config, mapper, dirIndex)

    private fun mockService(): ImageProcessingService = mock(ImageProcessingService::class.java)

    /** 常规放行配置；个别开关可用参覆盖。 */
    private fun defaultServerConfig(
        enabled: Boolean = true,
        automationEnabled: Boolean = true,
        periodicEnabled: Boolean = true,
        defaultType: String = ProcessingAutomation.DEFAULT_TYPE,
        lastScan: Long = 0L,
    ): ServerConfigService = mock(ServerConfigService::class.java).also { sc ->
        `when`(sc.getBoolean(ProcessingAutomation.PROCESSING_ENABLED_KEY, false)).thenReturn(enabled)
        `when`(sc.getBoolean(ServerConfigService.KEY_AUTOMATION_ENABLED, false)).thenReturn(automationEnabled)
        `when`(sc.getBoolean(ServerConfigService.KEY_PERIODIC_ENABLED, false)).thenReturn(periodicEnabled)
        `when`(sc.get(ProcessingAutomation.KEY_DEFAULT_TYPE, ProcessingAutomation.DEFAULT_TYPE)).thenReturn(defaultType)
        `when`(sc.get(ProcessingAutomation.KEY_OUTPUT_FORMAT, ProcessingAutomation.DEFAULT_OUTPUT_FORMAT))
            .thenReturn("png")
        `when`(sc.get(ProcessingAutomation.KEY_OUTPUT_QUALITY, ProcessingAutomation.DEFAULT_OUTPUT_QUALITY))
            .thenReturn("90")
        `when`(sc.getLong(ServerConfigService.KEY_PERIODIC_INTERVAL, ProcessingAutomation.DEFAULT_INTERVAL_MINUTES))
            .thenReturn(60L)
        `when`(sc.getLong(ServerConfigService.KEY_AUTOMATION_LAST_SCAN, 0L)).thenReturn(lastScan)
    }

    /** UPSCALE_2X 已映射（D5 默认表）；其余类型缺省 null。 */
    private fun defaultMapper(): CapabilityMapper = mock(CapabilityMapper::class.java).also { mapper ->
        `when`(mapper.resolve(ProcessingType.UPSCALE_2X))
            .thenReturn(CapabilityMapper.Mapping("realesr", "upscale", mapOf("scale_factor" to 2)))
    }

    private fun progress(gid: Long, state: Int, total: Int) = DownloadProgress(
        gid = gid, state = state, downloaded = total, total = total, speed = 0, label = 0,
    )

    private fun finishedRow(gid: Long, pages: Int): DownloadInfoEntity = DownloadInfoEntity().apply {
        this.gid = gid
        this.state = ProcessingAutomation.DOWNLOAD_STATE_FINISHED
        this.pages = pages
        this.total = pages
        this.done = pages
        this.deleted = false
        this.title = "gallery $gid"
    }

    /** 退避评估用的 store 历史记录形状（FAILED 无进展/有进展/中性终态）。 */
    private fun taskRecord(
        taskId: String,
        gid: Long,
        state: TaskState,
        pagesDone: Int = 0,
        errorCode: String = "",
    ) = ProcessingTaskRecord(
        taskId = taskId,
        galleryId = gid,
        state = state,
        pagesTotal = 2,
        pagesDone = pagesDone,
        pagesFailed = if (pagesDone == 0) 2 else 0,
        errorCode = errorCode,
    )

    private fun taskStatus(galleryId: Long) = ProcessingTaskStatus(
        taskId = "proc-active01",
        galleryId = galleryId,
        state = TaskState.PROCESSING,
        totalPages = 1,
        processedPages = 0,
        failedPages = 0,
        currentPage = 0,
        startedAt = java.time.Instant.now(),
        completedAt = null,
        error = null,
    )
}
