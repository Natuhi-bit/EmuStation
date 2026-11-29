package com.emustation.emusync.desktop

import com.emustation.emusync.data.api.PlayLocks
import com.emustation.emusync.desktop.data.AppConfig
import com.emustation.emusync.desktop.data.ConfigStore
import com.emustation.emusync.desktop.data.Game
import com.emustation.emusync.desktop.data.SystemConfig
import com.emustation.emusync.desktop.domain.AppController
import com.emustation.emusync.desktop.domain.PlayPhase
import com.emustation.emusync.desktop.domain.SyncOutcome
import com.emustation.emusync.desktop.domain.SyncService
import com.emustation.emusync.domain.sync.RemoteApi
import com.emustation.emusync.domain.sync.SyncMode
import com.emustation.emusync.domain.sync.TargetMutexes
import com.emustation.emusync.testing.FakeServer
import com.emustation.emusync.testing.OfflineRemote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Steam のようなプレイの流れ：ロック → 同期 → 起動 → 終了を待つ → 送信 → ロック解除 */
class PlayControllerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = FakeServer()
    private var offline = false
    private var onRun: (File) -> Unit = {}

    /** エミュで遊んでいる時間（ミリ秒） */
    private var playMs = 0L
    private val launched = java.util.Collections.synchronizedList(mutableListOf<List<String>>())
    private lateinit var saves: File
    private lateinit var app: AppController
    private lateinit var game: Game

    /** このパスの受信を失敗させる（通信が途中で切れた） */
    private var failDownload: String? = null

    private fun remote(device: String): RemoteApi {
        if (offline) return OfflineRemote
        val base = server.client(device)
        return object : RemoteApi by base, PlayLocks by server.locks(device) {
            override suspend fun download(path: String, out: java.io.OutputStream, version: Int?) =
                if (path == failDownload) throw com.emustation.emusync.data.api.ApiException.Network(java.io.IOException("connection reset"))
                else base.download(path, out, version)
        }
    }

    @Before
    fun setUp() {
        saves = tmp.newFolder("PCSX2", "memcards")
        val exe = File(tmp.root, "PCSX2/pcsx2-qt.exe").apply { writeText("") }
        game = Game(id = "p3", title = "Persona 3", target = "ps2", rom = "D:\\p3.iso")
        val store = ConfigStore(File(tmp.root, "config.json"))
        store.save(
            AppConfig(serverUrl = "https://x/emusync").withToken("t")
                .withSystem(SystemConfig("ps2", exe.path, "-batch -- \"{rom}\"", saves.path, listOf("*.bak")))
                .withGame(game),
        )
        app = AppController(
            store, tmp.newFolder("data"), CoroutineScope(Dispatchers.Default),
            syncFactory = { c, r -> SyncService(c, File(tmp.root, "data"), r, apiFactory = { remote("win") }, mutexes = TargetMutexes()) },
            // 起動の代わり：エミュが遊んでセーブを書いたことにする
            runAndWait = { cmd, started ->
                launched += cmd
                started()
                onRun(saves)
                if (playMs > 0) kotlinx.coroutines.delay(playMs)
                90L
            },
            metadata = offlineMetadata(File(tmp.root, "metadata")),
            lockRenewEveryMs = 100,
        )
    }

    private fun play(force: Boolean = false) = runBlocking { app.play.play(app.config.value.games.single(), force) }

    @Test
    fun play_syncsLaunchesWaitsAndSaves() {
        server.seed("ps2/Mcd001.ps2", "from android".toByteArray(), 1)
        onRun = { dir ->
            assertEquals("from android", File(dir, "Mcd001.ps2").readText()) // 起動前に取得している
            assertEquals("win", server.lockHolder("ps2")) // 遊んでいる間はロックを持つ
            File(dir, "Mcd001.ps2").writeText("played on windows")
            File(dir, "Mcd001.ps2").setLastModified(System.currentTimeMillis() + 5_000)
        }
        play()
        val p = app.play.phase.value
        assertTrue("$p", p is PlayPhase.Finished)
        assertEquals(listOf(listOf(File(tmp.root, "PCSX2/pcsx2-qt.exe").path, "-batch", "--", "D:\\p3.iso")), launched)
        assertEquals("played on windows", String(server.get("ps2/Mcd001.ps2")!!.data))
        assertNull(server.lockHolder("ps2"))
        assertTrue(app.records.sessions().isEmpty())
        val g = app.config.value.games.single()
        assertEquals(90L, g.playSeconds)
        assertTrue(g.lastPlayedAt != null)
        assertEquals(listOf("finish", "play"), app.records.log().map { it.trigger })
    }

    @Test
    fun lockedByOtherDevice_doesNotLaunch_untilForce() {
        runBlocking { server.locks("android").lock("ps2", 3600, false) }
        play()
        val p = app.play.phase.value
        assertTrue("$p", p is PlayPhase.LockedByOther && p.device == "android")
        assertTrue(launched.isEmpty())
        app.play.dismiss()
        play(force = true)
        assertTrue(app.play.phase.value is PlayPhase.Finished)
        assertEquals(1, launched.size)
    }

    @Test
    fun offline_launchesWithoutSync_andSendsLater() {
        offline = true
        play()
        assertTrue(app.play.phase.value is PlayPhase.Unreachable)
        onRun = { File(it, "Mcd001.ps2").writeText("offline play") }
        runBlocking { app.play.playOffline(app.config.value.games.single()) }
        val p = app.play.phase.value
        assertTrue("$p", p is PlayPhase.Failed && p.message.contains("つながったときに自動で送ります"))
        assertEquals(1, app.records.sessions().size)

        // つながったら、定期送信が送り残しを送る
        offline = false
        runBlocking { app.periodicOnce() }
        assertEquals("offline play", String(server.get("ps2/Mcd001.ps2")!!.data))
        assertTrue(app.records.sessions().isEmpty())
    }

    @Test
    fun lockIsRenewedWhilePlaying_andStopsAfter() {
        playMs = 650
        play()
        val renews = server.lockLog.count { it == "win lock ps2 ttl=${com.emustation.emusync.desktop.domain.PlayController.PLAY_LOCK_TTL} force=false" }
        assertTrue("延長の回数 $renews（最初の 1 回を含む）", renews >= 4)
        assertNull(server.lockHolder("ps2")) // 遊び終わったら外す
        val after = server.lockLog.size
        Thread.sleep(300)
        assertEquals(after, server.lockLog.size) // 遊び終わったら延長しない
    }

    @Test
    fun syncErrorsBeforePlay_stopLaunch_untilRetryOrLaunchAnyway() {
        // セーブが 2 つのファイル。1 つは取れたが、もう 1 つは通信が切れて取れなかった（新旧が混ざる）
        server.seed("ps2/Mcd001.ps2", "new card 1".toByteArray(), 1)
        server.seed("ps2/Mcd002.ps2", "new card 2".toByteArray(), 1)
        failDownload = "ps2/Mcd002.ps2"
        play()
        val p = app.play.phase.value
        assertTrue("$p", p is PlayPhase.SyncErrors)
        assertEquals(listOf("Mcd002.ps2"), (p as PlayPhase.SyncErrors).result.errors.map { it.rel })
        assertTrue(launched.isEmpty()) // 起動しない
        assertEquals("win", server.lockHolder("ps2")) // ロックは持ったまま

        // つながるようになって、もう一度同期すれば起動する
        failDownload = null
        play()
        assertEquals(1, launched.size)
        assertEquals("new card 2", File(saves, "Mcd002.ps2").readText())
        assertNull(server.lockHolder("ps2"))
    }

    @Test
    fun syncErrorsBeforePlay_abortReleasesLock() {
        server.seed("ps2/Mcd001.ps2", "new".toByteArray(), 1)
        failDownload = "ps2/Mcd001.ps2"
        play()
        assertTrue(app.play.phase.value is PlayPhase.SyncErrors)
        runBlocking { app.play.abort(app.config.value.games.single()) }
        assertNull(server.lockHolder("ps2"))
        assertTrue(launched.isEmpty())
    }

    @Test
    fun firstSyncConflict_preferRemote_launchesWithServerSave() {
        server.seed("ps2/Mcd001.ps2", "real progress".toByteArray(), 3)
        File(saves, "Mcd001.ps2").writeText("blank card made by the emulator")
        play()
        val p = app.play.phase.value
        assertTrue("$p", p is PlayPhase.Conflicts && p.result.firstSync)
        runBlocking { app.play.playPreferRemote(app.config.value.games.single()) }
        assertEquals(1, launched.size)
        assertEquals("real progress", File(saves, "Mcd001.ps2").readText())
        assertNull(server.lockHolder("ps2"))
        // 手元の空のカードは退避してある
        val backups = File(tmp.root, "data/backups/ps2").walkTopDown().filter { it.isFile }.map { it.readText() }.toList()
        assertEquals(listOf("blank card made by the emulator"), backups)
    }

    @Test
    fun conflicts_stopLaunch_keepLock_untilAbortOrIgnore() {
        server.seed("ps2/Mcd001.ps2", "server".toByteArray(), 1)
        File(saves, "Mcd001.ps2").writeText("local, never synced")
        play()
        assertTrue(app.play.phase.value is PlayPhase.Conflicts)
        assertTrue(launched.isEmpty())
        assertEquals("win", server.lockHolder("ps2"))
        runBlocking { app.play.abort(app.config.value.games.single()) }
        assertNull(server.lockHolder("ps2"))
        assertEquals(1, app.records.conflicts("ps2").size)
    }

    @Test
    fun whilePlaying_pullIsRefused() = runBlocking {
        app.records.putSession(com.emustation.emusync.desktop.data.PlaySession("ps2", "p3", 0, true))
        val o = app.sync.run("ps2", SyncMode.SYNC)
        assertTrue(o is SyncOutcome.Failed && o.message.contains("プレイ中"))
        assertTrue(app.sync.run("ps2", SyncMode.PUSH) is SyncOutcome.Done)
    }

    @Test
    fun periodic_pushesOnly() = runBlocking {
        server.seed("ps2/Mcd002.ps2", "remote only".toByteArray(), 1)
        File(saves, "Mcd001.ps2").writeText("local")
        app.periodicOnce()
        assertEquals("local", String(server.get("ps2/Mcd001.ps2")!!.data))
        assertEquals(false, File(saves, "Mcd002.ps2").exists())
    }

    @Test
    fun rapidRepeatedPlay_launchesEmulatorOnce() {
        // Enter の長押し（キーリピート）やダブルクリックで、同時に何回もプレイを押された
        val launches = java.util.concurrent.atomic.AtomicInteger()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        onRun = { launches.incrementAndGet(); runBlocking { gate.await() } }
        val g = app.config.value.games.single()
        val jobs = (1..8).map { app.playGame(g) } + (1..4).map { app.playOffline(g) }
        Thread.sleep(1500)
        gate.complete(Unit)
        runBlocking { jobs.forEach { it.join() } }
        assertEquals("エミュは 1 回だけ起動する", 1, launches.get())
        assertEquals(1, launched.size)
    }

    @Test
    fun emulatorFailsToStart_releasesLock() {
        onRun = { throw java.io.IOException("起動できません") }
        play()
        assertTrue(app.play.phase.value is PlayPhase.Failed)
        assertNull("遊んでいないのにロックが残っている", server.lockHolder("ps2"))
        assertTrue(app.records.sessions().isEmpty())
    }

    @Test
    fun releaseFailsWhileOffline_isRetriedLater() = runBlocking {
        server.seed("ps2/Mcd001.ps2", "server".toByteArray(), 1)
        File(saves, "Mcd001.ps2").writeText("local")
        app.play.play(game) // 競合：ロックは持ったまま
        assertTrue(app.play.phase.value is PlayPhase.Conflicts)
        assertEquals("win", server.lockHolder("ps2"))
        offline = true
        app.play.abort(game) // [やめる] のときにつながらない → 外せない
        assertEquals("win", server.lockHolder("ps2"))
        offline = false
        app.periodicOnce() // つながったら外し直す
        assertNull(server.lockHolder("ps2"))
    }
}
