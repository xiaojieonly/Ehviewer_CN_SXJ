package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteFilter
import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.entity.FilterEntity
import com.hippo.anotherviewer.web.repository.FilterRepository
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Example
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.data.repository.query.FluentQuery
import java.util.Optional
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Function

/**
 * [BlockFilterService]：`filter` 表（手机端同步上行的拉黑）→ core 全局过滤器。
 *
 * 这条接线是「拉黑是全局的」那条约定的实际落点：装好之后，任何走
 * `SiteEngine.getGalleryList` 的列表（搜索/首页/热门/订阅）都会自动过滤。
 *
 * 仓库用内存替身而非 Mockito 打桩：被测的就是「同 (type,text) 去重 / 墓碑复活 /
 * 整表替换」这些仓储语义，打桩等于把待验证的行为自己写一遍。
 */
class BlockFilterServiceTest {

    private lateinit var repository: InMemoryFilterRepository
    private lateinit var service: BlockFilterService

    /** 订阅规则仓库替身：默认没有规则（不需要标签补拉），个别用例可改写。 */
    private fun emptyRuleRepo(): SubscriptionRuleRepository {
        val repo = mock(SubscriptionRuleRepository::class.java)
        `when`(repo.findByEnabledTrueAndDeletedFalseOrderByIdAsc()).thenReturn(emptyList())
        return repo
    }

    @BeforeEach
    fun setUp() {
        repository = InMemoryFilterRepository()
        service = BlockFilterService(
            repository,
            SyncClock(),
            CurrentUsernameProvider(),
            mock(SyncService::class.java),
            emptyRuleRepo(),
        )
        SiteFilter.reset()
    }

    @AfterEach
    fun tearDown() {
        // 过滤器与「规则消费标签」都是全局静态状态：跑完必须清掉，
        // 否则会污染同 JVM 的其它测试（尤其是 SiteEngine 的补拉判定）。
        SiteFilter.reset()
        SiteFilter.setTagsConsumedByRules(false)
    }

    private fun gallery(uploader: String? = null, tags: Array<String>? = null, title: String = "Some Gallery") =
        GalleryInfo().apply {
            gid = 1L
            this.title = title
            this.uploader = uploader
            this.simpleTags = tags
        }

    // ── 读取 → 安装 ──

    @Test
    fun `install makes list filtering reject blocked uploaders`() {
        repository.insert(BlockFilterService.MODE_UPLOADER, "bad-artist")

        assertEquals(1, service.install())
        assertFalse(
            SiteFilter.getInstance().filterGalleryInfo(gallery(uploader = "bad-artist")),
            "装好之后列表路径就该拦下来",
        )
        assertTrue(SiteFilter.getInstance().filterGalleryInfo(gallery(uploader = "good-artist")))
    }

    @Test
    fun `install makes list filtering reject blocked tags and namespaces`() {
        repository.insert(BlockFilterService.MODE_TAG, "Netorare")
        repository.insert(BlockFilterService.MODE_TAG_NAMESPACE, "ns")

        assertEquals(2, service.install())
        val filter = SiteFilter.getInstance()
        assertFalse(filter.filterGalleryInfo(gallery(tags = arrayOf("misc:netorare"))))
        // 命名空间 ns 已被拉黑：该空间下任意标签都应被拒。
        assertFalse(filter.filterGalleryInfo(gallery(tags = arrayOf("ns:x1"))))
        assertTrue(filter.filterGalleryInfo(gallery(tags = arrayOf("female:yuri"))))
    }

    @Test
    fun `install replaces the previous rule set so deletions take effect`() {
        val row = repository.insert(BlockFilterService.MODE_UPLOADER, "bad")
        service.install()
        assertFalse(SiteFilter.getInstance().filterUploader(gallery(uploader = "bad")))

        // 用户在手机上删掉这条拉黑：下一次安装必须让它消失。
        repository.deleteById(row.id)
        assertEquals(0, service.install())
        assertTrue(SiteFilter.getInstance().filterUploader(gallery(uploader = "bad")))
    }

    @Test
    fun `tombstoned and disabled rows are not installed`() {
        repository.insert(BlockFilterService.MODE_UPLOADER, "gone", deleted = true)
        repository.insert(BlockFilterService.MODE_UPLOADER, "off", enabled = false)

        assertEquals(0, service.install())
        assertTrue(SiteFilter.getInstance().filterGalleryInfo(gallery(uploader = "gone")))
        assertTrue(SiteFilter.getInstance().filterGalleryInfo(gallery(uploader = "off")))
    }

    @Test
    fun `blank text rows are skipped`() {
        repository.insert(BlockFilterService.MODE_TITLE, "   ")
        assertEquals(0, service.install())
    }

    @Test
    fun `snapshot only contains active rows grouped by mode`() {
        repository.insert(BlockFilterService.MODE_TITLE, "Ugly")
        repository.insert(BlockFilterService.MODE_UPLOADER, "BadArtist")
        repository.insert(BlockFilterService.MODE_TAG, "Netorare")
        repository.insert(BlockFilterService.MODE_TAG_NAMESPACE, "Male")
        repository.insert(BlockFilterService.MODE_TAG, "gone", deleted = true)

        val snapshot = service.snapshot()

        assertEquals(listOf("ugly"), snapshot.titles)
        assertEquals(listOf("badartist"), snapshot.uploaders)
        assertEquals(listOf("netorare"), snapshot.tags)
        assertEquals(listOf("male"), snapshot.tagNamespaces)
    }

    @Test
    fun `startup install does not blow up when the table is unreadable`() {
        val broken = object : FilterRepository by repository {
            override fun findAll(): MutableList<FilterEntity> = throw RuntimeException("db down")
        }
        val failing = BlockFilterService(
            broken,
            SyncClock(),
            CurrentUsernameProvider(),
            mock(SyncService::class.java),
            emptyRuleRepo(),
        )

        // 不抛：启动失败只该 WARN，过滤器保持空 = 不过滤（与接入前一致）。
        failing.startupInstall()
        assertTrue(SiteFilter.getInstance().filterGalleryInfo(gallery(uploader = "anything")))
    }

    // ── 标签数据消费开关（决定 SiteEngine 要不要补拉 gdata）──

    @Test
    fun `install marks tags as consumed when a rule uses tag predicates`() {
        val ruleRepo = mock(SubscriptionRuleRepository::class.java)
        val rule = com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity().apply {
            id = 1
            enabled = true
            params = """{"includeTags":["ns:a1"],"excludeTags":[]}"""
        }
        `when`(ruleRepo.findByEnabledTrueAndDeletedFalseOrderByIdAsc()).thenReturn(listOf(rule))
        val svc = BlockFilterService(
            repository, SyncClock(), CurrentUsernameProvider(), mock(SyncService::class.java), ruleRepo,
        )

        svc.install()

        assertTrue(
            SiteFilter.isTagsConsumedByRules(),
            "规则用标签时，列表页的预览子集不够，必须让 SiteEngine 走 API 补拉",
        )
    }

    @Test
    fun `install marks tags as consumed when a rule has a logic expression`() {
        val ruleRepo = mock(SubscriptionRuleRepository::class.java)
        val rule = com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity().apply {
            id = 1
            enabled = true
            // 表达式可能引用 tag 谓词，保守起见一律视为需要标签。
            params = """{"expr":{"type":"pred","pred":{"kind":"tag","value":"ns:a1"}}}"""
        }
        `when`(ruleRepo.findByEnabledTrueAndDeletedFalseOrderByIdAsc()).thenReturn(listOf(rule))
        val svc = BlockFilterService(
            repository, SyncClock(), CurrentUsernameProvider(), mock(SyncService::class.java), ruleRepo,
        )

        svc.install()

        assertTrue(SiteFilter.isTagsConsumedByRules())
    }

    @Test
    fun `install does not request tags when no rule uses them`() {
        // 默认 setUp 用的是空规则仓库。
        service.install()

        assertFalse(
            SiteFilter.isTagsConsumedByRules(),
            "没有标签谓词时不该白拉一轮 gdata（那是额外的上游请求）",
        )
    }

    // ── WebUI 写入（POST /subscription/blocks/add|delete）──

    @Test
    fun `add writes a normalized row and installs it immediately`() {
        assertEquals(1, service.add(BlockFilterService.MODE_UPLOADER, "  BadArtist  "))
        assertEquals("BadArtist", repository.activeRows().single().text, "上传者保留原串，只去空白")
        assertFalse(
            SiteFilter.getInstance().filterGalleryInfo(gallery(uploader = "badartist")),
            "写完立刻生效，不用等下一次启动",
        )
    }

    @Test
    fun `add normalizes title and tag to lowercase`() {
        service.add(BlockFilterService.MODE_TAG, "Netorare")
        assertEquals("netorare", repository.activeRows().single().text)
        assertFalse(SiteFilter.getInstance().filterGalleryInfo(gallery(tags = arrayOf("misc:netorare"))))
    }

    @Test
    fun `add revives an existing tombstone instead of inserting a duplicate`() {
        val tomb = repository.insert(BlockFilterService.MODE_TAG, "netorare", deleted = true)

        service.add(BlockFilterService.MODE_TAG, "netorare")

        assertEquals(1, repository.activeRows().size, "只有一行，不是两行")
        assertFalse(tomb.deleted, "复活而不是新增重复行")
        assertTrue(tomb.enabled)
    }

    @Test
    fun `remove tombstones an active row`() {
        val active = repository.insert(BlockFilterService.MODE_UPLOADER, "bad-artist")

        assertTrue(service.remove(BlockFilterService.MODE_UPLOADER, "bad-artist"))
        assertTrue(active.deleted)
        assertEquals(0, repository.activeRows().size)
        assertTrue(
            SiteFilter.getInstance().filterGalleryInfo(gallery(uploader = "bad-artist")),
            "撤销后立刻不再拦",
        )
    }

    @Test
    fun `remove is idempotent when nothing matches`() {
        assertFalse(service.remove(BlockFilterService.MODE_TAG, "never-blocked"))
    }
}

/** 内存过滤器仓库：只实现本测试走到的派生查询，其余按 Spring Data 默认形态。 */
internal class InMemoryFilterRepository : FilterRepository {
    private val rows = mutableListOf<FilterEntity>()
    private val seq = AtomicLong()

    fun insert(type: Int, text: String, enabled: Boolean = true, deleted: Boolean = false): FilterEntity =
        save(
            FilterEntity().apply {
                this.type = type
                this.text = text
                this.enabled = enabled
                this.deleted = deleted
            },
        )

    fun activeRows(): List<FilterEntity> = rows.filter { !it.deleted && it.enabled }

    override fun findAll(): MutableList<FilterEntity> = rows.toMutableList()

    override fun findByTypeAndTextIgnoreCaseOrderByLastModifiedDesc(type: Int, text: String): List<FilterEntity> =
        rows.filter { it.type == type && it.text.equals(text, ignoreCase = true) }
            .sortedByDescending { it.lastModified }

    override fun findByText(text: String): FilterEntity? = rows.firstOrNull { it.text == text }

    override fun findByType(type: Int): List<FilterEntity> = rows.filter { it.type == type }

    override fun findByTypeAndText(type: Int, text: String): FilterEntity? =
        rows.firstOrNull { it.type == type && it.text == text }

    override fun findByTypeAndEnabled(type: Int, enabled: Boolean): List<FilterEntity> =
        rows.filter { it.type == type && it.enabled == enabled }

    override fun findAllByUsernameIsNull(): List<FilterEntity> = rows.filter { it.username == null }

    override fun countByUsername(username: String): Long = rows.count { it.username == username }.toLong()

    override fun findByUsernameAndLastModifiedGreaterThan(
        username: String,
        lastModified: Long,
    ): List<FilterEntity> = rows.filter { it.username == username && it.lastModified > lastModified }

    override fun findByUsername(username: String): List<FilterEntity> =
        rows.filter { it.username == username }

    override fun findByUsernameAndDeletedTrueOrderById(username: String): List<FilterEntity> =
        rows.filter { it.username == username && it.deleted }.sortedBy { it.id }

    override fun findByDeletedTrueAndLastModifiedBefore(lastModified: Long): List<FilterEntity> =
        rows.filter { it.deleted && it.lastModified < lastModified }

    override fun countByUsernameAndDeletedFalse(username: String): Long =
        rows.count { it.username == username && !it.deleted }.toLong()

    override fun maxLastModified(): Long = rows.maxOfOrNull { it.lastModified } ?: 0L

    @Suppress("UNCHECKED_CAST")
    override fun <S : FilterEntity> save(entity: S): S {
        if (entity.id == 0L) entity.id = seq.incrementAndGet()
        rows.removeAll { it.id == entity.id }
        rows += entity
        return entity
    }

    override fun <S : FilterEntity> saveAll(entities: Iterable<S>): MutableList<S> =
        entities.map { save(it) }.toMutableList()

    override fun findById(id: Long): Optional<FilterEntity> = Optional.ofNullable(rows.firstOrNull { it.id == id })

    override fun existsById(id: Long): Boolean = rows.any { it.id == id }

    override fun findAllById(ids: Iterable<Long>): MutableList<FilterEntity> {
        val wanted = ids.toSet()
        return rows.filter { it.id in wanted }.toMutableList()
    }

    override fun count(): Long = rows.size.toLong()

    override fun deleteById(id: Long) {
        rows.removeAll { it.id == id }
    }

    override fun delete(entity: FilterEntity) = deleteById(entity.id)

    override fun deleteAllById(ids: Iterable<Long>) = ids.forEach { deleteById(it) }

    override fun deleteAll(entities: Iterable<FilterEntity>) = entities.forEach { delete(it) }

    override fun deleteAll() = rows.clear()

    override fun deleteAllInBatch(entities: Iterable<FilterEntity>) = deleteAll(entities)

    override fun deleteAllInBatch() = deleteAll()

    override fun deleteAllByIdInBatch(ids: Iterable<Long>) = deleteAllById(ids)

    override fun flush() = Unit

    override fun <S : FilterEntity> saveAndFlush(entity: S): S = save(entity)

    override fun <S : FilterEntity> saveAllAndFlush(entities: Iterable<S>): MutableList<S> = saveAll(entities)

    override fun getById(id: Long): FilterEntity = findById(id).orElseThrow()

    @Deprecated("deprecated in Spring Data 3")
    override fun getOne(id: Long): FilterEntity = getById(id)

    @Deprecated("deprecated in Spring Data 3")
    override fun getReferenceById(id: Long): FilterEntity = getById(id)

    override fun findAll(sort: Sort): MutableList<FilterEntity> = findAll()

    override fun findAll(pageable: Pageable): Page<FilterEntity> = PageImpl(findAll(), pageable, count())

    override fun <S : FilterEntity> findAll(example: Example<S>): MutableList<S> =
        @Suppress("UNCHECKED_CAST")
        findAll() as MutableList<S>

    override fun <S : FilterEntity> findAll(example: Example<S>, sort: Sort): MutableList<S> = findAll(example)

    override fun <S : FilterEntity> findAll(example: Example<S>, pageable: Pageable): Page<S> =
        @Suppress("UNCHECKED_CAST")
        PageImpl(findAll() as MutableList<S>, pageable, count())

    override fun <S : FilterEntity> findOne(example: Example<S>): Optional<S> =
        @Suppress("UNCHECKED_CAST")
        Optional.ofNullable((findAll() as List<S>).firstOrNull())

    override fun <S : FilterEntity> count(example: Example<S>): Long = count()

    override fun <S : FilterEntity> exists(example: Example<S>): Boolean = count() > 0

    override fun <S : FilterEntity, R : Any> findBy(
        example: Example<S>,
        queryFunction: Function<FluentQuery.FetchableFluentQuery<S>, R>,
    ): R? = null
}
