package com.emustation.emusync.desktop.platform

import java.util.concurrent.TimeUnit

/**
 * Linux の窓の操作（wmctrl があれば使う。なければ何もしない）。
 * X11（Wayland のデスクトップでも、エミュ・EmuStation の窓は多くが XWayland）の窓に
 * 「閉じて」（いつもの閉じるボタンと同じ）・「前に出て」と頼む
 */
object LinuxWindows {
    /** `wmctrl -lp` の 1 行：窓の ID・デスクトップ・プロセス ID・ホスト名・題名 */
    internal fun parseList(text: String): List<Pair<String, Long>> = text.lines().mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"), limit = 5)
        if (parts.size < 3 || !parts[0].startsWith("0x")) return@mapNotNull null
        val pid = parts[2].toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        parts[0] to pid
    }

    /** [pids] のプロセスの窓すべてに「閉じて」と頼む。頼んだ窓の数 */
    fun closeWindowsOf(pids: Set<Long>): Int {
        if (!isLinux) return 0
        val list = run("wmctrl", "-lp") ?: return 0
        val targets = parseList(list).filter { it.second in pids }.map { it.first }
        targets.forEach { run("wmctrl", "-i", "-c", it) }
        return targets.size
    }

    /** X11 の窓 ID の窓を前に出す（デスクトップによっては、点滅させるだけのこともある） */
    fun activate(xid: Long): Boolean {
        if (!isLinux || xid <= 0) return false
        return run("wmctrl", "-i", "-a", "0x%08x".format(xid)) != null
    }

    private fun run(vararg cmd: String): String? = runCatching {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(3, TimeUnit.SECONDS)) { p.destroyForcibly(); return null }
        out.takeIf { p.exitValue() == 0 }
    }.getOrNull()
}
