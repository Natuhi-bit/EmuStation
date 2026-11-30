package com.emustation.emusync.desktop

import com.emustation.emusync.desktop.domain.Presets
import com.emustation.emusync.desktop.platform.Autostart
import com.emustation.emusync.desktop.platform.Launcher
import com.emustation.emusync.desktop.platform.LinuxWindows
import com.emustation.emusync.desktop.platform.expandHome
import com.emustation.emusync.desktop.platform.RemotePlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Linux（自宅のサーバーでリモートプレイを受ける）で動かすための部分 */
class LinuxSupportTest {
    @Test
    fun wmctrlList_isParsed() {
        val text = """
            0x03a00007  0 4321   server PCSX2 - Persona 3 FES
            0x03a0000b -1 4321   server
            0x04000003  0 0      server 窓のプロセスが分からないもの
            0x05200004  0 98765  server EmuStation

        """.trimIndent()
        assertEquals(
            listOf("0x03a00007" to 4321L, "0x03a0000b" to 4321L, "0x05200004" to 98765L),
            LinuxWindows.parseList(text),
        )
        assertEquals(emptyList<Pair<String, Long>>(), LinuxWindows.parseList("wmctrl: cannot open display"))
    }

    @Test
    fun autostartEntry_runsInstalledLauncherMinimized() {
        val e = Autostart.desktopEntry("/opt/emustation/bin/EmuStation")
        assertTrue(e.startsWith("[Desktop Entry]\n"))
        assertTrue(e.contains("\nExec=\"/opt/emustation/bin/EmuStation\" --minimized\n"))
        assertTrue(e.contains("\nType=Application\n"))
        assertTrue(Autostart.desktopFile(File("/home/u")).path.replace('\\', '/').endsWith("autostart/emustation.desktop"))
    }

    /** 「~/.local/share/flatpak/exports/bin/…」のように ~ で入れても見つかる（~ を広げるのはシェルなので、自分で広げる） */
    @Test
    fun tildePaths_areExpandedToHome() {
        val home = System.getProperty("user.home")
        assertEquals("$home/.local/share/flatpak/exports/bin/net.pcsx2.PCSX2", expandHome("~/.local/share/flatpak/exports/bin/net.pcsx2.PCSX2"))
        assertEquals(home, expandHome("~"))
        assertEquals("/opt/x", expandHome("/opt/x"))
        assertEquals("PCSG00001", expandHome("PCSG00001"))
        assertEquals("a~/b", expandHome("a~/b"))
        assertEquals(
            listOf("$home/bin/pcsx2", "-batch", "--", "$home/ROM/p3.iso"),
            Launcher.buildCommand("~/bin/pcsx2", "-batch -- \"{rom}\"", "~/ROM/p3.iso"),
        )
    }

    @Test
    fun sunshineCommands_forLinuxLauncher() {
        assertEquals("\"/opt/emustation/bin/EmuStation\" --remote", RemotePlay.command("/opt/emustation/bin/EmuStation"))
        assertEquals("\"/opt/emustation/bin/EmuStation\" --remote-end", RemotePlay.endCommand("/opt/emustation/bin/EmuStation"))
    }

    @Test
    fun presets_haveLinuxExecutables_andSaveFolders() {
        for (p in Presets.all) assertTrue("${p.target} の Linux の実行ファイル名", p.linuxExeNames.isNotEmpty())
        val home = System.getProperty("user.home")
        fun has(target: String, path: String) {
            val all = Presets.byTarget(target)!!.saveCandidates(null).map { it.path.replace('\\', '/') }
            assertTrue("$target: $path が候補にない（$all）", all.any { it.endsWith(path) && it.startsWith(home.replace('\\', '/')) })
        }
        has("ps2", ".config/PCSX2/memcards")
        has("ps2", ".var/app/net.pcsx2.PCSX2/config/PCSX2/memcards")
        has("psp", ".config/ppsspp/PSP/SAVEDATA")
        has("ps3", ".config/rpcs3/dev_hdd0/home/00000001/savedata")
        has("vita", ".local/share/Vita3K/Vita3K/ux0/user/00/savedata")
        has("wii", ".local/share/dolphin-emu/Wii/title/00010000")
        has("wii", ".var/app/org.DolphinEmu.dolphin-emu/data/dolphin-emu/Wii/title/00010000")
        has("3ds", ".local/share/azahar-emu/sdmc/Nintendo 3DS/00000000000000000000000000000000/00000000000000000000000000000000")
    }
}
