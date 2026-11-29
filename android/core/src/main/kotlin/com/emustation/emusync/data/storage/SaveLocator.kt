package com.emustation.emusync.data.storage

import java.io.File

/**
 * 選んだフォルダの中から、機種ごとのセーブのフォルダを探す（Android 版・Windows 版で共通）。
 * 目印はフォルダの並び（例 PSP なら …/PSP/SAVEDATA）。大文字・小文字は問わない（Windows のため）。
 * 選んだフォルダが目印の途中（…/PSP）や、セーブのフォルダそのもの（…/SAVEDATA）でも見つける
 */
object SaveLocator {
    /**
     * 見つけたセーブのフォルダ。
     * [base] と [rel] は Android 版のターゲットの「データフォルダ」と「同期するフォルダ（相対パス）」に入れる形
     */
    data class Found(val dir: File, val base: File, val rel: String, val score: Int)

    /** 目印：最後の [suffix] 個のフォルダの名前（正規表現）。そのうち後ろの [relLen] 個が Android の相対パス */
    private class Spec(val suffix: List<Regex>, val relLen: Int, val fileBonus: (File) -> Int = { 0 })

    private fun seg(s: String) = Regex(Regex.escape(s), RegexOption.IGNORE_CASE)
    private val HEX32 = Regex("[0-9a-f]{32}", RegexOption.IGNORE_CASE)
    private val USER8 = Regex("\\d{8}")

    private fun countFiles(dir: File, ext: String?): Int =
        dir.listFiles()?.count { it.isFile && (ext == null || it.extension.equals(ext, true)) } ?: 0

    private fun specFor(target: String): Spec? = when (target) {
        "psp" -> Spec(listOf(seg("PSP"), seg("SAVEDATA")), 1)
        "vita" -> Spec(listOf(seg("ux0"), seg("user"), seg("00"), seg("savedata")), 4)
        "ps2" -> Spec(listOf(seg("memcards")), 1) { countFiles(it, "ps2") * 10 }
        "ps3" -> Spec(listOf(seg("dev_hdd0"), seg("home"), USER8, seg("savedata")), 4)
        "3ds" -> Spec(listOf(seg("sdmc"), seg("Nintendo 3DS"), HEX32, HEX32), 4)
        "wii" -> Spec(listOf(seg("Wii"), seg("title"), seg("00010000")), 3)
        else -> null
    }

    /** 探せる機種か */
    fun supports(target: String) = target == "nds" || specFor(target) != null

    /**
     * [root] の中を探す。見つけたものを、ありそうな順に返す（中身があるもの・浅いものが先）。
     * 調べるのは [maxDepth] 段まで、フォルダ [maxDirs] 個まで（大きなフォルダを選んでも止まらないように）
     */
    fun find(target: String, root: File, maxDepth: Int = 7, maxDirs: Int = 30_000): List<Found> {
        if (!root.isDirectory) return emptyList()
        val out = mutableListOf<Found>()
        val spec = specFor(target)
        var visited = 0
        val queue = ArrayDeque<Pair<File, Int>>()
        queue += root.absoluteFile to 0
        while (queue.isNotEmpty() && visited < maxDirs) {
            val (dir, depth) = queue.removeFirst()
            visited++
            if (spec != null) {
                matchTail(dir, spec)?.let { base ->
                    val score = 100 + (countFiles(dir, null) + subdirs(dir).size).coerceAtMost(50) + spec.fileBonus(dir) - depth
                    out += Found(dir, base, relOf(dir, spec.relLen), score)
                }
            } else if (target == "nds") {
                // melonDS：.sav のあるフォルダ（名前が saves などなら、なおよい）
                val sav = countFiles(dir, "sav")
                if (sav > 0) {
                    val named = if (dir.name.lowercase() in setOf("saves", "save", "sav", "savedata", "battery")) 30 else 0
                    out += Found(dir, dir, "", 100 + sav.coerceAtMost(50) * 2 + named - depth)
                }
            }
            if (depth >= maxDepth) continue
            for (child in subdirs(dir)) {
                if (skip(child)) continue
                queue += child to depth + 1
            }
        }
        return out.distinctBy { it.dir.path }.sortedByDescending { it.score }
    }

    /** フォルダの名前の並びの後ろが目印と合えば、データフォルダ（相対パスを除いた部分）を返す */
    private fun matchTail(dir: File, spec: Spec): File? {
        var cur: File? = dir
        for (re in spec.suffix.asReversed()) {
            val c = cur ?: return null
            if (!re.matches(c.name)) return null
            cur = c.parentFile
        }
        var base: File = dir
        repeat(spec.relLen) { base = base.parentFile ?: return null }
        return base
    }

    private fun relOf(dir: File, n: Int): String {
        val parts = ArrayDeque<String>()
        var cur: File? = dir
        repeat(n) { parts.addFirst(cur!!.name); cur = cur!!.parentFile }
        return parts.joinToString("/")
    }

    private fun subdirs(dir: File): List<File> =
        dir.listFiles()?.filter { it.isDirectory && !java.nio.file.Files.isSymbolicLink(it.toPath()) }.orEmpty()
            .sortedBy { it.name.lowercase() }

    /** 隠しフォルダと、ほかのアプリから読めない Android/data・Android/obb は飛ばす */
    private fun skip(dir: File): Boolean {
        val n = dir.name
        if (n.startsWith(".")) return true
        if ((n == "data" || n == "obb") && dir.parentFile?.name == "Android") return true
        if (n.equals("\$Recycle.Bin", true) || n.equals("System Volume Information", true)) return true
        return false
    }
}
