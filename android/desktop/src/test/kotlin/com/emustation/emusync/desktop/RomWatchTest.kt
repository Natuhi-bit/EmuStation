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

    private var now = 1_800_000_000_000L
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
