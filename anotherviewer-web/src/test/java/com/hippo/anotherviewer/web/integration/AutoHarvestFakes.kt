package com.hippo.anotherviewer.web.integration

import com.hippo.anotherviewer.web.dto.DownloadAddRequest
import com.hippo.anotherviewer.web.entity.DownloadInfoEntity
import com.hippo.anotherviewer.web.entity.FilterEntity
import com.hippo.anotherviewer.web.entity.SubscriptionRuleEntity
import com.hippo.anotherviewer.web.entity.SubscriptionSeenEntity
import com.hippo.anotherviewer.web.entity.TriageDecisionEntity
import com.hippo.anotherviewer.web.repository.DownloadInfoRepository
import com.hippo.anotherviewer.web.repository.FilterRepository
import com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository
import com.hippo.anotherviewer.web.repository.SubscriptionSeenRepository
import com.hippo.anotherviewer.web.repository.TriageDecisionRepository
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.repository.DownloadLabelRepository
import com.hippo.anotherviewer.web.repository.HistoryInfoRepository
import com.hippo.anotherviewer.web.service.DownloadDirIndex
import com.hippo.anotherviewer.web.service.DownloadService
import com.hippo.anotherviewer.web.service.EhAvailabilityService
import com.hippo.anotherviewer.web.service.GalleryLookupService
import com.hippo.anotherviewer.web.service.ImageCacheService
import com.hippo.anotherviewer.web.service.ServerConfigService
import com.hippo.anotherviewer.web.service.SiteSessionManager
import org.mockito.Mockito.mock
import org.springframework.context.ApplicationEventPublisher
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
 * [AutoHarvestFlowTest] 用到的内存替身（同包、不启 Spring 上下文）。
 *
 * 每个仓库替身都直接实现自己的 Spring Data 接口：Kotlin 的 override 解析在
 * 「泛型 abstract 基类 + 具体派生接口」这一组合下会把继承来的实现当成未实现，
 * 所以不共用实现基类，只共用一个不含接口的 [InMemoryStore] 存行。
 * 唯一性约束（(subscriptionId, gid) 水位、gid 级判定缓存）由替身自己保证——
 * 它们正是被测的不变量。
 */

/** 极简行存储：自增 id + 按 id 覆盖写，无事务、无 flush 语义。 */
internal class InMemoryStore<T : Any>(
    private val idOf: (T) -> Long,
    private val setId: (T, Long) -> Unit,
) {
    private val rows = mutableListOf<T>()
    private val seq = AtomicLong()

    fun snapshot(): List<T> = synchronized(rows) { rows.toList() }

    fun put(entity: T): T {
        synchronized(rows) {
            if (idOf(entity) == 0L) setId(entity, seq.incrementAndGet())
            val id = idOf(entity)
            rows.removeAll { idOf(it) == id }
            rows += entity
        }
        return entity
    }

    fun byId(id: Long): T? = synchronized(rows) { rows.firstOrNull { idOf(it) == id } }

    fun remove(predicate: (T) -> Boolean) {
        synchronized(rows) { rows.removeAll(predicate) }
    }

    fun clear() = synchronized(rows) { rows.clear() }
}

/** 内存规则仓库：enabled/deleted 过滤走真实字段。 */
internal class FakeRuleRepository : SubscriptionRuleRepository {
    private val store = InMemoryStore<SubscriptionRuleEntity>({ it.id }, { e, id -> e.id = id })

    override fun findByEnabledTrueAndDeletedFalseOrderByIdAsc(): List<SubscriptionRuleEntity> =
        store.snapshot().filter { it.enabled && !it.deleted }.sortedBy { it.id }

    override fun findByDeletedFalseOrderByIdAsc(): List<SubscriptionRuleEntity> =
        store.snapshot().filter { !it.deleted }.sortedBy { it.id }

    override fun findByName(name: String): SubscriptionRuleEntity? =
        store.snapshot().firstOrNull { it.name == name && !it.deleted }

    override fun findByNameAndDeletedTrue(name: String): SubscriptionRuleEntity? =
        store.snapshot().firstOrNull { it.name == name && it.deleted }

    override fun findByUsernameAndLastModifiedGreaterThan(
        username: String,
        lastModified: Long,
    ): List<SubscriptionRuleEntity> = store.snapshot().filter { it.username == username && it.lastModified > lastModified }

    @Suppress("UNCHECKED_CAST")
    override fun <S : SubscriptionRuleEntity> save(entity: S): S = store.put(entity) as S

    override fun <S : SubscriptionRuleEntity> saveAll(entities: Iterable<S>): MutableList<S> =
        entities.map { save(it) }.toMutableList()

    override fun findById(id: Long): Optional<SubscriptionRuleEntity> = Optional.ofNullable(store.byId(id))

    override fun existsById(id: Long): Boolean = store.byId(id) != null

    override fun findAll(): MutableList<SubscriptionRuleEntity> = store.snapshot().toMutableList()

    override fun findAllById(ids: Iterable<Long>): MutableList<SubscriptionRuleEntity> {
        val wanted = ids.toSet()
        return store.snapshot().filter { it.id in wanted }.toMutableList()
    }

    override fun count(): Long = store.snapshot().size.toLong()

    override fun deleteById(id: Long) = store.remove { it.id == id }

    override fun delete(entity: SubscriptionRuleEntity) = deleteById(entity.id)

    override fun deleteAllById(ids: Iterable<Long>) = ids.forEach { deleteById(it) }

    override fun deleteAll(entities: Iterable<SubscriptionRuleEntity>) = entities.forEach { delete(it) }

    override fun deleteAll() = store.clear()

    override fun deleteAllInBatch(entities: Iterable<SubscriptionRuleEntity>) = deleteAll(entities)

    override fun deleteAllInBatch() = deleteAll()

    override fun deleteAllByIdInBatch(ids: Iterable<Long>) = deleteAllById(ids)

    override fun flush() = Unit

    override fun <S : SubscriptionRuleEntity> saveAndFlush(entity: S): S = save(entity)

    override fun <S : SubscriptionRuleEntity> saveAllAndFlush(entities: Iterable<S>): MutableList<S> = saveAll(entities)

    override fun getById(id: Long): SubscriptionRuleEntity = store.byId(id)!!

    @Deprecated("deprecated in Spring Data 3")
    override fun getOne(id: Long): SubscriptionRuleEntity = getById(id)

    @Deprecated("deprecated in Spring Data 3")
    override fun getReferenceById(id: Long): SubscriptionRuleEntity = getById(id)

    override fun findAll(sort: Sort): MutableList<SubscriptionRuleEntity> = findAll()

    override fun findAll(pageable: Pageable): Page<SubscriptionRuleEntity> =
        PageImpl(findAll(), pageable, count())

    override fun <S : SubscriptionRuleEntity> findAll(example: Example<S>): MutableList<S> =
        @Suppress("UNCHECKED_CAST")
        findAll() as MutableList<S>

    override fun <S : SubscriptionRuleEntity> findAll(example: Example<S>, sort: Sort): MutableList<S> = findAll(example)

    override fun <S : SubscriptionRuleEntity> findAll(example: Example<S>, pageable: Pageable): Page<S> =
        @Suppress("UNCHECKED_CAST")
        PageImpl(findAll() as MutableList<S>, pageable, count())

    override fun <S : SubscriptionRuleEntity> findOne(example: Example<S>): Optional<S> =
        @Suppress("UNCHECKED_CAST")
        Optional.ofNullable((findAll() as List<S>).firstOrNull())

    override fun <S : SubscriptionRuleEntity> count(example: Example<S>): Long = count()

    override fun <S : SubscriptionRuleEntity> exists(example: Example<S>): Boolean = count() > 0

    override fun <S : SubscriptionRuleEntity, R : Any> findBy(
        example: Example<S>,
        queryFunction: Function<FluentQuery.FetchableFluentQuery<S>, R>,
    ): R? = null
}

/** 内存去重水位：业务键 (subscriptionId, gid) 由 [existsBySubscriptionIdAndGid] 守卫。 */
internal class FakeSeenRepository : SubscriptionSeenRepository {
    private val store = InMemoryStore<SubscriptionSeenEntity>({ it.id }, { e, id -> e.id = id })

    override fun existsBySubscriptionIdAndGid(subscriptionId: Long, gid: Long): Boolean =
        store.snapshot().any { it.subscriptionId == subscriptionId && it.gid == gid }

    override fun findBySubscriptionId(subscriptionId: Long): List<SubscriptionSeenEntity> =
        store.snapshot().filter { it.subscriptionId == subscriptionId }

    override fun deleteBySubscriptionId(subscriptionId: Long) = store.remove { it.subscriptionId == subscriptionId }

    @Suppress("UNCHECKED_CAST")
    override fun <S : SubscriptionSeenEntity> save(entity: S): S = store.put(entity) as S

    override fun <S : SubscriptionSeenEntity> saveAll(entities: Iterable<S>): MutableList<S> =
        entities.map { save(it) }.toMutableList()

    override fun findById(id: Long): Optional<SubscriptionSeenEntity> = Optional.ofNullable(store.byId(id))

    override fun existsById(id: Long): Boolean = store.byId(id) != null

    override fun findAll(): MutableList<SubscriptionSeenEntity> = store.snapshot().toMutableList()

    override fun findAllById(ids: Iterable<Long>): MutableList<SubscriptionSeenEntity> {
        val wanted = ids.toSet()
        return store.snapshot().filter { it.id in wanted }.toMutableList()
    }

    override fun count(): Long = store.snapshot().size.toLong()

    override fun deleteById(id: Long) = store.remove { it.id == id }

    override fun delete(entity: SubscriptionSeenEntity) = deleteById(entity.id)

    override fun deleteAllById(ids: Iterable<Long>) = ids.forEach { deleteById(it) }

    override fun deleteAll(entities: Iterable<SubscriptionSeenEntity>) = entities.forEach { delete(it) }

    override fun deleteAll() = store.clear()

    override fun deleteAllInBatch(entities: Iterable<SubscriptionSeenEntity>) = deleteAll(entities)

    override fun deleteAllInBatch() = deleteAll()

    override fun deleteAllByIdInBatch(ids: Iterable<Long>) = deleteAllById(ids)

    override fun flush() = Unit

    override fun <S : SubscriptionSeenEntity> saveAndFlush(entity: S): S = save(entity)

    override fun <S : SubscriptionSeenEntity> saveAllAndFlush(entities: Iterable<S>): MutableList<S> = saveAll(entities)

    override fun getById(id: Long): SubscriptionSeenEntity = store.byId(id)!!

    @Deprecated("deprecated in Spring Data 3")
    override fun getOne(id: Long): SubscriptionSeenEntity = getById(id)

    @Deprecated("deprecated in Spring Data 3")
    override fun getReferenceById(id: Long): SubscriptionSeenEntity = getById(id)

    override fun findAll(sort: Sort): MutableList<SubscriptionSeenEntity> = findAll()

    override fun findAll(pageable: Pageable): Page<SubscriptionSeenEntity> = PageImpl(findAll(), pageable, count())

    override fun <S : SubscriptionSeenEntity> findAll(example: Example<S>): MutableList<S> =
        @Suppress("UNCHECKED_CAST")
        findAll() as MutableList<S>

    override fun <S : SubscriptionSeenEntity> findAll(example: Example<S>, sort: Sort): MutableList<S> = findAll(example)

    override fun <S : SubscriptionSeenEntity> findAll(example: Example<S>, pageable: Pageable): Page<S> =
        @Suppress("UNCHECKED_CAST")
        PageImpl(findAll() as MutableList<S>, pageable, count())

    override fun <S : SubscriptionSeenEntity> findOne(example: Example<S>): Optional<S> =
        @Suppress("UNCHECKED_CAST")
        Optional.ofNullable((findAll() as List<S>).firstOrNull())

    override fun <S : SubscriptionSeenEntity> count(example: Example<S>): Long = count()

    override fun <S : SubscriptionSeenEntity> exists(example: Example<S>): Boolean = count() > 0

    override fun <S : SubscriptionSeenEntity, R : Any> findBy(
        example: Example<S>,
        queryFunction: Function<FluentQuery.FetchableFluentQuery<S>, R>,
    ): R? = null
}

/** 内存判定仓仓库：findByGid 即 gid 级缓存查询（墓碑行不参与命中）。 */
internal class FakeTriageDecisionRepository : TriageDecisionRepository {
    private val store = InMemoryStore<TriageDecisionEntity>({ it.id }, { e, id -> e.id = id })

    override fun findByGid(gid: Long): TriageDecisionEntity? =
        store.snapshot().firstOrNull { it.gid == gid && !it.deleted }

    override fun findByGidIn(gids: Collection<Long>): List<TriageDecisionEntity> {
        val wanted = gids.toSet()
        return store.snapshot().filter { it.gid in wanted && !it.deleted }
    }

    override fun findByUsernameAndDeletedFalseOrderByCreatedAtDesc(
        username: String,
        pageable: Pageable,
    ): Page<TriageDecisionEntity> =
        PageImpl(
            store.snapshot().filter { it.username == username && !it.deleted }.sortedByDescending { it.createdAt },
            pageable,
            count(),
        )

    override fun findByUsernameAndVerdictAndDeletedFalseOrderByCreatedAtDesc(
        username: String,
        verdict: String,
        pageable: Pageable,
    ): Page<TriageDecisionEntity> =
        PageImpl(
            store.snapshot()
                .filter { it.username == username && it.verdict == verdict && !it.deleted }
                .sortedByDescending { it.createdAt },
            pageable,
            count(),
        )

    override fun countByUsernameAndVerdictAndDeletedFalse(username: String, verdict: String): Long =
        store.snapshot().count { it.username == username && it.verdict == verdict && !it.deleted }.toLong()

    override fun findByUsernameAndLastModifiedGreaterThan(
        username: String,
        lastModified: Long,
    ): List<TriageDecisionEntity> = store.snapshot().filter { it.username == username && it.lastModified > lastModified }

    override fun findBySubscriptionIdInAndDeletedFalse(subscriptionIds: Collection<Long>): List<TriageDecisionEntity> {
        val wanted = subscriptionIds.toSet()
        return store.snapshot().filter { it.subscriptionId in wanted && !it.deleted }
    }

    override fun countByScoreIsNotNull(): Long =
        store.snapshot().count { it.score != null }.toLong()

    override fun findQueuedAccepts(pageable: Pageable): Page<TriageDecisionEntity> {
        val rows = store.snapshot()
            .filter { it.verdict == "ACCEPT" && it.score != null && !it.deleted }
            .sortedWith(compareByDescending<TriageDecisionEntity> { it.score }.thenBy { it.createdAt })
        return PageImpl(rows, pageable, rows.size.toLong())
    }

    @Suppress("UNCHECKED_CAST")
    override fun <S : TriageDecisionEntity> save(entity: S): S = store.put(entity) as S

    override fun <S : TriageDecisionEntity> saveAll(entities: Iterable<S>): MutableList<S> =
        entities.map { save(it) }.toMutableList()

    override fun findById(id: Long): Optional<TriageDecisionEntity> = Optional.ofNullable(store.byId(id))

    override fun existsById(id: Long): Boolean = store.byId(id) != null

    override fun findAll(): MutableList<TriageDecisionEntity> = store.snapshot().toMutableList()

    override fun findAllById(ids: Iterable<Long>): MutableList<TriageDecisionEntity> {
        val wanted = ids.toSet()
        return store.snapshot().filter { it.id in wanted }.toMutableList()
    }

    override fun count(): Long = store.snapshot().size.toLong()

    override fun deleteById(id: Long) = store.remove { it.id == id }

    override fun delete(entity: TriageDecisionEntity) = deleteById(entity.id)

    override fun deleteAllById(ids: Iterable<Long>) = ids.forEach { deleteById(it) }

    override fun deleteAll(entities: Iterable<TriageDecisionEntity>) = entities.forEach { delete(it) }

    override fun deleteAll() = store.clear()

    override fun deleteAllInBatch(entities: Iterable<TriageDecisionEntity>) = deleteAll(entities)

    override fun deleteAllInBatch() = deleteAll()

    override fun deleteAllByIdInBatch(ids: Iterable<Long>) = deleteAllById(ids)

    override fun flush() = Unit

    override fun <S : TriageDecisionEntity> saveAndFlush(entity: S): S = save(entity)

    override fun <S : TriageDecisionEntity> saveAllAndFlush(entities: Iterable<S>): MutableList<S> = saveAll(entities)

    override fun getById(id: Long): TriageDecisionEntity = store.byId(id)!!

    @Deprecated("deprecated in Spring Data 3")
    override fun getOne(id: Long): TriageDecisionEntity = getById(id)

    @Deprecated("deprecated in Spring Data 3")
    override fun getReferenceById(id: Long): TriageDecisionEntity = getById(id)

    override fun findAll(sort: Sort): MutableList<TriageDecisionEntity> = findAll()

    override fun findAll(pageable: Pageable): Page<TriageDecisionEntity> = PageImpl(findAll(), pageable, count())

    override fun <S : TriageDecisionEntity> findAll(example: Example<S>): MutableList<S> =
        @Suppress("UNCHECKED_CAST")
        findAll() as MutableList<S>

    override fun <S : TriageDecisionEntity> findAll(example: Example<S>, sort: Sort): MutableList<S> = findAll(example)

    override fun <S : TriageDecisionEntity> findAll(example: Example<S>, pageable: Pageable): Page<S> =
        @Suppress("UNCHECKED_CAST")
        PageImpl(findAll() as MutableList<S>, pageable, count())

    override fun <S : TriageDecisionEntity> findOne(example: Example<S>): Optional<S> =
        @Suppress("UNCHECKED_CAST")
        Optional.ofNullable((findAll() as List<S>).firstOrNull())

    override fun <S : TriageDecisionEntity> count(example: Example<S>): Long = count()

    override fun <S : TriageDecisionEntity> exists(example: Example<S>): Boolean = count() > 0

    override fun <S : TriageDecisionEntity, R : Any> findBy(
        example: Example<S>,
        queryFunction: Function<FluentQuery.FetchableFluentQuery<S>, R>,
    ): R? = null
}

/** 内存过滤器仓库：移动端拉黑经 sync 上行落这里（`type` = Android SiteFilter.MODE_*）。 */
internal class FakeFilterRepository : FilterRepository {
    private val store = InMemoryStore<FilterEntity>({ it.id }, { e, id -> e.id = id })

    /** 造一行过滤器（默认启用、未删除）。 */
    fun insert(type: Int, text: String, enabled: Boolean = true, deleted: Boolean = false) =
        save(
            FilterEntity().apply {
                this.type = type
                this.text = text
                this.enabled = enabled
                this.deleted = deleted
            },
        )

    override fun findByText(text: String): FilterEntity? = store.snapshot().firstOrNull { it.text == text }

    override fun findByType(type: Int): List<FilterEntity> = store.snapshot().filter { it.type == type }

    override fun findByTypeAndText(type: Int, text: String): FilterEntity? =
        store.snapshot().firstOrNull { it.type == type && it.text == text }

    override fun findByTypeAndTextIgnoreCaseOrderByLastModifiedDesc(type: Int, text: String): List<FilterEntity> =
        store.snapshot()
            .filter { it.type == type && it.text.equals(text, ignoreCase = true) }
            .sortedByDescending { it.lastModified }

    override fun findByTypeAndEnabled(type: Int, enabled: Boolean): List<FilterEntity> =
        store.snapshot().filter { it.type == type && it.enabled == enabled }

    override fun findAllByUsernameIsNull(): List<FilterEntity> = store.snapshot().filter { it.username == null }

    override fun countByUsername(username: String): Long = store.snapshot().count { it.username == username }.toLong()

    override fun findByUsernameAndLastModifiedGreaterThan(
        username: String,
        lastModified: Long,
    ): List<FilterEntity> = store.snapshot().filter { it.username == username && it.lastModified > lastModified }

    override fun findByUsername(username: String): List<FilterEntity> =
        store.snapshot().filter { it.username == username }

    override fun findByUsernameAndDeletedTrueOrderById(username: String): List<FilterEntity> =
        store.snapshot().filter { it.username == username && it.deleted }.sortedBy { it.id }

    override fun findByDeletedTrueAndLastModifiedBefore(lastModified: Long): List<FilterEntity> =
        store.snapshot().filter { it.deleted && it.lastModified < lastModified }

    override fun countByUsernameAndDeletedFalse(username: String): Long =
        store.snapshot().count { it.username == username && !it.deleted }.toLong()

    override fun maxLastModified(): Long = store.snapshot().maxOfOrNull { it.lastModified } ?: 0L

    @Suppress("UNCHECKED_CAST")
    override fun <S : FilterEntity> save(entity: S): S = store.put(entity) as S

    override fun <S : FilterEntity> saveAll(entities: Iterable<S>): MutableList<S> =
        entities.map { save(it) }.toMutableList()

    override fun findById(id: Long): Optional<FilterEntity> = Optional.ofNullable(store.byId(id))

    override fun existsById(id: Long): Boolean = store.byId(id) != null

    override fun findAll(): MutableList<FilterEntity> = store.snapshot().toMutableList()

    override fun findAllById(ids: Iterable<Long>): MutableList<FilterEntity> {
        val wanted = ids.toSet()
        return store.snapshot().filter { it.id in wanted }.toMutableList()
    }

    override fun count(): Long = store.snapshot().size.toLong()

    override fun deleteById(id: Long) = store.remove { it.id == id }

    override fun delete(entity: FilterEntity) = deleteById(entity.id)

    override fun deleteAllById(ids: Iterable<Long>) = ids.forEach { deleteById(it) }

    override fun deleteAll(entities: Iterable<FilterEntity>) = entities.forEach { delete(it) }

    override fun deleteAll() = store.clear()

    override fun deleteAllInBatch(entities: Iterable<FilterEntity>) = deleteAll(entities)

    override fun deleteAllInBatch() = deleteAll()

    override fun deleteAllByIdInBatch(ids: Iterable<Long>) = deleteAllById(ids)

    override fun flush() = Unit

    override fun <S : FilterEntity> saveAndFlush(entity: S): S = save(entity)

    override fun <S : FilterEntity> saveAllAndFlush(entities: Iterable<S>): MutableList<S> = saveAll(entities)

    override fun getById(id: Long): FilterEntity = store.byId(id)!!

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

/** 内存下载行仓库：gid 幂等是这里的主要职责（[findAllByGid] 供服务复活查重）。 */
internal class FakeDownloadInfoRepository : DownloadInfoRepository {
    private val store = InMemoryStore<DownloadInfoEntity>({ it.id }, { e, id -> e.id = id })

    /** 造一行下载记录（等价于 addDownload 成功后的落库）。 */
    fun insert(gid: Long, label: Int, token: String, title: String?): DownloadInfoEntity =
        save(
            DownloadInfoEntity().apply {
                this.gid = gid
                this.label = label
                this.token = token
                this.title = title
            },
        )

    override fun findByGid(gid: Long): DownloadInfoEntity? = store.snapshot().lastOrNull { it.gid == gid }

    override fun findAllByGid(gid: Long): List<DownloadInfoEntity> = store.snapshot().filter { it.gid == gid }

    override fun findByLabel(label: Int): List<DownloadInfoEntity> = store.snapshot().filter { it.label == label }

    override fun findByLabelAndDeletedFalse(label: Int, pageable: Pageable): Page<DownloadInfoEntity> =
        PageImpl(store.snapshot().filter { it.label == label && !it.deleted }, pageable, count())

    override fun countByLabelAndDeletedFalse(label: Int): Long =
        store.snapshot().count { it.label == label && !it.deleted }.toLong()

    override fun findByStateAndDeletedFalse(state: Int): List<DownloadInfoEntity> =
        store.snapshot().filter { it.state == state && !it.deleted }

    override fun countByStateAndDeletedFalse(state: Int): Long =
        store.snapshot().count { it.state == state && !it.deleted }.toLong()

    override fun findAllByDeletedFalse(pageable: Pageable): Page<DownloadInfoEntity> =
        PageImpl(store.snapshot().filter { !it.deleted }, pageable, countByDeletedFalse())

    override fun countByDeletedFalse(): Long = store.snapshot().count { !it.deleted }.toLong()

    override fun findAllByDeletedFalseOrderById(): List<DownloadInfoEntity> =
        store.snapshot().filter { !it.deleted }.sortedBy { it.id }

    override fun findAllByUsernameIsNull(): List<DownloadInfoEntity> = store.snapshot().filter { it.username == null }

    override fun countByUsername(username: String): Long = store.snapshot().count { it.username == username }.toLong()

    override fun deleteByGid(gid: Long) = store.remove { it.gid == gid }

    override fun findByUsernameAndLastModifiedGreaterThan(
        username: String,
        lastModified: Long,
    ): List<DownloadInfoEntity> = store.snapshot().filter { it.username == username && it.lastModified > lastModified }

    override fun findByUsername(username: String): List<DownloadInfoEntity> =
        store.snapshot().filter { it.username == username }

    override fun findByUsernameAndDeletedTrueOrderById(username: String): List<DownloadInfoEntity> =
        store.snapshot().filter { it.username == username && it.deleted }.sortedBy { it.id }

    override fun findByDeletedTrueAndLastModifiedBefore(lastModified: Long): List<DownloadInfoEntity> =
        store.snapshot().filter { it.deleted && it.lastModified < lastModified }

    override fun countByUsernameAndDeletedFalse(username: String): Long =
        store.snapshot().count { it.username == username && !it.deleted }.toLong()

    override fun maxLastModified(): Long = store.snapshot().maxOfOrNull { it.lastModified } ?: 0L

    /** 简化搜索：label 可空过滤 + 标题大小写不敏感包含，恒只看存活行。 */
    override fun searchDownloads(label: Int?, q: String?, pageable: Pageable): Page<DownloadInfoEntity> {
        val rows = store.snapshot().filter { row ->
            !row.deleted &&
                (label == null || row.label == label) &&
                (
                    q.isNullOrEmpty() ||
                        row.title?.contains(q, ignoreCase = true) == true ||
                        row.titleJpn?.contains(q, ignoreCase = true) == true
                    )
        }
        return PageImpl(rows, pageable, rows.size.toLong())
    }

    override fun countSearchDownloads(label: Int?, q: String?): Long =
        searchDownloads(label, q, Pageable.unpaged()).totalElements

    override fun countMetadataGaps(since: Long, retryBefore: Long, commentsRetryBefore: Long): Long =
        store.snapshot().count { isCandidate(it, since, retryBefore, commentsRetryBefore) }.toLong()

    override fun countCommentGaps(commentsRetryBefore: Long): Long =
        store.snapshot().count { it.isCommentGap(commentsRetryBefore) }.toLong()

    override fun findMetadataGapsAfter(
        since: Long,
        retryBefore: Long,
        commentsRetryBefore: Long,
        afterId: Long,
        pageable: Pageable,
    ): Page<DownloadInfoEntity> {
        val rows = store.snapshot()
            .filter { isCandidate(it, since, retryBefore, commentsRetryBefore) && it.id > afterId }
            .sortedBy { it.id }
        return PageImpl(rows, pageable, rows.size.toLong())
    }

    /**
     * [DownloadInfoRepository.findMetadataGapsAfter] 的同口径谓词：存活 + 评论到期，
     * 或（未查过 / 过重试期 / 有窗口时新鲜）且任一字段残缺。评论是元数据的一部分，
     * 所以它在**外层**或里——即使字段都在，评论到期也要入选。
     */
    private fun isCandidate(row: DownloadInfoEntity, since: Long, retryBefore: Long, commentsRetryBefore: Long): Boolean =
        !row.deleted &&
            (
                row.isCommentGap(commentsRetryBefore) ||
                    (
                        (
                            row.metadataCheckedAt == 0L ||
                                row.metadataCheckedAt < retryBefore ||
                                (since > 0L && row.lastModified > since)
                            ) &&
                            row.hasFieldGap()
                        )
                    )

    private fun DownloadInfoEntity.isCommentGap(commentsRetryBefore: Long): Boolean =
        !deleted && token.isNotEmpty() && (commentsCheckedAt == 0L || commentsCheckedAt < commentsRetryBefore)

    private fun DownloadInfoEntity.hasFieldGap(): Boolean =
        titleJpn.isNullOrEmpty() ||
            title.isNullOrEmpty() ||
            uploader.isNullOrEmpty() ||
            category == 0 ||
            pages <= 0 ||
            simpleTags.isNullOrEmpty() ||
            posted.isNullOrEmpty() ||
            rating == 0f ||
            simpleLanguage.isNullOrEmpty() ||
            titleJpn == title

    override fun findAllIdsBy(label: Int?, q: String?, pageable: Pageable): Page<Long> =
        PageImpl(searchDownloads(label, q, pageable).content.map { it.id }, pageable, 0)

    override fun findTitlesByLabel(label: Int?): List<DownloadInfoRepository.TitleProjection> =
        store.snapshot().filter { !it.deleted && (label == null || it.label == label) }.map { row -> projection(row) }

    private fun projection(row: DownloadInfoEntity) = object : DownloadInfoRepository.TitleProjection {
        override val id: Long get() = row.id
        override val title: String? get() = row.title
        override val titleJpn: String? get() = row.titleJpn
        override val simpleTags: String? get() = row.simpleTags
        override val time: Long get() = row.time
    }

    @Suppress("UNCHECKED_CAST")
    override fun <S : DownloadInfoEntity> save(entity: S): S = store.put(entity) as S

    override fun <S : DownloadInfoEntity> saveAll(entities: Iterable<S>): MutableList<S> =
        entities.map { save(it) }.toMutableList()

    override fun findById(id: Long): Optional<DownloadInfoEntity> = Optional.ofNullable(store.byId(id))

    override fun existsById(id: Long): Boolean = store.byId(id) != null

    override fun findAll(): MutableList<DownloadInfoEntity> = store.snapshot().toMutableList()

    override fun findAllById(ids: Iterable<Long>): MutableList<DownloadInfoEntity> {
        val wanted = ids.toSet()
        return store.snapshot().filter { it.id in wanted }.toMutableList()
    }

    override fun count(): Long = store.snapshot().size.toLong()

    override fun deleteById(id: Long) = store.remove { it.id == id }

    override fun delete(entity: DownloadInfoEntity) = deleteById(entity.id)

    override fun deleteAllById(ids: Iterable<Long>) = ids.forEach { deleteById(it) }

    override fun deleteAll(entities: Iterable<DownloadInfoEntity>) = entities.forEach { delete(it) }

    override fun deleteAll() = store.clear()

    override fun deleteAllInBatch(entities: Iterable<DownloadInfoEntity>) = deleteAll(entities)

    override fun deleteAllInBatch() = deleteAll()

    override fun deleteAllByIdInBatch(ids: Iterable<Long>) = deleteAllById(ids)

    override fun flush() = Unit

    override fun <S : DownloadInfoEntity> saveAndFlush(entity: S): S = save(entity)

    override fun <S : DownloadInfoEntity> saveAllAndFlush(entities: Iterable<S>): MutableList<S> = saveAll(entities)

    override fun getById(id: Long): DownloadInfoEntity = store.byId(id)!!

    @Deprecated("deprecated in Spring Data 3")
    override fun getOne(id: Long): DownloadInfoEntity = getById(id)

    @Deprecated("deprecated in Spring Data 3")
    override fun getReferenceById(id: Long): DownloadInfoEntity = getById(id)

    override fun findAll(sort: Sort): MutableList<DownloadInfoEntity> = findAll()

    override fun findAll(pageable: Pageable): Page<DownloadInfoEntity> = PageImpl(findAll(), pageable, count())

    override fun <S : DownloadInfoEntity> findAll(example: Example<S>): MutableList<S> =
        @Suppress("UNCHECKED_CAST")
        findAll() as MutableList<S>

    override fun <S : DownloadInfoEntity> findAll(example: Example<S>, sort: Sort): MutableList<S> = findAll(example)

    override fun <S : DownloadInfoEntity> findAll(example: Example<S>, pageable: Pageable): Page<S> =
        @Suppress("UNCHECKED_CAST")
        PageImpl(findAll() as MutableList<S>, pageable, count())

    override fun <S : DownloadInfoEntity> findOne(example: Example<S>): Optional<S> =
        @Suppress("UNCHECKED_CAST")
        Optional.ofNullable((findAll() as List<S>).firstOrNull())

    override fun <S : DownloadInfoEntity> count(example: Example<S>): Long = count()

    override fun <S : DownloadInfoEntity> exists(example: Example<S>): Boolean = count() > 0

    override fun <S : DownloadInfoEntity, R : Any> findBy(
        example: Example<S>,
        queryFunction: Function<FluentQuery.FetchableFluentQuery<S>, R>,
    ): R? = null
}

/**
 * 下载服务假件：`addDownload` 按 gid 幂等（同一 gid 已有活行 → false，不再插行），
 * `startDownload` 只记账。其余构造参数用 mock 占位——本测试只关心这两个方法。
 */
internal class FakeDownloadService(
    private val repo: FakeDownloadInfoRepository,
) : DownloadService(
    downloadRepository = repo,
    labelRepository = mock(DownloadLabelRepository::class.java),
    config = SiteCoreConfigProperties(),
    eventPublisher = mock(ApplicationEventPublisher::class.java),
    imageCacheService = mock(ImageCacheService::class.java),
    sessionManager = mock(SiteSessionManager::class.java),
    galleryLookup = mock(GalleryLookupService::class.java),
    serverConfigService = mock(ServerConfigService::class.java),
    availability = mock(EhAvailabilityService::class.java),
    downloadDirIndex = mock(DownloadDirIndex::class.java),
    historyRepository = mock(HistoryInfoRepository::class.java),
    usernameProvider = CurrentUsernameProvider(),
) {

    val addCalls = mutableListOf<DownloadAddRequest>()
    val startCalls = mutableListOf<Long>()
    var addResult = true
    var startResult = true

    override fun addDownload(request: DownloadAddRequest): Boolean {
        addCalls += request
        if (!addResult) return false
        if (repo.findAllByGid(request.gid).isNotEmpty()) return false
        repo.insert(request.gid, request.label, request.token, request.title)
        return true
    }

    override fun startDownload(id: Long): Boolean {
        startCalls += id
        return startResult
    }
}
