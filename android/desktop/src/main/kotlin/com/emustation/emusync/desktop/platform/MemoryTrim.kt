package com.emustation.emusync.desktop.platform

import kotlin.concurrent.thread

/**
 * 使っていないメモリを OS に返す。ウィンドウを閉じた（トレイに入れた）とき・ゲームを始めたときに呼ぶ。
 * GC でヒープを縮め（-XX:MaxHeapFreeRatio、build.gradle.kts）、Skia の画像などネイティブのメモリも後片付けされる。
 * 画面の操作を止めないよう、別のスレッドで行う
 */
object MemoryTrim {
    @Volatile private var running = false

    fun now() {
        if (running) return
        running = true
        thread(isDaemon = true, name = "memory-trim") {
            try {
                System.gc()
                // ネイティブのメモリ（Cleaner で後片付けするもの）が片付いてから、もう一度縮める
                Thread.sleep(1_000)
                System.gc()
            } finally {
                running = false
            }
        }
    }
}
