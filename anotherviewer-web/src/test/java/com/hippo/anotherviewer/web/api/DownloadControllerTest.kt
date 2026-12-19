package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.argThatK
import com.hippo.anotherviewer.web.captureK
import com.hippo.anotherviewer.web.eq
import com.hippo.anotherviewer.web.config.GlobalExceptionHandler
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.DownloadLabelEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.DownloadLabelRepository
import com.hippo.anotherviewer.web.service.DownloadDirIndex
import com.hippo.anotherviewer.web.service.DownloadDirs
import com.hippo.anotherviewer.web.service.DownloadService
import com.hippo.anotherviewer.web.service.EhAvailabilityService
import com.hippo.anotherviewer.web.service.GalleryLookupService
import com.hippo.anotherviewer.web.service.ImageCacheService
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.SiteSessionManager
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.*
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.io.File
import java.util.Optional

class DownloadControllerTest {

    private lateinit var downloadRepository: DownloadInfoRepository
    private lateinit var labelRepository: DownloadLabelRepository
    private lateinit var serverConfigService: ServerConfigService
    private lateinit var config: SiteCoreConfigProperties
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        downloadRepository = mock(DownloadInfoRepository::class.java)
        labelRepository = mock(DownloadLabelRepository::class.java)
        serverConfigService = mock(ServerConfigService::class.java)
        config = SiteCoreConfigProperties().apply {
            download.path = File(System.getProperty("java.io.tmpdir"), "av-dl-test-${System.nanoTime()}").absolutePath
        }
        val downloadService = DownloadService(
            downloadRepository,
            labelRepository,
            config,
            mock(ApplicationEventPublisher::class.java),
            mock(ImageCacheService::class.java),
            mock(SiteSessionManager::class.java),
            mock(GalleryLookupService::class.java),
            serverConfigService,
            mock(EhAvailabilityService::class.java),
            mock(DownloadDirIndex::class.java),
            mock(com.hippo.anotherviewer.web.repository.HistoryInfoRepository::class.java),
            mock(com.hippo.anotherviewer.web.config.CurrentUsernameProvider::class.java)
        )
        mockMvc = MockMvcBuilders.standaloneSetup(DownloadController(downloadService))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
    }    // ── fixtures ────────────────────────────────────────────────

    private fun entity(id: Long, gid: Long, label: Int = 0): DownloadInfoEntity {
        val e = DownloadInfoEntity()
        e.id = id
        e.gid = gid
        e.token = "token$gid"
        e.title = "Title $gid"
        e.state = 3
        e.total = 10
        e.done = 10
        e.label = label
        e.time = gid
        return e
    }

    private fun titleProj(id: Long, title: String?, titleJpn: String?, time: Long, simpleTags: String? = null): DownloadInfoRepository.TitleProjection =
        object : DownloadInfoRepository.TitleProjection {
            override val id: Long = id
            override val title: String? = title
            override val titleJpn: String? = titleJpn
            override val simpleTags: String? = simpleTags
            override val time: Long = time
        }

    private fun labelEntity(id: Long, name: String): DownloadLabelEntity {
        val e = DownloadLabelEntity()
        e.id = id
        e.label = name
        e.time = id
        return e
    }

    // ── add ─────────────────────────────────────────────────────

    @Test
    fun `add forwards the request and saves the entity`() {
        `when`(downloadRepository.findByGid(123L)).thenReturn(null)

        mockMvc.perform(
            post("/api/v1/download/add")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"token":"a1b2c3d4e5","title":"T","thumb":null,"label":0}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(true))
        verify(downloadRepository).save(
            argThatK { it.gid == 123L && it.token == "a1b2c3d4e5" && it.title == "T" && it.label == 0 }
        )
    }

    @Test
    fun `add always forces auto false even when client sends auto true`() {
        `when`(downloadRepository.findByGid(124L)).thenReturn(null)

        mockMvc.perform(
            post("/api/v1/download/add")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":124,"token":"a1b2c3d4e5","title":"T","thumb":null,"auto":true}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(true))
        // HTTP 交互入口恒为用户手动：请求体里的 auto=true 不得透传到落库实体，
        // 订阅自动来源只能由服务端内部入队路径产生。
        verify(downloadRepository).save(
            argThatK { it.gid == 124L && it.auto == false }
        )
    }

    @Test
    fun `add rejects blank token with 400 envelope`() {
        mockMvc.perform(
            post("/api/v1/download/add")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":123,"token":"","title":"T"}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.status").value(400))
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("token is required"))
            .andExpect(jsonPath("$.error.traceId").exists())
        verify(downloadRepository, never()).save(any(DownloadInfoEntity::class.java))
    }

    @Test
    fun `add rejects non-positive gid with 400 envelope`() {
        mockMvc.perform(
            post("/api/v1/download/add")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"gid":0,"token":"a1b2c3d4e5"}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        verify(downloadRepository, never()).save(any(DownloadInfoEntity::class.java))
    }

    // ── start：跨机器迁移路径自愈 ───────────────────────────────

    @Test
    fun `start heals a download dir migrated from another host`() {
        val migrated = entity(7, 700).apply {
            state = 0
            total = 0
            downloadDir = "/Users/bob/AnotherViewer/./data/downloads/700"
        }
        `when`(downloadRepository.findById(7L)).thenReturn(Optional.of(migrated))

        mockMvc.perform(post("/api/v1/download/start/7"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(true))

        val expected = File(config.download.path, DownloadDirs.dirName(700, "Title 700")).path
        // 等 worker 收尾（页数拉取失败 → state=4），避免与异步保存竞争验证。
        awaitWorkerSettled(migrated)
        // 启动即写回当前主机可用的目录（异步 worker 的后续保存也保持该值）。
        verify(downloadRepository, atLeastOnce()).save(
            argThatK { it.downloadDir == expected }
        )
    }

    @Test
    fun `start keeps an existing directory under the current root`() {
        val kept = File(config.download.path, "42").apply { mkdirs() }
        val row = entity(8, 42).apply {
            state = 0
            total = 0
            downloadDir = kept.absolutePath
        }
        `when`(downloadRepository.findById(8L)).thenReturn(Optional.of(row))

        mockMvc.perform(post("/api/v1/download/start/8"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(true))

        verify(downloadRepository, atLeastOnce()).save(
            argThatK { it.downloadDir == kept.canonicalPath }
        )
    }

    /** 轮询等待异步 worker 终态（mock 页数拉取失败 → state=4），最多 5s。 */
    private fun awaitWorkerSettled(row: DownloadInfoEntity) {
        val deadline = System.currentTimeMillis() + 5_000
        while (row.state != 4 && System.currentTimeMillis() < deadline) Thread.sleep(10)
    }

    // ── labels ──────────────────────────────────────────────────

    @Test
    fun `createLabel accepts a valid label`() {
        `when`(labelRepository.findByLabel("MyLabel")).thenReturn(null)

        mockMvc.perform(
            post("/api/v1/download/label")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"label":"MyLabel"}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(true))
        verify(labelRepository).save(argThatK { it.label == "MyLabel" })
    }

    @Test
    fun `createLabel rejects blank label with 400 envelope`() {
        mockMvc.perform(
            post("/api/v1/download/label")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"label":""}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        verify(labelRepository, never()).save(any(DownloadLabelEntity::class.java))
    }

    // ── list pagination ─────────────────────────────────────────

    @Test
    fun `list defaults to offset 0 limit 100 and returns total`() {
        val page = PageImpl(listOf(entity(1, 101), entity(2, 102)), PageRequest.of(0, 100), 7)
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java))).thenReturn(page)
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(7L)
        `when`(labelRepository.findAll()).thenReturn(listOf(labelEntity(1, "L1")))

        mockMvc.perform(get("/api/v1/download/list"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.downloads.length()").value(2))
            .andExpect(jsonPath("$.downloads[0].gid").value(101))
            .andExpect(jsonPath("$.labels.length()").value(1))
            .andExpect(jsonPath("$.labels[0].label").value("L1"))
            .andExpect(jsonPath("$.total").value(7))
        val captor = ArgumentCaptor.forClass(Pageable::class.java)
        verify(downloadRepository).findAllByDeletedFalse(captureK<Pageable>(captor))
        verify(downloadRepository).countByDeletedFalse()
        verify(downloadRepository, never()).findByLabelAndDeletedFalse(anyInt(), any(Pageable::class.java))
        verify(downloadRepository, never()).countByLabelAndDeletedFalse(anyInt())
        assertEquals(0, captor.value.pageNumber)
        assertEquals(100, captor.value.pageSize)
    }

    @Test
    fun `list converts row offset to page index`() {
        // A5 契约：offset 是行偏移。offset=5&limit=20 → pageIndex=0（前 20 行）；
        // offset=100&limit=100 → pageIndex=1（101..200 行）。
        val page = PageImpl(listOf(entity(1, 101)), PageRequest.of(0, 20), 1)
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java))).thenReturn(page)
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(1L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list").param("offset", "5").param("limit", "20"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.downloads.length()").value(1))

        val captor = ArgumentCaptor.forClass(Pageable::class.java)
        verify(downloadRepository).findAllByDeletedFalse(captureK<Pageable>(captor))
        assertEquals(0, captor.value.pageNumber)
        assertEquals(20, captor.value.pageSize)
    }

    @Test
    fun `list maps row offset 100 with limit 100 to page 1`() {
        val page = PageImpl(listOf(entity(2, 102)), PageRequest.of(1, 100), 500)
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java))).thenReturn(page)
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(500L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list").param("offset", "100").param("limit", "100"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(500))

        val captor = ArgumentCaptor.forClass(Pageable::class.java)
        verify(downloadRepository).findAllByDeletedFalse(captureK<Pageable>(captor))
        assertEquals(1, captor.value.pageNumber)
        assertEquals(100, captor.value.pageSize)
    }

    @Test
    fun `list defaults to time_desc sort (newest first)`() {
        val page = PageImpl(emptyList<DownloadInfoEntity>(), PageRequest.of(0, 100), 0)
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java))).thenReturn(page)
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(0L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list"))
            .andExpect(status().isOk)

        val captor = ArgumentCaptor.forClass(Pageable::class.java)
        verify(downloadRepository).findAllByDeletedFalse(captureK<Pageable>(captor))
        val order = captor.value.sort.getOrderFor("time")
        assertEquals(Sort.Direction.DESC, order?.direction)
    }

    @Test
    fun `list forwards the requested sort mode`() {
        val page = PageImpl(emptyList<DownloadInfoEntity>(), PageRequest.of(0, 100), 0)
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java))).thenReturn(page)
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(0L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list").param("sort", "title_asc"))
            .andExpect(status().isOk)

        val captor = ArgumentCaptor.forClass(Pageable::class.java)
        verify(downloadRepository).findAllByDeletedFalse(captureK<Pageable>(captor))
        val order = captor.value.sort.getOrderFor("title")
        assertEquals(Sort.Direction.ASC, order?.direction)
    }

    @Test
    fun `list falls back to time_desc for an unknown sort value`() {
        val page = PageImpl(emptyList<DownloadInfoEntity>(), PageRequest.of(0, 100), 0)
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java))).thenReturn(page)
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(0L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list").param("sort", "bogus"))
            .andExpect(status().isOk)

        val captor = ArgumentCaptor.forClass(Pageable::class.java)
        verify(downloadRepository).findAllByDeletedFalse(captureK<Pageable>(captor))
        assertEquals(Sort.Direction.DESC, captor.value.sort.getOrderFor("time")?.direction)
    }

    @Test
    fun `list filters by label with countByLabel total`() {
        val page = PageImpl(listOf(entity(3, 103, label = 7)), PageRequest.of(0, 20), 4)
        `when`(downloadRepository.findByLabelAndDeletedFalse(eq(7), any(Pageable::class.java))).thenReturn(page)
        `when`(downloadRepository.countByLabelAndDeletedFalse(7)).thenReturn(4L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list").param("label", "7").param("limit", "20"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.downloads.length()").value(1))
            .andExpect(jsonPath("$.downloads[0].label").value(7))
            .andExpect(jsonPath("$.total").value(4))
        verify(downloadRepository).findByLabelAndDeletedFalse(eq(7), any(Pageable::class.java))
        verify(downloadRepository).countByLabelAndDeletedFalse(7)
        verify(downloadRepository, never()).findAllByDeletedFalse(any(Pageable::class.java))
        verify(downloadRepository, never()).count()
    }

    @Test
    fun `list clamps limit above 500 to 500`() {
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java)))
            .thenReturn(PageImpl(emptyList(), PageRequest.of(0, 500), 0))
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(0L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list").param("limit", "9999"))
            .andExpect(status().isOk)
        val captor = ArgumentCaptor.forClass(Pageable::class.java)
        verify(downloadRepository).findAllByDeletedFalse(captureK<Pageable>(captor))
        assertEquals(500, captor.value.pageSize)
    }

    @Test
    fun `list clamps non-positive limit to 1`() {
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java)))
            .thenReturn(PageImpl(emptyList(), PageRequest.of(0, 1), 0))
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(0L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list").param("limit", "0"))
            .andExpect(status().isOk)
        mockMvc.perform(get("/api/v1/download/list").param("limit", "-8"))
            .andExpect(status().isOk)

        val captor = ArgumentCaptor.forClass(Pageable::class.java)
        verify(downloadRepository, times(2)).findAllByDeletedFalse(captureK<Pageable>(captor))
        assertEquals(1, captor.value.pageSize)
    }

    @Test
    fun `list forwards regex mode and invalid pattern yields 400`() {
        `when`(downloadRepository.findTitlesByLabel(any())).thenReturn(listOf(
            titleProj(1L, "Futanari Story", "フタナリ", 100L),
            titleProj(2L, "Plain", null, 200L),
            titleProj(3L, "Futa and More", "futa", 300L),
        ))
        `when`(downloadRepository.findAllById(listOf(3L, 1L))).thenReturn(listOf(entity(3, 103), entity(1, 101)))

        mockMvc.perform(get("/api/v1/download/list").param("q", "(?i)^futa").param("regex", "true"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(2))
        verify(downloadRepository).findTitlesByLabel(nullable(Int::class.java))
        verify(downloadRepository, never()).searchDownloads(any(), any(), any(Pageable::class.java))

        // 非法正则 → 400 REGEX_INVALID（service 抛 IllegalArgumentException）。
        mockMvc.perform(get("/api/v1/download/list").param("q", "(").param("regex", "true"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("REGEX_INVALID"))
    }

    @Test
    fun `regex page honours label filter and sort`() {
        `when`(downloadRepository.findTitlesByLabel(7)).thenReturn(listOf(
            titleProj(1L, "Alpha", null, 100L),
            titleProj(2L, "Beta", null, 50L),
        ))
        `when`(downloadRepository.findAllById(listOf(1L, 2L))).thenReturn(listOf(entity(1, 101), entity(2, 102)))

        // title_asc 排序 + label=7 + regex 匹配全部。
        mockMvc.perform(get("/api/v1/download/list").param("q", ".*").param("regex", "true").param("label", "7").param("sort", "title_asc"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(2))
        verify(downloadRepository).findTitlesByLabel(7)
    }

    @Test
    fun `list clamps negative offset to 0`() {
        `when`(downloadRepository.findAllByDeletedFalse(any(Pageable::class.java)))
            .thenReturn(PageImpl(emptyList(), PageRequest.of(0, 100), 0))
        `when`(downloadRepository.countByDeletedFalse()).thenReturn(0L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list").param("offset", "-3"))
            .andExpect(status().isOk)
        val captor = ArgumentCaptor.forClass(Pageable::class.java)
        verify(downloadRepository).findAllByDeletedFalse(captureK<Pageable>(captor))
        assertEquals(0, captor.value.pageNumber)
    }
    // ── batch (Android multi-select Start/Stop/Delete/Move) ─────

    @Test
    fun `start-range calls startDownloads and returns the count`() {
        val service = mock(DownloadService::class.java)
        val mvc = MockMvcBuilders.standaloneSetup(DownloadController(service))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
        `when`(service.startDownloads(listOf(1L, 2L), false, null, null, false)).thenReturn(2)

        mvc.perform(
            post("/api/v1/download/start-range")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"ids":[1,2]}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(2))
        verify(service).startDownloads(listOf(1L, 2L), false, null, null, false)
    }

    @Test
    fun `stop-range calls pauseDownloads and returns the count`() {
        val service = mock(DownloadService::class.java)
        val mvc = MockMvcBuilders.standaloneSetup(DownloadController(service))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
        `when`(service.pauseDownloads(listOf(3L), false, null, null, false)).thenReturn(1)

        mvc.perform(
            post("/api/v1/download/stop-range")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"ids":[3]}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(1))
        verify(service).pauseDownloads(listOf(3L), false, null, null, false)
    }

    @Test
    fun `delete-range calls deleteDownloads and returns the count`() {
        val service = mock(DownloadService::class.java)
        val mvc = MockMvcBuilders.standaloneSetup(DownloadController(service))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
        `when`(service.deleteDownloads(listOf(1L, 2L, 3L), false, null, null, false)).thenReturn(3)

        mvc.perform(
            post("/api/v1/download/delete-range")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"ids":[1,2,3]}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(3))
        verify(service).deleteDownloads(listOf(1L, 2L, 3L), false, null, null, false)
    }

    @Test
    fun `move forwards ids and labelId`() {
        val service = mock(DownloadService::class.java)
        val mvc = MockMvcBuilders.standaloneSetup(DownloadController(service))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
        `when`(service.moveDownloads(listOf(1L, 2L), false, null, null, false, 7)).thenReturn(2)

        mvc.perform(
            post("/api/v1/download/move")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"ids":[1,2],"labelId":7}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(2))
        verify(service).moveDownloads(listOf(1L, 2L), false, null, null, false, 7)
    }

    @Test
    fun `move rejects unknown label with 400 envelope`() {
        val service = mock(DownloadService::class.java)
        val mvc = MockMvcBuilders.standaloneSetup(DownloadController(service))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
        `when`(service.moveDownloads(listOf(1L), false, null, null, false, -1)).thenReturn(0)

        mvc.perform(
            post("/api/v1/download/move")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"ids":[1],"labelId":-1}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
    }

    @Test
    fun `batch range forwards all mode with label and q filters`() {
        val service = mock(DownloadService::class.java)
        val mvc = MockMvcBuilders.standaloneSetup(DownloadController(service))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
        `when`(service.startDownloads(null, true, 7, "futa", false)).thenReturn(42)

        mvc.perform(
            post("/api/v1/download/start-range")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"all":true,"label":7,"q":"futa"}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(42))
        verify(service).startDownloads(null, true, 7, "futa", false)
    }

    @Test
    fun `batch range rejects missing ids when all is false`() {
        val service = mock(DownloadService::class.java)
        val mvc = MockMvcBuilders.standaloneSetup(DownloadController(service))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()

        mvc.perform(
            post("/api/v1/download/delete-range")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"ids":[]}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        verify(service, never()).deleteDownloads(anyList(), anyBoolean(), nullable(Int::class.java), nullable(String::class.java), anyBoolean())
    }

    @Test
    fun `list forwards the search q to the search queries`() {
        `when`(downloadRepository.searchDownloads(nullable(Int::class.java), eq("futa"), any(Pageable::class.java)))
            .thenReturn(PageImpl(emptyList(), PageRequest.of(0, 100), 0))
        `when`(downloadRepository.countSearchDownloads(nullable(Int::class.java), eq("futa"))).thenReturn(0L)
        `when`(labelRepository.findAll()).thenReturn(emptyList())

        mockMvc.perform(get("/api/v1/download/list").param("q", "futa"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(0))
        verify(downloadRepository).searchDownloads(nullable(Int::class.java), eq("futa"), any(Pageable::class.java))
        verify(downloadRepository).countSearchDownloads(nullable(Int::class.java), eq("futa"))
        verify(downloadRepository, never()).findAllByDeletedFalse(any(Pageable::class.java))
    }

    // ── 下载页搜索 = 标题 OR 标签（Android DownloadListInfosExecutor 口径）──

    @Test
    fun `tag namespace search matches simpleTags and not the same name of another namespace`() {
        `when`(downloadRepository.findTitlesByLabel(nullable(Int::class.java))).thenReturn(listOf(
            titleProj(1L, "plain title", null, 100L, "female:futanari, language:chinese"),
            titleProj(2L, "other title", null, 200L, "male:futanari"),
            titleProj(3L, "無関係", null, 300L, "female:stockings"),
        ))
        `when`(downloadRepository.findAllById(listOf(1L))).thenReturn(listOf(entity(1, 101)))

        mockMvc.perform(get("/api/v1/download/list").param("q", "female:futanari"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.downloads[0].gid").value(101))
        // 命名空间相等是内存谓词，不能再落到 LIKE 查询。
        verify(downloadRepository).findTitlesByLabel(nullable(Int::class.java))
        verify(downloadRepository, never()).searchDownloads(any(), any(), any(Pageable::class.java))
    }

    @Test
    fun `all ids batch resolves tag namespace search too`() {
        `when`(downloadRepository.findTitlesByLabel(nullable(Int::class.java))).thenReturn(listOf(
            titleProj(1L, "a", null, 100L, "female:futanari"),
            titleProj(2L, "b", null, 200L, "male:futanari"),
        ))

        mockMvc.perform(post("/api/v1/download/delete-range").contentType(MediaType.APPLICATION_JSON)
            .content("""{"all":true,"q":"female:futanari"}"""))
            .andExpect(status().isOk)
        // 只有 female:futanari 的 1 号行被删（male:futanari 是另一个命名空间）。
        verify(downloadRepository).findById(1L)
        verify(downloadRepository, never()).findById(2L)
    }

    @Test
    fun `double-space keyword requires every tag and every part can also hit the title`() {
        `when`(downloadRepository.findTitlesByLabel(nullable(Int::class.java))).thenReturn(listOf(
            titleProj(1L, "Futanari Story", null, 100L, "female:futanari, female:stockings"),
            titleProj(2L, "Futanari Story", null, 200L, "female:futanari"),
        ))
        `when`(downloadRepository.findAllById(listOf(1L))).thenReturn(listOf(entity(1, 101)))

        // 引擎侧双空格 = 多标签 AND；单空格属标签名本身。
        mockMvc.perform(get("/api/v1/download/list").param("q", "futanari  stockings"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(1))
    }

    @Test
    fun `regex search covers simpleTags as well as titles`() {
        `when`(downloadRepository.findTitlesByLabel(nullable(Int::class.java))).thenReturn(listOf(
            titleProj(1L, "plain", null, 100L, "female:futanari"),
            titleProj(2L, "plain", null, 200L, "female:stockings"),
        ))
        `when`(downloadRepository.findAllById(listOf(1L))).thenReturn(listOf(entity(1, 101)))

        mockMvc.perform(get("/api/v1/download/list").param("q", "female:.*futa").param("regex", "true"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(1))
    }

    // ── filter slots（筛选槽位 CRUD）────────────────────────────

    @Test
    fun `slots GET returns empty array when never configured`() {
        `when`(serverConfigService.get(eq("download.filterSlots"), eq(""))).thenReturn("")

        mockMvc.perform(get("/api/v1/download/slots"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.slots.length()").value(0))
    }

    @Test
    fun `slots GET returns empty array when stored value is corrupt`() {
        `when`(serverConfigService.get(eq("download.filterSlots"), eq(""))).thenReturn("{broken")

        mockMvc.perform(get("/api/v1/download/slots"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.slots.length()").value(0))
    }

    @Test
    fun `slots PUT accepts valid slots and persists the JSON`() {
        // captureK/eq matchers return null at runtime and NPE on Kotlin-class
        // mocks with non-null params — record the persisted value via doAnswer
        // with Mockito's anyString() (returns "" at runtime) instead.
        var persistedJson: String? = null
        doAnswer { invocation ->
            persistedJson = invocation.getArgument(1) as String
            null
        }.`when`(serverConfigService).set(anyString(), anyString())

        mockMvc.perform(
            put("/api/v1/download/slots")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"slots":[{"id":"a1","name":" Futa ","pattern":"(?i)futa"},{"id":"a2","name":"NTR","pattern":"ntr"}]}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.slots.length()").value(2))
            .andExpect(jsonPath("$.slots[0].id").value("a1"))
            .andExpect(jsonPath("$.slots[0].name").value("Futa"))
            .andExpect(jsonPath("$.slots[0].pattern").value("(?i)futa"))
            .andExpect(jsonPath("$.slots[1].id").value("a2"))

        assertEquals(
            """[{"id":"a1","name":"Futa","pattern":"(?i)futa"},{"id":"a2","name":"NTR","pattern":"ntr"}]""",
            persistedJson
        )
    }

    @Test
    fun `slots GET reads back the persisted slots`() {
        `when`(serverConfigService.get(eq("download.filterSlots"), eq("")))
            .thenReturn("""[{"id":"a1","name":"Futa","pattern":"(?i)futa"},{"id":"a2","name":"NTR","pattern":"ntr"}]""")

        mockMvc.perform(get("/api/v1/download/slots"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.slots.length()").value(2))
            .andExpect(jsonPath("$.slots[1].name").value("NTR"))
            .andExpect(jsonPath("$.slots[1].pattern").value("ntr"))
    }

    @Test
    fun `slots PUT rejects an invalid regex with 400 envelope`() {
        mockMvc.perform(
            put("/api/v1/download/slots")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"slots":[{"id":"a1","name":"Bad","pattern":"("}]}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message", containsString("invalid regex")))
        verify(serverConfigService, never()).set(anyString(), anyString())
    }

    @Test
    fun `slots PUT rejects more than 20 slots with 400 envelope`() {
        val many = (1..21).joinToString(",") { """{"id":"s$it","name":"n$it","pattern":"p$it"}""" }
        mockMvc.perform(
            put("/api/v1/download/slots")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"slots":[$many]}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("at most 20 filter slots"))
        verify(serverConfigService, never()).set(anyString(), anyString())
    }

    @Test
    fun `slots PUT rejects blank name with 400 envelope`() {
        mockMvc.perform(
            put("/api/v1/download/slots")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"slots":[{"id":"a1","name":"   ","pattern":"futa"}]}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("slot name must not be blank"))
        verify(serverConfigService, never()).set(anyString(), anyString())
    }

    @Test
    fun `slots PUT rejects pattern longer than 256 characters`() {
        val longPattern = "a".repeat(257)
        mockMvc.perform(
            put("/api/v1/download/slots")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"slots":[{"id":"a1","name":"Long","pattern":"$longPattern"}]}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("slot pattern must be at most 256 characters"))
        verify(serverConfigService, never()).set(anyString(), anyString())
    }
}
