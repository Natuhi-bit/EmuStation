#!/usr/bin/env bash
# 本物の emusync サーバー（server/app.py）を一時的に立てて、Android 版の通信と同期を確かめる。
#   1. サーバー起動中：
#      - ping（正しいトークンで成功、違うトークンで 401）、ロック、409、履歴と復元
#      - 同期のシナリオ 1〜6（RealServerScenarioTest）
#      - Python 版クライアントとの相互運用（PythonInteropTest）
#      - 同期のでたらめなテスト：Kotlin 版 2 台と Python 版 1 台が、でたらめに書き換え・削除・同期し、つながりの不具合・
#        割り込みも起こして、セーブが消えない・混ざらない・最後に全部そろうこと（RealServerFuzzTest）
#      - プレイの流れ：ロック・423・奪って起動・オフライン・送信（RealServerPlayTest）
#      - 競合のファイルごとの解決、履歴と復元（RealServerResolveTest）
#      - アプリ全体のモンキーテスト：でたらめに操作しつつ、ほかの端末の送信・ロックも起こし、
#        最後にロック・送り残しがなく、手元とサーバーが一致すること（AppMonkeyTest）
#   2. サーバー停止後：「つながらない」（Offline）、モンキーテスト（つながらないまま画面だけ）
# 使い方: android/scripts/server-integration.sh   （python3 と JDK が必要）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK="$(mktemp -d)"
PORT="${EMUSYNC_IT_PORT:-18765}"
trap 'kill "${SERVER_PID:-}" 2>/dev/null || true; rm -rf "$WORK"; rm -rf "$ROOT/server/__pycache__" "$ROOT/client/__pycache__"' EXIT

python3 -m venv "$WORK/venv"
"$WORK/venv/bin/pip" install -q -r "$ROOT/server/requirements.txt" requests pyyaml

export EMUSYNC_DATA="$WORK/data"
# でたらめなテストで、セーブがサーバーの履歴に残っているかを確かめるので、履歴を切り詰めない
export EMUSYNC_KEEP_VERSIONS=100000
TOKEN="$(cd "$ROOT/server" && "$WORK/venv/bin/python" app.py add-device it-android | tail -n 1)"
TOKEN_B="$(cd "$ROOT/server" && "$WORK/venv/bin/python" app.py add-device it-windows | tail -n 1)"
TOKEN_C="$(cd "$ROOT/server" && "$WORK/venv/bin/python" app.py add-device it-python | tail -n 1)"

(cd "$ROOT/server" && exec "$WORK/venv/bin/uvicorn" app:app --host 127.0.0.1 --port "$PORT" --log-level warning) &
SERVER_PID=$!
for _ in $(seq 50); do
  curl -s -o /dev/null "http://127.0.0.1:$PORT/api/ping" && break
  sleep 0.2
done

cd "$ROOT/android"
export EMUSYNC_IT_URL="http://127.0.0.1:$PORT" EMUSYNC_IT_TOKEN="$TOKEN" EMUSYNC_IT_DEVICE="it-android"
export EMUSYNC_IT_TOKEN_B="$TOKEN_B" EMUSYNC_IT_TOKEN_C="$TOKEN_C" EMUSYNC_IT_PYTHON="$WORK/venv/bin/python" EMUSYNC_IT_CLIENT="$ROOT/client/emusync.py"

# 共通モジュール（:core）と Android アプリ（:app）のテスト
CORE_CLASSES=(ServerIntegrationTest RealServerScenarioTest PythonInteropTest RealServerFuzzTest)
APP_CLASSES=(RealServerPlayTest RealServerResolveTest AppMonkeyTest)
run_tests() {
  local args=(:core:test)
  for c in "${CORE_CLASSES[@]}"; do args+=(--tests "*.$c"); done
  args+=(--rerun :app:testDebugUnitTest)
  for c in "${APP_CLASSES[@]}"; do args+=(--tests "*.$c"); done
  # 失敗しても止めず、下の check で失敗の理由を出してから止める
  ./gradlew -q --max-workers 2 "${args[@]}" --rerun || true
}

# テスト結果の XML から、クラスごとに「実行（スキップ以外）された件数」と失敗の件数を出し、期待値と照合する
# 引数: クラス名=期待する実行件数 ...
check() {
  python3 - "$@" <<'PY'
import glob, sys, xml.etree.ElementTree as ET
ok = True
for arg in sys.argv[1:]:
    cls, want = arg.split("=")
    found = glob.glob(f"*/build/test-results/*/TEST-*.{cls}.xml")
    if not found:
        print(f"  !! {cls}: 結果がない（ビルドの失敗など）")
        ok = False
        continue
    r = ET.parse(found[0]).getroot()
    for c in r.iter("testcase"):
        state = "skip" if c.find("skipped") is not None else (
            "FAIL" if c.find("failure") is not None or c.find("error") is not None else "pass")
        print(f"  {state:4}  {cls}.{c.get('name')}")
        if state == "FAIL":
            f = c.find("failure") if c.find("failure") is not None else c.find("error")
            print("        " + (f.text or "")[:4000].replace("\n", "\n        "))
    ran = int(r.get("tests")) - int(r.get("skipped"))
    bad = int(r.get("failures")) + int(r.get("errors"))
    if ran != int(want) or bad:
        print(f"  !! {cls}: 実行 {ran} 件（期待 {want}）、失敗 {bad} 件")
        ok = False
sys.exit(0 if ok else 1)
PY
}

echo "== サーバー起動中"
EMUSYNC_IT_DOWN=0 run_tests
check ServerIntegrationTest=5 RealServerScenarioTest=8 PythonInteropTest=4 RealServerFuzzTest=1 RealServerPlayTest=14 RealServerResolveTest=8 AppMonkeyTest=2

echo "== サーバー停止後"
kill "$SERVER_PID"; wait "$SERVER_PID" 2>/dev/null || true; SERVER_PID=
EMUSYNC_IT_DOWN=1 run_tests
check ServerIntegrationTest=1 RealServerScenarioTest=0 PythonInteropTest=0 RealServerFuzzTest=0 RealServerPlayTest=0 RealServerResolveTest=0 AppMonkeyTest=2

echo "OK"
