"""同期 API（クライアントが使うもの）の動き。管理画面を足しても変わらないことを確かめる。"""
from conftest import add_device, sha


def put(client, h, path, data, base):
    return client.put(f"/api/files/{path}", content=data,
                      headers={**h, "If-Match": str(base), "X-SHA256": sha(data)})


def test_auth(client, core):
    assert client.get("/api/ping").status_code == 401
    assert client.get("/api/ping", headers={"Authorization": "Bearer nope"}).json()["detail"] == "トークンが無効です"
    h = add_device(core, "phone")
    assert client.get("/api/ping", headers=h).json()["device"] == "phone"


def test_put_versions_conflict_unchanged(client, core):
    h = add_device(core, "phone")
    r = put(client, h, "psp/A/DATA.BIN", b"v1", 0)
    assert r.json() == {"path": "psp/A/DATA.BIN", "version": 1, "sha256": sha(b"v1")}
    assert put(client, h, "psp/A/DATA.BIN", b"v2", 1).json()["version"] == 2
    # 同じ内容は版を進めない
    assert put(client, h, "psp/A/DATA.BIN", b"v2", 2).json() == {
        "path": "psp/A/DATA.BIN", "version": 2, "sha256": sha(b"v2"), "unchanged": True}
    # 基準の版が古い → 409
    r = put(client, h, "psp/A/DATA.BIN", b"v3", 1)
    assert r.status_code == 409
    assert r.json()["detail"]["server_version"] == 2
    # 新規なのに 0 以外 → 409
    assert put(client, h, "psp/B", b"x", 5).status_code == 409
    # ハッシュ不一致 → 400
    r = client.put("/api/files/psp/C", content=b"x", headers={**h, "If-Match": "0", "X-SHA256": sha(b"y")})
    assert r.status_code == 400
    # 不正なパス → 400
    # （httpx は .. を送る前に正規化するので、エンコードして送る）
    assert put(client, h, "psp/%2E%2E/x", b"x", 0).status_code == 400


def test_manifest_download_history_restore(client, core):
    h = add_device(core, "phone")
    for i, data in enumerate([b"one", b"two", b"three", b"four"]):
        put(client, h, "ps2/Mcd001.ps2", data, i)
    put(client, h, "psp/x", b"x", 0)

    files = client.get("/api/manifest", params={"prefix": "ps2/"}, headers=h).json()["files"]
    assert [(f["path"], f["version"], f["device"]) for f in files] == [("ps2/Mcd001.ps2", 4, "phone")]

    r = client.get("/api/files/ps2/Mcd001.ps2", headers=h)
    assert r.content == b"four" and r.headers["X-Version"] == "4" and r.headers["X-SHA256"] == sha(b"four")
    assert client.get("/api/files/ps2/Mcd001.ps2", params={"version": 3}, headers=h).content == b"three"
    assert client.get("/api/files/ps2/none", headers=h).status_code == 404

    # 版は 3 つまで残る（テストでは EMUSYNC_KEEP_VERSIONS=3）
    assert [v["version"] for v in client.get("/api/history/ps2/Mcd001.ps2", headers=h).json()["versions"]] == [4, 3, 2]

    r = client.post("/api/restore/ps2/Mcd001.ps2", json={"version": 2}, headers=h)
    assert r.json() == {"path": "ps2/Mcd001.ps2", "version": 5}
    assert client.get("/api/files/ps2/Mcd001.ps2", headers=h).content == b"two"
    assert client.get("/api/manifest", params={"prefix": "ps2/"}, headers=h).json()["files"][0]["device"] == "phone(restore v2)"
    assert client.post("/api/restore/ps2/Mcd001.ps2", json={"version": 1}, headers=h).status_code == 404


def test_locks(client, core):
    a = add_device(core, "a")
    b = add_device(core, "b")
    assert client.post("/api/locks/psp", json={"ttl": 100}, headers=a).json()["device"] == "a"
    r = client.post("/api/locks/psp", json={}, headers=b)
    assert r.status_code == 423 and r.json()["detail"]["device"] == "a"
    assert client.post("/api/locks/psp", json={"force": True}, headers=b).json()["device"] == "b"
    client.delete("/api/locks/psp", headers=a)  # 他の端末のロックは消せない
    assert [l["device"] for l in client.get("/api/locks", headers=a).json()["locks"]] == ["b"]
    client.delete("/api/locks/psp", headers=b)
    assert client.get("/api/locks", headers=a).json()["locks"] == []
    assert client.post("/api/locks/bad name", json={}, headers=a).status_code == 400


def test_gc_removes_blobs_of_trimmed_versions(client, core):
    """古い版を切り詰めたあとに残る実体を、掃除で消す（KEEP_VERSIONS=3）。使っているもの・新しいものは消さない"""
    import os
    h = add_device(core, "win")
    datas = [f"save-{i}".encode() for i in range(6)]
    for i, d in enumerate(datas):
        put(client, h, "psp/S/DATA.BIN", d, i)
    blobs = {sha(d): core.blob_path(sha(d)) for d in datas}
    assert all(p.exists() for p in blobs.values())  # 切り詰めても、実体は残っている
    old = 1_700_000_000
    for p in blobs.values():
        os.utime(p, (old, old))
    # 書かれたばかり（送信中かもしれない）の、どこからも使われていない実体
    fresh = core.blob_path(core.write_blob(b"just uploaded"))

    r = core.ADMIN.backup.gc()
    kept = [sha(d) for d in datas[-3:]]  # 残っている 3 版
    assert r["removed_blobs"] == 3 and r["freed_bytes"] > 0
    for s, p in blobs.items():
        assert p.exists() == (s in kept), s
    assert fresh.exists()
    # 履歴の版はそのまま取れる
    hist = client.get("/api/history/psp/S/DATA.BIN", headers=h).json()["versions"]
    for v in hist:
        assert client.get("/api/files/psp/S/DATA.BIN", params={"version": v["version"]}, headers=h).status_code == 200
    # 1 日たつまでは、自動ではもう一度動かない
    assert not core.ADMIN.backup.gc_due()
    assert core.ADMIN.backup.gc_due(now=r and (__import__("time").time() + 25 * 3600))


def test_reusing_old_blob_refreshes_it_so_gc_keeps_it(client, core):
    """消えかけの古い実体と同じ内容が送られてきたら、日時を新しくする（登録の前に消されないように）"""
    import os
    data = b"same content"
    p = core.blob_path(core.write_blob(data))
    os.utime(p, (1_700_000_000, 1_700_000_000))
    core.write_blob(data)  # 送信で使い回す
    core.gc_blobs()  # まだ登録されていなくても
    assert p.exists()


def test_gzip_upload_and_download(client, core):
    """アプリは gzip で圧縮して送る（X-SHA256 は圧縮前）。受信も Accept-Encoding: gzip なら圧縮して返す"""
    import gzip
    h = add_device(core, "win")
    card = b"\xff" * 2_000_000 + b"SAVE" * 100  # メモリーカードのように、大半が空き
    packed = gzip.compress(card)
    assert len(packed) < len(card) // 50
    r = client.put("/api/files/ps2/Mcd001.ps2", content=packed,
                   headers={**h, "If-Match": "0", "X-SHA256": sha(card), "Content-Encoding": "gzip"})
    assert r.status_code == 200, r.text
    assert r.json()["sha256"] == sha(card)
    # 受信：圧縮して返す（httpx が展開する）
    g = client.get("/api/files/ps2/Mcd001.ps2", headers={**h, "Accept-Encoding": "gzip"})
    assert g.headers.get("content-encoding") == "gzip"
    assert g.content == card and g.headers["x-sha256"] == sha(card)
    # 圧縮を求めなければ、そのまま
    g2 = client.get("/api/files/ps2/Mcd001.ps2", headers={**h, "Accept-Encoding": "identity"})
    assert g2.headers.get("content-encoding") is None and g2.content == card
    # 圧縮しないで送るのも、今までどおり
    assert client.put("/api/files/ps2/raw.bin", content=b"abc",
                      headers={**h, "If-Match": "0", "X-SHA256": sha(b"abc")}).status_code == 200


def test_gzip_upload_rejects_broken_and_bombs(client, core, monkeypatch):
    import gzip
    h = add_device(core, "win")
    data = b"x" * 1000
    bad = client.put("/api/files/psp/a.bin", content=b"not gzip at all",
                     headers={**h, "If-Match": "0", "X-SHA256": sha(data), "Content-Encoding": "gzip"})
    assert bad.status_code == 400
    cut = gzip.compress(data)[:-10]
    assert client.put("/api/files/psp/a.bin", content=cut,
                      headers={**h, "If-Match": "0", "X-SHA256": sha(data), "Content-Encoding": "gzip"}).status_code == 400
    assert client.put("/api/files/psp/a.bin", content=data,
                      headers={**h, "If-Match": "0", "X-SHA256": sha(data), "Content-Encoding": "br"}).status_code == 415
    # 展開すると上限を超える（圧縮爆弾）
    monkeypatch.setattr(core, "MAX_BYTES", 10_000)
    bomb = gzip.compress(b"\0" * 1_000_000)
    assert client.put("/api/files/psp/b.bin", content=bomb,
                      headers={**h, "If-Match": "0", "X-SHA256": sha(b"\0" * 1_000_000), "Content-Encoding": "gzip"}).status_code == 413


def test_delete_file_keeps_history_and_recreate_continues_versions(client, core):
    h = add_device(core, "win")
    put(client, h, "psp/S/DATA.BIN", b"v1", 0)
    put(client, h, "psp/S/DATA.BIN", b"v2", 1)
    # 古い版を基準にした削除は 409（その間にほかの端末が更新した）
    r = client.delete("/api/files/psp/S/DATA.BIN", headers={**h, "If-Match": "1"})
    assert r.status_code == 409 and r.json()["detail"]["server_version"] == 2
    assert client.delete("/api/files/psp/S/DATA.BIN", headers={**h, "If-Match": "2"}).json()["deleted"]
    m = client.get("/api/manifest", params={"prefix": "psp/"}, headers=h).json()
    assert "psp/S/DATA.BIN" not in [f["path"] for f in m["files"]]
    # 消した印（アプリは、これがあるときだけ手元からも消す）
    assert [(d["path"], d["version"], d["device"]) for d in m["deleted"]] == [("psp/S/DATA.BIN", 2, "win")]
    assert client.get("/api/files/psp/S/DATA.BIN", headers=h).status_code == 404
    # もう消えていれば、そのまま成功
    assert client.delete("/api/files/psp/S/DATA.BIN", headers={**h, "If-Match": "2"}).json()["already"]
    # 履歴は残り、戻せる
    hist = client.get("/api/history/psp/S/DATA.BIN", headers=h).json()["versions"]
    assert [v["version"] for v in hist] == [2, 1]
    r = client.post("/api/restore/psp/S/DATA.BIN", json={"version": 1}, headers=h)
    assert r.json()["version"] == 3
    assert client.get("/api/manifest", params={"prefix": "psp/"}, headers=h).json()["deleted"] == []  # 戻したら印は外れる
    assert client.get("/api/files/psp/S/DATA.BIN", headers=h).content == b"v1"
    # 消してから作り直す（基準は 0）と、版番号は履歴の続き
    client.delete("/api/files/psp/S/DATA.BIN", headers={**h, "If-Match": "3"})
    r = put(client, h, "psp/S/DATA.BIN", b"new", 0)
    assert r.status_code == 200 and r.json()["version"] == 4
    assert client.get("/api/manifest", params={"prefix": "psp/"}, headers=h).json()["deleted"] == []  # 作り直したら印は外れる
