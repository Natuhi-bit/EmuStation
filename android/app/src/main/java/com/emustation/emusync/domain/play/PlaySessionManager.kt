package com.emustation.emusync.domain.play

import com.emustation.emusync.R
import com.emustation.emusync.data.SyncOutcome
import com.emustation.emusync.data.SyncRepository
import com.emustation.emusync.data.api.ApiException
import com.emustation.emusync.data.api.PlayLocks
import com.emustation.emusync.data.db.PlaySessionDao
import com.emustation.emusync.data.db.PlaySessionEntity
import com.emustation.emusync.data.db.TargetDao
import com.emustation.emusync.domain.sync.Prefer
import com.emustation.emusync.domain.sync.SyncMode
import com.emustation.emusync.domain.sync.SyncResult
import com.emustation.emusync.ui.common.UiText
import com.emustation.emusync.ui.common.connectionErrorText
import kotlin.coroutines.cancellation.CancellationException

/** 「遊ぶ」の途中経過 */
enum class PlayStep { FINISHING_PREVIOUS, LOCKING, SYNCING }

/** 「遊ぶ」の結果（設計書 §5.1） */
sealed interface StartResult {
    /** 準備ができた。プレイセッションを記録したので、エミュを起動してよい */
    data class Ready(val session: PlaySessionEntity, val sync: SyncResult?) : StartResult

    /** 423：他の端末がプレイ中。[やめる] / [奪って起動] */
    data class LockedByOther(val device: String, val expiresAt: Double) : StartResult

    /** サーバーにつながらない。[同期せずに起動] / [やめる] */
    data class Unreachable(val message: UiText) : StartResult

    /** 同期で競合が出た。ロックは持ったまま。[無視して起動] / [やめる] */
    data class Conflicts(val result: SyncResult) : StartResult

    /** 同期で送受信できなかったファイルがある（新旧が混ざらないように止める）。ロックは持ったまま。[もう一度] / [このまま起動] / [やめる] */
    data class SyncErrors(val result: SyncResult) : StartResult

    /** 起動をやめる */
    data class Failed(val message: UiText) : StartResult
}

data class ResumeResult(val session: PlaySessionEntity, val lockedBy: String?)

/** プレイ後の送信の結果（設計書 §5.2） */
sealed interface FinishResult {
    data object NoSession : FinishResult

    /** 送信してロックを解除し、プレイセッションを消した。競合が出ていれば [SyncResult.conflicts] にある */
    data class Done(val result: SyncResult) : FinishResult

    /** 送信できなかった。プレイセッションは残す（あとで再試行） */
    data class Failed(val message: UiText, val unreachable: Boolean) : FinishResult
}

/**
 * プレイの流れ（設計書 §5）。通知とエミュの起動は呼び出し側（画面・ジョブ）が行う。
 *
 * @param locks サーバーのロック API。サーバーが未設定なら null を返す
 */
class PlaySessionManager(
    private val targets: TargetDao,
    private val sessions: PlaySessionDao,
    private val sync: SyncRepository,
    private val locks: suspend () -> PlayLocks?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun session(target: String): PlaySessionEntity? = sessions.get(target)

    /**
     * 「遊ぶ」の 1〜5（ロック → SYNC → 競合の確認 → プレイセッションの記録）。
     * @param force 他の端末のロックを奪う
     */
    suspend fun start(target: String, force: Boolean = false, onStep: (PlayStep) -> Unit = {}): StartResult {
        val t = targets.get(target) ?: return StartResult.Failed(UiText(R.string.err_target_missing, target))

        // 1. 前回のプレイセッションが残っていれば、先にその送信を終える
        if (sessions.get(target) != null) {
            onStep(PlayStep.FINISHING_PREVIOUS)
            val f = finish(target)
            // つながらないときは、このあとのロック取得でも同じになるので、そこで「同期せずに起動」を選べるようにする
            if (f is FinishResult.Failed && !f.unreachable) {
                return StartResult.Failed(UiText(R.string.err_previous_finish_failed, f.message))
            }
        }

        // 2. ロック
        onStep(PlayStep.LOCKING)
        val api = locks() ?: return StartResult.Unreachable(UiText(R.string.err_server_not_configured))
        try {
            api.lock(target, PLAY_LOCK_TTL, force)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException.Locked423) {
            return StartResult.LockedByOther(e.device, e.expiresAt)
        } catch (e: Exception) {
            return if (isUnreachable(e)) {
                StartResult.Unreachable(connectionErrorText(e))
            } else {
                StartResult.Failed(connectionErrorText(e))
            }
        }

        // 3. 同期（取得と送信）
        onStep(PlayStep.SYNCING)
        val r = when (val o = sync.run(t, SyncMode.SYNC)) {
            is SyncOutcome.Failed -> {
                releaseQuietly(api, target)
                return StartResult.Failed(o.message)
            }
            is SyncOutcome.Done -> o.result
        }

        // 4. 一部のファイルを取得できなかったら起動を止める（通信が途中で切れたなど）。新しいファイルと古いファイルが混ざった
        //    セーブで遊ぶと、混ざったまま保存して送ってしまうおそれがある（ロックは持ったまま）
        if (r.errors.isNotEmpty()) return StartResult.SyncErrors(r)
        // 5. 競合が出たら起動を止める（ロックは持ったまま。無視して起動するか、やめるかを選ぶ）
        if (r.conflicts.isNotEmpty()) return StartResult.Conflicts(r)

        // 6. プレイセッションを記録する
        return StartResult.Ready(begin(target, online = true), r)
    }

    /** サーバーにつながらないまま起動する（オフラインのプレイセッション） */
    suspend fun startOffline(target: String): StartResult.Ready {
        // 前回のプレイセッションが残っていれば、その開始時刻を引き継ぐ（まだ送っていないので）
        val prev = sessions.get(target)
        val s = PlaySessionEntity(target, prev?.startedAt ?: clock(), online = false)
        sessions.upsert(s)
        return StartResult.Ready(s, null)
    }

    /** 競合を無視して起動する（ロックは [start] で取得済み） */
    suspend fun startIgnoringConflicts(target: String): StartResult.Ready =
        StartResult.Ready(begin(target, online = true), null)

    /**
     * 競合したファイルはサーバーのセーブを使って起動する（初めての同期のとき。手元のファイルは backups に退避する）。
     * ロックは [start] で取得済み
     */
    suspend fun startPreferRemote(target: String): StartResult {
        val t = targets.get(target) ?: return StartResult.Failed(UiText(R.string.err_target_missing, target))
        val r = when (val o = sync.run(t, SyncMode.SYNC, prefer = Prefer.REMOTE)) {
            is SyncOutcome.Failed -> {
                locks()?.let { releaseQuietly(it, target) }
                return StartResult.Failed(o.message)
            }
            is SyncOutcome.Done -> o.result
        }
        if (r.errors.isNotEmpty()) return StartResult.SyncErrors(r)
        if (r.conflicts.isNotEmpty()) return StartResult.Conflicts(r)
        return StartResult.Ready(begin(target, online = true), r)
    }

    /**
     * 自動で送ったあとで、エミュに戻ってきた（まだ遊んでいた）。プレイ中に戻す。
     * 手元のセーブが最新なので、取得はしない。ロックは取り直す（他の端末が持っていれば、オフラインとして続ける）
     *
     * @return 他の端末がロックを持っていれば、その端末名
     */
    suspend fun resumeAfterAutoFinish(target: String): ResumeResult {
        sessions.get(target)?.let { return ResumeResult(it, null) }
        var online = false
        var lockedBy: String? = null
        locks()?.let { api ->
            try {
                api.lock(target, PLAY_LOCK_TTL, force = false)
                online = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException.Locked423) {
                lockedBy = e.device
            } catch (_: Exception) {
                // つながらない。オフラインのプレイセッションとして続ける
            }
        }
        val s = PlaySessionEntity(target, clock(), online)
        sessions.upsert(s)
        return ResumeResult(s, lockedBy)
    }

    /** 競合が出たあとで起動をやめる。ロックを解除する */
    suspend fun abort(target: String) {
        locks()?.let { releaseQuietly(it, target) }
    }

    private suspend fun begin(target: String, online: Boolean): PlaySessionEntity {
        val s = PlaySessionEntity(target, clock(), online)
        sessions.upsert(s)
        return s
    }

    /**
     * プレイ後の送信（設計書 §5.2）。PUSH → ロック解除 → プレイセッションの削除。
     * オフラインのプレイセッションなら、まずロックの取得を試みる（失敗してもよい）。
     * 取得（pull）はしない。
     */
    suspend fun finish(target: String): FinishResult {
        val s = sessions.get(target) ?: return FinishResult.NoSession
        val t = targets.get(target)
        if (t == null) {
            sessions.delete(target)
            return FinishResult.NoSession
        }
        val api = locks()
        if (!s.online && api != null) {
            try {
                api.lock(target, PLAY_LOCK_TTL, force = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 失敗してもよい（他の端末がプレイ中でも、手元の変更は送る）
            }
        }
        val r = when (val o = sync.run(t, SyncMode.PUSH)) {
            is SyncOutcome.Failed -> return FinishResult.Failed(o.message, o.cause?.let(::isUnreachable) == true)
            is SyncOutcome.Done -> o.result
        }
        if (r.errors.isNotEmpty()) {
            return FinishResult.Failed(UiText(R.string.err_some_files_failed, r.errors.size), unreachable = false)
        }
        if (api != null) releaseQuietly(api, target)
        sessions.delete(target)
        return FinishResult.Done(r)
    }

    /**
     * 遊んでいる間に、ロックの期限を延ばす（見張りのサービスが 30 分ごとに呼ぶ）。
     * つながらないときは何もしない。ほかの端末が奪っていたら（423）、その端末名を返す
     */
    suspend fun renewLock(target: String): String? {
        val s = sessions.get(target) ?: return null
        if (!s.online) return null
        val api = locks() ?: return null
        return try {
            api.lock(target, PLAY_LOCK_TTL, force = false)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException.Locked423) {
            e.device
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun releaseQuietly(api: PlayLocks, target: String) {
        try {
            api.unlock(target)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 解除できなくても、期限切れで自動的に解除される
        }
    }

    companion object {
        /**
         * プレイ中ロックの期限（秒）。遊んでいる間は見張りのサービスが [RENEW_EVERY_MS] ごとに延ばす。
         * 端末が落ちても、ほかの端末が待たされるのはこの時間まで（以前は 12 時間）。
         * 見張りのサービスは「エミュを閉じたら自動で送る」が有効なときだけ動くので、Windows（3 時間）より長め
         */
        const val PLAY_LOCK_TTL = 6 * 3600

        /** ロックを延ばす間隔 */
        const val RENEW_EVERY_MS = 30 * 60_000L

        /** サーバーまで届かなかったエラーか（VPN を確認） */
        fun isUnreachable(e: Throwable) = e is ApiException.Offline || e is ApiException.Network
    }
}
