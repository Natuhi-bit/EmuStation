package com.emustation.emusync.domain.sync

import java.io.OutputStream

/**
 * 同期エンジンが使うサーバーの操作（設計書 §3.1〜3.3）。
 * 実装は data/api/EmusyncApi。テストでは偽サーバーに差し替える。
 */
interface RemoteApi {
    /** `GET /api/manifest?prefix=`。キーは prefix を取り除いた相対パス */
    suspend fun manifest(prefix: String): Map<String, RemoteFile>

    /** 一覧と、消したファイルの印（同じ `GET /api/manifest`）。印を返さない実装は、消したものは空 */
    suspend fun manifestWithDeletions(prefix: String): RemoteManifest = RemoteManifest(manifest(prefix))

    /**
     * `GET /api/files/{path}`。本文を [out] に書き、SHA-256 を検証する。
     * 一致しなければ例外を投げる（[out] に書いた内容は呼び出し側が捨てる）。
     */
    suspend fun download(path: String, out: OutputStream, version: Int? = null): Downloaded

    /** `PUT /api/files/{path}`。409 は例外ではなく [UploadOutcome.Rejected] で返す */
    suspend fun upload(path: String, content: UploadContent, baseVersion: Int): UploadOutcome

    /**
     * `DELETE /api/files/{path}`（手元で消したファイルを、サーバーからも消す。履歴は残る）。
     * 409 は [DeleteOutcome.Rejected]。削除に対応していないサーバーは [DeleteOutcome.Unsupported]
     */
    suspend fun delete(path: String, baseVersion: Int): DeleteOutcome = DeleteOutcome.Unsupported
}

/** 手元のファイル操作。実装は data/storage/JavaLocalFs */
interface LocalFs {
    /**
     * セーブフォルダを再帰的に走査して `{相対パス: sha256}` を返す（設計書 §4.1）。
     * `.emusync-tmp` で終わるファイルと、除外パターンに一致するファイルは含めない。
     * フォルダがなければ空。
     */
    fun scan(target: SyncTarget): Map<String, String>

    /** 送信のために、今の内容のサイズと SHA-256 を計算する */
    fun prepareUpload(path: String): UploadContent

    /**
     * 今のファイルの SHA-256（キャッシュを使わずに計算する）。ファイルがなければ null。
     * 上書き・削除の直前に、走査したあとで書き換えられていないかを確かめるのに使う
     */
    fun currentSha256(path: String): String?

    /** アトミックな書き込みを始める（設計書 §4.3） */
    fun beginAtomicWrite(path: String): AtomicWrite

    /** ファイルをコピーする（更新日時も保つ）。コピー先の親フォルダは作る */
    fun copy(src: String, dst: String)

    /** ファイルを移す（既存のファイルは置き換える）。移し先の親フォルダは作る */
    fun move(src: String, dst: String)

    /** ファイルを消す（ほかの端末で消されたセーブ。呼ぶ前に backups に写しておく） */
    fun delete(path: String) {
        throw UnsupportedOperationException("delete")
    }

    /** 同期するフォルダがあるか（なければ、手元から消えたように見えても、サーバーからは消さない） */
    fun rootExists(target: SyncTarget): Boolean = true

    /**
     * そのファイルのハッシュの記録（キャッシュ）を消して、次の走査で計算し直させる。
     * 送信・受信したファイルに使う（記録が古い中身のままだと、送ったのに「未送信」と出続ける）
     */
    fun forgetHash(target: SyncTarget, rel: String) = Unit
}

/** `<ファイル名>.emusync-tmp` に書き、[commit] で fsync して本来の名前に rename する */
interface AtomicWrite {
    val output: OutputStream

    fun commit()

    /** 一時ファイルを消す。commit 後に呼んでも何もしない */
    fun abort()
}

/** 前回同期した状態の保存先（設計書 §7 の base_state） */
interface BaseStateStore {
    suspend fun load(target: String): Map<String, BaseEntry>

    /** ターゲットの状態を丸ごと置き換える */
    suspend fun save(target: String, entries: Map<String, BaseEntry>)
}
