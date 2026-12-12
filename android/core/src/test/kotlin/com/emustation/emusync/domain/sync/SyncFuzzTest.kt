package com.emustation.emusync.domain.sync

import com.emustation.emusync.testing.FakeServer
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 同期のでたらめなテスト（[SyncFuzzWorld]）を、偽サーバーでたくさんの seed について動かす。
 * 回数は SYNC_FUZZ_SEEDS・SYNC_FUZZ_STEPS で変えられる。失敗したら、その seed を SYNC_FUZZ_SEED に入れると同じ流れを再現できる
 */
class SyncFuzzTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun runSeed(seed: Long, steps: Int, concurrentLocalWrites: Boolean = true) {
        val server = FakeServer()
        val dir = tmp.newFolder("seed$seed")
        val world = SyncFuzzWorld(
            dir, seed, "ps2",
            remoteFor = { server.client(it) },
            serverHas = { path, sha -> runBlocking { server.history("check").history(path) }.any { it.sha256 == sha } },
            setAfterManifest = { server.afterManifest = it },
            concurrentLocalWrites = concurrentLocalWrites,
        )
        runBlocking { world.run(steps) }
        total.putAll(world.stats.mapValues { (k, v) -> (total[k] ?: 0) + v })
    }

    private val total = sortedMapOf<String, Int>()

    @Test
    fun manyDevices_randomEdits_faults_crashes_races_neverLoseOrMixSaves_andConverge() {
        val one = System.getenv("SYNC_FUZZ_SEED")?.toLong()
        val seeds = System.getenv("SYNC_FUZZ_SEEDS")?.toInt() ?: 200
        val steps = System.getenv("SYNC_FUZZ_STEPS")?.toInt() ?: 120
        if (one != null) return runSeed(one, steps)
        // SYNC_FUZZ_COLLECT があれば、失敗しても止めずに、失敗の種類ごとにまとめて出す（調べるとき用）
        if (System.getenv("SYNC_FUZZ_COLLECT") != null) {
            val kinds = sortedMapOf<String, MutableList<Long>>()
            for (seed in 1L..seeds) {
                try {
                    runSeed(seed, steps)
                } catch (e: AssertionError) {
                    val kind = e.message!!.lineSequence().first().substringAfter(": ").replace(Regex("\\[.*"), "").take(60)
                    kinds.getOrPut(kind) { mutableListOf() } += seed
                }
            }
            println("SYNC_FUZZ_SUMMARY " + kinds.entries.joinToString("\n") { "${it.value.size}x ${it.key} seeds=${it.value.take(8)}" })
            return
        }
        for (seed in 1L..seeds) runSeed(seed, steps)
        println("SyncFuzz 集計: $total")
    }
}
