package com.emustation.emusync.domain.sync

import com.emustation.emusync.data.storage.InMemoryHashCache
import com.emustation.emusync.data.storage.JavaLocalFs
import com.emustation.emusync.testing.InMemoryBaseStateStore
import com.emustation.emusync.testing.sha256
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.random.Random

/**
 * セーブの同期の「でたらめなテスト」の世界。何台もの端末が、同じターゲットのセーブを
 * 書き換える・消す・同期するを、でたらめな順に繰り返す。合間に、つながりが切れる（送ったのに返事が来ない、
 * 受け取りの途中で切れる）・同期の記録を保存する前に落ちる・同期の最中にほかの端末が割り込む・
 * SD カードが外れる・エミュを入れ直してフォルダが空になる、も起こす。
 *
 * 1 手ごとに、次を確かめる（破ったら、seed と直前の操作を添えて失敗にする）：
 * - セーブが消えない：同期を始めた時点で端末にあった中身は、どれも、どこか（サーバーの履歴・どれかの端末・
 *   conflicts・backups）から取り出せる（利用者がそのあと自分で上書き・削除したものを除く）
 * - セーブが混ざらない：競合したセーブ（同じフォルダのファイルのまとまり）は、その同期で 1 つも送受信・削除しない
 * - 消してよいものだけ消す：サーバーから消すのは、その端末で利用者が消したファイルだけ
 * - 書きかけのファイル（.emusync-tmp）が残らない
 * - きれいに終わった同期のあとは、手元とサーバーが一致し、すぐもう一度同期しても何も起きない
 * 最後に、競合を解決しながら全部の端末を同期し、全部の端末とサーバーが同じになる（収束する）ことを確かめる。
 *
 * サーバーは [remoteFor]（偽サーバー・本物のサーバー）、サーバーの履歴は [serverHas] で差し替える。
 */
class SyncFuzzWorld(
    private val dir: File,
    private val seed: Long,
    private val targetName: String,
    private val remoteFor: (device: String) -> RemoteApi,
    /** サーバー（今の版または履歴）に、そのパスのその中身があるか */
    private val serverHas: (path: String, sha: String) -> Boolean,
    /** 割り込み（manifest を返した直後に、ほかの端末が動く）を仕掛ける。null なら割り込みは起こさない */
    private val setAfterManifest: ((suspend () -> Unit)?) -> Unit = {},
    private val devices: List<String> = listOf("A", "B", "C"),
    /** 同期の最中にエミュが同じ端末のファイルを書き換える、も起こすか */
    private val concurrentLocalWrites: Boolean = true,
    /** Python 版のクライアント（client/emusync.py）も端末の 1 台として混ぜる（本物のサーバーのときだけ） */
    private val python: PythonClient? = null,
) {
    /** Python 版のクライアントを動かすのに要るもの */
    data class PythonClient(val python: String, val client: String, val url: String, val token: String, val name: String = "P")

    private val rnd = Random(seed)

    /** 何が起きたかの集計（テストが本当にいろいろな場面を通ったかを確かめる） */
    val stats = sortedMapOf<String, Int>()
    private fun count(k: String, n: Int = 1) { if (n > 0) stats[k] = (stats[k] ?: 0) + n }
    private val log = ArrayDeque<String>()
    private val excludes = listOf("*.log")

    /** 同期するファイル。セーブのまとまり（unitOf）が、いちばん上のファイル・フォルダ・3DS の title/… になるように */
    private val universe = listOf(
        "Mcd001.ps2", "Mcd002.ps2",
        "ULJM05800/DATA.BIN", "ULJM05800/PARAM.SFO", "ULJM05800/ICON0.PNG",
        "NPJH50465/DATA.BIN", "NPJH50465/SDDATA.BIN",
        "title/00040000/00030700/data/00000001", "title/00040000/00030700/data/00000002",
        "title/00040000/00055D00/data/00000001",
        "debug.log",
    )

    // ---------------------------------------------------------------- 時計（ファイルの更新日時は 2 秒刻み：SD カードの FAT と同じ）
    private var nowMs = 1_764_000_000_000L
    private fun tick(max: Int = 4_000) { nowMs += rnd.nextInt(max + 1) }
    private fun mtime() = nowMs / 2_000 * 2_000
    private fun localNow(): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC)

    // ---------------------------------------------------------------- 端末
    inner class Device(val name: String, val py: PythonClient? = null) {
        val root = File(dir, "$name/save")
        val away = File(dir, "$name/save.away") // SD カードが外れている間の中身
        val appDir = File(dir, "$name/app")
        val cache = InMemoryHashCache()
        val fs = JavaLocalFs(cache) { nowMs }
        val baseStore = InMemoryBaseStateStore()
        val mutexes = TargetMutexes()
        val target get() = SyncTarget(targetName, root.path, excludes)

        /** 前回の同期のあと、利用者が消したファイル（サーバーから消してよいもの） */
        val userDeleted = mutableSetOf<String>()

        fun engine(remote: RemoteApi, store: BaseStateStore = baseStore) =
            SyncEngine(remote, fs, store, appDir.path, now = ::localNow, mutexes = mutexes)

        fun files(): Map<String, ByteArray> {
            if (!root.isDirectory) return emptyMap()
            return root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path.replace('\\', '/') to it.readBytes() }
        }

        fun syncedFiles() = files().filterKeys { rel -> !rel.endsWith(".log") }

        /** 前回の同期の記録（Python 版は state_dir/state/<ターゲット>.json） */
        suspend fun base(): Map<String, BaseEntry> = if (py == null) baseStore.load(targetName) else {
            val f = File(appDir, "state/$targetName.json")
            if (!f.isFile) emptyMap() else kotlinx.serialization.json.Json.parseToJsonElement(f.readText()).let { e ->
                (e as kotlinx.serialization.json.JsonObject).mapValues { (_, v) ->
                    val o = v as kotlinx.serialization.json.JsonObject
                    BaseEntry(
                        (o["sha256"] as kotlinx.serialization.json.JsonPrimitive).content,
                        (o["version"] as kotlinx.serialization.json.JsonPrimitive).content.toInt(),
                    )
                }
            }
        }

        fun hasBase() = if (py == null) baseStore.data[targetName].orEmpty().isNotEmpty() else runBlockingBase().isNotEmpty()
        private fun runBlockingBase() = kotlinx.coroutines.runBlocking { base() }

        /** Python 版で同期する（端末の 1 台として）。結果は画面の出力から読み取る */
        fun pythonSync(mode: SyncMode, prefer: Prefer?): SyncResult? {
            val p = py!!
            val config = File(dir, "$name/config.yaml")
            config.writeText(
                """
                server: "${p.url}"
                token: "${p.token}"
                state_dir: "${appDir.path}"
                targets:
                  $targetName:
                    path: "${root.path}"
                    exclude: ["*.log"]
                """.trimIndent(),
            )
            val cmd = when (mode) { SyncMode.SYNC -> "sync"; SyncMode.PULL -> "pull"; SyncMode.PUSH -> "push" }
            val args = mutableListOf(p.python, p.client, "-c", config.path, cmd, targetName)
            if (prefer != null) args += listOf("--prefer", prefer.name.lowercase())
            val proc = ProcessBuilder(args).redirectErrorStream(true).start()
            proc.outputStream.close()
            val out = proc.inputStream.use { it.bufferedReader().readText() }
            if (!proc.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) error("Python 版が終わらない")
            proc.errorStream.close()
            val code = proc.exitValue()
            if (code != 0 && code != 2) {
                note("    → （Python）同期できなかった（終了コード $code）: ${out.takeLast(400)}")
                return null
            }
            val up = mutableListOf<String>(); val down = mutableListOf<String>()
            val delR = mutableListOf<String>(); val delL = mutableListOf<String>()
            val conflicts = mutableListOf<SyncConflict>(); val errors = mutableListOf<SyncError>()
            for (line in out.lines()) {
                val t = line.trim()
                fun item(prefix: String) = t.removePrefix(prefix).trim().substringBefore("（")
                when {
                    t.startsWith("↑ 送信") -> up += item("↑ 送信")
                    t.startsWith("↓ 取得") -> down += item("↓ 取得")
                    t.startsWith("↑ 削除") -> delR += item("↑ 削除")
                    t.startsWith("↓ 削除") -> delL += item("↓ 削除")
                    t.startsWith("! 競合") -> {
                        val kind = when {
                            "同じセーブ" in t -> SyncConflict.Kind.SAME_SAVE
                            "（" in t -> SyncConflict.Kind.UPLOAD_REJECTED
                            else -> SyncConflict.Kind.BOTH_CHANGED
                        }
                        conflicts += SyncConflict(item("! 競合"), kind, 0, null, null)
                    }
                    t.startsWith("× 失敗") -> {
                        val msg = t.removePrefix("× 失敗").trim()
                        if (msg.startsWith("同期するフォルダが見つかりません")) {
                            note("    → （Python）同期できなかった（$msg）")
                            return null
                        }
                        errors += SyncError(msg.substringBefore(":"), msg)
                    }
                }
            }
            return SyncResult(targetName, mode, prefer, false, up, down, conflicts, errors, deletedLocal = delL, deletedRemote = delR)
        }
    }

    private val devs = devices.map { Device(it) } + listOfNotNull(python?.let { Device(it.name, it) })
    private fun dev(name: String) = devs.first { it.name == name }

    // ---------------------------------------------------------------- 取り出せるはずの中身（端末, 相対パス, SHA-256）
    private data class Precious(val device: String, val rel: String, val sha: String)

    private val precious = mutableSetOf<Precious>()

    /** その中身を、どこかから取り出せるか。[skipLive] の端末・パスの、今のファイルは数えない（これから上書きされるため） */
    private fun recoverable(rel: String, sha: String, skipLive: Pair<String, String>? = null): Boolean {
        if (serverHas("$targetName/$rel", sha)) return true
        for (d in devs) {
            if (skipLive != d.name to rel) {
                val live = File(d.root, rel)
                if (live.isFile && sha256(live.readBytes()) == sha) return true
                val gone = File(d.away, rel)
                if (gone.isFile && sha256(gone.readBytes()) == sha) return true
            }
            for (sub in listOf("conflicts/$targetName", "backups/$targetName")) {
                val base = File(d.appDir, sub)
                if (!base.isDirectory) continue
                if (base.walkTopDown().any { f ->
                        f.isFile && sha256(f.readBytes()) == sha &&
                            f.relativeTo(base).path.replace('\\', '/').let { p -> p.endsWith("/$rel") || p.startsWith("$rel.server-v") }
                    }
                ) return true
            }
        }
        return false
    }

    /**
     * 利用者が上書き・削除する前に呼ぶ。これで最後の写しがなくなる中身は、利用者が自分で捨てたので、守る対象から外す
     * （ほかの端末の中身が、偶然この端末のファイルと同じで、そこにしか残っていなかった場合も）
     */
    private fun userTouches(d: Device, rel: String) {
        precious.removeAll { p -> p.rel == rel && !recoverable(rel, p.sha, skipLive = d.name to rel) }
    }

    private fun content(): ByteArray {
        // 大きさはいつも同じ（メモリーカードのように）。中身は少ない種類から選ぶ（端末どうしで偶然同じになることもある）
        val n = rnd.nextInt(12)
        return "save-%03d".format(n).toByteArray()
    }

    private fun write(d: Device, rel: String) {
        userTouches(d, rel)
        val f = File(d.root, rel)
        f.parentFile.mkdirs()
        f.writeBytes(content())
        f.setLastModified(mtime())
        d.userDeleted -= rel
    }

    private fun userDelete(d: Device, rel: String) {
        val f = File(d.root, rel)
        if (!f.isFile) return
        userTouches(d, rel)
        f.delete()
        d.userDeleted += rel
    }

    // ---------------------------------------------------------------- つながりの不具合を起こすサーバー
    private inner class Faulty(private val inner: RemoteApi, private val p: Double) : RemoteApi {
        var faults = 0
        private fun maybe(where: String) {
            if (rnd.nextDouble() < p) {
                faults++
                throw IOException("（テスト）つながりが切れた: $where")
            }
        }

        override suspend fun manifest(prefix: String) = inner.manifest(prefix)
        override suspend fun manifestWithDeletions(prefix: String): RemoteManifest {
            maybe("manifest")
            return inner.manifestWithDeletions(prefix)
        }

        override suspend fun download(path: String, out: OutputStream, version: Int?): Downloaded {
            maybe("download の前")
            if (rnd.nextDouble() < p) {
                // 途中まで受け取って切れる
                faults++
                out.write("partial".toByteArray())
                throw IOException("（テスト）受け取りの途中で切れた")
            }
            return inner.download(path, out, version)
        }

        override suspend fun upload(path: String, content: UploadContent, baseVersion: Int): UploadOutcome {
            maybe("upload の前")
            val o = inner.upload(path, content, baseVersion)
            maybe("upload の返事") // サーバーには届いたが、返事が届かない
            return o
        }

        override suspend fun delete(path: String, baseVersion: Int): DeleteOutcome {
            maybe("delete の前")
            val o = inner.delete(path, baseVersion)
            maybe("delete の返事")
            return o
        }
    }

    /** 同期の記録を保存する前に落ちる（保存しない） */
    private class CrashingStore(private val inner: BaseStateStore) : BaseStateStore {
        override suspend fun load(target: String) = inner.load(target)
        override suspend fun save(target: String, entries: Map<String, BaseEntry>) = Unit
    }

    // ---------------------------------------------------------------- 同期と、そのたびの確かめ
    private fun fail(msg: String): Nothing =
        throw AssertionError("seed=$seed: $msg\n直前の操作:\n" + log.joinToString("\n") { "  $it" })

    private fun note(s: String) {
        log += s
        while (log.size > 40) log.removeFirst()
    }

    private suspend fun sync(
        d: Device,
        mode: SyncMode = SyncMode.SYNC,
        prefer: Prefer? = null,
        only: Set<String>? = null,
        faultP: Double = 0.0,
        crash: Boolean = false,
        race: (suspend () -> Unit)? = null,
    ): SyncResult? {
        // 同期を始めた時点の中身は、守る対象
        for ((rel, b) in d.syncedFiles()) precious += Precious(d.name, rel, sha256(b))
        if (d.py != null) {
            // Python 版は別のプロセスなので、つながりの不具合・落ちる・割り込み・only は起こさない
            val deletable = d.userDeleted.toSet()
            val r = d.pythonSync(mode, prefer)
            count(if (r == null) "${d.name}:同期できなかった" else "${d.name}:同期")
            if (r != null) {
                count("Python:送信", r.uploaded.size); count("Python:受信", r.downloaded.size)
                for (c in r.conflicts) count("Python:競合:${c.kind}")
                note("    → （Python）送信 ${r.uploaded} 受信 ${r.downloaded} 手元から削除 ${r.deletedLocal} サーバーから削除 ${r.deletedRemote} " +
                    "競合 ${r.conflicts.map { "${it.rel}(${it.kind})" }} 失敗 ${r.errors.map { it.message }}")
                checkResult(d, r, deletable)
                d.userDeleted -= (r.deletedRemote.toSet() + r.deletedLocal.toSet())
            }
            checkAlways()
            return r
        }
        val remote = Faulty(remoteFor(d.name), faultP)
        val store = if (crash) CrashingStore(d.baseStore) else d.baseStore
        val deletableBefore = d.userDeleted.toSet()
        setAfterManifest(race?.let { r -> { setAfterManifest(null); r() } })
        val r = try {
            d.engine(remote, store).sync(d.target, mode, prefer, dryRun = false, only = only)
        } catch (e: IOException) {
            note("    → 同期できなかった（${e.message}）")
            null
        } finally {
            setAfterManifest(null)
        }
        count(if (r == null) "${d.name}:同期できなかった" else "${d.name}:同期")
        if (r != null) {
            count("送信", r.uploaded.size); count("受信", r.downloaded.size)
            count("手元から削除", r.deletedLocal.size); count("サーバーから削除", r.deletedRemote.size)
            for (c in r.conflicts) count("競合:${c.kind}")
            count("失敗", r.errors.size)
            note("    → 送信 ${r.uploaded} 受信 ${r.downloaded} 手元から削除 ${r.deletedLocal} サーバーから削除 ${r.deletedRemote} " +
                "競合 ${r.conflicts.map { "${it.rel}(${it.kind})" }} 失敗 ${r.errors.map { it.rel }}")
            checkResult(d, r, deletableBefore)
            if (!crash) d.userDeleted -= (r.deletedRemote.toSet() + r.deletedLocal.toSet())
        }
        checkAlways()
        return r
    }

    private fun checkResult(d: Device, r: SyncResult, deletable: Set<String>) {
        // 競合したセーブは、1 つも送受信・削除しない（セーブの中身が混ざらないように）
        val conflicted = r.conflicts.filter { it.kind != SyncConflict.Kind.UPLOAD_REJECTED }.map { SyncEngine.unitOf(it.rel) }.toSet()
        val touched = (r.uploaded + r.downloaded + r.deletedLocal + r.deletedRemote).filter { SyncEngine.unitOf(it) in conflicted }
        if (r.prefer == null && touched.isNotEmpty()) fail("${d.name}: 競合したセーブのファイルを送受信・削除した: $touched")
        // サーバーから消すのは、利用者が消したファイルだけ。ただし「手元を使う」で競合を解決するときは、
        // サーバーのセーブを手元のセーブにそろえるため、手元にないファイルも消す（履歴には残る）
        val wrong = if (r.prefer == Prefer.LOCAL) emptyList() else r.deletedRemote.filter { it !in deletable }
        if (wrong.isNotEmpty()) fail("${d.name}: 利用者が消していないファイルをサーバーから消した: $wrong")
    }

    private fun checkAlways() {
        for (d in devs) {
            val tmp = d.root.walkTopDown().filter { it.name.endsWith(".emusync-tmp") }.toList()
            if (tmp.isNotEmpty()) fail("${d.name}: 書きかけのファイルが残っている: $tmp")
        }
        val lost = precious.filter { !recoverable(it.rel, it.sha) }
        if (lost.isNotEmpty()) fail("セーブが失われた（どこからも取り出せない）: $lost")
    }

    /** きれいに終わった同期のあと：手元とサーバーが一致し、もう一度同期しても何も起きない */
    private suspend fun checkSettled(d: Device, r: SyncResult) {
        val remote = remoteFor(d.name)
        val m = remote.manifest("$targetName/")
        val local = d.syncedFiles().mapValues { sha256(it.value) }
        val server = m.mapValues { it.value.sha256 }
        if (local != server) fail("${d.name}: きれいに同期したのに、手元とサーバーが違う\n  手元 $local\n  サーバー $server")
        val base = d.base()
        val expect = m.mapValues { BaseEntry(it.value.sha256, it.value.version) }
        if (base != expect) fail("${d.name}: 前回の同期の記録がサーバーと違う\n  記録 $base\n  サーバー $expect")
        val again = if (d.py != null) d.pythonSync(SyncMode.SYNC, null) ?: fail("${d.name}: 同期できなかった") else d.engine(remote).sync(d.target)
        if (again.hasChanges) fail("${d.name}: すぐもう一度同期したら、何か起きた: $again")
    }

    // ---------------------------------------------------------------- でたらめな操作
    suspend fun run(steps: Int) {
        for (d in devs) {
            d.root.mkdirs()
            d.appDir.mkdirs()
        }
        repeat(steps) { step ->
            tick()
            val d = devs.random(rnd)
            val roll = rnd.nextInt(100)
            when {
                roll < 33 -> { // エミュがセーブを書く
                    if (!d.root.isDirectory) return@repeat
                    val rel = universe.random(rnd)
                    note("$step: ${d.name} が $rel を書く")
                    write(d, rel)
                }
                roll < 40 -> { // 利用者がセーブを消す
                    val rel = d.syncedFiles().keys.randomOrNull(rnd) ?: return@repeat
                    note("$step: ${d.name} が $rel を消す")
                    userDelete(d, rel)
                }
                roll < 41 -> { // エミュを入れ直して、フォルダが空になった
                    note("$step: ${d.name} のフォルダが空になる")
                    for (rel in d.syncedFiles().keys) userDelete(d, rel)
                }
                roll < 43 -> { // SD カードが外れる・戻る
                    if (d.away.exists()) {
                        note("$step: ${d.name} の SD カードが戻る")
                        // 外れている間に同じ場所に作られたものは、差し戻すと見えなくなる（本物の SD カードと同じ）
                        d.root.deleteRecursively()
                        d.away.renameTo(d.root)
                    } else if (d.root.isDirectory && d.hasBase()) {
                        // 外れるのは、一度は同期した端末（初めての同期では、フォルダがなければ作って受信する。新しい端末のため）
                        note("$step: ${d.name} の SD カードが外れる")
                        d.root.renameTo(d.away)
                    }
                }
                else -> { // 同期
                    val mode = when (rnd.nextInt(10)) { 0 -> SyncMode.PUSH; 1 -> SyncMode.PULL; else -> SyncMode.SYNC }
                    val prefer = when (rnd.nextInt(14)) { 0 -> Prefer.LOCAL; 1 -> Prefer.REMOTE; else -> null }
                    val only = if (rnd.nextInt(10) == 0) setOf(universe.random(rnd)) else null
                    val faultP = if (rnd.nextInt(5) == 0) 0.15 else 0.0
                    val crash = rnd.nextInt(25) == 0
                    val race: (suspend () -> Unit)? = when (rnd.nextInt(10)) {
                        0 -> { // ほかの端末が割り込んで、書いて同期する
                            val o = devs.filter { it !== d && it.root.isDirectory }.randomOrNull(rnd)
                            o?.let { other ->
                                val rel = universe.random(rnd)
                                suspend {
                                    note("    （割り込み）${other.name} が $rel を書いて同期する")
                                    write(other, rel)
                                    sync(other)
                                    Unit
                                }
                            }
                        }
                        1 -> if (concurrentLocalWrites && d.root.isDirectory) { // 同期の最中に、エミュが同じ端末のセーブを書く
                            val rel = universe.random(rnd)
                            suspend {
                                note("    （同期の最中）${d.name} のエミュが $rel を書く")
                                write(d, rel)
                                // 同期の最中に書いた中身も、利用者の最新のセーブ。同期が上書きして消してはいけない
                                precious += Precious(d.name, rel, sha256(File(d.root, rel).readBytes()))
                            }
                        } else null
                        else -> null
                    }
                    note("$step: ${d.name} が同期する mode=$mode prefer=$prefer only=$only 不具合=$faultP 落ちる=$crash 割り込み=${race != null}")
                    val r = sync(d, mode, prefer, only, faultP, crash, race)
                    if (r != null && r.isClean && mode == SyncMode.SYNC && prefer == null && only == null &&
                        faultP == 0.0 && !crash && race == null && d.root.isDirectory
                    ) {
                        checkSettled(d, r)
                    }
                }
            }
        }
        converge()
    }

    /** 最後に：SD カードを戻し、競合を解決しながら同期を繰り返すと、全部の端末とサーバーが同じになる */
    private suspend fun converge() {
        note("== 収束させる")
        for (d in devs) {
            if (d.away.exists()) {
                d.root.deleteRecursively()
                d.away.renameTo(d.root)
            }
            d.root.mkdirs()
        }
        repeat(6) { round ->
            for (d in devs) {
                tick()
                note("収束 $round: ${d.name} が同期する")
                val r = sync(d) ?: fail("${d.name}: 不具合なしで同期できなかった")
                if (r.errors.isNotEmpty()) fail("${d.name}: 失敗した: ${r.errors}")
                // 競合は、ラウンドごとに交互に「手元を使う」「サーバーを使う」で解決する
                if (r.conflicts.isNotEmpty()) {
                    note("収束 $round: ${d.name} の競合を解決する")
                    sync(d, prefer = if (round % 2 == 0) Prefer.LOCAL else Prefer.REMOTE)
                }
            }
        }
        // 全部の端末で、もう何も起きない・同じ中身
        val server = remoteFor(devs.first().name).manifest("$targetName/").mapValues { it.value.sha256 }
        for (d in devs) {
            tick()
            val r = sync(d) ?: fail("${d.name}: 同期できなかった")
            if (r.hasChanges) fail("${d.name}: 収束したはずなのに、まだ変化がある: $r")
            val local = d.syncedFiles().mapValues { sha256(it.value) }
            if (local != server) fail("${d.name}: 収束したのに、手元とサーバーが違う\n  手元 $local\n  サーバー $server")
        }
    }
}
