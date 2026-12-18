package com.hippo.anotherviewer.web.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class DownloadDirsTest {

    @TempDir
    lateinit var tempDir: File

    private val root: File get() = File(tempDir, "downloads")

    // ── 跨机器迁移：外来绝对路径回落 <root>/<gid> ──

    @Test
    fun `absolute path from another host falls back to root-gid`() {
        val resolved = DownloadDirs.resolve(root.absolutePath, 3513582L, "/Users/bob/AnotherViewer/./data/downloads/3513582")
        assertEquals(File(root, "3513582").path, resolved.path)
    }

    @Test
    fun `any foreign absolute prefix is ignored`() {
        val resolved = DownloadDirs.resolve(root.absolutePath, 1L, "/some/other/nas/share/1")
        assertEquals(File(root, "1").path, resolved.path)
    }

    // ── 本机正常情形：根内绝对路径原样保留 ──

    @Test
    fun `absolute path inside the current root is kept`() {
        root.mkdirs()
        val inside = File(root, "42").apply { mkdirs() }
        val resolved = DownloadDirs.resolve(root.absolutePath, 42L, inside.absolutePath)
        assertTrue(resolved.canonicalPath == inside.canonicalPath)
    }

    // ── 兼容旧相对路径与缺省 ──

    @Test
    fun `relative stored path keeps resolving against working directory`() {
        val resolved = DownloadDirs.resolve(root.absolutePath, 7L, "./data/downloads/7")
        assertEquals("./data/downloads/7", resolved.path)
    }

    @Test
    fun `null or blank stored path falls back to root-gid`() {
        assertEquals(File(root, "9").path, DownloadDirs.resolve(root.absolutePath, 9L, null).path)
        assertEquals(File(root, "9").path, DownloadDirs.resolve(root.absolutePath, 9L, "").path)
        assertEquals(File(root, "9").path, DownloadDirs.resolve(root.absolutePath, 9L, "   ").path)
    }

    // ── 2026-08-30：Android 对齐目录命名 `{gid}-{title}` ──

    @Test
    fun `dirName builds gid-title and falls back to plain gid when title blank`() {
        assertEquals("123-Some Title", DownloadDirs.dirName(123L, "Some Title"))
        assertEquals("123", DownloadDirs.dirName(123L, ""))
        assertEquals("123", DownloadDirs.dirName(123L, null))
    }

    @Test
    fun `dirName sanitizes filesystem-special chars like Android sanitizeFilename`() {
        // 与 Android sanitizeFilename（\ / : * ? " < > | + control 移除）对齐——
        // 方括号/括弧和空格保留，超长/空白标题回落到纯 gid。
        assertEquals(
            "1014380-(C84) [Behind Moon (Q)] DRII Ep.3 Hermes no-komodo",
            DownloadDirs.dirName(
                1014380L,
                "(C84) [Behind Moon (Q)] DRII: Ep.3 \"Hermes\" <no-komodo> \\ | ? *",
            ),
        )
    }

    @Test
    fun `parseGid reads legacy plain and gid-title directory names`() {
        assertEquals(123L, DownloadDirs.parseGid("123"))
        assertEquals(123L, DownloadDirs.parseGid("123-Some Title"))
        assertEquals(123L, DownloadDirs.parseGid("123-(C84) 标题"))
        assertNull(DownloadDirs.parseGid("-123"))
        assertNull(DownloadDirs.parseGid("not-a-number"))
    }

    @Test
    fun `isOursDir accepts both layouts and rejects others`() {
        assertTrue(DownloadDirs.isOursDir("123"))
        assertTrue(DownloadDirs.isOursDir("123-title"))
        assertTrue(!DownloadDirs.isOursDir("title-only"))
        assertTrue(!DownloadDirs.isOursDir(""))
    }

    @Test
    fun `resolve with a title falls back to gid-title dir`() {
        val resolved = DownloadDirs.resolve(root.absolutePath, 7L, "/some/old/nas/dir", "Alpha")
        assertEquals(File(root, "7-Alpha").path, resolved.path)
    }

    // ── 既有目录发现（2026-10-11）：downloadDir 为空/失效时找回 gid-title 目录 ──

    @Test
    fun `findExisting prefers exact gid dir then gid-title`() {
        root.mkdirs()
        File(root, "123-Titled Dir").mkdirs()
        // 只有标题目录：命中 gid-*。
        assertEquals(File(root, "123-Titled Dir").path, DownloadDirs.findExisting(root.absolutePath, 123L)?.path)
        // 精确 <gid> 存在时优先于标题目录（legacy 判定口径）。
        File(root, "123").mkdirs()
        assertEquals(File(root, "123").path, DownloadDirs.findExisting(root.absolutePath, 123L)?.path)
        // 都不存在 → null（新下载走既定 resolve 路径）。
        assertNull(DownloadDirs.findExisting(root.absolutePath, 999L))
    }

    @Test
    fun `findExisting ignores files and unrelated names`() {
        root.mkdirs()
        File(root, "456").writeText("not a dir")
        File(root, "456-extra.txt").writeText("file with prefix")
        assertNull(DownloadDirs.findExisting(root.absolutePath, 456L))
    }

    @Test
    fun `listOurDirs maps gid to dir and skips foreign names`() {
        root.mkdirs()
        File(root, "1").mkdirs()
        File(root, "2-With Title").mkdirs()
        File(root, "module-info").mkdirs()
        File(root, "readme.txt").writeText("x")
        val dirs = DownloadDirs.listOurDirs(root.absolutePath)
        assertEquals(setOf(1L, 2L), dirs.keys)
        assertEquals(File(root, "2-With Title").path, dirs[2L]?.path)
    }

    // ── 2026-12：超长标题目录名 ENAMETOOLONG —— 255 字节上限必须计入 `{gid}-` 前缀 ──

    @Test
    fun `dirName counts the gid prefix within the 255 byte component limit`() {
        val longMixed = "中文全角ＡＢＣ１２３English-Title_".repeat(20)
        assertTrue(longMixed.toByteArray(Charsets.UTF_8).size > 255)
        val name = DownloadDirs.dirName(12345L, longMixed)
        val bytes = name.toByteArray(Charsets.UTF_8)
        assertTrue(bytes.size <= 255, "utf8 bytes=${bytes.size}")
        assertTrue(name.length <= 255, "utf16 chars=${name.length}")
        // 按 UTF-8 编码回读仍是原字符串：截断没有落在多字节字符中间。
        assertEquals(name, String(bytes, Charsets.UTF_8))
        assertFalse(name.contains('\uFFFD'))
        // gid 前缀完整可回读，且保留了可读的标题前缀。
        assertTrue(name.startsWith("12345-"))
        assertEquals(12345L, DownloadDirs.parseGid(name))
        assertTrue(name.length > 8)
        // 传入的标题本身不被修改（数据库仍保存完整 title）。
        assertEquals(20 * "中文全角ＡＢＣ１２３English-Title_".length, longMixed.length)
    }

    @Test
    fun `dirName leaves short titles and exact-fit titles untouched and truncates only overflow`() {
        // 短标题（含中文/全角）行为不变。
        assertEquals("12345-(C84) 中文标题 ＡＢＣ 123", DownloadDirs.dirName(12345L, "(C84) 中文标题 ＡＢＣ 123"))
        // 12345- 前缀占 6 字节，预算 249 字节：刚好占满时不改动。
        val fitAscii = "A".repeat(249)
        assertEquals("12345-$fitAscii", DownloadDirs.dirName(12345L, fitAscii))
        // 中文按 3 字节计：83 个汉字 = 249 字节正好，第 84 个整体舍弃。
        val fitCjk = "中".repeat(83)
        assertEquals("12345-$fitCjk", DownloadDirs.dirName(12345L, fitCjk))
        assertEquals("12345-$fitCjk", DownloadDirs.dirName(12345L, "中".repeat(84)))
    }

    @Test
    fun `dirName truncates long single-byte titles to the remaining budget`() {
        val name = DownloadDirs.dirName(12345L, "A".repeat(400))
        assertEquals("12345-" + "A".repeat(249), name)
        assertEquals(255, name.length)
        assertEquals(255, name.toByteArray(Charsets.UTF_8).size)
    }

    @Test
    fun `dirName never splits a four-byte character when truncating`() {
        // 245 ASCII + 第一个 emoji(4B) = 249B 占满预算；第二个 emoji 整体舍弃，不留下半个代理对。
        val name = DownloadDirs.dirName(12345L, "A".repeat(245) + "😀😀")
        assertEquals("12345-" + "A".repeat(245) + "😀", name)
        assertEquals(255, name.toByteArray(Charsets.UTF_8).size)
        // 末尾是完整 emoji 的低代理：代理对未被拆开。
        assertTrue(Character.isLowSurrogate(name.last()))
        assertEquals("😀", name.substring(name.length - 2))
        // 截断点正好落在 4 字节 emoji 之前：前一个字符放不下时连 emoji 一起不要。
        val beforeEmoji = DownloadDirs.dirName(12345L, "A".repeat(246) + "😀")
        assertEquals("12345-" + "A".repeat(246), beforeEmoji)
        assertTrue(beforeEmoji.toByteArray(Charsets.UTF_8).size <= 255)
    }

    @Test
    fun `dirName truncates two byte characters without splitting them`() {
        // 西里尔字母「ж」= 2 UTF-8 字节：预算 249 → 124 个（248 字节），第 125 个整体舍弃。
        val name = DownloadDirs.dirName(12345L, "ж".repeat(130))
        assertEquals("12345-" + "ж".repeat(124), name)
        assertEquals(6 + 248, name.toByteArray(Charsets.UTF_8).size)
    }

    @Test
    fun `dirName trims trailing spaces exposed by truncation`() {
        // sanitizeTitle 先按 255 字节截断标题（247 A + 3 空格 + 5 B = 255），
        // dirName 再按 249 字节预算截断：247 A + 2 空格 = 249，末尾空格被 trim。
        val name = DownloadDirs.dirName(12345L, "A".repeat(247) + "   " + "B".repeat(20))
        assertEquals("12345-" + "A".repeat(247), name)
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255)
    }

    @Test
    fun `dirName tolerates malformed lone surrogates without exceeding the budget`() {
        val name = DownloadDirs.dirName(12345L, "A".repeat(245) + "\uD83D" + "B".repeat(20))
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(name.length <= 255)
        assertTrue(name.startsWith("12345-"))
        assertEquals(12345L, DownloadDirs.parseGid(name))
    }

    @Test
    fun `dirName strips traversal separators so the result stays directly under the root`() {
        assertEquals("12345-....etcpasswd", DownloadDirs.dirName(12345L, "../../etc/passwd"))
        assertEquals("12345-..", DownloadDirs.dirName(12345L, ".."))
        val resolved = DownloadDirs.resolve(root.absolutePath, 12345L, null, "../../etc/passwd")
        assertEquals(File(root, "12345-....etcpasswd").path, resolved.path)
        assertEquals(root.canonicalPath, resolved.canonicalFile.parentFile.canonicalPath)
    }

    @Test
    fun `dirName reserves budget for the longest gid prefix`() {
        val gid = Long.MAX_VALUE
        val name = DownloadDirs.dirName(gid, "中文标题".repeat(30))
        assertTrue(name.startsWith("$gid-"))
        assertEquals(gid, DownloadDirs.parseGid(name))
        // 前缀 20 字节 → 标题预算 235 字节 → 78 个汉字（234 字节），合计 254 字节。
        // 19 组「中文标题」= 19*12 = 228 字节，再加「中文」6 字节 = 234 字节（合计 254）。
        val expected = "$gid-" + "中文标题".repeat(19) + "中文"
        assertEquals(expected, name)
        assertEquals(254, name.toByteArray(Charsets.UTF_8).size)
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255)
    }

    @Test
    fun `dirName falls back to plain gid when sanitized title is blank`() {
        assertEquals("12345", DownloadDirs.dirName(12345L, "   "))
        assertEquals("12345", DownloadDirs.dirName(12345L, " \t\n "))
        assertEquals("12345", DownloadDirs.dirName(12345L, "\\/:*?\"<>|"))
        assertEquals("12345", DownloadDirs.dirName(12345L, "\\/:*?\"<>|" + " ".repeat(300)))
    }

    @Test
    fun `dirName result can be created on disk and accepts a page file`() {
        root.mkdirs()
        val longTitle = "中文标题与English long title 全角ＡＢＣ１２３ ".repeat(12)
        val name = DownloadDirs.dirName(12345L, longTitle)
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(name.length <= 255)
        val dir = File(root, name)
        assertTrue(dir.mkdirs(), "mkdirs failed for a ${name.toByteArray(Charsets.UTF_8).size}-byte name")
        assertTrue(dir.isDirectory)
        val page = File(dir, "00000001.jpg")
        page.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(page.isFile)
        assertEquals(3L, page.length())
        assertEquals(12345L, DownloadDirs.parseGid(dir.name))
        assertEquals(setOf(12345L), DownloadDirs.listOurDirs(root.absolutePath).keys)
    }

    @Test
    fun `resolve and findExisting locate the dir built from a truncated long title`() {
        root.mkdirs()
        val longTitle = "长标题LongTitle".repeat(30)
        val expected = File(root, DownloadDirs.dirName(12345L, longTitle)).apply { mkdirs() }
        assertTrue(expected.isDirectory)
        assertTrue(expected.name.toByteArray(Charsets.UTF_8).size <= 255)
        // 外来路径/缺省 downloadDir 都按新目录名回落，且与写入方同一路径。
        val foreign = if (File.separatorChar == '\\') "Z:\\old\\nas\\dir" else "/some/old/nas/dir"
        assertEquals(expected.path, DownloadDirs.resolve(root.absolutePath, 12345L, foreign, longTitle).path)
        assertEquals(expected.path, DownloadDirs.resolve(root.absolutePath, 12345L, null, longTitle).path)
        assertEquals(expected.path, DownloadDirs.findExisting(root.absolutePath, 12345L)?.path)
        assertEquals(12345L, DownloadDirs.parseGid(expected.name))
    }

    @Test
    fun `legacy gid-title dir stays reachable when the title is now truncated differently`() {
        root.mkdirs()
        val legacy = File(root, "12345-Legacy Title").apply { mkdirs() }
        val longTitle = "新的超长标题NewTitle".repeat(40)
        assertTrue(legacy.isDirectory)
        // 旧目录名与新 dirName 不同：findExisting 仍按 gid- 前缀找到它，
        // 行内既有的根内绝对路径由 resolve 原样保留（不重建、不重复下载）。
        assertEquals(legacy.path, DownloadDirs.findExisting(root.absolutePath, 12345L)?.path)
        assertEquals(
            legacy.canonicalPath,
            DownloadDirs.resolve(root.absolutePath, 12345L, legacy.absolutePath, longTitle).canonicalPath,
        )
        assertFalse(File(root, DownloadDirs.dirName(12345L, longTitle)).exists())
    }

    @Test
    fun `sanitizeTitle still strips forbidden chars and caps a title at 255 bytes`() {
        assertEquals("Some Title", DownloadDirs.sanitizeTitle(" Some: Title? "))
        assertEquals("", DownloadDirs.sanitizeTitle("\\\\/:*?\"<>|"))
        assertEquals("中".repeat(85), DownloadDirs.sanitizeTitle("中".repeat(100)))
        assertEquals("😀".repeat(63), DownloadDirs.sanitizeTitle("😀".repeat(70)))
    }

    @Test
    fun `resolve discards a stored dir inside the root whose component exceeds 255 bytes`() {
        root.mkdirs()
        val longTitle = "超长标题LongTitle".repeat(30)
        val overlong = File(root, "12345-$longTitle")
        assertTrue(overlong.name.toByteArray(Charsets.UTF_8).size > 255)
        // 旧版本落库的根内绝对路径名已超限（永远建不出目录）：不沿用，回落到
        // 新 dirName 的截断目录，后续 downloadDir 可自愈。
        val resolved = DownloadDirs.resolve(root.absolutePath, 12345L, overlong.absolutePath, longTitle)
        val expected = File(root, DownloadDirs.dirName(12345L, longTitle))
        assertEquals(expected.path, resolved.path)
        assertTrue(resolved.name.toByteArray(Charsets.UTF_8).size <= 255)
        assertEquals(12345L, DownloadDirs.parseGid(resolved.name))
        // 正常可用的根内存储路径（含旧式 gid-title 目录名）仍原样保留。
        val legacy = File(root, "12345-Legacy Title").apply { mkdirs() }
        assertEquals(legacy.canonicalPath, DownloadDirs.resolve(root.absolutePath, 12345L, legacy.absolutePath, longTitle).canonicalPath)
        // 不带 title 的调用方（maintenance/trash 等）仍按既有外来路径口径回落裸 gid。
        assertEquals(File(root, "12345").path, DownloadDirs.resolve(root.absolutePath, 12345L, overlong.absolutePath).path)
    }

    @Test
    fun `resolve rejects a stored path that escapes the root through dotdot`() {
        root.mkdirs()
        File(tempDir, "12345-outside").mkdirs()
        val escape = File(root, "../12345-outside").absolutePath
        assertEquals(
            File(root, "12345-Some Title").path,
            DownloadDirs.resolve(root.absolutePath, 12345L, escape, "Some Title").path,
        )
        assertEquals(File(root, "12345").path, DownloadDirs.resolve(root.absolutePath, 12345L, escape).path)
    }
}
