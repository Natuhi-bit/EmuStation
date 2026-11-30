package com.emustation.emusync.desktop.platform

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import kotlin.concurrent.thread

val isWindows: Boolean = System.getProperty("os.name").startsWith("Windows")
val isLinux: Boolean = System.getProperty("os.name").startsWith("Linux")

/**
 * 先頭の ~ をホームのフォルダに置き換える（「~/.local/share/…」のように入れられたとき。~ を広げるのはシェルの役目で、
 * Java はそのまま「~」という名前のフォルダを探してしまうため）。ほかはそのまま返す
 */
fun expandHome(path: String): String {
    val p = path.trim()
    return if (p == "~" || p.startsWith("~/") || p.startsWith("~\\")) System.getProperty("user.home") + p.substring(1) else path
}

/**
 * データの置き場所。Windows は %APPDATA%\emusync（アプリの名前を EmuStation に変える前からの場所のまま。設定とゲームをそのまま使うため）。
 * Linux は ~/.config/emusync-desktop（自分だけが読めるようにする。トークンが入るため）。テストでは EMUSYNC_DESKTOP_HOME で変えられる
 */
object AppPaths {
    val root: File by lazy {
        val override = System.getenv("EMUSYNC_DESKTOP_HOME")
        val dir = when {
            override != null -> File(override)
            isWindows -> File(System.getenv("APPDATA") ?: System.getProperty("user.home"), "emusync")
            else -> File(System.getProperty("user.home"), ".config/emusync-desktop")
        }
        dir.apply {
            mkdirs()
            if (!isWindows && override == null) runCatching {
                java.nio.file.Files.setPosixFilePermissions(toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
            }
        }
    }
}

/**
 * トークンなどの秘密を、この Windows ユーザーだけが読める形にする（DPAPI）。
 * Windows 以外では Base64 にするだけ（Linux はデータのフォルダを自分だけが読めるようにして守る）。
 */
object SecretBox {
    fun protect(plain: String): String =
        if (isWindows) "dpapi:" + Base64.getEncoder().encodeToString(Crypt32Util.cryptProtectData(plain.toByteArray()))
        else "plain:" + Base64.getEncoder().encodeToString(plain.toByteArray())

    /** 読めなければ null（別のユーザー・別の PC で保存したもの など） */
    fun unprotect(stored: String): String? = runCatching {
        val (kind, body) = stored.split(":", limit = 2)
        val bytes = Base64.getDecoder().decode(body)
        when (kind) {
            "dpapi" -> String(Crypt32Util.cryptUnprotectData(bytes))
            "plain" -> String(bytes)
            else -> null
        }
    }.getOrNull()
}

/**
 * サインインしたときに起動する。
 * Windows は HKCU の Run キー、Linux は ~/.config/autostart/emustation.desktop（デスクトップにログインしたとき）
 */
object Autostart {
    private const val KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val NAME = "EmuStation"

    /** 名前を変える前（emusync）の登録。見つけたら消す */
    private const val OLD_NAME = "emusync"

    /** インストールしたアプリの exe（jpackage が設定する）。開発中は null */
    val exePath: String? get() = System.getProperty("jpackage.app-path")

    val supported: Boolean get() = (isWindows || isLinux) && exePath != null

    /** Linux の自動起動の登録ファイル */
    internal fun desktopFile(home: File = File(System.getProperty("user.home"))): File {
        val config = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }?.let(::File) ?: File(home, ".config")
        return File(config, "autostart/emustation.desktop")
    }

    /** Linux の自動起動の登録ファイルの中身 */
    internal fun desktopEntry(exe: String): String = """
        [Desktop Entry]
        Type=Application
        Name=EmuStation
        Comment=エミュのセーブを自宅サーバーと同期するランチャー
        Exec="$exe" --minimized
        Terminal=false
        X-GNOME-Autostart-enabled=true
    """.trimIndent() + "\n"

    fun isEnabled(): Boolean = when {
        !supported -> false
        isWindows -> runReg("query", KEY, "/v", NAME) == 0
        else -> desktopFile().isFile
    }

    fun set(enabled: Boolean): Boolean {
        if (!supported) return false
        if (!isWindows) return runCatching {
            val f = desktopFile()
            if (enabled) f.apply { parentFile.mkdirs() }.writeText(desktopEntry(exePath!!)) else f.delete()
            isEnabled() == enabled
        }.getOrDefault(false)
        runReg("delete", KEY, "/v", OLD_NAME, "/f")
        return if (enabled) {
            runReg("add", KEY, "/v", NAME, "/t", "REG_SZ", "/d", "\"$exePath\" --minimized", "/f") == 0
        } else {
            runReg("delete", KEY, "/v", NAME, "/f") == 0 || !isEnabled()
        }
    }

    private fun runReg(vararg args: String): Int =
        ProcessBuilder(listOf("reg") + args).redirectErrorStream(true).start().let {
            it.inputStream.readAllBytes()
            it.waitFor()
        }
}

/**
 * 同時に1つだけ動かす。2つ目を起動したら、1つ目のウィンドウを前に出して終わる
 * （Windows の起動時に常駐したあとで、スタートメニューから開いたとき）。
 */
class SingleInstance(private val port: Int = 47615) {
    private var server: ServerSocket? = null

    /** 2つ目から1つ目へのお願い */
    enum class Request(val message: String) {
        /** 表示して */
        Show("emusync:show"),

        /** 全画面で表示して（リモートプレイの Sunshine から起動されたとき） */
        Remote("emusync:show:remote"),

        /** リモートプレイが終わった（Moonlight で「アプリを終了」したとき）。全画面を解いて最小化して */
        RemoteEnd("emusync:remote:end"),
    }

    /** 1つ目なら true。2つ目なら1つ目に [request] を伝えて false */
    fun acquire(request: Request = Request.Show, onRequest: (Request) -> Unit): Boolean {
        return try {
            val s = ServerSocket(port, 4, InetAddress.getLoopbackAddress())
            server = s
            thread(isDaemon = true, name = "single-instance") {
                while (!s.isClosed) {
                    runCatching {
                        s.accept().use { c ->
                            val line = c.getInputStream().bufferedReader().readLine()
                            Request.entries.firstOrNull { it.message == line }?.let(onRequest)
                        }
                    }
                }
            }
            true
        } catch (_: java.io.IOException) {
            send(request)
            false
        }
    }

    /** 1つ目に伝えるだけ（1つ目がいなければ false） */
    fun send(request: Request): Boolean = runCatching {
        WindowActivator.allowOthers() // 1つ目が前に出られるように
        Socket(InetAddress.getLoopbackAddress(), port).use { it.getOutputStream().write("${request.message}\n".toByteArray()) }
        true
    }.getOrDefault(false)

    fun release() = runCatching { server?.close() }
}
