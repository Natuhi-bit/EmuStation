package com.emustation.emusync.desktop.domain

import com.emustation.emusync.desktop.data.AppConfig
import com.emustation.emusync.desktop.data.RomFolder
import com.emustation.emusync.desktop.platform.isWindows
import java.io.File

/**
 * 見張る ROM のフォルダ（[AppConfig.romFolders]）から、まだライブラリにないゲームを探す。
 * [AppController] が定期的に呼び、見つけたものをライブラリに追加する。
 *
 * - コピーの途中のファイル（大きな ISO など）は、大きさと更新日時が前回と変わらなくなってから追加する
 *   （書きかけのファイルから型番やタイトルを調べると、間違った情報になるため）。更新日時が [settledMs] より古いものはすぐ追加する
 * - ライブラリから外したゲーム（[AppConfig.ignoredRoms]）は、自動では追加し直さない
 * - フォルダがない（外付けのドライブを外しているなど）ときは、そのフォルダを飛ばす
 */
class RomWatcher(
    private val clock: () -> Long = System::currentTimeMillis,
    private val settledMs: Long = 60_000,
) {
    /** 前回見たときの大きさと更新日時（コピーの途中かどうかを見分ける） */
    private val seen = HashMap<String, Pair<Long, Long>>()

    /** 新しく見つかった、追加してよいゲーム */
    fun scan(config: AppConfig): List<Pair<RomFolder, LibraryScanner.Found>> {
        val known = (config.games.map { it.rom } + config.ignoredRoms).map(::key).toSet()
        // 同じゲームの別のファイル（"X.iso" と "X.chd"、別のフォルダの同じゲームなど）も、追加済みとして扱う
        val knownGames = (config.games.map { it.target to it.rom } + config.ignoredRoms.map { null to it })
            .map { (t, r) -> t to LibraryScanner.identity(r) }.toSet()
        val out = mutableListOf<Pair<RomFolder, LibraryScanner.Found>>()
        val stillSeen = HashSet<String>()
        for (folder in config.romFolders) {
            val preset = Presets.byTarget(folder.target) ?: continue
            val dir = File(folder.path)
            if (!dir.isDirectory) continue
            for (found in LibraryScanner.scan(preset, dir)) {
                val k = key(found.rom)
                val id = LibraryScanner.identity(found.rom)
                if (k in known || (folder.target to id) in knownGames || (null to id) in knownGames) continue
                if (out.any { it.first.target == folder.target && LibraryScanner.identity(it.second.rom) == id }) continue
                val f = File(found.rom)
                if (!f.isFile) { // Vita のタイトル ID（インストール済みのフォルダ）
                    out += folder to found
                    continue
                }
                val now = f.length() to f.lastModified()
                stillSeen += k
                val settled = seen[k] == now || clock() - now.second > settledMs
                seen[k] = now
                if (settled) out += folder to found
            }
        }
        seen.keys.retainAll(stillSeen)
        return out
    }

    companion object {
        /** パスを比べるための形（Windows は大文字・小文字を区別しない） */
        fun key(path: String): String {
            val p = runCatching { File(path).absoluteFile.normalize().path }.getOrDefault(path)
            return if (isWindows) p.lowercase() else p
        }

        /** その ROM が、見張っているフォルダの中にあるか */
        fun inWatched(config: AppConfig, target: String, rom: String): Boolean {
            // Vita はタイトル ID（パスではない）。Vita のフォルダを見張っていれば、見張っているものとする
            if (!File(rom).isAbsolute) return config.romFolders.any { it.target == target }
            val k = key(rom)
            return config.romFolders.any { it.target == target && k.startsWith(key(it.path).trimEnd(File.separatorChar) + File.separator) }
        }
    }
}
