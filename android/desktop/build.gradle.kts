// Windows 用のアプリ（タスクトレイ常駐、ゲームのライブラリ、PS3 風の画面）。同期は :core を使う
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.jetbrains.compose)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.jna.platform)
    // 操作音の MP3 を読む
    implementation(libs.jlayer)
    // コントローラー（PlayStation・Xbox・Switch Pro など）を SDL3 で読む
    implementation(libs.lwjgl.core)
    implementation(libs.lwjgl.sdl)
    // ネイティブは、ビルドする OS の分だけ入れる（Windows の CI → Windows 版、Linux の CI → Linux 版）
    val hostNatives = if (System.getProperty("os.name").startsWith("Windows")) "natives-windows" else "natives-linux"
    for (lib in listOf(libs.lwjgl.core, libs.lwjgl.sdl)) {
        runtimeOnly(variantOf(lib) { classifier(hostNatives) })
    }

    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(compose.desktop.uiTestJUnit4)
}

tasks.withType<Test>().configureEach {
    // CI のログで失敗の理由（モンキーテストの seed と直前の操作など）が見えるように
    testLogging {
        // CI_TEST_TRACE があれば、テストの始まりも出す（止まったときに、どのテストで止まったか分かるように）
        if (System.getenv("CI_TEST_TRACE") != null) events("started", "passed", "skipped", "failed") else events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = false
    }
    environment("LC_ALL", "C.UTF-8")
}

compose.desktop {
    application {
        mainClass = "com.emustation.emusync.desktop.MainKt"
        // メモリを控えめに（常駐し、エミュと同時に動くため）。
        // 何も指定しないと、ヒープの上限は実メモリの 1/4（16GB の PC で 4GB）で、G1 は一度広げたヒープをなかなか返さない。
        // Serial GC：小さなヒープに向き、GC のための管理領域も小さい。GC のあとに空きが 30% を超えたら縮めて OS に返す
        jvmArgs += listOf(
            "-XX:+UseSerialGC",
            "-Xms32m",
            "-Xmx512m",
            "-XX:MinHeapFreeRatio=10",
            "-XX:MaxHeapFreeRatio=30",
            "-XX:ReservedCodeCacheSize=64m",
        )
        nativeDistributions {
            // Windows はインストーラー（Inno Setup）を CI で作る。Linux（自宅のサーバーでリモートプレイを受ける）は .deb
            targetFormats(TargetFormat.Msi, TargetFormat.Deb)
            // アプリの名前（exe の名前・インストール先のフォルダ名にもなる）
            packageName = "EmuStation"
            packageVersion = "1.0.0"
            vendor = "EmuStation"
            description = "エミュのセーブを自宅サーバーと同期するランチャー"
            // suggestRuntimeModules の結果 ＋ TLS（楕円曲線の暗号）
            modules("java.instrument", "jdk.unsupported", "jdk.crypto.ec", "java.naming")
            windows {
                iconFile.set(project.file("packaging/emusync.ico"))
                menuGroup = "EmuStation"
                upgradeUuid = "6b1f3a52-8a0e-4c3e-9a55-3f8f2a7f5e10"
            }
            linux {
                // /opt/emustation に入り、起動するのは /opt/emustation/bin/EmuStation
                packageName = "emustation"
                iconFile.set(project.file("src/main/resources/icon.png"))
                shortcut = true
                menuGroup = "Game"
                appCategory = "games"
                debMaintainer = "emustation@localhost"
            }
        }
    }
}
