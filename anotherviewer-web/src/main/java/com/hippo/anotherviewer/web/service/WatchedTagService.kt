package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.Settings
import com.hippo.anotherviewer.client.SiteClient
import com.hippo.anotherviewer.client.SiteEngine
import com.hippo.anotherviewer.client.SiteRequestBuilder
import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.client.data.userTag.UserTag
import com.hippo.anotherviewer.client.parser.MyTagLitParser
import com.hippo.anotherviewer.web.config.SiteCoreConfigProperties
import com.hippo.anotherviewer.web.dto.WatchedTagDto
import com.hippo.anotherviewer.web.util.bytesBounded
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * EH 账号原生 watched tags（`/mytags`）的读写服务。
 *
 * ## 为什么是账号级共享状态
 *
 * 服务器与 Android 共用同一个 EH 账号（`eh_session` 单例经 LWW 同步，见 ADR-0004），
 * EH 的 watched 列表因此是**两边看到同一份**的状态：WebUI 在这里增删标签，Android
 * 订阅页立刻可见，反之亦然。这也是「订阅刷新」优先走 `GET /api/v1/gallery/feed?
 * mode=subscription` 的原因（EH 侧推送式列表，省掉全网搜索式轮询宽度，计划 §2.4/§7.1）。
 *
 * ## 为什么不直接调 [SiteEngine.addTag] / `deleteWatchedTag`
 *
 * 核心 [com.hippo.anotherviewer.client.data.userTag.TagPushParam] 是空壳（
 * `addTagParam()` 返回 ""），[UserTag.deleteParam] 的 `tagname_delete` 路径也不在本
 * 仓库里经任何调用方验证。本服务直接构造表单体（与 Android 端
 * `app/.../data/userTag/TagPushParam.java` 的字段集一致），复用
 * [SiteRequestBuilder]（Host/UA/Accept/Referer/Origin 指纹与站点其余流量一致）与
 * [MyTagLitParser]（返回值就是刷新后的完整列表），并在 IO 失败时喂熔断器。
 *
 * 读取走 [SiteEngine.getWatchedList]：它已经做了 `Settings.isLogin()` 短路，且
 * [com.hippo.anotherviewer.web.service.SiteSessionManager] 会把真实会话状态同步进
 * 该标志位。
 *
 * ## 契约
 *
 * 三个公开入口的返回值都是**操作后的完整列表**（EH 每次 POST 都回整页），调用方
 * 无需再补一次 GET。会话过期抛 [SiteSessionExpiredException]（→401），EH DOWN 抛
 * [EhUnavailableException]（→503），两种情况都**不**发起上游请求、不触发探测。
 */
@Service
class WatchedTagService(
    private val sessionManager: SiteSessionManager,
    private val availability: EhAvailabilityService,
    private val config: SiteCoreConfigProperties,
) {

    private val logger = LoggerFactory.getLogger(WatchedTagService::class.java)

    private val client: OkHttpClient get() = sessionManager.okHttpClient

    /**
     * 当前账号的全部 user tag（含未订阅项；watch/hide 由 EH 的 checked 状态回显）。
     *
     * EH 会话不可用时返回给调用方的是异常而不是空列表——空列表在 UI 上与「真的没有
     * 标签」无法区分，订阅页会把熔断误导成"账号清空了"。
     */
    fun listTags(): List<WatchedTagDto> = fetchRawTags().map { it.toDto() }

    /**
     * 新增 user tag。默认 `watch=true`：本功能的语义就是"订阅这个标签"，
     * 只登记不订阅才显式传 false。
     *
     * @param name 标签名，如 `language:chinese`；服务端负责 URL 编码。
     * @param hidden 订阅时隐藏该标签的列表条目（EH `taghide_new`）。
     */
    fun addTag(name: String, watch: Boolean = true, hidden: Boolean = false): List<WatchedTagDto> =
        post(requireNotNull(buildAddParam(name, watch, hidden)) { "empty param" })

    /**
     * 按标签名删除。EH 的删除走「批量修改」分支，按行标识提交
     * （`modify_usertags[]=<id>`），因此先读一次当前列表把名字解析成行标识；
     * 名字不在列表里则按"已删除"幂等返回当前列表。
     */
    fun deleteTag(name: String): List<WatchedTagDto> {
        sessionManager.requireValidSession()
        val current = fetchRawTags()
        val body = buildDeleteBody(name, current)
        if (body == null) {
            logger.debug("Watched tag not found, nothing to delete: {}", name.trim())
            return current.map { it.toDto() }
        }
        return post(body)
    }

    /**
     * 刷新任务（SubscriptionRefreshService）是否应优先走 EH `/watched` 列表。
     *
     * watched 源是账号级的推送式列表：只要会话可用且熔断未 DOWN 就该用它，退化为
     * 关键词搜索只是兜底。此方法不发请求，只做本地判定，供调用方在拉列表前分支。
     */
    fun preferWatchedSource(): Boolean =
        Settings.isLogin() && !availability.isBlocked() && !sessionManager.isExpired()

    // ── 内部：上游访问 ──

    /** 读 `/mytags`，返回核心 [UserTag]（删除路径还要用它解析行标识）。 */
    private fun fetchRawTags(): List<UserTag> {
        sessionManager.requireValidSession()
        if (availability.isBlocked()) throw EhUnavailableException()
        val list = try {
            SiteEngine.getWatchedList(SimpleTask, client, SiteUrl.getMyTag())
        } catch (e: Exception) {
            throw translateFailure(e, "GET")
        }
        // getWatchedList 只在 !Settings.isLogin() 时回 null —— 标志位与真实会话脱节。
        if (list == null) throw SiteSessionExpiredException()
        return list.userTags.orEmpty()
    }

    private fun post(param: String): List<WatchedTagDto> {
        sessionManager.requireValidSession()
        if (availability.isBlocked()) throw EhUnavailableException()
        val url = SiteUrl.getMyTag()
        val request = SiteRequestBuilder(url).post(param.toRequestBody(FORM_MEDIA_TYPE)).build()
        val call = client.newCall(request)
        return try {
            call.execute().use { response ->
                val body = response.body?.bytesBounded(config.proxy.maxResponseBytes)
                    ?.toString(Charsets.UTF_8).orEmpty()
                if (response.code !in 200..299) {
                    availability.recordFailure("mytags HTTP ${response.code}")
                    throw EhUnavailableException("EH 平台标签操作失败（HTTP ${response.code}）")
                }
                MyTagLitParser.parse(body).userTags.orEmpty().map { it.toDto() }
                    .also { logger.info("Watched tags updated ({} entries)", it.size) }
            }
        } catch (e: Exception) {
            throw translateFailure(e, "POST")
        }
    }

    /**
     * 上游异常 → 业务异常。IO 失败喂熔断器（[EhAvailabilityService.recordFailure]），
     * 解析失败（登录页/错误块）算会话问题回 401——两者都不触发探测。
     */
    private fun translateFailure(e: Exception, method: String): RuntimeException = when {
        e is SiteSessionExpiredException -> e
        e is EhUnavailableException -> e
        isTransportFailure(e) -> {
            availability.recordFailure("mytags $method failed: ${e.message}")
            EhUnavailableException()
        }
        else -> {
            logger.warn("Watched tag $method failed: {}", e.message)
            SiteSessionExpiredException()
        }
    }

    private fun isTransportFailure(e: Exception): Boolean = when (e) {
        is java.io.IOException -> true
        is com.hippo.network.StatusCodeException -> true
        is com.hippo.anotherviewer.client.exception.SiteException -> false
        else -> e.message?.startsWith("EH 平台") == true
    }

    /** 核心接口要求非空 task；本服务同步执行、不取消，故只要一个哑实现。 */
    private object SimpleTask : SiteClient.Task {
        override fun isCancelled(): Boolean = false
        override fun setCall(call: Call) = Unit
    }

    private fun UserTag.toDto() = WatchedTagDto(
        name = tagName.orEmpty(),
        tagName = tagName.orEmpty(),
        watched = watched,
        hidden = hidden,
        color = color?.takeIf { it.isNotBlank() },
        tagWeight = if (tagWeight > 0) tagWeight else null,
    )

    internal companion object {

        /** x-www-form-urlencoded；EH 只认这一种表单编码。 */
        val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

        /**
         * 构造新增表单体（镜像 Android `TagPushParam.addTagParam()` 的字段集）。
         *
         * `taghidden_new` 只在 hidden=true 时出现；`tagweight_new` 固定 10（app 端同值）。
         */
        internal fun buildAddParam(name: String, watch: Boolean = true, hidden: Boolean = false): String =
            buildString {
                append("usertag_action=add")
                append("&tagname_new=").append(encode(name))
                if (watch) append("&tagwatch_new=on")
                if (hidden) append("&taghide_new=on")
                append("&tagcolor_new=&tagweight_new=10&usertag_target=0")
            }

        /**
         * 删除体：名字 → 行标识的解析结果落在 [bodyFor]，纯函数、可单测。
         * EH 的删除没有独立端点，走 `/mytags` 页面的「批量修改」分支
         * （[MASS] 标记 + `modify_usertags[]`，见 Better EH 用户脚本与 eros_fe
         * 同款提交）。`tagweight_new` 回填该行权重，否则 EH 会重置成 10。
         */
        internal fun buildDeleteBody(name: String, tags: List<UserTag>): String? {
            val wanted = name.trim()
            val row = tags.firstOrNull { it.tagName?.trim() == wanted } ?: return null
            return buildString {
                append("usertag_action=").append(MASS)
                append("&tagname_new=&tagcolor_new=")
                append("&tagweight_new=").append(if (row.tagWeight > 0) row.tagWeight else 10)
                append("&modify_usertags%5B%5D=").append(row.getId())
                append("&usertag_target=0")
            }
        }

        private const val MASS = "mass"

        /**
         * 表单值编码：空格 → `+`，其余按 RFC 3986（`language:chinese` → `language%3Achinese`）。
         */
        internal fun encode(value: String): String =
            java.net.URLEncoder.encode(value.trim(), "UTF-8")
    }
}
