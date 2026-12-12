package com.emustation.emusync.domain.sync

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/** 同じターゲットの同期が同時に走らないようにする（設計書 §8.4）。プロセスで1つ */
class TargetMutexes {
    private val map = ConcurrentHashMap<String, Mutex>()

    fun of(target: String): Mutex = map.getOrPut(target) { Mutex() }

    companion object {
        val process = TargetMutexes()
    }
}

/**
 * 同期エンジン（設計書 §4）。Python 版クライアント（client/emusync.py）の `sync_target` と同じ動作にする。
 *
 * Android の API には依存しない。ファイル操作は [LocalFs]、通信は [RemoteApi]、
 * 前回同期の状態は [BaseStateStore] を通して行う。
 *
 * @param appDir アプリ専用外部領域（`getExternalFilesDir(null)`）。conflicts/ と backups/ を置く
 */
class SyncEngine(
    private val remote: RemoteApi,
    private val fs: LocalFs,
    private val baseStore: BaseStateStore,
    private val appDir: String,
    private val now: () -> LocalDateTime = LocalDateTime::now,
    private val mutexes: TargetMutexes = TargetMutexes.process,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * 1つのターゲットを同期する。
     *
     * 走査と manifest の取得に失敗したときは例外を投げる（Python 版と同じ）。
     * ファイルごとの失敗は [SyncResult.errors] に入れて、ほかのファイルの処理を続ける。
     *
     * @param only 指定すると、その相対パスだけを処理する（競合の画面でファイルごとに解決するため。
     *   Android 版で追加）。1ファイルごとの判定は変わらない。ほかのファイルの base はそのまま残す
     */
    suspend fun sync(
        target: SyncTarget,
        mode: SyncMode = SyncMode.SYNC,
        prefer: Prefer? = null,
        dryRun: Boolean = false,
        only: Set<String>? = null,
    ): SyncResult = mutexes.of(target.name).withLock {
        withContext(io) { Run(target, mode, prefer, dryRun, only).execute() }
    }

    /** 1 つのファイルの扱い（判定の結果） */
    enum class Action {
        SAME, PUSH_NEW, PULL_NEW, UP, DOWN, CONFLICT, SAME_SAVE,

        /** ほかの端末で消された（手元は前回の同期から変わっていない）→ 手元も消す（backups に退避） */
        DELETE_LOCAL,

        /** 手元で消した（サーバーは前回の同期から変わっていない）→ サーバーからも消す（履歴は残る） */
        DELETE_REMOTE,

        /** 両方で消えている → 前回の同期の記録を消す */
        FORGET,

        /**
         * 競合しているセーブの、手元にしかないファイル。送らずに止めておく（送ると、サーバーのセーブの中身が混ざる）。
         * 競合として知らせる（サーバーにないので、サーバー版の写しはない）
         */
        HOLD,

        /**
         * 競合を「サーバーを使う」で解決するときの、手元にしかないファイル。セーブをサーバーのものにそろえるため、
         * backups に退避してから手元から消す
         */
        REMOVE_LOCAL,
    }

    private inner class Run(
        val t: SyncTarget,
        val mode: SyncMode,
        val prefer: Prefer?,
        val dryRun: Boolean,
        val only: Set<String>?,
    ) {
        val prefix = t.name + "/"
        val stamp: String = now().format(STAMP)
        val base = mutableMapOf<String, BaseEntry>()

        val uploaded = mutableListOf<String>()
        val downloaded = mutableListOf<String>()
        val deletedLocal = mutableListOf<String>()

        /** サーバーで消したファイルの印（相対パス → 消したときの版） */
        var tombstones: Map<String, Int> = emptyMap()
        val deletedRemote = mutableListOf<String>()
        val conflicts = mutableListOf<SyncConflict>()
        val errors = mutableListOf<SyncError>()

        fun localPath(rel: String) = joinPath(t.root, rel)

        /** 走査した時点の手元（相対パス → SHA-256） */
        var scanned: Map<String, String> = emptyMap()

        suspend fun execute(): SyncResult {
            val local = fs.scan(t)
            scanned = local
            base += baseStore.load(t.name)
            // 前に同期したフォルダがない（SD カードが外れている・フォルダの場所が変わったなど）ときは、何もしない。
            // 作り直して受信すると、あとで元のフォルダが戻ったときに、記録と中身が合わなくなる
            // （古いセーブを新しい版として送ったり、利用者が消していないファイルをサーバーから消したりする）
            if (!fs.rootExists(t) && base.isNotEmpty()) {
                throw java.io.IOException("同期するフォルダが見つかりません: ${t.root}（SD カードが外れている・フォルダの場所が変わったなど）")
            }
            val m = remote.manifestWithDeletions(prefix)
            val remoteFiles = m.files
            tombstones = m.deleted
            val firstSync = base.isEmpty()

            val all = local.keys + remoteFiles.keys + base.keys
            // only を指定したら、同じセーブのファイルまで広げる（セーブの一部だけを解決して中身が混ざらないように）
            val scope: Set<String>? = only?.let { o ->
                val units = o.map(::unitOf).toSet()
                all.filter { it in o || unitOf(it) in units }.toSet() + o
            }
            val rels = all.filter { scope == null || it in scope }.sortedWith(CODE_POINT_ORDER)
            // 1. 判定（設計書 §4.2）
            val actions = rels.associateWith { classify(it, local[it], remoteFiles[it]) }
            // 2. 競合のあるセーブの、片方だけ変わったファイルも競合にする（送受信すると、セーブの中身が混ざる）。削除もしない
            val conflicted = actions.filterValues { it == Action.CONFLICT }.keys.map(::unitOf).toSet()
            // 3. サーバーからの削除の安全策：同期するフォルダがない（SD カードが外れているなど）・手元にファイルが 1 つもない
            //    （エミュを入れ直してフォルダが空になったなど）・一度にたくさん消えている（6 件以上で、前回の同期の半分以上。
            //    設定の間違いなど）ときは、消したとは扱わず、手元にないファイルとして扱う（取得もする同期なら、サーバーから取り戻す）
            val deletions = actions.filterValues { it == Action.DELETE_REMOTE }.keys
            val blockDeletes = !fs.rootExists(t) || local.isEmpty() ||
                (deletions.size > MASS_DELETE_MIN && deletions.size * 2 >= base.size)
            for (rel in rels) {
                try {
                    var a = actions.getValue(rel)
                    if (unitOf(rel) in conflicted) {
                        a = inConflictedSave(a, blockDeletes) ?: continue
                    } else if (a == Action.DELETE_REMOTE && blockDeletes) {
                        a = Action.PULL_NEW
                    }
                    act(rel, a, local[rel], remoteFiles[rel])
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 1ファイルの失敗で全体を止めない
                    errors += SyncError(rel, e.message ?: e.javaClass.simpleName, e)
                }
            }

            if (!dryRun) baseStore.save(t.name, base.toMap())
            return SyncResult(
                t.name, mode, prefer, dryRun,
                uploaded.toList(), downloaded.toList(), conflicts.toList(), errors.toList(),
                firstSync = firstSync,
                scope = scope,
                deletedLocal = deletedLocal.toList(),
                deletedRemote = deletedRemote.toList(),
            )
        }

        /**
         * 競合しているセーブ（[unitOf]）のファイルの扱い。null なら何もしない。
         * - 解決しないとき：何も送受信・削除しない（片方だけで変わった・増えた・消えたファイルも。セーブの中身が混ざらないように）
         * - 「手元を使う」：サーバーのセーブを、手元のセーブにそろえる（手元にないファイルはサーバーから消す。履歴には残る）
         * - 「サーバーを使う」：手元のセーブを、サーバーのセーブにそろえる（サーバーにないファイルは backups に退避して消す）
         */
        fun inConflictedSave(a: Action, blockDeletes: Boolean): Action? {
            val useLocal = prefer == Prefer.LOCAL && mode.push
            val useRemote = prefer == Prefer.REMOTE && mode.pull
            return when (a) {
                Action.SAME, Action.FORGET, Action.CONFLICT -> a
                Action.UP, Action.DOWN -> Action.SAME_SAVE
                Action.PULL_NEW -> when {
                    useRemote -> Action.PULL_NEW
                    useLocal -> if (blockDeletes) null else Action.DELETE_REMOTE
                    else -> Action.SAME_SAVE
                }
                Action.PUSH_NEW -> when {
                    useLocal -> Action.PUSH_NEW
                    useRemote -> Action.REMOVE_LOCAL
                    else -> Action.HOLD
                }
                Action.DELETE_LOCAL -> when {
                    useRemote -> Action.DELETE_LOCAL
                    useLocal -> Action.PUSH_NEW
                    else -> null
                }
                Action.DELETE_REMOTE -> when {
                    useLocal && !blockDeletes -> Action.DELETE_REMOTE
                    useRemote -> Action.PULL_NEW
                    else -> null
                }
                Action.SAME_SAVE, Action.HOLD, Action.REMOVE_LOCAL -> a
            }
        }

        /**
         * 手元のファイルを上書き・削除する直前に、走査したあとで書き換えられていないか確かめる
         * （同期の最中にエミュがセーブを書いたら、その新しいセーブを消してしまわないように）
         */
        fun checkUnchangedSinceScan(rel: String) {
            if (fs.currentSha256(localPath(rel)) != scanned[rel]) {
                fs.forgetHash(t, rel)
                throw IllegalStateException("同期の途中で手元のファイルが書き換えられました。もう一度同期してください: $rel")
            }
        }

        /** 設計書 §4.2 の判定 */
        fun classify(rel: String, l: String?, r: RemoteFile?): Action {
            val b = base[rel]
            return when {
                l != null && r != null && l == r.sha256 -> Action.SAME
                l == null && r == null -> Action.FORGET // 両方で消えている（前回の同期の記録だけある）
                // サーバーにない：初めて送る。ほかの端末で消された（サーバーに消した印があり、手元が前回の同期から変わって
                // いなければ消す。変えていれば送る）。印がなければ（サーバーを戻した・別のサーバーにした）手元のものを送り直す
                r == null -> {
                    val gone = tombstones[rel]
                    if (b != null && l == b.sha256 && gone != null && gone >= b.version) Action.DELETE_LOCAL else Action.PUSH_NEW
                }
                // 手元にない：初めて取る。前回の同期のあと手元で消した（サーバーが変わっていなければ消す。変わっていれば取る）
                l == null -> if (b != null && r.sha256 == b.sha256) Action.DELETE_REMOTE else Action.PULL_NEW
                else -> {
                    val localChanged = l != b?.sha256
                    val remoteChanged = b == null || r.sha256 != b.sha256
                    when {
                        localChanged && !remoteChanged -> Action.UP
                        remoteChanged && !localChanged -> Action.DOWN
                        else -> Action.CONFLICT // 両方変化、または初回で内容が違う
                    }
                }
            }
        }

        suspend fun act(rel: String, a: Action, l: String?, r: RemoteFile?) {
            when (a) {
                Action.SAME -> base[rel] = BaseEntry(r!!.sha256, r.version) // 一致。記録だけ更新する
                Action.PUSH_NEW -> if (mode.push) upload(rel, 0)
                Action.PULL_NEW -> if (mode.pull) download(rel)
                Action.UP -> if (mode.push) upload(rel, r!!.version)
                Action.DOWN -> if (mode.pull) download(rel)
                Action.CONFLICT -> conflict(rel, r!!, SyncConflict.Kind.BOTH_CHANGED)
                Action.SAME_SAVE -> conflict(rel, r!!, SyncConflict.Kind.SAME_SAVE)
                Action.DELETE_LOCAL -> if (mode.pull) deleteLocal(rel)
                Action.DELETE_REMOTE -> if (mode.push) deleteRemote(rel, r!!)
                Action.FORGET -> if (!dryRun) base.remove(rel)
                Action.HOLD -> conflicts += SyncConflict(rel, SyncConflict.Kind.SAME_SAVE, 0, null, null)
                Action.REMOVE_LOCAL -> if (mode.pull) deleteLocal(rel)
            }
        }

        /** ほかの端末で消されたファイルを、手元からも消す。消す前に backups に写す */
        suspend fun deleteLocal(rel: String) {
            if (dryRun) {
                deletedLocal += rel
                return
            }
            checkUnchangedSinceScan(rel)
            fs.copy(localPath(rel), joinPath(appDir, "backups/${t.name}/$stamp/$rel"))
            fs.delete(localPath(rel))
            fs.forgetHash(t, rel)
            base.remove(rel)
            deletedLocal += rel
        }

        /** 手元で消したファイルを、サーバーからも消す（サーバーの履歴には残る） */
        suspend fun deleteRemote(rel: String, r: RemoteFile) {
            if (dryRun) {
                deletedRemote += rel
                return
            }
            when (val o = remote.delete(prefix + rel, r.version)) {
                DeleteOutcome.Ok -> {
                    base.remove(rel)
                    deletedRemote += rel
                }
                // 消す前に、ほかの端末が更新した。次の同期で取得する
                is DeleteOutcome.Rejected -> conflicts += SyncConflict(
                    rel, SyncConflict.Kind.UPLOAD_REJECTED, o.serverVersion, o.serverSha256, null,
                )
                DeleteOutcome.Unsupported -> Unit // サーバーがまだ削除に対応していない。記録は残し、あとでまた試す
            }
        }

        suspend fun download(rel: String) {
            if (dryRun) {
                downloaded += rel
                return
            }
            val d = writeAtomic(localPath(rel)) { out ->
                val got = remote.download(prefix + rel, out)
                checkUnchangedSinceScan(rel) // 受け取っている間に書き換えられていないか（置き換える直前に確かめる）
                got
            }
            base[rel] = BaseEntry(d.sha256, d.version)
            fs.forgetHash(t, rel)
            downloaded += rel
        }

        suspend fun upload(rel: String, baseVersion: Int) {
            if (dryRun) {
                uploaded += rel
                return
            }
            val content = fs.prepareUpload(localPath(rel))
            when (val o = remote.upload(prefix + rel, content, baseVersion)) {
                // 送信中に他の端末が更新した。base は更新しない
                is UploadOutcome.Rejected -> conflicts += SyncConflict(
                    rel, SyncConflict.Kind.UPLOAD_REJECTED, o.serverVersion, o.serverSha256, null,
                )
                is UploadOutcome.Ok -> {
                    base[rel] = BaseEntry(o.sha256, o.version)
                    // 送ったのは今の本当の中身。ハッシュの記録が古い中身のままだと「未送信」と出続けるので、計算し直させる
                    fs.forgetHash(t, rel)
                    uploaded += rel
                }
            }
        }

        /** 設計書 §4.4 */
        suspend fun conflict(rel: String, r: RemoteFile, kind: SyncConflict.Kind) {
            if (prefer == Prefer.LOCAL && mode.push) {
                upload(rel, r.version) // サーバーの旧版は履歴に残るので失われない
            } else if (prefer == Prefer.REMOTE && mode.pull) {
                if (!dryRun) { // 手元の版は backups/ に退避する
                    checkUnchangedSinceScan(rel)
                    fs.copy(localPath(rel), joinPath(appDir, "backups/${t.name}/$stamp/$rel"))
                }
                download(rel)
            } else {
                if (dryRun) {
                    conflicts += SyncConflict(rel, kind, r.version, r.sha256, null)
                    return
                }
                // 何も上書きしない。サーバー版を conflicts/ に保存する。
                // 名前に入れる版番号は受信してみるまで決まらないので、いったん隣の一時ファイルに受ける
                val staging = joinPath(appDir, "conflicts/${t.name}/$rel.server-incoming")
                val d = writeAtomic(staging) { out -> remote.download(prefix + rel, out) }
                val dst = joinPath(appDir, "conflicts/${t.name}/$rel.server-v${d.version}")
                fs.move(staging, dst)
                conflicts += SyncConflict(rel, kind, d.version, d.sha256, dst)
            }
        }

        /** 書き込みに失敗したら一時ファイルを消し、本来のファイルには触れない */
        suspend fun <T> writeAtomic(path: String, block: suspend (OutputStream) -> T): T {
            val w = fs.beginAtomicWrite(path)
            try {
                val v = block(w.output)
                w.commit()
                return v
            } finally {
                w.abort()
            }
        }
    }

    companion object {
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

        /** これより多く（かつ前回の同期の半分以上）手元から消えていたら、サーバーからは消さない */
        const val MASS_DELETE_MIN = 5

        /**
         * セーブ 1 本（中身が混ざってはいけないファイルのまとまり）。Python 版の unit_of と同じ。
         * - フォルダの中のファイルは、いちばん上のフォルダ（PSP・PS3・Vita のセーブのフォルダ、Wii のタイトル）
         * - 3DS の title/…/… と extdata/…/… は 3 段目まで（ゲームごと）
         * - いちばん上のファイル（PS2 のメモリーカード、DS の .sav）は、そのファイルだけ
         */
        fun unitOf(rel: String): String {
            val parts = rel.split('/')
            return when {
                parts.size >= 4 && (parts[0] == "title" || parts[0] == "extdata") -> parts.take(3).joinToString("/")
                parts.size >= 2 -> parts[0]
                else -> rel
            }
        }

        /** Python の文字列比較（コードポイント順）と同じ並び */
        val CODE_POINT_ORDER = Comparator<String> { a, b ->
            val ia = a.codePoints().iterator()
            val ib = b.codePoints().iterator()
            while (ia.hasNext() && ib.hasNext()) {
                val c = ia.nextInt().compareTo(ib.nextInt())
                if (c != 0) return@Comparator c
            }
            ia.hasNext().compareTo(ib.hasNext())
        }

        fun joinPath(root: String, rel: String): String = root.trimEnd('/') + "/" + rel
    }
}
