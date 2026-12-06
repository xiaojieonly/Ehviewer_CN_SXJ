package com.hippo.anotherviewer.web.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hippo.anotherviewer.client.SiteRequestBuilder
import com.hippo.anotherviewer.client.SiteUrl
import com.hippo.anotherviewer.web.dto.TagSuggestionDto
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * 站点标签补全（规则表单的标签 chip 输入用）。
 *
 * EH 的补全走 `api.php` 的 `tagsuggest` 方法：`{"method":"tagsuggest","text":"futa"}`
 * → `{"tags":{"1067":{"ns":"female","tn":"futanari"},…}}`。返回以标签 id 为键，
 * `ns`/`tn` 是命名空间与去命名空间的标签名；`text` 里带冒号（`female:futa`）
 * 就只在那个命名空间里补全。
 *
 * 为什么不直接用 `SiteEngine.getGalleryList` 之类：站点把补全放在 API host 上，
 * 走的是 POST JSON，和列表拉取的 HTML 路径不同；但 cookie jar 与指纹仍然要
 * 一致，所以照旧用 [SiteRequestBuilder]（它会挂上同样的头）与会话 [OkHttpClient]。
 *
 * **它是兜底而不是主路径**：命中一律先查本地 [TagDictionaryService]，只有本地
 * 查不到（词库没拉下来、或者要的确实是冷门新标签）才打站点。
 */
@Service
class TagSuggestService(
    private val sessionManager: SiteSessionManager,
    private val dictionary: TagDictionaryService,
) {
    private val logger = LoggerFactory.getLogger(TagSuggestService::class.java)

    /** 会话客户端：与列表拉取共用同一个 cookie jar 与指纹。 */
    private val client: OkHttpClient get() = sessionManager.okHttpClient

    /**
     * 按前缀 [text] 取标签候选。空白输入直接回空。本地有结果就不再打站点。
     *
     * 站点出错（网络、非 200、JSON 变形）一律降级为空列表或已拿到的本地结果：
     * 补全是锦上添花，挂了不该让规则表单出错。
     */
    fun suggest(text: String): List<TagSuggestionDto> {
        val needle = text.trim()
        if (needle.isEmpty()) return emptyList()
        val local = dictionary.suggest(needle)
        if (local.isNotEmpty()) return local
        return runCatching { fetch(needle) }
            .getOrElse { t ->
                logger.warn("tag suggest failed for '{}': {}", needle, t.message)
                emptyList()
            }
    }

    private fun fetch(needle: String): List<TagSuggestionDto> {
        val payload = json.writeValueAsString(
            mapOf("method" to "tagsuggest", "text" to needle.take(MAX_TEXT)),
        )
        val builder = SiteRequestBuilder(
            SiteUrl.getApiUrl(),
            SiteUrl.getReferer() + "/",
            SiteUrl.getOrigin(),
        ).post(payload.toRequestBody(JSON))
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            val body = response.body?.string().orEmpty()
            val tags = json.readTree(body).path("tags")
            if (!tags.isObject) return emptyList()
            return tags.fields().asSequence()
                .mapNotNull { (key, node) -> node.toSuggestion(key) }
                .take(LIMIT)
                .toList()
        }
    }

    private fun JsonNode.toSuggestion(id: String): TagSuggestionDto? {
        val tag = path("tn").asText("").takeIf { it.isNotBlank() } ?: return null
        return TagSuggestionDto(
            namespace = path("ns").asText("").takeIf { it.isNotBlank() },
            tag = tag,
            // 站点给的 id；前端拿它做 :key，同名标签（不同命名空间）不会撞键。
            id = id,
        )
    }

    private companion object {
        const val LIMIT = 20
        const val MAX_TEXT = 128
        val JSON = "application/json; charset=utf-8".toMediaType()
        val json = jacksonObjectMapper()
    }
}
