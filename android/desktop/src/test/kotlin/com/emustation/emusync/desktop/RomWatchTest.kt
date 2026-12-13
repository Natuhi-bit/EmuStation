package com.emustation.emusync.desktop

import com.emustation.emusync.desktop.data.AppConfig
import com.emustation.emusync.desktop.data.ConfigStore
import com.emustation.emusync.desktop.data.Game
import com.emustation.emusync.desktop.data.RomFolder
import com.emustation.emusync.desktop.domain.AppController
import com.emustation.emusync.desktop.domain.RomWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 見張る ROM のフォルダ：増えたゲームを自動でライブラリに追加する */
class RomWatchTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // 今の時刻から（アプリの見張りは本物の時計を使うので、ROM の更新日時を未来にしない）
    private var now = System.currentTimeMillis()
    private val old = now - 3_600_000

    private fun rom(dir: File, name: String, size: Int = 10, mtime: Long = old) = File(dir, name).apply {
        parentFile.mkdirs()
        writeBytes(ByteArray(size))
        setLastModified(mtime)
    }

    @Test
    fun watcher_findsNewRoms_waitsForCopiesToFinish_skipsKnownIgnoredAndMissingFolders() {
        val ps2 = tmp.newFolder("PS2")
        rom(ps2, "Persona 3 FES (Japan).iso")
        rom(ps2, "RPG/Dragon Quest VIII (Japan).chd") // 下のフォルダも
        rom(ps2, "readme.txt")
        val config = AppConfig(
            romFolders = listOf(RomFolder("ps2", ps2.path), RomFolder("ps2", File(tmp.root, "unplugged").path)),
            games = listOf(Game(title = "x", target = "ps2", rom = File(ps2, "RPG/Dragon Quest VIII (Japan).chd").path)),
            ignoredRoms = emptyList(),
        )
        val w = RomWatcher(clock = { now })
        // 古いファイルはすぐ追加。追加済み・ROM でないもの・ないフォルダは飛ばす
        assertEquals(listOf("Persona 3 FES"), w.scan(config).map { it.second.title })

        // コピーの途中（更新されたばかり）のファイルは、大きさと更新日時が変わらなくなってから
        val copying = rom(ps2, "Kingdom Hearts (Japan).iso", size = 100, mtime = now - 1_000)
        val cfg2 = config.copy(games = config.games + Game(title = "p3", target = "ps2", rom = File(ps2, "Persona 3 FES (Japan).iso").path))
        assertTrue(w.scan(cfg2).isEmpty())
        now += 30_000
        copying.writeBytes(ByteArray(200)); copying.setLastModified(now - 1_000) // まだ書いている
        assertTrue(w.scan(cfg2).isEmpty())
        now += 30_000 // 書き終わった（変わっていない）
        assertEquals(listOf("Kingdom Hearts"), w.scan(cfg2).map { it.second.title })

        // 外したゲームは追加し直さない
        val cfg3 = cfg2.copy(ignoredRoms = listOf(copying.path))
        assertTrue(w.scan(cfg3).isEmpty())
    }

    /** 同じゲームの重複は 1 つにする：.cue と組の .bin、音楽のトラック、同じ名前で形式だけ違うもの、決まった名前の EBOOT */
    @Test
    fun scanner_skipsDuplicates() {
        val ps2 = tmp.newFolder("PS2dup")
        File(ps2, "Ace Combat 5 (Japan).cue").writeText("FILE \"Ace Combat 5 (Japan) (Track 1).bin\" BINARY\n  TRACK 01 MODE2/2352\nFILE \"Ace Combat 5 (Japan) (Track 2).bin\" BINARY\n")
        rom(ps2, "Ace Combat 5 (Japan) (Track 1).bin")
        rom(ps2, "Ace Combat 5 (Japan) (Track 2).bin")
        rom(ps2, "Okami (Japan).iso")
        rom(ps2, "other/Okami (Japan).chd") // 同じゲームを別の形式でも持っている
        rom(ps2, "Shin Megami Tensei (Japan) (Disc 1).iso") // ディスクが違うものは別
        rom(ps2, "Shin Megami Tensei (Japan) (Disc 2).iso")
        rom(ps2, "Single (Japan).bin") // .cue のない .bin 単体は 1 本
        val found = com.emustation.emusync.desktop.domain.LibraryScanner.scan(com.emustation.emusync.desktop.domain.Presets.byTarget("ps2")!!, ps2)
        assertEquals(
            listOf("Ace Combat 5 (Japan).cue", "Okami (Japan).chd", "Shin Megami Tensei (Japan) (Disc 1).iso", "Shin Megami Tensei (Japan) (Disc 2).iso", "Single (Japan).bin"),
            found.map { File(it.rom).name }.sorted(),
        )
        // PSP の EBOOT.PBP は、フォルダの名前で見分ける（全部 "EBOOT" でも別のゲーム）
        val psp = tmp.newFolder("PSPgame")
        rom(psp, "NPJH50465/EBOOT.PBP")
        rom(psp, "NPJH50999/EBOOT.PBP")
        assertEquals(2, com.emustation.emusync.desktop.domain.LibraryScanner.scan(com.emustation.emusync.desktop.domain.Presets.byTarget("psp")!!, psp).size)
    }

    /** 3DS：インストールしたゲーム（title/00040000/タイトル ID/content の .app）は 1 本につき 1 つ。更新データ・追加コンテンツは数えない */
    @Test
    fun scanner_3ds_installedTitlesAndLooseApps() {
        val azahar = tmp.newFolder("Azahar")
        val base = "sdmc/Nintendo 3DS/00000000000000000000000000000000/00000000000000000000000000000000/title"
        rom(azahar, "$base/00040000/00055D00/content/00000000.app", size = 5000) // 本体
        rom(azahar, "$base/00040000/00055D00/content/00000001.app", size = 100) // 説明書
        rom(azahar, "$base/00040000/00055D00/content/00000000.tmd", size = 10)
        rom(azahar, "$base/00040000/00030700/content/00000000.app", size = 4000) // 別のゲーム（同じ 00000000.app でも別）
        rom(azahar, "$base/0004000e/00055D00/content/00000000.app", size = 3000) // 更新データ
        rom(azahar, "$base/0004008c/00055D00/content/00000000.app", size = 3000) // 追加コンテンツ
        rom(azahar, "roms/Pokemon Y (Japan).3ds")
        rom(azahar, "roms/Zelda (Japan).app") // ばらの .app
        val found = com.emustation.emusync.desktop.domain.LibraryScanner.scan(com.emustation.emusync.desktop.domain.Presets.byTarget("3ds")!!, azahar)
        val rels = found.map { File(it.rom).relativeTo(azahar).invariantSeparatorsPath }.toSet()
        assertEquals(
            setOf(
                "$base/00040000/00055D00/content/00000000.app",
                "$base/00040000/00030700/content/00000000.app",
                "roms/Pokemon Y (Japan).3ds",
                "roms/Zelda (Japan).app",
            ),
            rels,
        )
        assertTrue(found.any { it.title == "3DS 00055D00" })
    }

    @Test
    fun watcher_andLibrary_skipAndMergeDuplicates() {
        val a = tmp.newFolder("A"); val b = tmp.newFolder("B")
        rom(a, "Okami (Japan).iso")
        rom(b, "Okami (Japan).chd") // 別の見張っているフォルダに、同じゲーム
        val store = ConfigStore(File(tmp.root, "config.json"))
        val app = AppController(store, File(tmp.root, "data"), CoroutineScope(Dispatchers.Default), metadata = offlineMetadata(File(tmp.root, "meta")))
        app.update { it.copy(romFolders = listOf(RomFolder("ps2", a.path), RomFolder("ps2", b.path))) }
        runBlocking { app.scanRomFolders() }
        assertEquals(1, app.config.value.games.size)
        assertEquals(0, runBlocking { app.scanRomFolders() }) // 次に調べても、もう片方を追加しない
        // 追加したゲームの情報を調べ終えるまで待つ（調べ終えたときにも重複を 1 つにするので、下と競り合わないように）
        runBlocking {
            kotlinx.coroutines.withTimeout(10_000) {
                while (app.config.value.games.any { it.infoCheckedAt == null } || app.infoBusy.value.isNotEmpty()) kotlinx.coroutines.delay(20)
            }
        }

        // 型番が同じゲーム（ファイル名が違う）は、遊んだもの・自分で追加したものを残して 1 つにする
        app.update { c ->
            c.copy(games = listOf(
                Game(id = "mine", title = "ペルソナ3", target = "ps2", rom = "/x/p3.iso", serial = "SLPM-66445", playSeconds = 3600),
                Game(id = "auto", title = "Persona 3 FES", target = "ps2", rom = File(a, "Persona 3 FES (Japan).iso").path, serial = "SLPM-66445", autoAdded = true),
                Game(id = "other", title = "Persona 3 FES", target = "ps2", rom = "/y/SLUS-21621.iso", serial = "SLUS-21621"), // 北米版は別
                Game(id = "psp", title = "同じ型番でも機種が違う", target = "psp", rom = "/z/x.iso", serial = "SLPM-66445"),
            ))
        }
        assertEquals(1, app.dedupeLibrary())
        assertEquals(setOf("mine", "other", "psp"), app.config.value.games.map { it.id }.toSet())
        assertTrue(File(a, "Persona 3 FES (Japan).iso").path in app.config.value.ignoredRoms) // 見張っているので追加し直さない
        // 遊んだもの同士・直したもの同士は、消さない
        app.update { c -> c.copy(games = c.games + Game(id = "played2", title = "p3", target = "ps2", rom = "/w/p3b.iso", serial = "SLPM-66445", lastPlayedAt = 1L)) }
        assertEquals(0, app.dedupeLibrary())
    }

    @Test
    fun app_addsFromWatchedFolder_removingIgnores_addingBackClearsIgnore() {
        val psp = tmp.newFolder("PSP")
        rom(psp, "Monster Hunter Portable 3rd (Japan).cso")
        val store = ConfigStore(File(tmp.root, "config.json"))
        val app = AppController(store, File(tmp.root, "data"), CoroutineScope(Dispatchers.Default), metadata = offlineMetadata(File(tmp.root, "meta")))
        app.addRomFolder("psp", psp.path)
        app.addRomFolder("psp", psp.path) // 同じフォルダは 1 つだけ
        assertEquals(1, app.config.value.romFolders.size)
        runBlocking { app.scanRomFolders() }
        val g = app.config.value.games.single()
        assertEquals("psp", g.target)

        // ライブラリから外す → 見張っていても追加し直さない
        app.removeGame(g.id)
        assertEquals(listOf(g.rom), app.config.value.ignoredRoms)
        assertEquals(0, runBlocking { app.scanRomFolders() })
        assertTrue(app.config.value.games.isEmpty())

        // 自分で追加し直したら、印も消える
        app.addGames(listOf(Game(title = "mh", target = "psp", rom = g.rom)))
        assertTrue(app.config.value.ignoredRoms.isEmpty())

        // 見張るのをやめたら、増えても追加しない
        app.removeRomFolder(app.config.value.romFolders.single())
        rom(psp, "Persona (Japan).iso")
        assertEquals(0, runBlocking { app.scanRomFolders() })
    }
}
