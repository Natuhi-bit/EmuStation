package com.emustation.emusync.domain.sync

import com.emustation.emusync.data.api.ApiException
import com.emustation.emusync.data.storage.JavaLocalFs
import com.emustation.emusync.testing.FakeServer
import com.emustation.emusync.testing.InMemoryBaseStateStore
import com.emustation.emusync.testing.sha256
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** シナリオ以外の細かい動作 */
class SyncEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = FakeServer()
    private val root by lazy { tmp.newFolder("root") }
    private val appDir by lazy { File(tmp.root, "app") }
    private val baseStore = InMemoryBaseStateStore()
    private val target by lazy { SyncTarget("psp", root.path) }

    private fun engine(remote: RemoteApi = server.client("me")) =
        SyncEngine(remote, JavaLocalFs(), baseStore, appDir.path, mutexes = TargetMutexes())

    private fun sync(mode: SyncMode = SyncMode.SYNC, prefer: Prefer? = null, dryRun: Boolean = false) =
        runBlocking { engine().sync(target, mode, prefer, dryRun) }

    private fun local(rel: String, text: String) = File(root, rel).apply {
        parentFile!!.mkdirs()
        writeText(text)
    }

    private fun remote(rel: String, text: String, version: Int) = server.seed("psp/$rel", text.toByteArray(), version)

    @Test
    fun staleHashCache_isRepairedAfterUpload_soUnsentClears() {
        // ハッシュの記録が古い中身のまま（大きさ・更新日時は今のファイルと同じ）になっていた端末。
        // 画面では「未送信」と出続け、同期しても消えなかった
        val f = local("Mcd001.ps2", "new!")
        val mtime = 1_700_000_000_000L
        f.setLastModified(mtime)
        remote("Mcd001.ps2", "new!", 1)
        runBlocking { baseStore.save("psp", mapOf("Mcd001.ps2" to BaseEntry(sha256("new!"), 1))) }
        val cache = com.emustation.emusync.data.storage.InMemoryHashCache()
        cache.put("psp", "Mcd001.ps2", com.emustation.emusync.data.storage.CachedHash(4, mtime, sha256("old!")))
        val fs = JavaLocalFs(cache)
        fun unsent() = runBlocking { baseStore.load("psp") }.let { base -> fs.scan(target).count { (rel, sha) -> base[rel]?.sha256 != sha } }
        assertEquals(1, unsent())

        // 同期すると本当の中身を送り、記録を消す → 次に調べると本当の中身になって「未送信」が消える
        runBlocking { SyncEngine(server.client("me"), fs, baseStore, appDir.path, mutexes = TargetMutexes()).sync(target, SyncMode.SYNC) }
        assertEquals(null, cache.get("psp", "Mcd001.ps2"))
        assertEquals(0, unsent())
        // もう一度同期しても、何も送らない
        val again = runBlocking { SyncEngine(server.client("me"), fs, baseStore, appDir.path, mutexes = TargetMutexes()).sync(target, SyncMode.SYNC) }
        assertEquals(emptyList<String>(), again.uploaded)
    }

    @Test
    fun download_forgetsHashOfReplacedFile() {
        val f = local("s.bin", "AAAA")
        val mtime = 1_700_000_000_000L
        f.setLastModified(mtime)
        val cache = com.emustation.emusync.data.storage.InMemoryHashCache()
        val fs = JavaLocalFs(cache)
        runBlocking { baseStore.save("psp", mapOf("s.bin" to BaseEntry(sha256("AAAA"), 1))) }
        remote("s.bin", "BBBB", 2)
        fs.scan(target)
        assertEquals(sha256("AAAA"), cache.get("psp", "s.bin")?.sha256)
        val r = runBlocking { SyncEngine(server.client("me"), fs, baseStore, appDir.path, mutexes = TargetMutexes()).sync(target, SyncMode.SYNC) }
        assertEquals(listOf("s.bin"), r.downloaded)
        assertEquals(null, cache.get("psp", "s.bin"))
        assertEquals(sha256("BBBB"), fs.scan(target)["s.bin"])
    }

    @Test
    fun unitOf_saveFolders() {
        assertEquals("ULJM05800", SyncEngine.unitOf("ULJM05800/DATA.BIN"))
        assertEquals("BLJM60051-SAVE", SyncEngine.unitOf("BLJM60051-SAVE/sub/x.dat"))
        assertEquals("Mcd001.ps2", SyncEngine.unitOf("Mcd001.ps2"))
        assertEquals("title/00040000/00030700", SyncEngine.unitOf("title/00040000/00030700/data/00000001.sav"))
        assertEquals("extdata/00000000/00000898", SyncEngine.unitOf("extdata/00000000/00000898/user/a.dat"))
        assertEquals("title", SyncEngine.unitOf("title/x.bin"))
    }

    /** 2 つのファイルでできたセーブ S1。前回の同期のあと、DATA.BIN は両方で、PARAM.SFO はサーバーだけで変わった */
    private fun mixedSave() {
        local("S1/DATA.BIN", "d0"); local("S1/PARAM.SFO", "p0"); local("S2/DATA.BIN", "x0")
        sync()
        local("S1/DATA.BIN", "d-local")
        remote("S1/DATA.BIN", "d-server", 2)
        remote("S1/PARAM.SFO", "p-server", 2)
        remote("S2/DATA.BIN", "x-server", 2) // 別のセーブ
    }

    @Test
    fun conflictInASave_holdsTheOtherFilesOfThatSave() {
        mixedSave()
        val r = sync()
        assertEquals(
            listOf("S1/DATA.BIN" to SyncConflict.Kind.BOTH_CHANGED, "S1/PARAM.SFO" to SyncConflict.Kind.SAME_SAVE),
            r.conflicts.map { it.rel to it.kind },
        )
        assertEquals(listOf("S2/DATA.BIN"), r.downloaded) // 別のセーブは今までどおり
        assertEquals("p0", File(root, "S1/PARAM.SFO").readText()) // 混ざらない（サーバーの PARAM.SFO を取らない）
    }

    @Test
    fun resolvingOneFile_resolvesTheWholeSave_local() {
        mixedSave()
        sync()
        val r = runBlocking { engine().sync(target, SyncMode.SYNC, Prefer.LOCAL, only = setOf("S1/DATA.BIN")) }
        assertEquals(setOf("S1/DATA.BIN", "S1/PARAM.SFO"), r.scope)
        assertEquals(listOf("S1/DATA.BIN", "S1/PARAM.SFO"), r.uploaded) // セーブ全体を手元のものに
        assertEquals("p0", String(server.get("psp/S1/PARAM.SFO")!!.data))
        assertTrue(r.conflicts.isEmpty())
    }

    @Test
    fun resolvingOneFile_resolvesTheWholeSave_remote() {
        mixedSave()
        sync()
        val r = runBlocking { engine().sync(target, SyncMode.SYNC, Prefer.REMOTE, only = setOf("S1/DATA.BIN")) }
        assertEquals(listOf("S1/DATA.BIN", "S1/PARAM.SFO"), r.downloaded) // セーブ全体をサーバーのものに
        assertEquals("d-server", File(root, "S1/DATA.BIN").readText())
        assertEquals("p-server", File(root, "S1/PARAM.SFO").readText())
        assertTrue(r.scope!!.none { it.startsWith("S2/") }) // ほかのセーブには触れない（S2 は前の同期で取得済み）
    }

    @Test
    fun threeDsGames_areSeparateSaves() {
        local("title/00040000/AAAA/data/a.sav", "a0"); local("title/00040000/BBBB/data/b.sav", "b0")
        sync()
        local("title/00040000/AAAA/data/a.sav", "a-local")
        remote("title/00040000/AAAA/data/a.sav", "a-server", 2)
        remote("title/00040000/BBBB/data/b.sav", "b-server", 2)
        val r = sync()
        assertEquals(listOf("title/00040000/AAAA/data/a.sav"), r.conflicts.map { it.rel })
        assertEquals(listOf("title/00040000/BBBB/data/b.sav"), r.downloaded) // ほかのゲームは止めない
    }

    @Test
    fun firstSync_isMarkedOnlyOnce() {
        local("a.bin", "a")
        assertTrue(sync().firstSync) // 前回の同期の記録がない
        assertFalse(sync().firstSync)
    }

    @Test
    fun dryRun_changesNothing() {
        local("up.bin", "u")
        remote("down.bin", "d", 1)
        local("both.bin", "L")
        remote("both.bin", "R", 1)

        val r = sync(dryRun = true)
        assertEquals(listOf("up.bin"), r.uploaded)
        assertEquals(listOf("down.bin"), r.downloaded)
        assertEquals(listOf("both.bin"), r.conflicts.map { it.rel })
        assertEquals(null, r.conflicts.single().savedCopyPath)
        assertTrue(r.dryRun)
        // サーバー・手元・base・conflicts/ のどれも変わらない
        assertEquals(emptyList<Pair<String, Int>>(), server.uploadLog)
        assertFalse(File(root, "down.bin").exists())
        assertEquals(0, baseStore.saveCount)
        assertFalse(appDir.exists())
    }

    @Test
    fun pullMode_doesNotUpload_pushMode_doesNotDownload() {
        local("up.bin", "u")
        remote("down.bin", "d", 1)

        val pull = sync(SyncMode.PULL)
        assertEquals(emptyList<String>(), pull.uploaded)
        assertEquals(listOf("down.bin"), pull.downloaded)

        File(root, "down.bin").delete()
        val push = sync(SyncMode.PUSH)
        assertEquals(listOf("up.bin"), push.uploaded)
        assertEquals(emptyList<String>(), push.downloaded)
        assertFalse(File(root, "down.bin").exists())
    }

    @Test
    fun deletion_isPropagatedToServer_andHistoryIsKept() {
        local("f.bin", "x")
        local("other.bin", "o") // 手元にファイルが 1 つもないときは消さない（フォルダが空になった）ので、もう 1 つ置く
        sync()
        File(root, "f.bin").delete()
        val r = sync()
        assertEquals(listOf("f.bin"), r.deletedRemote) // 手元で消したので、サーバーからも消す
        assertEquals(null, server.get("psp/f.bin"))
        assertEquals(mapOf("psp/f.bin" to 1), server.deletions.toMap()) // 消した印
        assertEquals(null, baseStore.data["psp"]!!["f.bin"])
        assertTrue(sync().let { it.uploaded.isEmpty() && it.downloaded.isEmpty() && it.deletedRemote.isEmpty() })
    }

    @Test
    fun emptiedFolder_doesNotDeleteServerSaves() {
        // エミュを入れ直してセーブのフォルダが空になった（PS2 のメモリーカード 2 枚）。サーバーからは消さず、取り戻す
        local("Mcd001.ps2", "1"); local("Mcd002.ps2", "2")
        sync()
        File(root, "Mcd001.ps2").delete(); File(root, "Mcd002.ps2").delete()
        val r = sync()
        assertTrue(r.deletedRemote.isEmpty())
        assertEquals(listOf("Mcd001.ps2", "Mcd002.ps2"), r.downloaded)
    }

    @Test
    fun deletionOnOtherDevice_isPropagatedLocally_withBackup() {
        local("f.bin", "x")
        sync()
        // ほかの端末が消した（サーバーに消した印がある）
        runBlocking { server.client("other").delete("psp/f.bin", 1) }
        val r = sync()
        assertEquals(listOf("f.bin"), r.deletedLocal)
        assertFalse(File(root, "f.bin").exists())
        val backup = File(appDir, "backups/psp").walkTopDown().single { it.isFile }
        assertEquals("x", backup.readText()) // 消す前に退避してある
    }

    @Test
    fun missingOnServerWithoutTombstone_isUploadedAgain() {
        // サーバーを古いバックアップから戻した・別のサーバーにした（消した印がない）。手元からは消さず、送り直す
        local("f.bin", "x")
        sync()
        val fresh = FakeServer()
        val r = runBlocking { SyncEngine(fresh.client("me"), JavaLocalFs(), baseStore, appDir.path, mutexes = TargetMutexes()).sync(target) }
        assertEquals(listOf("f.bin"), r.uploaded)
        assertTrue(r.deletedLocal.isEmpty())
        assertEquals("x", File(root, "f.bin").readText())
    }

    @Test
    fun modificationWinsOverDeletion() {
        local("f.bin", "x")
        local("other.bin", "o")
        sync()
        // ほかの端末が消したが、手元では変えていた → 手元のものを送る
        runBlocking { server.client("other").delete("psp/f.bin", 1) }
        local("f.bin", "changed")
        assertEquals(listOf("f.bin"), sync().uploaded)
        assertEquals("changed", String(server.get("psp/f.bin")!!.data))
        // 手元で消したが、ほかの端末が変えていた → サーバーのものを取る
        File(root, "f.bin").delete()
        remote("f.bin", "edited elsewhere", 3)
        assertEquals(listOf("f.bin"), sync().downloaded)
    }

    @Test
    fun deletion_safetyGuards() {
        for (i in 1..8) local("S$i/DATA.BIN", "$i")
        local("keep.bin", "k")
        sync()
        // 一度にたくさん消えている（8 件。前回の 9 件の半分以上。フォルダが空になったなど）→ サーバーからは消さない。
        // 送信だけの同期（遊び終わり）は何もしない（失敗にもしない）。取得もする同期では、サーバーから取り戻す
        for (i in 1..8) File(root, "S$i/DATA.BIN").delete()
        val push = sync(SyncMode.PUSH)
        assertTrue(push.deletedRemote.isEmpty() && push.errors.isEmpty())
        assertEquals(9, runBlocking { server.client("x").manifest("psp/") }.size)
        val r = sync()
        assertTrue(r.deletedRemote.isEmpty())
        assertEquals(8, r.downloaded.size)
        assertEquals("1", File(root, "S1/DATA.BIN").readText())
        // 同期するフォルダごとない（SD カードが外れている）→ 何もしない（失敗にする）。フォルダを作り直して受信もしない
        // （作り直したフォルダで同期の記録を作ると、元のフォルダが戻ったときに、古いセーブを送ったり、消していないファイルを
        // サーバーから消したりする）
        root.deleteRecursively()
        for (mode in SyncMode.entries) {
            try {
                sync(mode)
                fail("フォルダがないのに同期した（$mode）")
            } catch (e: java.io.IOException) {
                assertTrue(e.message!!.contains("見つかりません"))
            }
        }
        assertFalse(root.exists())
        assertEquals(9, runBlocking { server.client("x").manifest("psp/") }.size)
        // 初めて同期する端末（記録がない）は、フォルダがなくても作って受信する（新しい端末にセーブを持ってくる）
        baseStore.data.clear()
        assertEquals(9, sync().downloaded.size)
        assertEquals("1", File(root, "S1/DATA.BIN").readText())
    }

    /**
     * 競合したセーブ（同じフォルダ）は、片方にしかないファイルも送受信しない（PSP のセーブは PARAM.SFO と DATA.BIN が組なので、
     * 片方の端末のファイルだけ混ざると壊れる）。「手元を使う」「サーバーを使う」では、セーブ全体をそちらにそろえる
     */
    @Test
    fun conflictedSave_filesOnOnlyOneSide_areHeld_andResolvingAlignsWholeSave() {
        local("ULJM05800/DATA.BIN", "base")
        sync()
        // 両方で DATA.BIN を書き換えた。サーバーには ICON0.PNG が増え、手元には PARAM.SFO が増えた
        local("ULJM05800/DATA.BIN", "mine")
        local("ULJM05800/PARAM.SFO", "my-sfo")
        remote("ULJM05800/DATA.BIN", "theirs", 2)
        remote("ULJM05800/ICON0.PNG", "their-icon", 1)
        val r = sync()
        assertEquals(emptyList<String>(), r.uploaded + r.downloaded)
        assertEquals(
            mapOf(
                "ULJM05800/DATA.BIN" to SyncConflict.Kind.BOTH_CHANGED,
                "ULJM05800/ICON0.PNG" to SyncConflict.Kind.SAME_SAVE,
                "ULJM05800/PARAM.SFO" to SyncConflict.Kind.SAME_SAVE,
            ),
            r.conflicts.associate { it.rel to it.kind },
        )
        assertFalse(File(root, "ULJM05800/ICON0.PNG").exists())
        assertEquals(null, server.get("psp/ULJM05800/PARAM.SFO"))

        // サーバーを使う：手元のセーブをサーバーのものにそろえる（手元にしかない PARAM.SFO は backups に退避して消す）
        val remoteWins = sync(prefer = Prefer.REMOTE)
        assertTrue(remoteWins.isClean)
        assertEquals(setOf("ULJM05800/DATA.BIN", "ULJM05800/ICON0.PNG"), File(root, "ULJM05800").list()!!.map { "ULJM05800/$it" }.toSet())
        assertEquals("theirs", File(root, "ULJM05800/DATA.BIN").readText())
        assertTrue(File(appDir, "backups/psp").walkTopDown().any { it.name == "PARAM.SFO" && it.readText() == "my-sfo" })
    }

    @Test
    fun conflictedSave_useLocal_makesServerSaveMatchLocal() {
        local("ULJM05800/DATA.BIN", "base")
        sync()
        local("ULJM05800/DATA.BIN", "mine")
        local("ULJM05800/PARAM.SFO", "my-sfo")
        remote("ULJM05800/DATA.BIN", "theirs", 2)
        remote("ULJM05800/ICON0.PNG", "their-icon", 1)
        val r = sync(prefer = Prefer.LOCAL)
        assertTrue(r.isClean)
        assertEquals(listOf("ULJM05800/ICON0.PNG"), r.deletedRemote) // 手元にないファイルはサーバーから消す（履歴には残る）
        assertEquals("mine", String(server.get("psp/ULJM05800/DATA.BIN")!!.data))
        assertEquals("my-sfo", String(server.get("psp/ULJM05800/PARAM.SFO")!!.data))
        assertEquals(null, server.get("psp/ULJM05800/ICON0.PNG"))
    }

    /** 同期の最中にエミュがセーブを書いた：その新しいセーブを、サーバーの版で上書きしない */
    @Test
    fun localFileWrittenDuringSync_isNotOverwritten() {
        local("Mcd001.ps2", "old")
        sync()
        remote("Mcd001.ps2", "server-new", 2) // ほかの端末が更新した → 本来は受信する
        server.afterManifest = {
            server.afterManifest = null
            local("Mcd001.ps2", "written-while-syncing") // 走査したあと、置き換える前に、エミュが書いた
        }
        val r = sync()
        assertEquals("written-while-syncing", File(root, "Mcd001.ps2").readText())
        assertTrue(r.downloaded.isEmpty())
        assertEquals(listOf("Mcd001.ps2"), r.errors.map { it.rel })
        // 次の同期では、両方変わっているので競合として扱う（どちらも消さない）
        val next = sync()
        assertEquals(listOf("Mcd001.ps2"), next.conflicts.map { it.rel })
        assertEquals("written-while-syncing", File(root, "Mcd001.ps2").readText())
    }

    @Test
    fun deletion_unsupportedServer_keepsBaseAndRetriesLater() {
        local("f.bin", "x")
        local("other.bin", "o")
        sync()
        File(root, "f.bin").delete()
        server.deleteUnsupported = true
        val r = sync()
        assertTrue(r.deletedRemote.isEmpty() && r.downloaded.isEmpty())
        assertEquals(1, baseStore.data["psp"]!!["f.bin"]!!.version)
        server.deleteUnsupported = false
        assertEquals(listOf("f.bin"), sync().deletedRemote)
    }

    @Test
    fun sameContentWithoutBase_onlyRecordsBase() {
        local("f.bin", "same")
        remote("f.bin", "same", 4)
        val r = sync()
        assertEquals(emptyList<String>(), r.uploaded + r.downloaded)
        assertTrue(r.isClean)
        assertEquals(BaseEntry(sha256("same"), 4), baseStore.data["psp"]!!["f.bin"])
    }

    @Test
    fun preferIgnoredWhenDirectionDisabled() {
        local("f.bin", "L")
        remote("f.bin", "R", 1)
        // 手元優先でも、PULL では送信しないので競合のまま
        assertEquals(1, sync(SyncMode.PULL, Prefer.LOCAL).conflicts.size)
        // サーバー優先でも、PUSH では取得しないので競合のまま
        assertEquals(1, sync(SyncMode.PUSH, Prefer.REMOTE).conflicts.size)
        assertEquals("L", File(root, "f.bin").readText())
        assertEquals(emptyList<Pair<String, Int>>(), server.uploadLog)
    }

    @Test
    fun oneFileFailure_doesNotStopOthers() {
        remote("a.bin", "a", 1)
        remote("bad.bin", "b", 1)
        remote("c.bin", "c", 1)
        server.corruptOnDownload += "psp/bad.bin"

        val r = sync()
        assertEquals(listOf("a.bin", "c.bin"), r.downloaded)
        assertEquals(listOf("bad.bin"), r.errors.map { it.rel })
        assertTrue(r.errors.single().message.contains("壊れています"))
        // 壊れたファイルは書かれず、一時ファイルも残らない。base にも載らない
        assertEquals(listOf("a.bin", "c.bin"), root.list()!!.sorted())
        assertEquals(setOf("a.bin", "c.bin"), baseStore.data["psp"]!!.keys)
    }

    @Test
    fun manifestFailure_throws_andBaseIsNotSaved() {
        local("f.bin", "x")
        val failing = object : RemoteApi by server.client("me") {
            override suspend fun manifestWithDeletions(prefix: String): RemoteManifest =
                throw ApiException.Offline("down")
        }
        try {
            runBlocking { engine(failing).sync(target) }
            fail()
        } catch (_: ApiException.Offline) {
        }
        assertEquals(0, baseStore.saveCount)
    }

    @Test
    fun filesAreProcessedInCodePointOrder_likePython() {
        // Python の sorted() はコードポイント順。UTF-16 の順とは 'ｚ'(U+FF5A) と '🎮'(U+1F3AE) で逆になる
        for (n in listOf("🎮", "ｚ", "a", "B")) local(n, n)
        assertEquals(listOf("B", "a", "ｚ", "🎮"), sync().uploaded)
    }

    @Test
    fun sameTarget_isNotSyncedConcurrently() = runBlocking {
        local("f.bin", "x")
        var inside = 0
        var maxInside = 0
        val slow = object : RemoteApi by server.client("me") {
            override suspend fun manifestWithDeletions(prefix: String): RemoteManifest {
                maxInside = maxOf(maxInside, ++inside)
                kotlinx.coroutines.delay(50)
                inside--
                return server.client("me").manifestWithDeletions(prefix)
            }
        }
        val mutexes = TargetMutexes()
        val e1 = SyncEngine(slow, JavaLocalFs(), baseStore, appDir.path, mutexes = mutexes)
        val e2 = SyncEngine(slow, JavaLocalFs(), baseStore, appDir.path, mutexes = mutexes)
        coroutineScope {
            listOf(async { e1.sync(target) }, async { e2.sync(target) }).forEach { it.await() }
        }
        assertEquals(1, maxInside)
    }

    @Test
    fun conflictCopy_usesVersionActuallyDownloaded() {
        local("f.bin", "L")
        remote("f.bin", "R", 1)
        // manifest のあとで他の端末が版 2 にした
        server.afterManifest = { server.seed("psp/f.bin", "W".toByteArray(), 2) }
        val c = sync().conflicts.single()
        assertEquals(2, c.serverVersion)
        assertEquals("W", File(c.savedCopyPath!!).readText())
        assertTrue(c.savedCopyPath!!.endsWith("conflicts/psp/f.bin.server-v2"))
    }

    @Test
    fun only_processesListedFiles_andKeepsOtherBase() {
        local("a.bin", "a")
        local("b.bin", "b")
        sync()
        local("a.bin", "a2")
        local("b.bin", "b2")
        remote("c.bin", "c", 1)

        val r = runBlocking { engine().sync(target, only = setOf("a.bin", "nope.bin")) }
        assertEquals(listOf("a.bin"), r.uploaded)
        assertEquals(emptyList<String>(), r.downloaded)
        assertFalse(File(root, "c.bin").exists())
        // ほかのファイルの base は残る（b は前回の版のまま）
        val base = baseStore.data["psp"]!!
        assertEquals(BaseEntry(sha256("a2"), 2), base["a.bin"])
        assertEquals(BaseEntry(sha256("b"), 1), base["b.bin"])
        // 残りは次の同期で処理される
        val rest = sync()
        assertEquals(listOf("b.bin"), rest.uploaded)
        assertEquals(listOf("c.bin"), rest.downloaded)
    }
}
