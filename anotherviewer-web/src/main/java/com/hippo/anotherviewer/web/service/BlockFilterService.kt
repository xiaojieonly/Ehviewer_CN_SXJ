package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteFilter
import com.hippo.anotherviewer.web.config.CurrentUsernameProvider
import com.hippo.anotherviewer.web.entity.FilterEntity
import com.hippo.anotherviewer.web.repository.FilterRepository
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

/**
 * 移动端「拉黑」在服务端的执行入口。
 *
 * Android 的 `client/SiteFilter.java`（`MODE_TITLE/UPLOADER/TAG/TAG_NAMESPACE`）写入
 * 本地 `FILTER` 表，经 `WebUiSyncEngine` 全量上行落服务端 `filter` 表
 * （`SyncService.applyFilterFields`：`type = dto.mode`）。同步链路早已存在，但服务端
 * 此前**没有任何执行侧消费者**——订阅刷新拉到的作品完全无视用户在手机上拉黑过的
 * 标题/上传者/标签，自动下载会把它们照样收进来。
 *
 * ## 两条消费路径
 *
 * 1. **全局列表**（[install]）：规则注入 core [SiteFilter]，由
 *    `SiteEngine.fillGalleryList` 在每次列表解析后统一过滤——搜索、首页最新、
 *    热门、排行榜、订阅刷新全都在内。这是"拉黑是全局的"那条约定的落点。
 *    **详情页/图片页/阅读器不经过列表路径**，所以按链接直接打开某部作品永远
 *    不受影响（用户显式访问 = 显式意图）。
 * 2. **订阅规则引擎**（[snapshot]）：`SubscriptionRuleEngine.evaluate` 把拉黑
 *    当作最高优先级硬拒，连"规则本无谓词"的纯拉取流也挡。
 *
 * ## 为什么规则引擎还要自己判一遍
 *
 * core 那层过滤发生在**列表解析之后、候选进入规则引擎之前**，理论上已经拦干净了。
 * 但规则引擎是纯函数、可单测、也是"这条为什么被拒"的可追溯点（理由写进
 * `triage_decision.rationale`）。两处都判的代价只是几个字符串比较，换来的是
 * 不依赖调用方是否走过列表路径这个隐含前提。
 *
 * 墓碑（`deleted`）与停用（`enabled=false`）行不参与——与 Android 在匹配时
 * 检查 `enable` 等价。
 */
@Service
class BlockFilterService(
    private val filterRepository: FilterRepository,
    private val syncClock: SyncClock,
    private val usernameProvider: CurrentUsernameProvider,
    private val syncService: SyncService,
    /** 读订阅规则，判断标签数据是否被规则消费（决定要不要补拉 gdata）。 */
    private val ruleRepository: com.hippo.anotherviewer.web.repository.SubscriptionRuleRepository,
) {

    private val logger = LoggerFactory.getLogger(BlockFilterService::class.java)

    /** 当前生效的拉黑快照（每轮刷新取一次，逐候选只做内存比对）。 */
    fun snapshot(): BlockedFilters {
        val rows = activeRows()
        return BlockedFilters(
            titles = rows.textsOf(MODE_TITLE),
            uploaders = rows.textsOf(MODE_UPLOADER),
            tags = rows.textsOf(MODE_TAG),
            tagNamespaces = rows.textsOf(MODE_TAG_NAMESPACE),
        )
    }

    /**
     * 把当前拉黑装进 core 过滤器，返回生效条数。
     *
     * 每次同步写入后（以及启动时）调用一次。过滤器是全局静态状态，所以这里
     * **整表替换**而不是增量合并——用户在手机上删掉一条拉黑，下一次安装必须
     * 让它消失。
     */
    fun install(): Int {
        val rows = activeRows()
        val rules = rows.mapNotNull { row ->
            val text = row.text.trim()
            if (text.isEmpty()) null else SiteFilter.Rule(row.type, normalize(row.type, text))
        }
        SiteFilter.install(rules)
        // 订阅规则是否也在吃标签：决定要不要为标签去补拉 gdata（列表只带预览子集）。
        // 只设标签拉黑、没写标签规则时，原先纯靠拉黑触发补拉属于巧合。
        SiteFilter.setTagsConsumedByRules(rulesConsumeTags())
        logger.info(
            "拉黑过滤器已安装：{} 条（标题 {} / 上传者 {} / 标签 {} / 命名空间 {}）",
            rules.size,
            rules.count { it.mode == MODE_TITLE },
            rules.count { it.mode == MODE_UPLOADER },
            rules.count { it.mode == MODE_TAG },
            rules.count { it.mode == MODE_TAG_NAMESPACE },
        )
        return rules.size
    }

    /**
     * 是否存在「会用到标签」的启用规则。
     *
     * 判据：扁平字段里写了 includeTags/excludeTags，或设了逻辑表达式（表达式
     * 可能引用 tag 谓词——保守起见一律视为需要）。读到损坏的 params 时也按
     * 需要处理：宁可多拉一次 gdata，也不要让标签谓词静默失明。
     */
    private fun rulesConsumeTags(): Boolean =
        runCatching {
            ruleRepository.findByEnabledTrueAndDeletedFalseOrderByIdAsc().any { rule ->
                val params = rule.params
                if (params.isNullOrBlank()) return@any false
                if (params.contains("\"expr\"")) return@any true
                params.contains("\"includeTags\":[") || params.contains("\"excludeTags\":[")
            }
        }.getOrDefault(true)

    /**
     * 启动即装一次：`filter` 表里的行是上次同步留下的，不需要等下一次 App 上行。
     * 失败不致命（过滤器保持空 = 不过滤，与接入前的行为一致）。
     */
    @PostConstruct
    fun startupInstall() {
        runCatching { install() }.onFailure {
            logger.warn("启动安装拉黑过滤器失败（后续同步会重试）：{}", it.message)
        }
    }

    /**
     * 同步写入后重装（`filter` 实体有生效变更才装）。
     *
     * AFTER_COMMIT：事务回滚时不能把没落库的拉黑装进过滤器。`fallbackExecution`
     * 让非事务上下文（回收站恢复/清除走的是另一条路径）也能触发。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    fun onSyncUpdate(event: SyncUpdateEvent) {
        if (event.counts["filters"] == null) return
        runCatching { install() }.onFailure {
            logger.warn("同步后重装拉黑过滤器失败（保持上一版）：{}", it.message)
        }
    }

    /**
     * 从 WebUI 新增一条拉黑（手机端「Block the uploader / Block the tag」的等价物）。
     *
     * 与手机端共写同一张 `filter` 表：来源标记为 "server"（`platformOf` 归 web 侧），
     * 所以随 sync 会回显到手机，两端口径一致。已存在同 (type,text) 的行则复活它，
     * 不新增重复行——同步合并按业务键去重，重复行只会让以后所有查询都要容错。
     *
     * @return 写入后的生效条数
     */
    @Transactional
    fun add(type: Int, text: String): Int {
        val normalized = normalize(type, text.trim())
        if (normalized.isEmpty()) return activeRows().size
        val existing = filterRepository
            .findByTypeAndTextIgnoreCaseOrderByLastModifiedDesc(type, normalized)
            .firstOrNull()
        if (existing != null) {
            existing.text = normalized
            existing.enabled = true
            existing.deleted = false
            existing.lastModified = syncClock.next()
            if (existing.username == null) existing.username = usernameProvider.currentUsername()
            filterRepository.save(existing)
        } else {
            filterRepository.save(
                FilterEntity().apply {
                    this.type = type
                    this.text = normalized
                    enabled = true
                    deleted = false
                    lastModified = syncClock.next()
                    username = usernameProvider.currentUsername()
                },
            )
        }
        syncService.stampServerProvenance(
            usernameProvider.currentUsername(),
            SyncService.TAG_FILTER,
            SyncService.filterKey(type, normalized),
        )
        install()
        return activeRows().size
    }

    /**
     * 从 WebUI 撤销一条拉黑（墓碑化，与手机端删除同语义）。
     *
     * @return 是否命中了一行（未命中按幂等 no-op 处理）
     */
    @Transactional
    fun remove(type: Int, text: String): Boolean {
        val normalized = normalize(type, text.trim())
        val existing = filterRepository
            .findByTypeAndTextIgnoreCaseOrderByLastModifiedDesc(type, normalized)
            .firstOrNull { !it.deleted }
        if (existing == null) return false
        existing.deleted = true
        existing.lastModified = syncClock.next()
        filterRepository.save(existing)
        syncService.stampServerProvenance(
            usernameProvider.currentUsername(),
            SyncService.TAG_FILTER,
            SyncService.filterKey(type, normalized),
        )
        install()
        return true
    }

    /** 生效行（墓碑与停用除外）——所有读路径的统一入口。 */
    private fun activeRows(): List<FilterEntity> =
        filterRepository.findAll().filter { !it.deleted && it.enabled }

    private fun List<FilterEntity>.textsOf(type: Int): List<String> =
        filter { it.type == type }
            .map { it.text.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()

    /** 标题/标签/命名空间按小写比较；上传者保留原串（比较时忽略大小写）。 */
    private fun normalize(type: Int, text: String): String =
        if (type == MODE_UPLOADER) text else text.lowercase()

    /** 与 Android `SiteFilter.MODE_*` 常量同值（同步上行时 `type = mode`）。 */
    companion object {
        const val MODE_TITLE = 0
        const val MODE_UPLOADER = 1
        const val MODE_TAG = 2
        const val MODE_TAG_NAMESPACE = 3
    }
}

/**
 * 移动端拉黑快照（[BlockFilterService.snapshot] 的产物）。
 *
 * 四个列表都已归一化（小写、去空白、去重）；`uploaders` 保留原串以便精确比较。
 */
data class BlockedFilters(
    val titles: List<String> = emptyList(),
    val uploaders: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val tagNamespaces: List<String> = emptyList(),
) {
    fun isEmpty(): Boolean =
        titles.isEmpty() && uploaders.isEmpty() && tags.isEmpty() && tagNamespaces.isEmpty()

    companion object {
        /** 无拉黑（服务未接线/无数据时的等价物）。 */
        val NONE = BlockedFilters()
    }
}
