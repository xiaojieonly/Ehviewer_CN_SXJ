package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.web.dto.*
import com.hippo.anotherviewer.web.entity.*
import com.hippo.anotherviewer.web.repository.*
import org.springframework.context.ApplicationEventPublisher
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest

private const val SKEW_TOLERANCE = 5000L

/** 平台判定（契约 v2 §1.4）：deviceId 前缀 `android-` → android，其余（`web-`、`server-` 等）→ web 侧。 */
private enum class SyncPlatform { ANDROID, WEB }

private fun platformOf(deviceId: String): SyncPlatform =
    if (deviceId.startsWith("android-")) SyncPlatform.ANDROID else SyncPlatform.WEB

@Service
class SyncService(
    private val favoriteRepository: LocalFavoriteInfoRepository,
    private val historyRepository: HistoryInfoRepository,
    private val downloadRepository: DownloadInfoRepository,
    private val bookmarkRepository: BookmarkInfoRepository,
    private val filterRepository: FilterRepository,
    private val quickSearchRepository: QuickSearchRepository,
    private val downloadLabelRepository: DownloadLabelRepository,
    private val deviceRepository: SyncDeviceRepository,
    private val preferenceRepository: UserPreferenceRepository,
    private val preferenceService: UserPreferenceService,
    private val serverConfig: ServerConfigService,
    private val ehSessionRepository: EhSessionRepository,
    private val siteSessionManager: SiteSessionManager,
    // v4（WP2）：服务器统一打戳时钟 + 事务提交后广播 sync.update 的事件通道。
    private val syncClock: SyncClock,
    private val eventPublisher: ApplicationEventPublisher,
) {

    private val logger = org.slf4j.LoggerFactory.getLogger(SyncService::class.java)

    // ---- SyncPolicy（契约 v2 §8，ADR-0003 D1/D2/D3/D4） ----

    /**
     * 当前策略；存储值被篡改/越界时回退契约缺省（v4: lww / 1 / 10s）。
     * 缺省从 device_priority 改为 lww 属 v4 语义基线调整（ServerConfigService
     * initDefaults 同步改默认值 + 一次性迁移存量 device_priority）。
     */
    fun currentPolicy(): SyncPolicyDto = SyncPolicyDto(
        conflictStrategy = ConflictStrategy.fromWire(
            serverConfig.get(ServerConfigService.KEY_SYNC_CONFLICT_STRATEGY, ConflictStrategy.LWW.wire)
        ) ?: ConflictStrategy.LWW,
        clientTier = serverConfig.get(ServerConfigService.KEY_SYNC_CLIENT_TIER, "1")
            .toIntOrNull()?.takeIf { it in CLIENT_TIER_RANGE } ?: CLIENT_TIER_DEFAULT,
        autoSyncIntervalSec = serverConfig.get(ServerConfigService.KEY_SYNC_AUTO_SYNC_INTERVAL_SEC, "10")
            .toIntOrNull()?.takeIf { it >= 0 } ?: AUTO_SYNC_INTERVAL_SEC_DEFAULT,
    )

    /** §8 校验：非法值 → 返回错误消息；合法 → null。conflictStrategy 由 Jackson 反序列化约束为枚举。 */
    fun validatePolicy(policy: SyncPolicyDto): String? = when {
        policy.clientTier !in CLIENT_TIER_RANGE -> "clientTier must be one of $CLIENT_TIER_RANGE"
        policy.autoSyncIntervalSec < 0 -> "autoSyncIntervalSec must be >= 0"
        else -> null
    }

    /**
     * 持久化 policy（等价 PUT，跨重启）。调用方须先过 [validatePolicy]。
     * android push 携带 policy 时走此路径（D2 权威覆盖）；WebUI PUT 亦走此路径，
     * 但会被下一次携带 policy 的 android push 覆盖（UI 须明示，契约 §8）。
     */
    fun updatePolicy(policy: SyncPolicyDto): SyncPolicyDto {
        validatePolicy(policy)?.let { throw IllegalArgumentException(it) }
        serverConfig.set(ServerConfigService.KEY_SYNC_CONFLICT_STRATEGY, policy.conflictStrategy.wire)
        serverConfig.set(ServerConfigService.KEY_SYNC_CLIENT_TIER, policy.clientTier.toString())
        serverConfig.set(ServerConfigService.KEY_SYNC_AUTO_SYNC_INTERVAL_SEC, policy.autoSyncIntervalSec.toString())
        return policy
    }

    @Transactional
    fun push(request: SyncPushRequest, username: String): SyncPushResponse {
        // D2（契约 §8）：android 平台 push 携带 policy = 权威覆盖并立即持久化（等价 PUT）；
        // 策略即时生效于其后的 merge——本次 push 的实体即按新策略合并（切换不追溯已收敛数据）。
        // web 端 push 携带 policy：忽略该字段——WebUI 改策略走 PUT /sync/policy，
        // 且会被下一次 android push 覆盖，push 通道不作为 web 的策略入口（契约 §8）。
        request.policy?.let { policy ->
            if (platformOf(request.deviceId) == SyncPlatform.ANDROID) updatePolicy(policy)
        }
        val strategy = currentPolicy().conflictStrategy

        adoptNullOwnership(username)
        // 生效写入数 = counts 派生和（见下）：merge 返回 true = 该键本次生效写入，
        // 返回 false = 未生效。create（活行/墓碑新建）/覆盖存量/复活墓碑/存量行墓碑化
        // （bump）均计 true，不再区分「create」与「冲突性覆盖」（2026-10 保真度修复前
        // create 路径返回 false，新建实体的 push 事件 counts 为空，WebUI 收不到失效通知）。
        var conflicts = 0
        // v4 §1.3/§5.1「到达戳」：每请求一个服务器单调时钟值，到达即重打戳全部
        // 入参的 lastModified。此后所有合并比较（B 判据 / soft 删除仲裁 / A/C
        // 同平台回退 / preferences 门控）的两侧都在同一服务器时钟域（契约要求
        // 「双行直接比较，无 skew」）；客户端上送值仅作诊断参考，不参与任何
        // 仲裁——时钟漂移不再影响胜负，且每批事务共享同一到达戳，落库比较
        // 严格按服务器收到的先后（clock.next() 单调 ⇒ 后到批的到达戳 > 先到批）。
        val arrival = syncClock.next()
        val e = request.entities.copy(
            favorites = request.entities.favorites.map { it.copy(lastModified = arrival) },
            history = request.entities.history.map { it.copy(lastModified = arrival) },
            downloads = request.entities.downloads.map { it.copy(lastModified = arrival) },
            bookmarks = request.entities.bookmarks.map { it.copy(lastModified = arrival) },
            filters = request.entities.filters.map { it.copy(lastModified = arrival) },
            quickSearches = request.entities.quickSearches.map { it.copy(lastModified = arrival) },
            downloadLabels = request.entities.downloadLabels.map { it.copy(lastModified = arrival) },
            ehSession = request.entities.ehSession.map { it.copy(lastModified = arrival) },
            preferences = request.entities.preferences?.copy(lastModified = arrival),
        )
        val pushDeviceId = request.deviceId
        // v4（WP2）：本次 push 各实体「生效写入」计数（merge 返回 true / preferences
        // 实际写入），事务提交后随 SyncUpdateEvent 广播到 /topic/sync（SyncUpdateHandler）。
        // 2026-10 保真度修复：merge 的 true 语义统一为「该键本次生效写入」——create
        // （活行/墓碑 create）/覆盖/复活均计 1；此前 create 成功路径返回 false，
        // 新建实体不进 counts，WebUI 收不到失效通知。
        val counts = LinkedHashMap<String, Int>()
        fun count(key: String, applied: Int) {
            if (applied > 0) counts[key] = applied
        }

        count("favorites", e.favorites.sumOf { if (mergeFavorite(it, username, strategy, pushDeviceId)) 1 else 0 })
        count("history", e.history.sumOf { if (mergeHistory(it, username, strategy, pushDeviceId)) 1 else 0 })
        count("downloads", e.downloads.sumOf { if (mergeDownload(it, username, strategy, pushDeviceId)) 1 else 0 })
        count("bookmarks", e.bookmarks.sumOf { if (mergeBookmark(it, username, strategy, pushDeviceId)) 1 else 0 })
        count("filters", e.filters.sumOf { if (mergeFilter(it, username, strategy, pushDeviceId)) 1 else 0 })
        count("quickSearches", e.quickSearches.sumOf { if (mergeQuickSearch(it, username, strategy, pushDeviceId)) 1 else 0 })
        count("downloadLabels", e.downloadLabels.sumOf { if (mergeDownloadLabel(it, username, strategy, pushDeviceId)) 1 else 0 })
        // ehSession（ADR-0004）：单例 LWW、策略独立，不参与 conflictStrategy。
        count("ehSession", e.ehSession.sumOf { if (mergeEhSession(it, pushDeviceId)) 1 else 0 })

        val prefApplied = e.preferences?.let { pref ->
            // v4：preferences 的 updatedAt 由服务器 syncClock 打戳（客户端上送值不落库），
            // LWW 门 `incoming.lastModified < existing.updatedAt → 丢弃`（同戳后到胜）。
            // preferences 不受 conflictStrategy 影响（契约 §1.3，ADR-0001：后同步者即最终设置）。
            preferenceService.replace(username, pref.preferences, pref.deviceId, pref.lastModified)
        } ?: false
        count("preferences", if (prefApplied) 1 else 0)

        // conflicts 字段 = counts 的派生和（生效写入数，不再区分 create/覆盖）；
        // preferences 计 1 仅供失效广播，不计入 conflicts（保持 v2 响应语义）。
        conflicts = counts.filterKeys { it != "preferences" }.values.sum()
        // v4：serverTimestamp 与 updateDevice 用同一 clock.next() 值（保持等式：
        // push 响应的 serverTimestamp == 设备行 lastSyncTimestamp == 本次写入水位）。
        val now = syncClock.next()
        updateDevice(request.deviceId, now, username)

        // 事务提交后广播（handler 为 AFTER_COMMIT，回滚不发）。
        eventPublisher.publishEvent(SyncUpdateEvent(deviceId = request.deviceId, counts = counts, serverTimestamp = now))
        return SyncPushResponse(success = true, serverTimestamp = now, conflicts = conflicts)
    }

    fun pull(since: Long, username: String, deviceId: String = ""): SyncPullResponse {
        adoptNullOwnership(username)
        val now = syncClock.next()
        if (deviceId.isNotEmpty()) updateDevice(deviceId, now, username)
        val prefEntity = preferenceRepository.findByUsername(username)
        // H-3: 增量拉取走 (username, lastModified) 派生查询，不再 findAll 全表扫描后内存过滤。
        // since == 0 是全量拉取：lastModified=0 的合法记录（如 time=0 的旧下载记录）必须一并
        // 返回，故用 findByUsername（不过滤 lastModified），不得回归 H-3 的 since=0 边界。
        //
        // v4（WP2）：增量下界回退 PULL_OVERLAP_MS——吸收「与上次 pull 并发提交」的行：那些行
        // 的戳可能 <= 客户端水位（响应 serverTimestamp 在提交前分配），只按 since 严格过滤会
        // 永久漏发。客户端按 (lastModified <= 自身水位) 幂等吸收回声，重复下发无副作用。
        val sinceWithOverlap = (since - PULL_OVERLAP_MS).coerceAtLeast(0L)
        fun <T> select(full: (String) -> List<T>, delta: (String, Long) -> List<T>): List<T> =
            if (since == 0L) full(username) else delta(username, sinceWithOverlap)
        val favorites = select(favoriteRepository::findByUsername, favoriteRepository::findByUsernameAndLastModifiedGreaterThan)
        val history = select(historyRepository::findByUsername, historyRepository::findByUsernameAndLastModifiedGreaterThan)
        val downloads = select(downloadRepository::findByUsername, downloadRepository::findByUsernameAndLastModifiedGreaterThan)
        val bookmarks = select(bookmarkRepository::findByUsername, bookmarkRepository::findByUsernameAndLastModifiedGreaterThan)
        val filters = select(filterRepository::findByUsername, filterRepository::findByUsernameAndLastModifiedGreaterThan)
        val quickSearches = select(quickSearchRepository::findByUsername, quickSearchRepository::findByUsernameAndLastModifiedGreaterThan)
        val downloadLabels = select(downloadLabelRepository::findByUsername, downloadLabelRepository::findByUsernameAndLastModifiedGreaterThan)
        // M-14: wire 上的 label 是标签名，落库是 download_label.id；一次拉取只解析一次 id→名字映射。
        val labelNames = downloadLabels.mapNotNull { l -> if (l.id == 0L) null else l.id.toInt() to l.label }.toMap()
        // ehSession（ADR-0004）：单例行；增量语义 = 仅当 lastModified > since（含 overlap）才返回
        // （since=0 全量）。与 7 类实体同一 overlap 口径，避免并发提交的会话行漏发。
        val ehSessionDto = siteSessionManager.loadSyncEhSession()
        val ehSessions = if (ehSessionDto != null &&
            (since == 0L || ehSessionDto.lastModified > sinceWithOverlap)
        ) {
            listOf(ehSessionDto)
        } else {
            emptyList()
        }
        // v2: deviceId 回显行级来源（last-writer），供客户端按策略本地 merge（契约 §6.2）；
        // 无来源记录的旧行保持 "server"（platformOf 归 web 侧，契约 §1.4）。
        val entities = SyncEntityCollection(
            favorites = favorites.map { it.toSyncFavoriteDto(provenanceOf(username, TAG_FAVORITE, it.gid.toString())) },
            history = history.map { it.toSyncHistoryDto(provenanceOf(username, TAG_HISTORY, it.gid.toString())) },
            downloads = downloads.map { it.toSyncDownloadDto(labelNames, provenanceOf(username, TAG_DOWNLOAD, it.gid.toString())) },
            bookmarks = bookmarks.map { it.toSyncBookmarkDto(provenanceOf(username, TAG_BOOKMARK, it.gid.toString())) },
            filters = filters.map { it.toSyncFilterDto(provenanceOf(username, TAG_FILTER, filterKey(it.type, it.text))) },
            quickSearches = quickSearches.map { it.toSyncQuickSearchDto(provenanceOf(username, TAG_QUICK_SEARCH, it.name)) },
            downloadLabels = downloadLabels.map { it.toSyncDownloadLabelDto(provenanceOf(username, TAG_DOWNLOAD_LABEL, it.label)) },
            ehSession = ehSessions,
            preferences = SyncPreferencesDto(
                preferences = preferenceService.getRaw(username),
                lastModified = prefEntity?.updatedAt ?: 0,
                deviceId = prefEntity?.updatedBy ?: "",
            ),
        )
        // v2: pull 附当前 policy（契约 §8）；旧客户端忽略未知字段。
        return SyncPullResponse(entities = entities, serverTimestamp = now, policy = currentPolicy())
    }

    fun status(username: String): SyncStatusResponse {
        val devices = deviceRepository.findAll().filter { it.username == username }
        val lastSync = devices.maxOfOrNull { it.lastSyncTimestamp } ?: 0L
        return SyncStatusResponse(
            lastSyncTimestamp = lastSync,
            connectedDevices = devices.map {
                ConnectedDeviceDto(
                    deviceId = it.deviceId,
                    deviceName = it.deviceName,
                    platform = it.platform,
                    lastSeen = it.lastSeen,
                )
            },
            entityCounts = EntityCountsDto(
                // v4：status 只数存活行（墓碑是同步删除的传播载体，不是用户数据）。
                favorites = favoriteRepository.countByUsernameAndDeletedFalse(username),
                history = historyRepository.countByUsernameAndDeletedFalse(username),
                downloads = downloadRepository.countByUsernameAndDeletedFalse(username),
                bookmarks = bookmarkRepository.countByUsernameAndDeletedFalse(username),
                filters = filterRepository.countByUsernameAndDeletedFalse(username),
                quickSearches = quickSearchRepository.countByUsernameAndDeletedFalse(username),
                downloadLabels = downloadLabelRepository.countByUsernameAndDeletedFalse(username),
                ehSession = if (ehSessionRepository.findByUsername(SiteSessionManager.EH_SESSION_OWNER)?.deleted == false) 1 else 0,
            ),
        )
    }

    fun listDevices(username: String): List<DeviceInfoDto> =
        deviceRepository.findAll()
            .filter { it.username == username }
            .map {
                DeviceInfoDto(
                    deviceId = it.deviceId,
                    deviceName = it.deviceName ?: it.deviceId,
                    platform = it.platform,
                    pairedAt = it.pairedAt,
                    lastSeen = it.lastSeen,
                )
            }
            .sortedByDescending { it.pairedAt }

    // ---- Ownership migration ----

    /**
     * Legacy rows (created before per-user scoping) have a null username.
     * The first user to sync claims them by stamping their username and a
     * minimal lastModified so the very first pull (since = 0) delivers them.
     */
    private fun adoptNullOwnership(username: String) {
        // MASTER-2026-08-22 P3：迁移完成后短路。NULL 行收养是一次性数据迁移，
        // 但此前每次 push/pull 都做 7 张表的全表 NULL 扫描，迁移完成后是纯开销。
        // 标志按 username 记录（多用户场景换人首同步仍会完整扫一遍）；导入/还原
        // 均显式落 username，不会再生 NULL 行——若手工恢复出 NULL 行，删除
        // server_config 键 sync.ownership.adopted.<user> 即可重触发。
        val flagKey = "$KEY_SYNC_OWNERSHIP_ADOPTED.$username"
        if (serverConfig.getBoolean(flagKey, false)) return
        fun <T : Any> adopt(list: List<T>, setOwner: (T, String) -> Unit, save: (T) -> Unit) {
            list.forEach {
                setOwner(it, username)
                save(it)
            }
        }
        adopt(favoriteRepository.findAllByUsernameIsNull(), { e, u -> e.username = u; e.lastModified = maxOf(e.lastModified, 1L) }, { favoriteRepository.save(it) })
        adopt(historyRepository.findAllByUsernameIsNull(), { e, u -> e.username = u; e.lastModified = maxOf(e.lastModified, 1L) }, { historyRepository.save(it) })
        adopt(downloadRepository.findAllByUsernameIsNull(), { e, u -> e.username = u; e.lastModified = maxOf(e.lastModified, 1L) }, { downloadRepository.save(it) })
        adopt(bookmarkRepository.findAllByUsernameIsNull(), { e, u -> e.username = u; e.lastModified = maxOf(e.lastModified, 1L) }, { bookmarkRepository.save(it) })
        adopt(filterRepository.findAllByUsernameIsNull(), { e, u -> e.username = u; e.lastModified = maxOf(e.lastModified, 1L) }, { filterRepository.save(it) })
        adopt(quickSearchRepository.findAllByUsernameIsNull(), { e, u -> e.username = u; e.lastModified = maxOf(e.lastModified, 1L) }, { quickSearchRepository.save(it) })
        adopt(downloadLabelRepository.findAllByUsernameIsNull(), { e, u -> e.username = u; e.lastModified = maxOf(e.lastModified, 1L) }, { downloadLabelRepository.save(it) })
        // 复核一遍：全部仓库均无剩余 NULL 行才置位（并发写入理论上可能再生）。
        val remaining = favoriteRepository.findAllByUsernameIsNull().isNotEmpty() ||
            historyRepository.findAllByUsernameIsNull().isNotEmpty() ||
            downloadRepository.findAllByUsernameIsNull().isNotEmpty() ||
            bookmarkRepository.findAllByUsernameIsNull().isNotEmpty() ||
            filterRepository.findAllByUsernameIsNull().isNotEmpty() ||
            quickSearchRepository.findAllByUsernameIsNull().isNotEmpty() ||
            downloadLabelRepository.findAllByUsernameIsNull().isNotEmpty()
        if (!remaining) {
            serverConfig.setBoolean(flagKey, true)
            logger.info("Legacy null-username rows fully adopted for user '{}'; future scans short-circuited", username)
        }
    }

    /** True when the row is unowned or owned by [username] (never another user's). */
    private fun <T> ownedBy(existing: T?, username: String, owner: (T) -> String?): T? {
        if (existing == null) return null
        val ownerName = owner(existing)
        return if (ownerName == null || ownerName == username) existing else null
    }

    // ---- Merge strategies (per contracts/sync-conflict-rules.md v2) ----
    //
    // 所有 merge 带 strategy 参数（§1.4）。v4 基线：默认策略 = B（lww），其判据改为
    // 纯服务器戳 LWW —— `lwwIncomingWins` = `incoming.lastModified >= existing.lastModified`
    // （同戳后到胜，无 skew 容忍、无实体 tie-break、无 union 保留：删除墓碑与活行
    // 同样按戳仲裁，新墓碑胜旧活行、新活行胜旧墓碑）。A/C 策略代码级保留：跨平台
    // 无条件优先端胜；同平台回退保留 v1 完整语义（skew ±5s 比较 + 实体 tie-break/bias）。
    //
    // 返回值约定（2026-10 保真度修复）：true = 该键本次生效写入——create（活行/墓碑
    // 新建）、覆盖存量、复活墓碑、存量行墓碑化（bump）均计 true；false = 未生效（仲裁
    // 失败/保留存量/优先端保留/他人已占该键）。push 的 counts/conflicts 即 true 的
    // 派生和，不再区分「create」与「冲突性覆盖」（旧惯例 true = 与存量冲突性覆盖，
    // create 路径返回 false，新建实体的失效通知因此丢失）。已知例外（保持现状）：
    // mergeEhSession 委托的 [SiteSessionManager.applySyncEhSession]（其 create/墓碑
    // 路径返回 false；ehSession 无 WebUI 列表消费方，失效通知缺位无实害）。

    /**
     * Favorites: union merge with soft-delete tombstones; 删除/复活按 §3.8 soft 实体规则。
     * 返回值 = 该键本次生效写入（create/覆盖/复活均计 true），详见 merge 段约定。
     */
    private fun mergeFavorite(incoming: SyncFavoriteDto, username: String, strategy: ConflictStrategy, pushDeviceId: String): Boolean {
        val incomingDevice = incoming.deviceId.ifEmpty { pushDeviceId }
        val incomingPlatform = platformOf(incomingDevice)
        val naturalKey = incoming.gid.toString()
        // A7-3（P1-1）：gid 查找 List 化——同 gid 多行（历史脏数据/属主并存）时单实体
        // 派生查询会抛 IncorrectResultSizeDataAccessException 毒化整条 push；属主行
        // 取自己的行或 NULL 行，他人已占则不插不覆盖（与旧 raw==null 守卫逐字等价）。
        val rows = favoriteRepository.findAllByGid(incoming.gid)
        val existing = rows.firstOrNull { it.username == null || it.username == username }
        if (existing == null) {
            // No own record: store the incoming row, tombstones included, so
            // deletions propagate to other devices (contract §4.1).
            if (rows.isEmpty()) {
                favoriteRepository.save(incoming.toFavoriteEntity(username))
                recordProvenance(username, TAG_FAVORITE, naturalKey, incomingDevice)
                // create 成功 = 该键本次生效写入（活行/墓碑同路，2026-10 保真度修复）。
                return true
            }
            return false // 他人已占该键：不插不覆盖，不算生效写入
        }
        val existingPlatform = platformOf(provenanceOf(username, TAG_FAVORITE, naturalKey))

        // delete vs alive（soft 实体，§3.8；v4：LWW 下墓碑按戳参与仲裁）
        if (incoming.deleted != existing.deleted) {
            val incomingIsTomb = incoming.deleted
            val tombPlatform = if (incomingIsTomb) incomingPlatform else existingPlatform
            val livePlatform = if (incomingIsTomb) existingPlatform else incomingPlatform
            val liveWins = softDeleteLiveWins(strategy, tombPlatform, livePlatform, incomingIsTomb, incoming.lastModified >= existing.lastModified)
            if (liveWins) {
                if (!incomingIsTomb) {
                    // incoming live 复活墓碑（B：新 live（戳不旧于墓碑）胜；A/C：优先端 live 胜非优先端 tomb）
                    applyFavoriteFields(existing, incoming)
                    favoriteRepository.save(existing)
                    recordProvenance(username, TAG_FAVORITE, naturalKey, incomingDevice)
                    return true
                }
                return false // incoming tombstone + existing alive -> keep alive
            }
            if (incomingIsTomb) {
                // 优先端删除无条件传播 / v4 LWW 下新墓碑胜旧活行：落 deleted=true 行（§4.1）
                applyFavoriteFields(existing, incoming)
                favoriteRepository.save(existing)
                recordProvenance(username, TAG_FAVORITE, naturalKey, incomingDevice)
                return true
            }
            return false // 非优先端 live vs 优先端 tomb → tomb 胜（保留墓碑）
        }

        // 同态（双活或双墓碑）
        priorityIncomingWins(strategy, existingPlatform, incomingPlatform)?.let { incomingWins ->
            if (incomingWins) {
                applyFavoriteFields(existing, incoming)
                favoriteRepository.save(existing)
                recordProvenance(username, TAG_FAVORITE, naturalKey, incomingDevice)
                return true
            }
            return false
        }
        // v4 策略 B（lww）：纯服务器戳 LWW —— 命中（同戳后到胜）走「incoming 胜」路径，
        // 未命中丢弃来包（不 save / 不计冲突）。
        if (strategy == ConflictStrategy.LWW) {
            if (!lwwIncomingWins(strategy, incoming.lastModified, existing.lastModified)) return false
            applyFavoriteFields(existing, incoming)
            favoriteRepository.save(existing)
            recordProvenance(username, TAG_FAVORITE, naturalKey, incomingDevice)
            return true
        }
        // A/C 同平台回退：v1 完整语义（LWW ± skew）。
        if (incoming.lastModified > existing.lastModified + SKEW_TOLERANCE) {
            applyFavoriteFields(existing, incoming)
            favoriteRepository.save(existing)
            recordProvenance(username, TAG_FAVORITE, naturalKey, incomingDevice)
            return true
        }
        return false
    }

    /**
     * History: last-write-wins；删除保留墓碑行（deleted=true + lastModified bump），增量 pull 才能传播删除。
     * 返回值 = 该键本次生效写入（create（活行/墓碑）/覆盖/复活均计 true），详见 merge 段约定。
     */
    private fun mergeHistory(incoming: SyncHistoryDto, username: String, strategy: ConflictStrategy, pushDeviceId: String): Boolean {
        val incomingDevice = incoming.deviceId.ifEmpty { pushDeviceId }
        val incomingPlatform = platformOf(incomingDevice)
        val naturalKey = incoming.gid.toString()
        // A7-3（P1-1）：gid 查找 List 化（见 mergeFavorite）。
        val rows = historyRepository.findAllByGid(incoming.gid)
        val existing = rows.firstOrNull { it.username == null || it.username == username }
        if (incoming.deleted) {
            // 软删: 不真删行，bump lastModified 使 since>0 的增量 pull 能取到墓碑。
            // tombstone 实体：删除任何策略下传播（§3.8），v1 行为保持不变。
            // v4：bump 改为 syncClock.next()（服务器统一打戳，跨实体单调）。
            if (existing != null) {
                existing.deleted = true
                existing.lastModified = syncClock.next()
                historyRepository.save(existing)
                recordProvenance(username, TAG_HISTORY, naturalKey, incomingDevice)
                // 存量活行→墓碑同为该键本次生效写入（删除必须计入 sync.update，
                // 否则 WebUI 历史列表收不到实时移除通知）。
                return true
            } else if (rows.isEmpty()) {
                // 未知 gid 也存墓碑，删除同样能传播到其他设备
                historyRepository.save(incoming.toHistoryEntity(username))
                recordProvenance(username, TAG_HISTORY, naturalKey, incomingDevice)
                // 墓碑 create 成功 = 该键本次生效写入（2026-10 保真度修复）。
                return true
            }
            return false
        }
        if (existing == null) {
            if (rows.isEmpty()) {
                historyRepository.save(incoming.toHistoryEntity(username))
                recordProvenance(username, TAG_HISTORY, naturalKey, incomingDevice)
                // 活行 create 成功 = 该键本次生效写入（2026-10 保真度修复）。
                return true
            }
            return false // 他人已占该键：不插不覆盖，不算生效写入
        }
        if (!existing.deleted) {
            // 双活同键：A/C 跨平台无条件优先端胜（§1.4）；存量是墓碑时不走策略序——
            // tombstone 实体复活按实体专属 LWW（§3.8 镜像，v1 同）。
            priorityIncomingWins(strategy, platformOf(provenanceOf(username, TAG_HISTORY, naturalKey)), incomingPlatform)?.let { incomingWins ->
                if (incomingWins) {
                    applyHistoryFields(existing, incoming)
                    historyRepository.save(existing)
                    recordProvenance(username, TAG_HISTORY, naturalKey, incomingDevice)
                    return true
                }
                return false
            }
        }
        // v4 策略 B（lww）：纯服务器戳 LWW —— 命中即整行 incoming 胜（不再有 time tie-break）。
        if (strategy == ConflictStrategy.LWW) {
            if (!lwwIncomingWins(strategy, incoming.lastModified, existing.lastModified)) return false
            applyHistoryFields(existing, incoming)
            historyRepository.save(existing)
            recordProvenance(username, TAG_HISTORY, naturalKey, incomingDevice)
            return true
        }
        // A/C 同平台回退 / 墓碑复活：v1 完整语义（LWW ± skew + time tie-break）。
        if (incoming.lastModified > existing.lastModified + SKEW_TOLERANCE) {
            applyHistoryFields(existing, incoming)
            historyRepository.save(existing)
            recordProvenance(username, TAG_HISTORY, naturalKey, incomingDevice)
            return true
        }
        if (existing.lastModified > incoming.lastModified + SKEW_TOLERANCE) return false
        // Within skew: prefer the later view time.
        if (incoming.time > existing.time) {
            applyHistoryFields(existing, incoming)
            historyRepository.save(existing)
            recordProvenance(username, TAG_HISTORY, naturalKey, incomingDevice)
            return true
        }
        return false
    }

    /**
     * Downloads: union merge + status sync (soft delete, tombstone stored); 删除/复活按 §3.8 soft 实体规则。
     * 返回值 = 该键本次生效写入（create（活行/墓碑）/覆盖/复活均计 true），详见 merge 段约定。
     */
    private fun mergeDownload(incoming: SyncDownloadDto, username: String, strategy: ConflictStrategy, pushDeviceId: String): Boolean {
        val incomingDevice = incoming.deviceId.ifEmpty { pushDeviceId }
        val incomingPlatform = platformOf(incomingDevice)
        val naturalKey = incoming.gid.toString()
        // A7-3（P1-1）：gid 查找 List 化（见 mergeFavorite）。
        val rows = downloadRepository.findAllByGid(incoming.gid)
        val existing = rows.firstOrNull { it.username == null || it.username == username }
        if (existing == null) {
            if (rows.isEmpty()) {
                val created = downloadRepository.save(incoming.toDownloadEntity(username))
                recordProvenance(username, TAG_DOWNLOAD, naturalKey, incomingDevice)
                // v4（WP3）：未知 gid 的墓碑落库 = 这台服务器上用户的下载被删除——
                // 内容目录（若有）交回收站。同态双墓碑不重复发（见下）。
                if (created.deleted) {
                    eventPublisher.publishEvent(DownloadTombstonedEvent(created.gid, created.downloadDir))
                }
                // create 成功 = 该键本次生效写入（活行/墓碑同路，2026-10 保真度修复）。
                return true
            }
            return false // 他人已占该键：不插不覆盖，不算生效写入
        }
        val existingPlatform = platformOf(provenanceOf(username, TAG_DOWNLOAD, naturalKey))

        // delete vs alive（soft 实体，§3.8；v4：LWW 下墓碑按戳参与仲裁）
        if (incoming.deleted != existing.deleted) {
            val incomingIsTomb = incoming.deleted
            val tombPlatform = if (incomingIsTomb) incomingPlatform else existingPlatform
            val livePlatform = if (incomingIsTomb) existingPlatform else incomingPlatform
            val liveWins = softDeleteLiveWins(strategy, tombPlatform, livePlatform, incomingIsTomb, incoming.lastModified >= existing.lastModified)
            if (liveWins) {
                if (!incomingIsTomb) {
                    applyDownloadFields(existing, incoming, username)
                    downloadRepository.save(existing)
                    recordProvenance(username, TAG_DOWNLOAD, naturalKey, incomingDevice)
                    return true
                }
                return false // incoming tombstone + existing alive -> keep alive
            }
            if (incomingIsTomb) {
                // 优先端删除无条件传播 / v4 LWW 新墓碑胜旧活行，落 deleted=true 行（§4.1）
                applyDownloadFields(existing, incoming, username)
                downloadRepository.save(existing)
                recordProvenance(username, TAG_DOWNLOAD, naturalKey, incomingDevice)
                // v4（WP3）：alive→tombstone 转换 = 内容目录进回收站（提交后移动）。
                eventPublisher.publishEvent(DownloadTombstonedEvent(existing.gid, existing.downloadDir))
                return true
            }
            return false // 非优先端 live vs 优先端 tomb → tomb 胜
        }

        // 同态（双活或双墓碑）：mutable state fields 按策略仲裁。
        priorityIncomingWins(strategy, existingPlatform, incomingPlatform)?.let { incomingWins ->
            if (incomingWins) {
                applyDownloadFields(existing, incoming, username)
                downloadRepository.save(existing)
                recordProvenance(username, TAG_DOWNLOAD, naturalKey, incomingDevice)
                return true
            }
            return false
        }
        // v4 策略 B（lww）：纯服务器戳 LWW —— 命中走「incoming 胜」路径；未命中丢弃来包
        // （同态双墓碑在此被丢弃，墓碑事件不重复发）。
        if (strategy == ConflictStrategy.LWW) {
            if (!lwwIncomingWins(strategy, incoming.lastModified, existing.lastModified)) return false
            applyDownloadFields(existing, incoming, username)
            downloadRepository.save(existing)
            recordProvenance(username, TAG_DOWNLOAD, naturalKey, incomingDevice)
            return true
        }
        // A/C 同平台回退：v1 完整语义（last-write-wins ± skew）。
        if (incoming.lastModified > existing.lastModified + SKEW_TOLERANCE) {
            applyDownloadFields(existing, incoming, username)
            downloadRepository.save(existing)
            recordProvenance(username, TAG_DOWNLOAD, naturalKey, incomingDevice)
            return true
        }
        return false
    }

    /**
     * Bookmarks: last-write-wins；删除保留墓碑行（deleted=true + lastModified bump），增量 pull 才能传播删除。
     * 返回值 = 该键本次生效写入（create（活行/墓碑）/覆盖/复活均计 true），详见 merge 段约定。
     */
    private fun mergeBookmark(incoming: SyncBookmarkDto, username: String, strategy: ConflictStrategy, pushDeviceId: String): Boolean {
        val incomingDevice = incoming.deviceId.ifEmpty { pushDeviceId }
        val incomingPlatform = platformOf(incomingDevice)
        val naturalKey = incoming.gid.toString()
        // A7-3（P1-1）：gid 查找 List 化（见 mergeFavorite）。
        val rows = bookmarkRepository.findAllByGid(incoming.gid)
        val existing = rows.firstOrNull { it.username == null || it.username == username }
        if (incoming.deleted) {
            // 软删: 不真删行，bump lastModified 使 since>0 的增量 pull 能取到墓碑。
            // tombstone 实体：删除任何策略下传播（§3.8），v1 行为保持不变。
            // v4：bump 改为 syncClock.next()（服务器统一打戳，跨实体单调）。
            if (existing != null) {
                existing.deleted = true
                existing.lastModified = syncClock.next()
                bookmarkRepository.save(existing)
                recordProvenance(username, TAG_BOOKMARK, naturalKey, incomingDevice)
                // 存量活行→墓碑同为该键本次生效写入（删除必须计入 sync.update，
                // 否则 WebUI 书签列表收不到实时移除通知）。
                return true
            } else if (rows.isEmpty()) {
                // 未知 gid 也存墓碑，删除同样能传播到其他设备
                bookmarkRepository.save(incoming.toBookmarkEntity(username))
                recordProvenance(username, TAG_BOOKMARK, naturalKey, incomingDevice)
                // 墓碑 create 成功 = 该键本次生效写入（2026-10 保真度修复）。
                return true
            }
            return false
        }
        if (existing == null) {
            if (rows.isEmpty()) {
                bookmarkRepository.save(incoming.toBookmarkEntity(username))
                recordProvenance(username, TAG_BOOKMARK, naturalKey, incomingDevice)
                // 活行 create 成功 = 该键本次生效写入（2026-10 保真度修复）。
                return true
            }
            return false // 他人已占该键：不插不覆盖，不算生效写入
        }
        if (!existing.deleted) {
            // 双活同键：A/C 跨平台无条件优先端胜（§1.4）；存量是墓碑时不走策略序——
            // tombstone 实体复活按实体专属 LWW（§3.8 镜像，v1 同）。
            priorityIncomingWins(strategy, platformOf(provenanceOf(username, TAG_BOOKMARK, naturalKey)), incomingPlatform)?.let { incomingWins ->
                if (incomingWins) {
                    applyBookmarkFields(existing, incoming)
                    bookmarkRepository.save(existing)
                    recordProvenance(username, TAG_BOOKMARK, naturalKey, incomingDevice)
                    return true
                }
                return false
            }
        }
        // v4 策略 B（lww）：纯服务器戳 LWW —— 命中即整行 incoming 胜（不再有 page tie-break）。
        if (strategy == ConflictStrategy.LWW) {
            if (!lwwIncomingWins(strategy, incoming.lastModified, existing.lastModified)) return false
            applyBookmarkFields(existing, incoming)
            bookmarkRepository.save(existing)
            recordProvenance(username, TAG_BOOKMARK, naturalKey, incomingDevice)
            return true
        }
        // A/C 同平台回退 / 墓碑复活：v1 完整语义（LWW ± skew + page tie-break）。
        if (incoming.lastModified > existing.lastModified + SKEW_TOLERANCE) {
            applyBookmarkFields(existing, incoming)
            bookmarkRepository.save(existing)
            recordProvenance(username, TAG_BOOKMARK, naturalKey, incomingDevice)
            return true
        }
        if (existing.lastModified > incoming.lastModified + SKEW_TOLERANCE) return false
        // Within skew: prefer higher page (further progress).
        val existingPage = existing.note?.toIntOrNull() ?: 0
        if (incoming.page > existingPage) {
            applyBookmarkFields(existing, incoming)
            bookmarkRepository.save(existing)
            recordProvenance(username, TAG_BOOKMARK, naturalKey, incomingDevice)
            return true
        }
        return false
    }

    /**
     * Filters: union merge keyed by (mode, text); local-wins outside skew, additive bias inside;
     * 删除/复活按 §3.8 soft 实体规则。
     * 返回值 = 该键本次生效写入（create/覆盖/复活均计 true），详见 merge 段约定。
     */
    private fun mergeFilter(incoming: SyncFilterDto, username: String, strategy: ConflictStrategy, pushDeviceId: String): Boolean {
        val incomingDevice = incoming.deviceId.ifEmpty { pushDeviceId }
        val incomingPlatform = platformOf(incomingDevice)
        val naturalKey = filterKey(incoming.mode, incoming.text)
        // MASTER-2026-08-22 P8：派生查询替代 findAll 全表扫描 + 内存 firstOrNull。
        // 2026-08-30 联调修复：历史数据允许 (type,text) 重复行（UNIQUE 约束仅约束新插入），
        // 单值 find* 会抛 NonUniqueResultException → 整个 push 500。改为 List + 取最近一条，
        // 幸存逻辑不变（existing==null / ownedBy / merge 分支均照旧语义）。
        val raw = filterRepository.findByTypeAndTextIgnoreCaseOrderByLastModifiedDesc(
            incoming.mode, incoming.text
        ).firstOrNull()
        val existing = ownedBy(raw, username) { it.username }
        if (existing == null) {
            if (raw == null) {
                filterRepository.save(incoming.toFilterEntity(username))
                recordProvenance(username, TAG_FILTER, naturalKey, incomingDevice)
                // create 成功 = 该键本次生效写入（活行/墓碑同路，2026-10 保真度修复）。
                return true
            }
            return false // 他人已占该键：不插不覆盖，不算生效写入
        }
        val existingPlatform = platformOf(provenanceOf(username, TAG_FILTER, naturalKey))

        // delete vs alive（soft 实体，§3.8；v4：LWW 下墓碑按戳参与仲裁）
        if (incoming.deleted != existing.deleted) {
            val incomingIsTomb = incoming.deleted
            val tombPlatform = if (incomingIsTomb) incomingPlatform else existingPlatform
            val livePlatform = if (incomingIsTomb) existingPlatform else incomingPlatform
            val liveWins = softDeleteLiveWins(strategy, tombPlatform, livePlatform, incomingIsTomb, incoming.lastModified >= existing.lastModified)
            if (liveWins) {
                if (!incomingIsTomb) {
                    applyFilterFields(existing, incoming)
                    filterRepository.save(existing)
                    recordProvenance(username, TAG_FILTER, naturalKey, incomingDevice)
                    return true
                }
                return false // incoming tombstone + existing alive -> keep alive
            }
            if (incomingIsTomb) {
                // 优先端删除无条件传播 / v4 LWW 新墓碑胜旧活行，落 deleted=true 行（§4.1）
                applyFilterFields(existing, incoming)
                filterRepository.save(existing)
                recordProvenance(username, TAG_FILTER, naturalKey, incomingDevice)
                return true
            }
            return false // 非优先端 live vs 优先端 tomb → tomb 胜
        }

        // 同态（双活或双墓碑）
        priorityIncomingWins(strategy, existingPlatform, incomingPlatform)?.let { incomingWins ->
            if (incomingWins) {
                applyFilterFields(existing, incoming)
                filterRepository.save(existing)
                recordProvenance(username, TAG_FILTER, naturalKey, incomingDevice)
                return true
            }
            return false
        }
        // v4 策略 B（lww）：纯服务器戳 LWW —— 命中即 incoming 胜（不再有 enabled bias）。
        if (strategy == ConflictStrategy.LWW) {
            if (!lwwIncomingWins(strategy, incoming.lastModified, existing.lastModified)) return false
            applyFilterFields(existing, incoming)
            filterRepository.save(existing)
            recordProvenance(username, TAG_FILTER, naturalKey, incomingDevice)
            return true
        }
        // A/C 同平台回退：v1 完整语义（local-wins outside skew, additive bias inside）。
        if (existing.lastModified > incoming.lastModified + SKEW_TOLERANCE) return false
        if (incoming.lastModified > existing.lastModified + SKEW_TOLERANCE) {
            applyFilterFields(existing, incoming)
            filterRepository.save(existing)
            recordProvenance(username, TAG_FILTER, naturalKey, incomingDevice)
            return true
        }
        // Within skew: additive bias — prefer enabled=true.
        if (incoming.enabled != existing.enabled && incoming.enabled) {
            applyFilterFields(existing, incoming)
            filterRepository.save(existing)
            recordProvenance(username, TAG_FILTER, naturalKey, incomingDevice)
            return true
        }
        return false
    }

    /**
     * QuickSearches: union merge keyed by name; local-wins outside skew; 删除/复活按 §3.8 soft 实体规则。
     * 返回值 = 该键本次生效写入（create/覆盖/复活均计 true），详见 merge 段约定。
     */
    private fun mergeQuickSearch(incoming: SyncQuickSearchDto, username: String, strategy: ConflictStrategy, pushDeviceId: String): Boolean {
        val incomingDevice = incoming.deviceId.ifEmpty { pushDeviceId }
        val incomingPlatform = platformOf(incomingDevice)
        val naturalKey = incoming.name
        val raw = quickSearchRepository.findByName(incoming.name)
        val existing = ownedBy(raw, username) { it.username }
        if (existing == null) {
            if (raw == null) {
                quickSearchRepository.save(incoming.toQuickSearchEntity(username))
                recordProvenance(username, TAG_QUICK_SEARCH, naturalKey, incomingDevice)
                // create 成功 = 该键本次生效写入（活行/墓碑同路，2026-10 保真度修复）。
                return true
            }
            return false // 他人已占该键：不插不覆盖，不算生效写入
        }
        val existingPlatform = platformOf(provenanceOf(username, TAG_QUICK_SEARCH, naturalKey))

        // delete vs alive（soft 实体，§3.8；v4：LWW 下墓碑按戳参与仲裁）
        if (incoming.deleted != existing.deleted) {
            val incomingIsTomb = incoming.deleted
            val tombPlatform = if (incomingIsTomb) incomingPlatform else existingPlatform
            val livePlatform = if (incomingIsTomb) existingPlatform else incomingPlatform
            val liveWins = softDeleteLiveWins(strategy, tombPlatform, livePlatform, incomingIsTomb, incoming.lastModified >= existing.lastModified)
            if (liveWins) {
                if (!incomingIsTomb) {
                    applyQuickSearchFields(existing, incoming)
                    quickSearchRepository.save(existing)
                    recordProvenance(username, TAG_QUICK_SEARCH, naturalKey, incomingDevice)
                    return true
                }
                return false // incoming tombstone + existing alive -> keep alive
            }
            if (incomingIsTomb) {
                // 优先端删除无条件传播 / v4 LWW 新墓碑胜旧活行，落 deleted=true 行（§4.1）
                applyQuickSearchFields(existing, incoming)
                quickSearchRepository.save(existing)
                recordProvenance(username, TAG_QUICK_SEARCH, naturalKey, incomingDevice)
                return true
            }
            return false // 非优先端 live vs 优先端 tomb → tomb 胜
        }

        // 同态（双活或双墓碑）
        priorityIncomingWins(strategy, existingPlatform, incomingPlatform)?.let { incomingWins ->
            if (incomingWins) {
                applyQuickSearchFields(existing, incoming)
                quickSearchRepository.save(existing)
                recordProvenance(username, TAG_QUICK_SEARCH, naturalKey, incomingDevice)
                return true
            }
            return false
        }
        // v4 策略 B（lww）：纯服务器戳 LWW —— 命中即 incoming 胜。
        if (strategy == ConflictStrategy.LWW) {
            if (!lwwIncomingWins(strategy, incoming.lastModified, existing.lastModified)) return false
            applyQuickSearchFields(existing, incoming)
            quickSearchRepository.save(existing)
            recordProvenance(username, TAG_QUICK_SEARCH, naturalKey, incomingDevice)
            return true
        }
        // A/C 同平台回退：v1 完整语义（local-wins outside skew）。
        if (existing.lastModified > incoming.lastModified + SKEW_TOLERANCE) return false
        if (incoming.lastModified > existing.lastModified + SKEW_TOLERANCE) {
            applyQuickSearchFields(existing, incoming)
            quickSearchRepository.save(existing)
            recordProvenance(username, TAG_QUICK_SEARCH, naturalKey, incomingDevice)
            return true
        }
        return false
    }

    /**
     * DownloadLabels: union merge keyed by label name; local-wins outside skew; 删除/复活按 §3.8 soft 实体规则。
     * 返回值 = 该键本次生效写入（create/覆盖/复活均计 true），详见 merge 段约定。
     */
    private fun mergeDownloadLabel(incoming: SyncDownloadLabelDto, username: String, strategy: ConflictStrategy, pushDeviceId: String): Boolean {
        val incomingDevice = incoming.deviceId.ifEmpty { pushDeviceId }
        val incomingPlatform = platformOf(incomingDevice)
        val naturalKey = incoming.label
        val raw = downloadLabelRepository.findByLabel(incoming.label)
        val existing = ownedBy(raw, username) { it.username }
        if (existing == null) {
            if (raw == null) {
                downloadLabelRepository.save(incoming.toDownloadLabelEntity(username))
                recordProvenance(username, TAG_DOWNLOAD_LABEL, naturalKey, incomingDevice)
                // create 成功 = 该键本次生效写入（活行/墓碑同路，2026-10 保真度修复）。
                return true
            }
            return false // 他人已占该键：不插不覆盖，不算生效写入
        }
        val existingPlatform = platformOf(provenanceOf(username, TAG_DOWNLOAD_LABEL, naturalKey))

        // delete vs alive（soft 实体，§3.8；v4：LWW 下墓碑按戳参与仲裁）
        if (incoming.deleted != existing.deleted) {
            val incomingIsTomb = incoming.deleted
            val tombPlatform = if (incomingIsTomb) incomingPlatform else existingPlatform
            val livePlatform = if (incomingIsTomb) existingPlatform else incomingPlatform
            val liveWins = softDeleteLiveWins(strategy, tombPlatform, livePlatform, incomingIsTomb, incoming.lastModified >= existing.lastModified)
            if (liveWins) {
                if (!incomingIsTomb) {
                    applyDownloadLabelFields(existing, incoming)
                    downloadLabelRepository.save(existing)
                    recordProvenance(username, TAG_DOWNLOAD_LABEL, naturalKey, incomingDevice)
                    return true
                }
                return false // incoming tombstone + existing alive -> keep alive
            }
            if (incomingIsTomb) {
                // 优先端删除无条件传播 / v4 LWW 新墓碑胜旧活行，落 deleted=true 行（§4.1）
                applyDownloadLabelFields(existing, incoming)
                downloadLabelRepository.save(existing)
                recordProvenance(username, TAG_DOWNLOAD_LABEL, naturalKey, incomingDevice)
                return true
            }
            return false // 非优先端 live vs 优先端 tomb → tomb 胜
        }

        // 同态（双活或双墓碑）
        priorityIncomingWins(strategy, existingPlatform, incomingPlatform)?.let { incomingWins ->
            if (incomingWins) {
                applyDownloadLabelFields(existing, incoming)
                downloadLabelRepository.save(existing)
                recordProvenance(username, TAG_DOWNLOAD_LABEL, naturalKey, incomingDevice)
                return true
            }
            return false
        }
        // v4 策略 B（lww）：纯服务器戳 LWW —— 命中即 incoming 胜。
        if (strategy == ConflictStrategy.LWW) {
            if (!lwwIncomingWins(strategy, incoming.lastModified, existing.lastModified)) return false
            applyDownloadLabelFields(existing, incoming)
            downloadLabelRepository.save(existing)
            recordProvenance(username, TAG_DOWNLOAD_LABEL, naturalKey, incomingDevice)
            return true
        }
        // A/C 同平台回退：v1 完整语义（local-wins outside skew）。
        if (existing.lastModified > incoming.lastModified + SKEW_TOLERANCE) return false
        if (incoming.lastModified > existing.lastModified + SKEW_TOLERANCE) {
            applyDownloadLabelFields(existing, incoming)
            downloadLabelRepository.save(existing)
            recordProvenance(username, TAG_DOWNLOAD_LABEL, naturalKey, incomingDevice)
            return true
        }
        return false
    }

    /**
     * ehSession（ADR-0004）：单例实体，LWW ±skew、策略独立（与 preferences 同级，A/C 平台序不适用）；
     * deleted=true tombstone 无条件传播。合并逻辑委托 [SiteSessionManager.applySyncEhSession]
     * （写库 + 生效到内存 cookieStore）。
     *
     * 返回值由委托方定义，与 7 类实体的「create 也计生效写入」约定**不同**：
     * [SiteSessionManager.applySyncEhSession] 仅在「live 覆盖存量行」时返回 true；
     * create（含墓碑 create）与墓碑 bump 均返回 false。这是本次 sync.update 保真度
     * 修复的已知遗留（2026-10）：新建/墓碑化的 ehSession 不计入 counts——保持现状
     * （不定制 [SiteSessionManager] 的既有语义），报告已说明。
     */
    private fun mergeEhSession(incoming: SyncEhSessionDto, pushDeviceId: String): Boolean =
        siteSessionManager.applySyncEhSession(incoming, pushDeviceId)

    // ---- Strategy arbitration helpers（契约 v2 §1.4 / §3.8） ----

    /**
     * v4（策略 B / lww）唯一判据：服务器打戳下的纯 LWW —— 后到者（incoming）胜当且
     * 仅当 `incoming.lastModified >= existing.lastModified`（同戳后到胜）。
     * 删除=墓碑与活行同一判据（新墓碑胜旧活行、新活行胜旧墓碑，见 [softDeleteLiveWins]）。
     */
    private fun lwwIncomingWins(strategy: ConflictStrategy, incomingLastModified: Long, existingLastModified: Long): Boolean =
        strategy == ConflictStrategy.LWW && incomingLastModified >= existingLastModified

    /**
     * soft 实体（favorite/download/filter/quickSearch/downloadLabel）删除 vs 保留（§3.8）：
     * - B（lww，v4）：墓碑按服务器戳参与 LWW —— incoming 侧胜出即 [lwwIncomingWins]，
     *   墓碑与活行同一判据（新墓碑胜旧活行；incoming tomb 时 liveWins 取反）。
     * - A/C：优先端删除无条件传播，非优先端删除 vs 优先端持有该键 → live 胜（保留），
     *   双方均非优先端 → 删除传播。
     * 返回 true = 保留 live 记录，false = tombstone 胜。
     */
    private fun softDeleteLiveWins(
        strategy: ConflictStrategy,
        tombPlatform: SyncPlatform,
        livePlatform: SyncPlatform,
        incomingIsTomb: Boolean,
        incomingWinsLww: Boolean,
    ): Boolean {
        if (strategy == ConflictStrategy.LWW) return if (incomingIsTomb) !incomingWinsLww else incomingWinsLww
        val prio = priorityPlatformOf(strategy)
        return when {
            tombPlatform == prio -> false
            livePlatform == prio -> true
            else -> false
        }
    }

    /**
     * A/C 同键跨平台冲突的无条件仲裁（§1.4）：返回 incoming 是否胜。
     * B 策略或同平台（如两个 android 设备）返回 null → 调用方回退 v1 LWW + skew tie-break。
     */
    private fun priorityIncomingWins(strategy: ConflictStrategy, existingPlatform: SyncPlatform, incomingPlatform: SyncPlatform): Boolean? {
        if (strategy == ConflictStrategy.LWW) return null
        if (existingPlatform == incomingPlatform) return null
        return incomingPlatform == priorityPlatformOf(strategy)
    }

    /** A → android 优先；C → web 优先。仅 A/C 调用。 */
    private fun priorityPlatformOf(strategy: ConflictStrategy): SyncPlatform = when (strategy) {
        ConflictStrategy.DEVICE_PRIORITY -> SyncPlatform.ANDROID
        ConflictStrategy.WEB_PRIORITY -> SyncPlatform.WEB
        ConflictStrategy.LWW -> throw IllegalStateException("lww has no priority platform; callers must guard")
    }

    // ---- Row provenance（行级 last-writer deviceId，A/C 平台判定依据） ----
    //
    // 契约 §3.8 以记录的 deviceId 判平台，但 v1 实体行不落 deviceId 列；此处以
    // server_config KV（键 sync.prov.{tag}.{sha1(username/key)}，值=last-writer deviceId）
    // 持久化行级来源，跨重启有效。无来源记录的旧行按 "server" 处理（platformOf 归
    // web 侧，契约 §1.4），与 pull 回显的缺省 deviceId 一致。

    private fun provenanceOf(username: String, tag: String, naturalKey: String): String =
        serverConfig.get(provenanceConfigKey(username, tag, naturalKey), PROVENANCE_FALLBACK_DEVICE)

    private fun recordProvenance(username: String, tag: String, naturalKey: String, deviceId: String) {
        serverConfig.set(provenanceConfigKey(username, tag, naturalKey), deviceId)
    }

    /**
     * v4（WP3）回收站恢复出口：把行级来源标记为 "server"（服务器自身动作，platformOf
     * 归 web 侧）。tag/key 约定与 provenance 记录一致（TAG_* + filterKey 等），
     * 供 [RecycleService] 复用而不必暴露内部键编码。
     */
    fun stampServerProvenance(username: String, tag: String, naturalKey: String) {
        recordProvenance(username, tag, naturalKey, PROVENANCE_FALLBACK_DEVICE)
    }

    private fun provenanceConfigKey(username: String, tag: String, naturalKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$username/$naturalKey".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "${ServerConfigService.KEY_PREFIX_SYNC_PROVENANCE}$tag.$digest"
    }

    /**
     * MASTER-2026-08-22 P2：provenance 孤儿键每日清理。
     *
     * sync.prov.* 键按「行」写入且从不删除——行被物理删除（或历史导入重置）后
     * 其 provenance 键成为孤儿，server_config 表随同步总量无界增长。此处按
     * 「存活行（含 tombstone 行，§3.8 平台仲裁仍需）重建期望键集」，删除不在
     * 集合内的键。与并发 push 的竞态窗口内误删的键会在该行下次推送时重写，
     * 平台判定短暂回退 "server" 兜底后自愈。
     */
    @Scheduled(fixedDelayString = "\${anotherviewer.sync.provenance-prune-interval-ms:86400000}")
    fun pruneOrphanProvenance() {
        val expected = HashSet<String>()
        fun add(username: String?, tag: String, naturalKey: String) {
            // 未采纳的 legacy NULL 行从未写过 provenance 键；跳过。
            if (username.isNullOrEmpty()) return
            expected += provenanceConfigKey(username, tag, naturalKey)
        }
        favoriteRepository.findAll().forEach { add(it.username, TAG_FAVORITE, it.gid.toString()) }
        historyRepository.findAll().forEach { add(it.username, TAG_HISTORY, it.gid.toString()) }
        downloadRepository.findAll().forEach { add(it.username, TAG_DOWNLOAD, it.gid.toString()) }
        bookmarkRepository.findAll().forEach { add(it.username, TAG_BOOKMARK, it.gid.toString()) }
        filterRepository.findAll().forEach { add(it.username, TAG_FILTER, filterKey(it.type, it.text)) }
        quickSearchRepository.findAll().forEach { add(it.username, TAG_QUICK_SEARCH, it.name) }
        downloadLabelRepository.findAll().forEach { add(it.username, TAG_DOWNLOAD_LABEL, it.label) }

        var removed = 0
        serverConfig.findByKeyStartingWith(ServerConfigService.KEY_PREFIX_SYNC_PROVENANCE).forEach { cfg ->
            if (cfg.key !in expected) {
                serverConfig.delete(cfg)
                removed++
            }
        }
        if (removed > 0) logger.info("Pruned {} orphan sync provenance keys", removed)
    }

    companion object {
        /**
         * v4（WP2）pull 增量 overlap：增量下界回退 1s，吸收「与上次 pull 并发提交」的行
         * （其戳可能 <= 客户端水位，严格 since 过滤会永久漏发）；客户端按幂等吸收回声。
         */
        const val PULL_OVERLAP_MS = 1000L

        /**
         * filter 的自然键编码 `"{type}|{text}"`（provenance/回收站共用，故 internal 公开）。
         */
        internal fun filterKey(mode: Int, text: String): String = "$mode|$text"

        const val TAG_FAVORITE = "fav"
        const val TAG_HISTORY = "hist"
        const val TAG_DOWNLOAD = "dl"
        const val TAG_BOOKMARK = "bm"
        const val TAG_FILTER = "flt"
        const val TAG_QUICK_SEARCH = "qs"
        const val TAG_DOWNLOAD_LABEL = "lbl"

        /** 无来源记录（v1 旧行/本地建行）的缺省 deviceId；platformOf("server") = web 侧（契约 §1.4）。 */
        const val PROVENANCE_FALLBACK_DEVICE = "server"

        /** MASTER-2026-08-22 P3：NULL 行收养完成标志（按 username 后缀）。 */
        const val KEY_SYNC_OWNERSHIP_ADOPTED = "sync.ownership.adopted"

        // 契约 §7 缺省常量
        const val CLIENT_TIER_DEFAULT = 1
        const val AUTO_SYNC_INTERVAL_SEC_DEFAULT = 10
        val CLIENT_TIER_RANGE = 0..3
    }

    // ---- Device tracking ----

    private fun updateDevice(deviceId: String, timestamp: Long, username: String) {
        val device = deviceRepository.findByDeviceId(deviceId)
        if (device != null) {
            // Never touch another user's device row.
            if (device.username != null && device.username != username) return
            device.username = username
            device.lastSeen = timestamp
            device.lastSyncTimestamp = timestamp
            deviceRepository.save(device)
        } else {
            val platform = deviceId.substringBefore("-", "other")
            deviceRepository.save(SyncDeviceEntity().apply {
                this.deviceId = deviceId
                this.platform = platform
                this.username = username
                this.lastSeen = timestamp
                this.lastSyncTimestamp = timestamp
            })
        }
    }

    // ---- DTO → Entity mapping ----

    private fun SyncFavoriteDto.toFavoriteEntity(username: String) = LocalFavoriteInfoEntity().apply {
        applyFavoriteFields(this, this@toFavoriteEntity)
        this.username = username
    }

    private fun applyFavoriteFields(entity: LocalFavoriteInfoEntity, dto: SyncFavoriteDto) {
        entity.gid = dto.gid
        entity.token = dto.token ?: ""
        entity.title = dto.title
        entity.titleJpn = dto.titleJpn
        entity.thumb = dto.thumb
        entity.category = dto.category
        entity.posted = dto.posted
        entity.uploader = dto.uploader
        entity.rating = dto.rating
        entity.rated = dto.rated
        entity.simpleLanguage = dto.simpleLanguage
        entity.simpleTags = dto.simpleTags
        entity.thumbWidth = dto.thumbWidth
        entity.thumbHeight = dto.thumbHeight
        entity.spanSize = dto.spanSize
        entity.spanIndex = dto.spanIndex
        entity.spanGroupIndex = dto.spanGroupIndex
        entity.favoriteSlot = dto.favoriteSlot
        entity.favoriteName = dto.favoriteName
        entity.pages = dto.pages
        entity.time = dto.time
        // v4（WP2）：lastModified 一律由服务器打戳（syncClock.next()，跨实体严格单调）；
        // 客户端上送值不落库（判据仍在 lwwIncomingWins 里用 incoming 值比较）。
        entity.lastModified = syncClock.next()
        entity.deleted = dto.deleted
    }

    private fun SyncHistoryDto.toHistoryEntity(username: String) = HistoryInfoEntity().apply {
        applyHistoryFields(this, this@toHistoryEntity)
        this.username = username
    }

    private fun applyHistoryFields(entity: HistoryInfoEntity, dto: SyncHistoryDto) {
        entity.gid = dto.gid
        entity.token = dto.token ?: ""
        entity.title = dto.title
        entity.titleJpn = dto.titleJpn
        entity.thumb = dto.thumb
        entity.category = dto.category
        entity.posted = dto.posted
        entity.uploader = dto.uploader
        entity.rating = dto.rating
        entity.rated = dto.rated
        entity.simpleLanguage = dto.simpleLanguage
        entity.simpleTags = dto.simpleTags
        entity.thumbWidth = dto.thumbWidth
        entity.thumbHeight = dto.thumbHeight
        entity.spanSize = dto.spanSize
        entity.spanIndex = dto.spanIndex
        entity.spanGroupIndex = dto.spanGroupIndex
        entity.favoriteSlot = dto.favoriteSlot
        entity.favoriteName = dto.favoriteName
        entity.pages = dto.pages
        entity.mode = dto.mode
        // D3: sync 合并里 page 取 max 的唯一落点（行胜路径）。旧 App push 不带
        // page（默认 0）→ max(存量, 0) 存量不丢；墓碑/行负路径不经过本函数，
        // 不碰 page。
        entity.page = maxOf(entity.page, dto.page)
        entity.time = dto.time
        // v4（WP2）：lastModified 一律由服务器打戳（syncClock.next()，跨实体严格单调）；
        // 客户端上送值不落库（判据仍在 lwwIncomingWins 里用 incoming 值比较）。
        entity.lastModified = syncClock.next()
        entity.deleted = dto.deleted
    }

    private fun SyncDownloadDto.toDownloadEntity(username: String) = DownloadInfoEntity().apply {
        applyDownloadFields(this, this@toDownloadEntity, username)
        this.username = username
    }

    private fun applyDownloadFields(entity: DownloadInfoEntity, dto: SyncDownloadDto, username: String) {
        entity.gid = dto.gid
        entity.token = dto.token ?: ""
        entity.title = dto.title
        entity.titleJpn = dto.titleJpn
        entity.thumb = dto.thumb
        entity.category = dto.category
        entity.posted = dto.posted
        entity.uploader = dto.uploader
        entity.rating = dto.rating
        entity.rated = dto.rated
        entity.simpleLanguage = dto.simpleLanguage
        entity.simpleTags = dto.simpleTags
        entity.thumbWidth = dto.thumbWidth
        entity.thumbHeight = dto.thumbHeight
        entity.spanSize = dto.spanSize
        entity.spanIndex = dto.spanIndex
        entity.spanGroupIndex = dto.spanGroupIndex
        entity.favoriteSlot = dto.favoriteSlot
        entity.favoriteName = dto.favoriteName
        entity.pages = dto.pages
        entity.state = dto.state
        entity.legacy = dto.legacy
        // 旧 App/历史行不带 auto（null）：保留服务端已判定的来源，不用 false 覆盖订阅自动标记。
        dto.auto?.let { entity.auto = it }
        entity.total = dto.total
        entity.done = dto.finished
        entity.time = dto.time
        // v4（WP2）：lastModified 一律由服务器打戳（syncClock.next()，跨实体严格单调）；
        // 客户端上送值不落库（判据仍在 lwwIncomingWins 里用 incoming 值比较）。
        entity.lastModified = syncClock.next()
        entity.deleted = dto.deleted
        entity.label = resolveLabelId(dto.label, username)
    }

    /**
     * M-14: wire 上的 label 是标签名字符串，落库是 download_label.id（与 DownloadService 的
     * 约定一致，`DownloadAddRequest.label` 也是 id）。映射不到时按 DownloadService.createLabel
     * 的语义新建。MASTER-2026-08-22 P3：创建即落 username（此前留 NULL 依赖
     * adoptNullOwnership 认领；短路优化后不再有后续认养扫描，必须当场落属主）。
     */
    private fun resolveLabelId(labelName: String?, username: String): Int {
        if (labelName.isNullOrEmpty()) return 0
        downloadLabelRepository.findByLabel(labelName)?.let { return it.id.toInt() }
        // v4（WP2）：新建标签行的水位由服务器打戳（不再沿用下载行的客户端戳）。
        val stamp = syncClock.next()
        val created = downloadLabelRepository.save(DownloadLabelEntity().apply {
            label = labelName
            time = stamp
            this.lastModified = stamp
            this.username = username
        })
        return created.id.toInt()
    }

    private fun SyncBookmarkDto.toBookmarkEntity(username: String) = BookmarkInfoEntity().apply {
        applyBookmarkFields(this, this@toBookmarkEntity)
        this.username = username
    }

    private fun applyBookmarkFields(entity: BookmarkInfoEntity, dto: SyncBookmarkDto) {
        entity.gid = dto.gid
        entity.token = dto.token ?: ""
        entity.title = dto.title
        entity.titleJpn = dto.titleJpn
        entity.thumb = dto.thumb
        entity.category = dto.category
        entity.posted = dto.posted
        entity.uploader = dto.uploader
        entity.rating = dto.rating
        entity.rated = dto.rated
        entity.simpleLanguage = dto.simpleLanguage
        entity.simpleTags = dto.simpleTags
        entity.thumbWidth = dto.thumbWidth
        entity.thumbHeight = dto.thumbHeight
        entity.spanSize = dto.spanSize
        entity.spanIndex = dto.spanIndex
        entity.spanGroupIndex = dto.spanGroupIndex
        entity.favoriteSlot = dto.favoriteSlot
        entity.favoriteName = dto.favoriteName
        entity.pages = dto.pages
        entity.time = dto.time
        entity.note = dto.page.toString()
        // v4（WP2）：lastModified 一律由服务器打戳（syncClock.next()，跨实体严格单调）；
        // 客户端上送值不落库（判据仍在 lwwIncomingWins 里用 incoming 值比较）。
        entity.lastModified = syncClock.next()
        entity.deleted = dto.deleted
    }

    private fun SyncFilterDto.toFilterEntity(username: String) = FilterEntity().apply {
        applyFilterFields(this, this@toFilterEntity)
        this.username = username
    }

    private fun applyFilterFields(entity: FilterEntity, dto: SyncFilterDto) {
        entity.type = dto.mode
        entity.text = dto.text
        entity.enabled = dto.enabled
        // v4（WP2）：lastModified 一律由服务器打戳（syncClock.next()，跨实体严格单调）；
        // 客户端上送值不落库（判据仍在 lwwIncomingWins 里用 incoming 值比较）。
        entity.lastModified = syncClock.next()
        entity.deleted = dto.deleted
    }

    private fun SyncQuickSearchDto.toQuickSearchEntity(username: String) = QuickSearchEntity().apply {
        applyQuickSearchFields(this, this@toQuickSearchEntity)
        this.username = username
    }

    private fun applyQuickSearchFields(entity: QuickSearchEntity, dto: SyncQuickSearchDto) {
        entity.name = dto.name
        entity.mode = dto.mode
        entity.category = dto.category
        entity.keyword = dto.keyword
        entity.advanceSearch = dto.advanceSearch
        entity.minRating = dto.minRating
        entity.pageFrom = dto.pageFrom
        entity.pageTo = dto.pageTo
        entity.time = dto.time
        // v4（WP2）：lastModified 一律由服务器打戳（syncClock.next()，跨实体严格单调）；
        // 客户端上送值不落库（判据仍在 lwwIncomingWins 里用 incoming 值比较）。
        entity.lastModified = syncClock.next()
        entity.deleted = dto.deleted
    }

    private fun SyncDownloadLabelDto.toDownloadLabelEntity(username: String) = DownloadLabelEntity().apply {
        applyDownloadLabelFields(this, this@toDownloadLabelEntity)
        this.username = username
    }

    private fun applyDownloadLabelFields(entity: DownloadLabelEntity, dto: SyncDownloadLabelDto) {
        entity.label = dto.label
        entity.time = dto.time
        // v4（WP2）：lastModified 一律由服务器打戳（syncClock.next()，跨实体严格单调）；
        // 客户端上送值不落库（判据仍在 lwwIncomingWins 里用 incoming 值比较）。
        entity.lastModified = syncClock.next()
        entity.deleted = dto.deleted
    }

    // ---- Entity → DTO mapping ----
    //
    // deviceId 回显行级来源（last-writer，provenanceOf）；无来源记录的旧行为
    // PROVENANCE_FALLBACK_DEVICE（"server"），与 v1 输出一致（客户端按 §1.4 归 web 侧）。

    private fun LocalFavoriteInfoEntity.toSyncFavoriteDto(writerDeviceId: String) = SyncFavoriteDto(
        gid = gid, token = token, title = title, titleJpn = titleJpn,
        thumb = thumb, category = category, posted = posted, uploader = uploader,
        rating = rating, rated = rated, simpleLanguage = simpleLanguage,
        simpleTags = simpleTags, thumbWidth = thumbWidth, thumbHeight = thumbHeight,
        spanSize = spanSize, spanIndex = spanIndex, spanGroupIndex = spanGroupIndex,
        favoriteSlot = favoriteSlot, favoriteName = favoriteName, pages = pages,
        time = time, lastModified = lastModified, deviceId = writerDeviceId,
        deleted = deleted,
    )

    private fun HistoryInfoEntity.toSyncHistoryDto(writerDeviceId: String) = SyncHistoryDto(
        gid = gid, token = token, title = title, titleJpn = titleJpn,
        thumb = thumb, category = category, posted = posted, uploader = uploader,
        rating = rating, rated = rated, simpleLanguage = simpleLanguage,
        simpleTags = simpleTags, thumbWidth = thumbWidth, thumbHeight = thumbHeight,
        spanSize = spanSize, spanIndex = spanIndex, spanGroupIndex = spanGroupIndex,
        favoriteSlot = favoriteSlot, favoriteName = favoriteName, pages = pages,
        mode = mode, page = page, time = time, lastModified = lastModified, deviceId = writerDeviceId,
        deleted = deleted,
    )

    private fun DownloadInfoEntity.toSyncDownloadDto(labelNames: Map<Int, String>, writerDeviceId: String) = SyncDownloadDto(
        gid = gid, token = token, title = title, titleJpn = titleJpn,
        thumb = thumb, category = category, posted = posted, uploader = uploader,
        rating = rating, rated = rated, simpleLanguage = simpleLanguage,
        simpleTags = simpleTags, thumbWidth = thumbWidth, thumbHeight = thumbHeight,
        spanSize = spanSize, spanIndex = spanIndex, spanGroupIndex = spanGroupIndex,
        favoriteSlot = favoriteSlot, favoriteName = favoriteName, pages = pages,
        state = state, legacy = legacy, auto = auto, total = total, finished = done,
        label = labelNames[label], time = time, lastModified = lastModified, deviceId = writerDeviceId,
        deleted = deleted,
    )

    private fun BookmarkInfoEntity.toSyncBookmarkDto(writerDeviceId: String) = SyncBookmarkDto(
        gid = gid, token = token, title = title, titleJpn = titleJpn,
        thumb = thumb, category = category, posted = posted, uploader = uploader,
        rating = rating, rated = rated, simpleLanguage = simpleLanguage,
        simpleTags = simpleTags, thumbWidth = thumbWidth, thumbHeight = thumbHeight,
        spanSize = spanSize, spanIndex = spanIndex, spanGroupIndex = spanGroupIndex,
        favoriteSlot = favoriteSlot, favoriteName = favoriteName, pages = pages,
        page = note?.toIntOrNull() ?: 0, time = time, lastModified = lastModified, deviceId = writerDeviceId,
        deleted = deleted,
    )

    private fun FilterEntity.toSyncFilterDto(writerDeviceId: String) = SyncFilterDto(
        mode = type, text = text, enabled = enabled,
        lastModified = lastModified, deviceId = writerDeviceId,
        deleted = deleted,
    )

    private fun QuickSearchEntity.toSyncQuickSearchDto(writerDeviceId: String) = SyncQuickSearchDto(
        name = name, mode = mode, category = category, keyword = keyword,
        advanceSearch = advanceSearch, minRating = minRating,
        pageFrom = pageFrom, pageTo = pageTo,
        time = time, lastModified = lastModified, deviceId = writerDeviceId,
        deleted = deleted,
    )

    private fun DownloadLabelEntity.toSyncDownloadLabelDto(writerDeviceId: String) = SyncDownloadLabelDto(
        label = label, time = time, lastModified = lastModified,
        deviceId = writerDeviceId, deleted = deleted,
    )
}
