package com.hippo.anotherviewer.web.repository

import com.hippo.anotherviewer.web.entity.TagDictionaryEntity
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface TagDictionaryRepository : JpaRepository<TagDictionaryEntity, Long> {

    fun countByTagNamespace(tagNamespace: String): Long

    /**
     * 前缀补全：命中标签名或中文名，按"多像"排序后截断。
     *
     * 排序是这里最要紧的一半：
     *
     *  1. 完全相等（打 `yuri` 出 `yuri`，打 `百合` 出 `yuri` 而不出「百合川华」）；
     *  2. 标签名前缀（真正在打标签名的人，要的就是前缀续写）；
     *  3. 其余中文名前缀；
     *  4. 命名空间优先级 —— 打 `yuri` 时 `female:yuri` 比某位叫 yuri 的画师相关；
     *  5. 短的在前，再按字母。
     *
     * 两个 LIKE 条件放一条 SQL 而不是两次查询：调用方只有一个 [Pageable]，
     * 分开查还得自己并集去重、自己截断。`namespace:` 前缀已在 service 里剥掉，
     * 这里只按裸名比。LIKE 的转义字符用 `\`（SQLite 默认），tag 里出现的
     * `%`/`_` 由 service 预转义。
     *
     * 注意 `escape '\'` 只有一个反斜杠：Kotlin 的三引号串不处理转义，写成
     * `'\\'` 会被 Hibernate 当成"两个字符的转义符"而拒绝启动。
     */
    @Query(
        """
        select t from TagDictionaryEntity t
         where (:namespace is null or t.tagNamespace = :namespace)
           and (lower(t.tag) like :needle escape '\' or t.translated like :needle escape '\')
         order by
           case
             when lower(t.tag) = :exact or t.translated = :exact then 0
             when lower(t.tag) like :needle escape '\' then 1
             else 2
           end,
           case
             when t.tagNamespace in ('female', 'male', 'mixed', 'other', 'language', 'misc')
               then 0 else 1
           end,
           length(t.tag),
           t.tag
        """,
    )
    fun search(
        @Param("namespace") namespace: String?,
        @Param("needle") needle: String,
        @Param("exact") exact: String,
        pageable: Pageable,
    ): List<TagDictionaryEntity>
}
