package com.emustation.emusync.desktop.domain

import com.emustation.emusync.desktop.platform.isWindows
import java.io.File

/** エミュのプリセット（Windows・Linux）。ターゲット名は Android と同じ（同じセーブを共有するため） */
data class SystemPreset(
    val target: String,
    val machine: String,
    val emulator: String,
    /** Windows の実行ファイルの名前 */
    val exeNames: List<String>,
    /** 起動の引数のひな形。{rom} をゲームのパスに置き換える */
    val args: String,
    val romExtensions: Set<String>,
    val excludes: List<String>,
    /** ROM の欄の説明 */
    val romHint: String,
    /** エミュの設定の画面に出す注意（なければ null） */
    val note: String? = null,
    /** Linux の実行ファイルの名前（AppImage・Flatpak は、入れ方の説明を [linuxHint] に） */
    val linuxExeNames: List<String> = emptyList(),
    /** セーブのフォルダの候補（エミュの exe の場所から探すものを含む） */
    val saveCandidates: (exeDir: File?) -> List<File>,
) {
    /** 実行ファイルの欄に出す例（この OS のもの） */
    val exeHint: String get() = (if (isWindows) exeNames else linuxExeNames).firstOrNull() ?: exeNames.first()
}

object Presets {
    /** DS のゲーム本体・アーカイブ（セーブと同じフォルダにあっても送らない）。all より前に置く（初期化の順番） */
    val NDS_EXCLUDES = listOf("*.nds", "*.dsi", "*.srl", "*.zip", "*.7z", "*.rar")

    private val home = File(System.getProperty("user.home"))
    private val appData = File(System.getenv("APPDATA") ?: home.path)
    private val documents = File(home, "Documents")

    // Linux（自宅のサーバーでリモートプレイを受けるとき）。ふつうに入れたもの・Flatpak の両方
    private val xdgConfig = File(System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() } ?: File(home, ".config").path)
    private val xdgData = File(System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: File(home, ".local/share").path)
    private fun flatpak(id: String, sub: String) = File(home, ".var/app/$id/$sub")

    val all = listOf(
        SystemPreset(
            "psp", "PSP", "PPSSPP", listOf("PPSSPPWindows64.exe", "PPSSPPWindows.exe"),
            "\"{rom}\"", setOf("iso", "cso", "chd", "pbp", "zso", "elf"), emptyList(),
            "ISO / CSO / CHD のファイル",
            linuxExeNames = listOf("PPSSPPSDL", "PPSSPPQt", "ppsspp"),
        ) { dir ->
            listOfNotNull(
                dir?.let { File(it, "memstick/PSP/SAVEDATA") }, File(documents, "PPSSPP/PSP/SAVEDATA"),
                File(xdgConfig, "ppsspp/PSP/SAVEDATA"), flatpak("org.ppsspp.PPSSPP", "config/ppsspp/PSP/SAVEDATA"),
            )
        },
        SystemPreset(
            "vita", "PS Vita", "Vita3K", listOf("Vita3K.exe"),
            "-r {rom}", emptySet(), emptyList(),
            "タイトル ID（例 PCSG00001）。Vita3K にインストール済みのもの",
            linuxExeNames = listOf("Vita3K"),
        ) { dir ->
            listOfNotNull(
                File(appData, "Vita3K/Vita3K/ux0/user/00/savedata"), dir?.let { File(it, "ux0/user/00/savedata") },
                File(xdgData, "Vita3K/Vita3K/ux0/user/00/savedata"),
            )
        },
        SystemPreset(
            "ps2", "PS2", "PCSX2", listOf("pcsx2-qt.exe", "pcsx2.exe"),
            // -batch：ゲームを閉じたら PCSX2 も終わる（終わったら送信するため）
            "-batch -- \"{rom}\"", setOf("iso", "chd", "cso", "bin", "cue", "gz", "zso", "mdf", "nrg"), listOf("*.bak"),
            "ISO / CHD などのファイル",
            linuxExeNames = listOf("pcsx2-qt", "pcsx2-Qt.AppImage"),
        ) { dir ->
            listOfNotNull(
                File(documents, "PCSX2/memcards"), dir?.let { File(it, "memcards") },
                File(xdgConfig, "PCSX2/memcards"), flatpak("net.pcsx2.PCSX2", "config/PCSX2/memcards"),
            )
        },
        SystemPreset(
            "ps3", "PS3", "RPCS3", listOf("rpcs3.exe"),
            // --no-gui：ゲームを閉じたら RPCS3 も終わる
            "--no-gui \"{rom}\"", setOf("bin", "iso"), emptyList(),
            "EBOOT.BIN（PS3_GAME\\USRDIR の中）または ISO",
            linuxExeNames = listOf("rpcs3", "rpcs3.AppImage"),
        ) { dir ->
            listOfNotNull(
                dir?.let { File(it, "dev_hdd0/home/00000001/savedata") },
                File(xdgConfig, "rpcs3/dev_hdd0/home/00000001/savedata"), flatpak("net.rpcs3.RPCS3", "config/rpcs3/dev_hdd0/home/00000001/savedata"),
            )
        },
        SystemPreset(
            "nds", "DS", "melonDS", listOf("melonDS.exe"),
            "\"{rom}\"", setOf("nds", "dsi", "srl", "zip", "7z"), NDS_EXCLUDES,
            "NDS のファイル",
            note = "melonDS の設定（Config → Path settings → Save files）で、セーブの置き場所を決めて、そのフォルダを選んでください。" +
                "セーブの名前はゲームのファイル名になるので、Android と同じファイル名にそろえてください",
            linuxExeNames = listOf("melonDS", "melonDS.AppImage"),
            saveCandidates = { dir -> listOfNotNull(File(documents, "melonDS/saves"), dir?.let { File(it, "saves") }, File(home, "melonDS/saves")) },
        ),
        SystemPreset(
            "3ds", "3DS", "Azahar", listOf("azahar.exe", "azahar-qt.exe", "lime3ds.exe", "lime3ds-gui.exe", "citra-qt.exe"),
            "\"{rom}\"", setOf("3ds", "cci", "cxi", "3dsx", "app"), listOf("*/content/*"),
            "3DS / CCI / CXI / APP のファイル（復号済みのもの）。インストールしたゲームは、Azahar のフォルダ（sdmc がある場所）を選ぶと見つかります",
            note = "インストールしたゲーム（CIA）も、セーブはこのフォルダに入ります（ゲーム本体は送りません）",
            linuxExeNames = listOf("azahar", "azahar.AppImage"),
            saveCandidates = { dir ->
                val sub = "sdmc/Nintendo 3DS/00000000000000000000000000000000/00000000000000000000000000000000"
                listOfNotNull(
                    dir?.let { File(it, "user/$sub") }, // ポータブル版
                    File(appData, "Azahar/$sub"), File(appData, "Lime3DS/$sub"), File(appData, "Citra/$sub"),
                    File(xdgData, "azahar-emu/$sub"), flatpak("org.azahar_emu.Azahar", "data/azahar-emu/$sub"),
                    File(xdgData, "lime3ds-emu/$sub"), File(xdgData, "citra-emu/$sub"),
                )
            },
        ),
        SystemPreset(
            "wii", "Wii", "Dolphin", listOf("Dolphin.exe"),
            // -b：ゲームを閉じたら Dolphin も終わる（終わったら送信するため）
            "-b -e \"{rom}\"", setOf("iso", "wbfs", "rvz", "wia", "gcz", "ciso", "dol", "elf"), emptyList(),
            "ISO / WBFS / RVZ のファイル",
            linuxExeNames = listOf("dolphin-emu"),
            saveCandidates = { dir ->
                val sub = "Wii/title/00010000"
                listOfNotNull(
                    dir?.let { File(it, "User/$sub") }, // ポータブル版（portable.txt）
                    File(appData, "Dolphin Emulator/$sub"), File(documents, "Dolphin Emulator/$sub"),
                    File(xdgData, "dolphin-emu/$sub"), flatpak("org.DolphinEmu.dolphin-emu", "data/dolphin-emu/$sub"),
                )
            },
        ),
    )

    fun byTarget(target: String) = all.firstOrNull { it.target == target }

    fun machineOf(target: String) = byTarget(target)?.machine ?: target

    /** セーブのフォルダの候補のうち、実際にあるもの */
    fun findSavePath(preset: SystemPreset, exe: String): String? =
        preset.saveCandidates(File(exe).parentFile).firstOrNull { it.isDirectory }?.path

    private val NAME_RE = Regex("[A-Za-z0-9._-]+")
    fun isValidTarget(name: String) = NAME_RE.matches(name)
}

/** フォルダの中のゲームを探す（ROM の拡張子で。PS3 は EBOOT.BIN、Vita は ux0/app のタイトル ID） */
object LibraryScanner {
    data class Found(val title: String, val rom: String)

    fun scan(preset: SystemPreset, folder: File, maxDepth: Int = 4): List<Found> {
        if (!folder.isDirectory) return emptyList()
        return when (preset.target) {
            "vita" -> {
                // ux0/app/<タイトルID> または、そのフォルダそのもの
                val app = listOf(File(folder, "ux0/app"), File(folder, "app"), folder).first { it.isDirectory }
                app.listFiles().orEmpty().filter { it.isDirectory && TITLE_ID.matches(it.name) }
                    .map { Found(it.name, it.name) }
            }
            "ps3" -> folder.walkTopDown().maxDepth(maxDepth + 2)
                .filter { it.isFile && (it.name.equals("EBOOT.BIN", true) && it.parentFile?.name.equals("USRDIR", true) || it.extension.equals("iso", true)) }
                .map { f ->
                    val gameDir = if (f.extension.equals("iso", true)) f else f.parentFile.parentFile.parentFile
                    Found(cleanTitle(gameDir.nameWithoutExtension), f.path)
                }.toList()
            "3ds" -> {
                // インストールしたゲーム（title/00040000/<タイトル ID>/content/*.app）は、1 本につき 1 つ（いちばん大きい .app が本体。
                // ほかは説明書など）。深い場所にあるので、深くまで探す。更新データ・追加コンテンツ（0004000e・0004008c）は数えない
                val installed = folder.walkTopDown().maxDepth(maxDepth + 6)
                    .filter { it.isDirectory && it.name.equals("content", true) && installedHigh(it) != null }
                    .mapNotNull { content ->
                        content.listFiles()?.filter { it.isFile && it.extension.equals("app", true) }?.maxByOrNull { it.length() }
                            ?.takeIf { installedHigh(content) in GAME_HIGH_IDS }
                            ?.let { Found("3DS ${content.parentFile.name.uppercase()}", it.path) }
                    }.toList()
                // ダンプしたファイル（.3ds・.cci・.cxi・.3dsx と、ばらの .app）。インストールしたゲームのフォルダの中は上で数えた
                val dumped = folder.walkTopDown().maxDepth(maxDepth)
                    .filter { it.isFile && it.extension.lowercase() in preset.romExtensions && installedHigh(it.parentFile) == null }
                    .map { Found(cleanTitle(it.nameWithoutExtension), it.path) }.toList()
                installed + dumped
            }
            else -> {
                val files = folder.walkTopDown().maxDepth(maxDepth)
                    .filter { it.isFile && it.extension.lowercase() in preset.romExtensions }.toList()
                // .cue と組の .bin（.cue が使う中身）と、音楽のトラック（"(Track 2).bin" など）は、ゲームとして数えない
                val usedByCue = files.filter { it.extension.equals("cue", true) }.flatMap(::cueFiles).map { it.absoluteFile.normalize() }.toSet()
                files.filter { f ->
                    !(f.extension.equals("bin", true) && (f.absoluteFile.normalize() in usedByCue || TRACK_N.containsMatchIn(f.nameWithoutExtension)))
                }.map { Found(cleanTitle(it.nameWithoutExtension), it.path) }
            }
        }.let(::dedupe).sortedBy { it.title.lowercase() }
    }

    /**
     * 同じゲームの重複を 1 つにする（同じ名前で形式だけ違う "X.iso" と "X.chd" など）。
     * 残すのは、使いやすい形式（.cue → .chd → .iso → …）
     */
    fun dedupe(found: List<Found>): List<Found> =
        found.groupBy { identity(it.rom) }.values.map { same -> same.minBy { FORMAT_ORDER.indexOf(File(it.rom).extension.lowercase()).let { i -> if (i < 0) 99 else i } } }

    /**
     * 重複を見分けるための、ゲームの名前。ファイル名（拡張子を除く。地域・ディスク番号の括弧は残す）。
     * EBOOT.PBP・EBOOT.BIN のような決まった名前は、ゲームのフォルダの名前を使う。Vita はタイトル ID
     */
    fun identity(rom: String): String {
        val f = File(rom)
        if (!f.isAbsolute && TITLE_ID.matches(rom)) return rom
        // 3DS のインストールしたゲームの .app（名前は 00000000.app など）：タイトル ID
        if (f.extension.equals("app", true) && f.parentFile?.let(::installedHigh) != null) return "3ds:" + f.parentFile.parentFile.name.lowercase()
        val name = f.nameWithoutExtension
        val dir = when {
            name.equals("EBOOT", true) && f.parentFile?.name.equals("USRDIR", true) -> f.parentFile?.parentFile?.parentFile // PS3：ゲーム/PS3_GAME/USRDIR
            name.lowercase() in GENERIC_NAMES -> f.parentFile
            else -> null
        }
        return (dir?.name ?: name).lowercase().trim()
    }

    /** 3DS のインストールしたゲームの content フォルダ（title/<上位>/<タイトル ID>/content）なら、上位の ID（00040000 など） */
    private fun installedHigh(content: File?): String? {
        if (content == null || !content.name.equals("content", true)) return null
        val low = content.parentFile ?: return null
        val high = low.parentFile ?: return null
        val title = high.parentFile ?: return null
        if (!title.name.equals("title", true) || !HEX8.matches(low.name) || !HEX8.matches(high.name)) return null
        return high.name.lowercase()
    }

    private val HEX8 = Regex("[0-9a-fA-F]{8}")

    /** ゲーム（00040000）と体験版（00040002）。更新データ（0004000e）・追加コンテンツ（0004008c）・本体のアプリは数えない */
    private val GAME_HIGH_IDS = setOf("00040000", "00040002")

    /** .cue が使うファイル（FILE "x.bin" BINARY） */
    private fun cueFiles(cue: File): List<File> = runCatching {
        cue.readLines().mapNotNull { line -> CUE_FILE.find(line)?.groupValues?.let { g -> g[1].ifEmpty { g[2] } } }
            .map { File(cue.parentFile, it) }
    }.getOrDefault(emptyList())

    private val CUE_FILE = Regex("^\\s*FILE\\s+(?:\"([^\"]+)\"|(\\S+))", RegexOption.IGNORE_CASE)
    private val TRACK_N = Regex("\\(Track 0*([2-9]|\\d{2,})\\)", RegexOption.IGNORE_CASE)
    private val GENERIC_NAMES = setOf("eboot", "main", "boot", "default", "game")
    private val FORMAT_ORDER = listOf("cue", "chd", "iso", "rvz", "wbfs", "cso", "zso", "pbp", "cci", "3ds", "nds", "bin")

    /** "Persona 3 FES (Japan) [SLPM-66445]" → "Persona 3 FES" */
    fun cleanTitle(name: String): String =
        name.replace(Regex("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]"), "").replace('_', ' ').trim().ifEmpty { name }

    private val TITLE_ID = Regex("[A-Z]{4}\\d{5}")
}
