package com.emustation.emusync.domain.sync

import com.emustation.emusync.data.api.EmusyncApi
import com.emustation.emusync.data.api.HttpClients
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.OutputStream
import java.net.Proxy
import java.util.UUID

/**
 * 同期のでたらめなテスト（[SyncFuzzWorld]）を、本物のサーバー（server/app.py）で動かす。
 * Kotlin 版の端末 2 台（Android・Windows）に、Python 版のクライアント（client/emusync.py）を 1 台混ぜる。
 * 環境変数があるときだけ動く（android/scripts/server-integration.sh）：
 * EMUSYNC_IT_URL, EMUSYNC_IT_TOKEN, EMUSYNC_IT_TOKEN_B, EMUSYNC_IT_TOKEN_C, EMUSYNC_IT_PYTHON, EMUSYNC_IT_CLIENT。
 * 回数は SYNC_FUZZ_REAL_SEEDS・SYNC_FUZZ_REAL_STEPS で変えられる
 */
class RealServerFuzzTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val url = System.getenv("EMUSYNC_IT_URL")
    private val tokens = mapOf(
        "A" to System.getenv("EMUSYNC_IT_TOKEN"),
        "B" to System.getenv("EMUSYNC_IT_TOKEN_B"),
        "P" to System.getenv("EMUSYNC_IT_TOKEN_C"),
    )
    private val python = System.getenv("EMUSYNC_IT_PYTHON")
    private val client = System.getenv("EMUSYNC_IT_CLIENT")

    // 端末ごとに 1 つ（呼ぶたびに作ると、つながりが増え続けてファイルを開きすぎる）
    private val http by lazy { HttpClients.base().newBuilder().proxy(Proxy.NO_PROXY).build() }
    private val apis = mutableMapOf<String, EmusyncApi>()
    private fun api(device: String) = apis.getOrPut(device) { EmusyncApi(url!!, tokens.getValue(device)!!, http) }

    /** manifest を返した直後に、割り込み（ほかの端末が動く）を起こせるようにした、本物のサーバーの窓口 */
    private class Hooked(private val inner: EmusyncApi, private val hook: () -> (suspend () -> Unit)?) : RemoteApi {
        override suspend fun manifest(prefix: String) = inner.manifest(prefix)
        override suspend fun manifestWithDeletions(prefix: String): RemoteManifest {
            val m = inner.manifestWithDeletions(prefix)
            hook()?.invoke()
            return m
        }
        override suspend fun download(path: String, out: OutputStream, version: Int?) = inner.download(path, out, version)
        override suspend fun upload(path: String, content: UploadContent, baseVersion: Int) = inner.upload(path, content, baseVersion)
        override suspend fun delete(path: String, baseVersion: Int) = inner.delete(path, baseVersion)
    }

    @Test
    fun kotlinAndPythonDevices_randomEdits_faults_races_onRealServer() {
        assumeTrue(
            url != null && tokens.values.all { it != null } && python != null && client != null &&
                System.getenv("EMUSYNC_IT_DOWN") != "1",
        )
        val seeds = System.getenv("SYNC_FUZZ_REAL_SEEDS")?.toInt() ?: 12
        val steps = System.getenv("SYNC_FUZZ_REAL_STEPS")?.toInt() ?: 80
        val total = sortedMapOf<String, Int>()
        for (seed in 1L..seeds) {
            var after: (suspend () -> Unit)? = null
            // テストごとに別のターゲットにして、前の seed のファイルが残らないようにする
            val target = "fz" + UUID.randomUUID().toString().take(8)
            val world = SyncFuzzWorld(
                tmp.newFolder("real$seed"), seed, target,
                remoteFor = { d -> Hooked(api(d)) { after } },
                serverHas = { path, sha -> runBlocking { api("A").history(path) }.any { it.sha256 == sha } },
                setAfterManifest = { after = it },
                devices = listOf("A", "B"),
                python = SyncFuzzWorld.PythonClient(python!!, client!!, url!!, tokens.getValue("P")!!),
            )
            runBlocking { world.run(steps) }
            total.putAll(world.stats.mapValues { (k, v) -> (total[k] ?: 0) + v })
        }
        println("RealServerFuzz 集計: $total")
    }
}
