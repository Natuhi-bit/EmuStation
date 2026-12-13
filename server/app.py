"""
emusync server - エミュレータのセーブデータ同期サーバー（最小構成）

保存方式:
  - ファイル実体は SHA-256 をファイル名にして DATA_DIR/blobs/ に保存（同じ内容は1つだけ）
  - どのパスがどの版かは SQLite で管理。版は消さずに履歴として残す
  - 送信時は If-Match ヘッダーで「手元が知っている版番号」を必須にし、
    サーバー側が先に進んでいたら 409 を返す（楽観ロック）

起動:
  EMUSYNC_DATA=/var/lib/emusync uvicorn app:app --host 127.0.0.1 --port 8765
端末登録:
  EMUSYNC_DATA=/var/lib/emusync python3 app.py add-device win-desktop
"""
from __future__ import annotations

import contextlib
import hashlib
import os
import re
import secrets
import sqlite3
import sys
import time
import zlib
from contextlib import asynccontextmanager, contextmanager
from pathlib import Path
from typing import Annotated

from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request
from fastapi.encoders import jsonable_encoder
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, JSONResponse
from pydantic import BaseModel, Field

DATA_DIR = Path(os.environ.get("EMUSYNC_DATA", "./data")).resolve()
BLOB_DIR = DATA_DIR / "blobs"
DB_PATH = DATA_DIR / "emusync.db"
MAX_BYTES = int(os.environ.get("EMUSYNC_MAX_BYTES", str(256 * 1024 * 1024)))
KEEP_VERSIONS = int(os.environ.get("EMUSYNC_KEEP_VERSIONS", "30"))  # パスごとの履歴保持数

# パス: "ppsspp/SAVEDATA/ULJM05800/DATA.BIN" のような相対パスのみ許可。
# 制御文字（改行など）は使えない。改行を含むパスは保存できても、URL の経路に合わず読み出せなくなる
PATH_RE = re.compile(r"[^/\\\x00-\x1f\x7f][^\\\x00-\x1f\x7f]*")

# 版番号は SQLite の整数に入る範囲だけ受け付ける（範囲外は 422。以前は 500 になっていた）
SqlInt = Annotated[int, Field(ge=-(2 ** 63), le=2 ** 63 - 1)]
LOCK_TTL_MAX = 366 * 24 * 3600

SCHEMA = """
CREATE TABLE IF NOT EXISTS devices (
    name TEXT PRIMARY KEY,
    token_sha256 TEXT NOT NULL UNIQUE,
    created_at REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS files (
    path TEXT PRIMARY KEY,
    version INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    size INTEGER NOT NULL,
    updated_at REAL NOT NULL,
    device TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS versions (
    path TEXT NOT NULL,
    version INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    size INTEGER NOT NULL,
    created_at REAL NOT NULL,
    device TEXT NOT NULL,
    PRIMARY KEY (path, version)
);
CREATE TABLE IF NOT EXISTS deletions (
    path TEXT PRIMARY KEY,
    version INTEGER NOT NULL,
    deleted_at REAL NOT NULL,
    device TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS locks (
    target TEXT PRIMARY KEY,
    device TEXT NOT NULL,
    expires_at REAL NOT NULL
);
"""


# ---------------------------------------------------------------- DB
def init_storage() -> None:
    BLOB_DIR.mkdir(parents=True, exist_ok=True)
    with db() as conn:
        conn.executescript(SCHEMA)


@contextmanager
def db():
    conn = sqlite3.connect(DB_PATH, timeout=30, isolation_level=None)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    try:
        yield conn
    finally:
        conn.close()


def blob_path(sha: str) -> Path:
    return BLOB_DIR / sha[:2] / sha


def check_path(path: str) -> str:
    parts = path.split("/")
    if not PATH_RE.fullmatch(path) or any(p in ("", ".", "..") for p in parts):
        raise HTTPException(400, f"不正なパス: {path}")
    return path


def check_target(target: str) -> str:
    if not re.fullmatch(r"[A-Za-z0-9._-]+", target):
        raise HTTPException(400, f"不正なターゲット名: {target}")
    return target


# ---------------------------------------------------------------- 認証
def current_device(authorization: str = Header(default="")) -> str:
    if not authorization.startswith("Bearer "):
        raise HTTPException(401, "トークンがありません")
    token_sha = hashlib.sha256(authorization[7:].strip().encode()).hexdigest()
    with db() as conn:
        row = conn.execute(
            "SELECT name FROM devices WHERE token_sha256=?", (token_sha,)
        ).fetchone()
    if not row:
        raise HTTPException(401, "トークンが無効です")
    return row["name"]


# ---------------------------------------------------------------- API
@asynccontextmanager
async def lifespan(_app):
    init_storage()
    # 毎日の二次バックアップ（設定した時刻を過ぎたら 1 日 1 回）。テストでは EMUSYNC_NO_SCHEDULER=1 で止める
    if os.environ.get("EMUSYNC_NO_SCHEDULER") != "1":
        ADMIN.backup.start_scheduler()
    yield
    ADMIN.backup.stop_scheduler()


app = FastAPI(title="emusync", lifespan=lifespan)


class FileGZip:
    """
    セーブのファイルの受信（GET /api/files/…）だけ、gzip で圧縮して返す（クライアントが Accept-Encoding: gzip のとき）。
    PS2 のメモリーカード（8MB）などは大半が空き領域なので、通信量が大きく減る。管理画面のバックアップの zip など、
    圧縮済みのものまで圧縮し直さないように、ほかのパスには使わない
    """

    def __init__(self, inner):
        from starlette.middleware.gzip import GZipMiddleware
        self.inner = inner
        self.gzip = GZipMiddleware(inner, minimum_size=1024, compresslevel=6)

    async def __call__(self, scope, receive, send):
        if scope["type"] == "http" and scope.get("method") == "GET" and scope.get("path", "").startswith("/api/files/"):
            await self.gzip(scope, receive, send)
        else:
            await self.inner(scope, receive, send)


app.add_middleware(FileGZip)


@app.exception_handler(RequestValidationError)
async def validation_error(_request: Request, exc: RequestValidationError):
    """
    入力の誤り（422）。FastAPI の既定の処理は、JSON でない本文（バイナリ）が来ると
    エラーの中の本文を文字列にできず 500 になるので、文字列に直してから返す
    """
    errors = []
    for e in exc.errors():
        e = dict(e)
        if isinstance(e.get("input"), (bytes, bytearray)):
            e["input"] = bytes(e["input"][:200]).decode("utf-8", "replace")
        errors.append(e)
    return JSONResponse(status_code=422, content={"detail": jsonable_encoder(errors)})


@app.get("/api/ping")
def ping(device: str = Depends(current_device)):
    return {"ok": True, "device": device, "time": time.time()}


@app.get("/api/manifest")
def manifest(prefix: str = "", device: str = Depends(current_device)):
    """prefix（例 'ppsspp/'）以下の全ファイルの最新版一覧"""
    with db() as conn:
        rows = conn.execute(
            "SELECT path, version, sha256, size, updated_at, device FROM files "
            "WHERE substr(path, 1, ?) = ? ORDER BY path",
            (len(prefix), prefix),
        ).fetchall()
        gone = conn.execute(
            "SELECT path, version, deleted_at, device FROM deletions WHERE substr(path, 1, ?) = ? ORDER BY path",
            (len(prefix), prefix),
        ).fetchall()
    # deleted：消したファイル（version は消したときの版）。アプリは、これがあるときだけ手元からも消す
    # （サーバーにないだけなら、サーバーを戻した・別のサーバーにしたのかもしれないので、手元のものを送り直す）
    return {"files": [dict(r) for r in rows], "deleted": [dict(r) for r in gone]}


@app.get("/api/files/{path:path}")
def get_file(
    path: str,
    version: Annotated[int | None, Query(ge=-(2 ** 63), le=2 ** 63 - 1)] = None,
    device: str = Depends(current_device),
):
    check_path(path)
    with db() as conn:
        if version is None:
            row = conn.execute("SELECT * FROM files WHERE path=?", (path,)).fetchone()
        else:
            row = conn.execute(
                "SELECT * FROM versions WHERE path=? AND version=?", (path, version)
            ).fetchone()
    if not row:
        raise HTTPException(404, "ありません")
    return FileResponse(
        blob_path(row["sha256"]),
        media_type="application/octet-stream",
        headers={"X-Version": str(row["version"]), "X-SHA256": row["sha256"]},
    )


@app.put("/api/files/{path:path}")
async def put_file(
    path: str,
    request: Request,
    if_match: str = Header(..., description="手元の基準版番号。新規は 0"),
    x_sha256: str = Header(...),
    device: str = Depends(current_device),
):
    check_path(path)
    try:
        base_version = int(if_match)
    except ValueError:
        raise HTTPException(400, "If-Match は版番号（整数）")

    raw = await request.body()
    if len(raw) > MAX_BYTES:
        raise HTTPException(413, "大きすぎます")
    body = decode_upload(raw, request.headers.get("content-encoding", ""))
    sha = hashlib.sha256(body).hexdigest()
    if sha != x_sha256.lower():
        raise HTTPException(400, "転送中に内容が壊れました（ハッシュ不一致）")
    return put_version(path, body, device, base_version)


def decode_upload(raw: bytes, encoding: str) -> bytes:
    """
    送られてきた中身。アプリは gzip で圧縮して送る（Content-Encoding: gzip。X-SHA256 は圧縮前の中身のもの）。
    展開すると極端に大きくなるもの（圧縮爆弾）は、MAX_BYTES を超えたところで断る
    """
    enc = encoding.strip().lower()
    if enc in ("", "identity"):
        return raw
    if enc != "gzip":
        raise HTTPException(415, f"この圧縮には対応していません: {encoding}")
    d = zlib.decompressobj(16 + zlib.MAX_WBITS)
    try:
        body = d.decompress(raw, MAX_BYTES + 1)
    except zlib.error:
        raise HTTPException(400, "圧縮された中身が壊れています")
    if len(body) > MAX_BYTES or d.unconsumed_tail:
        raise HTTPException(413, "大きすぎます")
    if not d.eof:
        raise HTTPException(400, "圧縮された中身が途中で切れています")
    return body


def write_blob(data: bytes) -> str:
    """実体を SHA-256 の名前で書く（同じ内容なら既にある）。返り値は SHA-256"""
    sha = hashlib.sha256(data).hexdigest()
    bp = blob_path(sha)
    if not bp.exists():
        bp.parent.mkdir(parents=True, exist_ok=True)
        tmp = bp.with_suffix(".tmp" + secrets.token_hex(4))
        tmp.write_bytes(data)
        os.replace(tmp, bp)
    else:
        # 同じ内容を使い回すときは日時を新しくする（掃除 gc_blobs が、登録される前に消さないように）
        with contextlib.suppress(OSError):
            os.utime(bp, None)
    return sha


def gc_blobs(min_age: float = 3600, now: float | None = None) -> dict:
    """
    どの版（files・versions）からも使われていない実体を消す。古い版を切り詰めたあとに残る分。
    書かれてから min_age 秒以内のもの（送信中で、まだ登録されていないかもしれない）は消さない
    """
    now = now if now is not None else time.time()
    with db() as conn:
        used = {r[0] for r in conn.execute("SELECT sha256 FROM files UNION SELECT sha256 FROM versions")}
    removed = 0
    freed = 0
    if BLOB_DIR.is_dir():
        for sub in BLOB_DIR.iterdir():
            if not sub.is_dir():
                continue
            for f in sub.iterdir():
                name = f.name
                try:
                    st = f.stat()
                except OSError:
                    continue
                if now - st.st_mtime < min_age:
                    continue
                # 書きかけの一時ファイルも、古ければ消す
                if name in used and ".tmp" not in name:
                    continue
                with contextlib.suppress(OSError):
                    f.unlink()
                    removed += 1
                    freed += st.st_size
    return {"removed_blobs": removed, "freed_bytes": freed}


def put_version(path: str, data: bytes, device: str, base_version: int | None) -> dict:
    """
    新しい版を作る。内容が今の版と同じなら版を進めない（unchanged）。
    base_version を指定すると楽観ロック（今の版と違えば 409）。None なら確かめない（管理画面のインポート用）
    """
    # 先に実体を書く（同じ内容なら既にある）
    sha = write_blob(data)
    body = data

    now = time.time()
    with db() as conn:
        conn.execute("BEGIN IMMEDIATE")
        try:
            row = conn.execute("SELECT version, sha256 FROM files WHERE path=?", (path,)).fetchone()
            current = row["version"] if row else 0
            # 消したファイルを作り直すときは、版番号を履歴の続きにする（履歴の版とぶつからないように）
            last = conn.execute("SELECT MAX(version) FROM versions WHERE path=?", (path,)).fetchone()[0] or 0
            if base_version is not None and current != base_version:
                conn.execute("ROLLBACK")
                raise HTTPException(
                    409,
                    {"message": "サーバー側が更新されています", "server_version": current,
                     "server_sha256": row["sha256"] if row else None},
                )
            if row and row["sha256"] == sha:  # 内容が同じなら版を進めない
                conn.execute("ROLLBACK")
                return {"path": path, "version": current, "sha256": sha, "unchanged": True}
            new_version = max(current, last) + 1
            conn.execute(
                "INSERT INTO files(path, version, sha256, size, updated_at, device) "
                "VALUES(?,?,?,?,?,?) ON CONFLICT(path) DO UPDATE SET "
                "version=excluded.version, sha256=excluded.sha256, size=excluded.size, "
                "updated_at=excluded.updated_at, device=excluded.device",
                (path, new_version, sha, len(body), now, device),
            )
            conn.execute(
                "INSERT INTO versions(path, version, sha256, size, created_at, device) "
                "VALUES(?,?,?,?,?,?)",
                (path, new_version, sha, len(body), now, device),
            )
            conn.execute("DELETE FROM deletions WHERE path=?", (path,))
            conn.execute(
                "DELETE FROM versions WHERE path=? AND version <= ?",
                (path, new_version - KEEP_VERSIONS),
            )
            conn.execute("COMMIT")
        except HTTPException:
            raise
        except Exception:
            conn.execute("ROLLBACK")
            raise
    return {"path": path, "version": new_version, "sha256": sha}


@app.delete("/api/files/{path:path}")
def delete_file(
    path: str,
    if_match: str = Header(..., description="手元の基準版番号"),
    device: str = Depends(current_device),
):
    """
    ファイルを消す（手元で消したセーブを、ほかの端末にも伝える）。消すのは今の版の印だけで、履歴の版は残す
    （履歴から戻せる）。その間にほかの端末が更新していたら 409
    """
    check_path(path)
    try:
        base_version = int(if_match)
    except ValueError:
        raise HTTPException(400, "If-Match は版番号（整数）")
    with db() as conn:
        conn.execute("BEGIN IMMEDIATE")
        row = conn.execute("SELECT version, sha256 FROM files WHERE path=?", (path,)).fetchone()
        if row is None:  # もう消えている（ほかの端末も消した）
            conn.execute("ROLLBACK")
            return {"path": path, "deleted": True, "already": True}
        if row["version"] != base_version:
            conn.execute("ROLLBACK")
            raise HTTPException(
                409,
                {"message": "サーバー側が更新されています", "server_version": row["version"],
                 "server_sha256": row["sha256"]},
            )
        conn.execute("DELETE FROM files WHERE path=?", (path,))
        conn.execute(
            "INSERT INTO deletions(path, version, deleted_at, device) VALUES(?,?,?,?) "
            "ON CONFLICT(path) DO UPDATE SET version=excluded.version, deleted_at=excluded.deleted_at, device=excluded.device",
            (path, base_version, time.time(), device),
        )
        conn.execute("COMMIT")
    return {"path": path, "deleted": True, "version": base_version, "device": device}


@app.get("/api/history/{path:path}")
def history(path: str, device: str = Depends(current_device)):
    check_path(path)
    with db() as conn:
        rows = conn.execute(
            "SELECT version, sha256, size, created_at, device FROM versions "
            "WHERE path=? ORDER BY version DESC",
            (path,),
        ).fetchall()
    return {"path": path, "versions": [dict(r) for r in rows]}


class RestoreReq(BaseModel):
    version: SqlInt


@app.post("/api/restore/{path:path}")
def restore(path: str, req: RestoreReq, device: str = Depends(current_device)):
    """過去の版の内容を「新しい版」として最新にする（履歴は消さない）"""
    check_path(path)
    return restore_version(path, req.version, device)


def restore_version(path: str, version: int, device: str) -> dict:
    """版 version の内容を新しい版として最新にする。記録する端末名は「<device>(restore v<版>)」"""
    req = RestoreReq(version=version)
    now = time.time()
    with db() as conn:
        conn.execute("BEGIN IMMEDIATE")
        old = conn.execute(
            "SELECT sha256, size FROM versions WHERE path=? AND version=?", (path, req.version)
        ).fetchone()
        cur = conn.execute("SELECT version FROM files WHERE path=?", (path,)).fetchone()
        if not old:
            conn.execute("ROLLBACK")
            raise HTTPException(404, "その版はありません")
        last = conn.execute("SELECT MAX(version) FROM versions WHERE path=?", (path,)).fetchone()[0] or 0
        v = max(cur["version"] if cur else 0, last) + 1
        # 消したファイルも戻せる（files の行を作り直す）
        conn.execute(
            "INSERT INTO files(path, version, sha256, size, updated_at, device) VALUES(?,?,?,?,?,?) "
            "ON CONFLICT(path) DO UPDATE SET version=excluded.version, sha256=excluded.sha256, "
            "size=excluded.size, updated_at=excluded.updated_at, device=excluded.device",
            (path, v, old["sha256"], old["size"], now, f"{device}(restore v{req.version})"),
        )
        conn.execute("DELETE FROM deletions WHERE path=?", (path,))
        conn.execute(
            "INSERT INTO versions VALUES(?,?,?,?,?,?)",
            (path, v, old["sha256"], old["size"], now, f"{device}(restore v{req.version})"),
        )
        conn.execute("COMMIT")
    return {"path": path, "version": v}


# ------------------------------------------------ プレイ中ロック
class LockReq(BaseModel):
    ttl: int = Field(6 * 3600, ge=1, le=LOCK_TTL_MAX)  # 秒。プレイ時間より長めに
    force: bool = False


@app.post("/api/locks/{target}")
def acquire_lock(target: str, req: LockReq, device: str = Depends(current_device)):
    check_target(target)
    now = time.time()
    with db() as conn:
        conn.execute("BEGIN IMMEDIATE")
        row = conn.execute("SELECT device, expires_at FROM locks WHERE target=?", (target,)).fetchone()
        if row and row["device"] != device and row["expires_at"] > now and not req.force:
            conn.execute("ROLLBACK")
            raise HTTPException(
                423, {"message": f"{row['device']} がプレイ中です", "device": row["device"],
                      "expires_at": row["expires_at"]},
            )
        conn.execute(
            "INSERT INTO locks(target, device, expires_at) VALUES(?,?,?) "
            "ON CONFLICT(target) DO UPDATE SET device=excluded.device, expires_at=excluded.expires_at",
            (target, device, now + req.ttl),
        )
        conn.execute("COMMIT")
    return {"target": target, "device": device, "expires_at": now + req.ttl}


@app.delete("/api/locks/{target}")
def release_lock(target: str, device: str = Depends(current_device)):
    check_target(target)
    with db() as conn:
        conn.execute("DELETE FROM locks WHERE target=? AND device=?", (target, device))
    return {"released": True}


@app.get("/api/locks")
def list_locks(device: str = Depends(current_device)):
    with db() as conn:
        rows = conn.execute(
            "SELECT * FROM locks WHERE expires_at > ?", (time.time(),)
        ).fetchall()
    return {"locks": [dict(r) for r in rows]}


# ---------------------------------------------------------------- 管理コマンド
def register_device(name: str) -> str:
    """端末を登録（同じ名前なら置き換え）して、新しいトークンを返す。トークンは保存しない（ハッシュだけ）"""
    token = secrets.token_urlsafe(32)
    with db() as conn:
        conn.execute(
            "INSERT OR REPLACE INTO devices VALUES(?,?,?)",
            (name, hashlib.sha256(token.encode()).hexdigest(), time.time()),
        )
    return token


def _cli() -> None:
    init_storage()
    if len(sys.argv) >= 3 and sys.argv[1] == "add-device":
        name = sys.argv[2]
        token = register_device(name)
        print(f"端末 '{name}' を登録しました。このトークンをクライアント設定に書いてください（再表示できません）:")
        print(token)
    elif len(sys.argv) >= 3 and sys.argv[1] == "remove-device":
        with db() as conn:
            conn.execute("DELETE FROM devices WHERE name=?", (sys.argv[2],))
        print("削除しました")
    elif len(sys.argv) >= 2 and sys.argv[1] == "list-devices":
        with db() as conn:
            for r in conn.execute("SELECT name, created_at FROM devices"):
                print(r["name"], time.strftime("%Y-%m-%d %H:%M", time.localtime(r["created_at"])))
    elif len(sys.argv) >= 2 and sys.argv[1] == "set-admin-password":
        import getpass
        pw = getpass.getpass("管理画面のパスワード（8文字以上）: ")
        if len(pw) < 8:
            sys.exit("8文字以上にしてください")
        if getpass.getpass("もう一度: ") != pw:
            sys.exit("一致しません")
        ADMIN.set_admin_password(pw)
        print("設定しました。ブラウザで https://<サーバー>/emusync/admin/ を開いてください")
    elif len(sys.argv) >= 2 and sys.argv[1] == "backup":
        # 今すぐバックアップ（--force：変わっていなくても世代を作る）
        for name, r in ADMIN.backup.run(force="--force" in sys.argv).items():
            print(name, r)
    elif len(sys.argv) >= 2 and sys.argv[1] == "restore-backup":
        _cli_restore(sys.argv[2:])
    elif len(sys.argv) >= 2 and sys.argv[1] == "gc":
        # 使われていない実体（古い版の切り詰めで残った分）を今すぐ消す
        r = ADMIN.backup.gc()
        print(f"{r['removed_blobs']} 個（{r['freed_bytes'] / 1024 / 1024:.1f} MB）消しました")
    else:
        print("使い方: python3 app.py add-device <名前> | remove-device <名前> | list-devices | set-admin-password\n"
              "                     | backup [--force] | restore-backup（--help で説明）| gc")


def _cli_restore(args: list[str]) -> None:
    """
    サーバーを失ったときに、バックアップから全体を戻す（新しく入れたサーバーでも使える）。
      --dir <フォルダ>                      別のディスク（例 /mnt/backup/emusync-backup）
      --webdav <URL> --user <ユーザー>       Nextcloud（パスワードは聞く）。--insecure で証明書を確かめない
      --zip <ファイル>                       管理画面でダウンロードした zip
      --list                                世代の一覧を出すだけ
      --snapshot <ID>                       戻す世代（省くと最新）
    """
    import argparse
    import backup as bk
    p = argparse.ArgumentParser(prog="app.py restore-backup", description=_cli_restore.__doc__,
                                formatter_class=argparse.RawDescriptionHelpFormatter)
    g = p.add_mutually_exclusive_group(required=True)
    g.add_argument("--dir")
    g.add_argument("--webdav")
    g.add_argument("--zip")
    p.add_argument("--user")
    p.add_argument("--insecure", action="store_true")
    p.add_argument("--snapshot")
    p.add_argument("--list", action="store_true")
    a = p.parse_args(args)
    if a.dir:
        src = bk.LocalDest(a.dir)
    elif a.zip:
        src = bk.ZipSource(a.zip)
    else:
        import getpass
        if not a.user:
            sys.exit("--user が必要です")
        src = bk.WebDavDest(a.webdav, a.user, getpass.getpass("Nextcloud のアプリパスワード: "), not a.insecure)
    snaps = ADMIN.backup.snapshots(src)
    if not snaps:
        sys.exit("世代が見つかりません")
    if a.list:
        for s in snaps:
            print(s["id"], time.strftime("%Y-%m-%d %H:%M", time.localtime(s["created_at"])), f'{s["files"]} ファイル', ",".join(s["targets"]))
        return
    sid = a.snapshot or snaps[0]["id"]
    print(f"{sid} の状態に、サーバー全体を戻します（今の DB は pre-restore-*.db に残します）")
    if input("よろしいですか？ [y/N] ").strip().lower() != "y":
        sys.exit("やめました")
    print(ADMIN.backup.restore_all(src, sid))


# ---------------------------------------------------------------- 管理画面（/admin/）
import admin as _admin  # noqa: E402

ADMIN = _admin.Core(
    db=db, data_dir=DATA_DIR, blob_path=blob_path, check_path=check_path, check_target=check_target,
    put_version=put_version, restore_version=restore_version, register_device=register_device,
    max_bytes=MAX_BYTES, gc_blobs=gc_blobs,
)
app.include_router(_admin.build_router(ADMIN))


if __name__ == "__main__":
    _cli()
