package com.hippo.anotherviewer.web.service

import java.io.File

/**
 * Resolve a download row's content directory against the CURRENT downloads root.
 *
 * Rows restored from a backup or copied from another machine carry absolute
 * paths of the old host (`/Users/...` on a macOS origin); those are
 * meaningless on this host and silently break every page write (ENOENT).
 * Backups are path-independent by contract, so a stored absolute path that
 * does not live under the current root is ignored and the default
 * `<root>/<gid>` layout is used instead. Relative stored paths keep
 * resolving against the working directory (legacy row format).
 *
 * Directory naming (2026-08-30): downloads also accept the Android-style
 * `{gid}-{title}` directory (human-readable, `{gid}` prefix leaves them
 * parseable). New writes use `{gid}-{title}` via [dirName]; legacy `{gid}`
 * dirs remain supported by [parseGid].
 */
object DownloadDirs {

    /**
     * Effective content directory for [gid]: the stored [storedDir] when it is
     * usable on this host (relative, or absolute inside the root whose name is
     * within the 255-byte component limit or already exists as a directory),
     * otherwise a directory under `<rootPath>` named [dirName] (or the legacy
     * plain gid dir when no title is known).
     */
    fun resolve(rootPath: String, gid: Long, storedDir: String?, title: String? = null): File {
        val root = File(rootPath)
        if (!storedDir.isNullOrBlank()) {
            val stored = File(storedDir)
            if (!stored.isAbsolute) return stored
            val canonical = runCatching { stored.canonicalFile }.getOrNull()
            val rootCanonical = runCatching { root.canonicalFile }.getOrNull()
            if (canonical != null && rootCanonical != null &&
                canonical.path.startsWith(rootCanonical.path + File.separator) &&
                // 旧版本只按标题自身限长，可能把超过单组件上限的 `{gid}-{title}`
                // 目录名写进 downloadDir（目录建不出来，每页 ENAMETOOLONG）。
                // 这种不可用的存量路径不保留，按新 dirName 的截断名重建；
                // 名字超限但确实存在的目录（NTFS 按 UTF-16 计数可 >255 字节）仍保留。
                (canonical.name.toByteArray(Charsets.UTF_8).size <= MAX_FILENAME_BYTES || canonical.isDirectory)
            ) {
                return canonical
            }
        }
        return if (!title.isNullOrBlank()) File(root, dirName(gid, title))
        else File(root, gid.toString())
    }

    /**
     * 目录名的新下载写入：`{gid}-{sanitizedTitle}`，对齐 Android
     * `FileUtils.sanitizeFilename(gid + "-" + title)`（SpiderDen.getGalleryDownloadDir），
     * 保证两端同一标题生成同一目录名（存储互用）。空白标题回落纯 `{gid}`。
     *
     * 255 字节上限作用于**整个目录组件**（`{gid}-` 前缀也计入）：只限制标题本身
     * 会让 `{gid}-{255 字节标题}` 超出 ext4/NTFS 的单组件上限（ENAMETOOLONG），
     * 目录建不出来、页文件也写不进去。这里给前缀留出字节预算后再截断标题；
     * 数据库/调用方持有的 title 保持完整，不受影响。
     */
    fun dirName(gid: Long, title: String?): String {
        val safe = title?.let(::sanitizeTitle).orEmpty()
        if (safe.isBlank()) return gid.toString()
        val prefix = "$gid-"
        val budget = MAX_FILENAME_BYTES - prefix.toByteArray(Charsets.UTF_8).size
        val kept = truncateUtf8(safe, budget).trim()
        return if (kept.isBlank()) gid.toString() else prefix + kept
    }

    /**
     * 与 Android `com.hippo.lib.yorozuya.FileUtils.sanitizeFilename` 对齐：
     * 移除 FORBIDDEN_FILENAME_CHARACTERS（\ / : * ? " < > |），UTF-8 字节数
     * ≤255 截断（4 字节代理对按一个 code point 整体计 4 字节、不拆开），trim。
     */
    fun sanitizeTitle(title: String): String {
        var filename = StringBuilder(title.length)
        for (ch in title) {
            if (ch !in FORBIDDEN_CHARS) filename.append(ch)
        }
        return truncateUtf8(filename.toString(), MAX_FILENAME_BYTES).trim()
    }

    /** 单个路径组件的 UTF-8 字节上限（ext4 NAME_MAX = 255 字节）。 */
    private const val MAX_FILENAME_BYTES = 255

    /**
     * [text] 的最长前缀，使其 UTF-8 字节数 ≤ [maxBytes]。逐 code point 累加：
     * 4 字节字符（代理对）要么完整保留、要么整体舍弃，绝不切开代理对。
     */
    private fun truncateUtf8(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        var byteCount = 0
        var end = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val bytes = when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            if (byteCount + bytes > maxBytes) break
            byteCount += bytes
            index += Character.charCount(codePoint)
            end = index
        }
        return text.substring(0, end)
    }

    private val FORBIDDEN_CHARS = charArrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')

    /**
     * Parse gid from a directory name: `1234` → 1234, `1234-Some Title` → 1234.
     * Returns null when the name has no leading numeric gid (not ours).
     */
    fun parseGid(dirName: String): Long? =
        dirName.substringBefore('-').toLongOrNull()

    /**
     * Match a directory name as an ours layout: `{gid}` or `{gid}-{title}`.
     */
    fun isOursDir(dirName: String): Boolean = parseGid(dirName) != null

    /**
     * 根目录一次 listFiles → gid → 目录（同名冲突保留首个）。
     *
     * 「全部下载」的磁盘校验逐行调用 [findExisting] 会退化成 N 次根目录扫描
     * （9000+ 目录规模下明显）；批量入口用它一次建表，逐行走 Map。
     */
    fun listOurDirs(rootPath: String): Map<Long, File> =
        File(rootPath).listFiles { f -> f.isDirectory && isOursDir(f.name) }
            .orEmpty()
            .mapNotNull { f -> parseGid(f.name)?.let { it to f } }
            .toMap()

    /**
     * 找到 gid 在磁盘上的既有目录：精确 `{gid}` 优先，其次任意 `{gid}-*`
     * （标题后缀，Android/新下载命名）。无既有目录时返回 null。
     *
     * 用途：DB 行的 downloadDir 为空/失效（App 推送行、旧机器绝对路径）而磁盘
     * 上已有内容目录时，让下载/校验找回它——否则会另建裸 `<gid>` 目录重复
     * 下载，或校验永远不过导致行卡死在 Wait/Downloading。
     */
    fun findExisting(rootPath: String, gid: Long): File? {
        val root = File(rootPath)
        val exact = File(root, gid.toString())
        if (exact.isDirectory) return exact
        return root.listFiles { f -> f.isDirectory && f.name.startsWith("$gid-") }?.firstOrNull()
    }
}
