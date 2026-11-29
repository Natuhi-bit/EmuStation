package com.emustation.emusync.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 選んだフォルダの中から、機種ごとのセーブのフォルダを探す */
class SaveLocatorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun dir(path: String) = File(tmp.root, path).apply { mkdirs() }
    private fun file(path: String) = File(tmp.root, path).apply { parentFile.mkdirs(); writeText("x") }
    private fun rel(f: File) = f.relativeTo(tmp.root).path.replace('\\', '/')

    @Test
    fun psp_fromStorageRoot_fromEmulatorFolder_andFromSaveFolderItself() {
        file("storage/PSP/SAVEDATA/ULJM05800/DATA.BIN")
        dir("storage/DCIM/Camera")
        val r = SaveLocator.find("psp", File(tmp.root, "storage")).first()
        assertEquals("storage/PSP/SAVEDATA", rel(r.dir))
        // Android 版：データフォルダは …/PSP、相対パスは SAVEDATA（プリセットと同じ）
        assertEquals("storage/PSP", rel(r.base))
        assertEquals("SAVEDATA", r.rel)
        // エミュのフォルダ・セーブのフォルダそのものを選んでも
        assertEquals("storage/PSP/SAVEDATA", rel(SaveLocator.find("psp", File(tmp.root, "storage/PSP")).first().dir))
        assertEquals("storage/PSP/SAVEDATA", rel(SaveLocator.find("psp", File(tmp.root, "storage/PSP/SAVEDATA")).first().dir))
    }

    @Test
    fun eachHardware() {
        file("emu/Vita3K/ux0/user/00/savedata/PCSG00001/sdslot.dat")
        file("emu/ARMSX2/memcards/Mcd001.ps2")
        file("emu/rpcs3/dev_hdd0/home/00000001/savedata/BLJM60051/PARAM.SFO")
        file("emu/Azahar/sdmc/Nintendo 3DS/00000000000000000000000000000000/00000000000000000000000000000000/title/00040000/00030700/data/00000001.sav")
        file("emu/Dolphin/Wii/title/00010000/524d434a/data/rksys.dat")
        file("emu/melonDS/saves/Pokemon.sav")
        val root = File(tmp.root, "emu")
        fun best(t: String) = SaveLocator.find(t, root).first()

        assertEquals("emu/Vita3K/ux0/user/00/savedata", rel(best("vita").dir))
        assertEquals("ux0/user/00/savedata", best("vita").rel)
        assertEquals("emu/ARMSX2/memcards", rel(best("ps2").dir))
        assertEquals("emu/rpcs3/dev_hdd0/home/00000001/savedata", rel(best("ps3").dir))
        val n3 = best("3ds")
        assertEquals("emu/Azahar", rel(n3.base))
        assertEquals("sdmc/Nintendo 3DS/00000000000000000000000000000000/00000000000000000000000000000000", n3.rel)
        assertEquals("emu/Dolphin/Wii/title/00010000", rel(best("wii").dir))
        assertEquals("Wii/title/00010000", best("wii").rel)
        val ds = best("nds")
        assertEquals("emu/melonDS/saves", rel(ds.dir))
        assertEquals("", ds.rel) // DS はデータフォルダ＝セーブのフォルダ
    }

    @Test
    fun prefersFolderWithSaves_overEmptyOne_andShallowerOne() {
        dir("a/PCSX2/memcards") // 空（入れただけのエミュ）
        file("b/ARMSX2/memcards/Mcd001.ps2")
        file("b/ARMSX2/memcards/Mcd002.ps2")
        val all = SaveLocator.find("ps2", tmp.root)
        assertEquals(2, all.size)
        assertEquals("b/ARMSX2/memcards", rel(all.first().dir))
    }

    @Test
    fun caseInsensitive_andSkipsHiddenAndAndroidData() {
        file("x/ppsspp/memstick/psp/savedata/A/DATA.BIN") // Windows は大文字・小文字を区別しない
        file("x/.hidden/PSP/SAVEDATA/B/DATA.BIN")
        file("x/Android/data/org.ppsspp.ppsspp/files/PSP/SAVEDATA/C/DATA.BIN")
        val all = SaveLocator.find("psp", File(tmp.root, "x"))
        assertEquals(listOf("x/ppsspp/memstick/psp/savedata"), all.map { rel(it.dir) })
    }

    @Test
    fun nothingFound_andLimits() {
        dir("empty/a/b")
        assertTrue(SaveLocator.find("psp", File(tmp.root, "empty")).isEmpty())
        assertTrue(SaveLocator.find("psp", File(tmp.root, "missing")).isEmpty())
        assertTrue(SaveLocator.find("unknown", tmp.root).isEmpty())
        // 深すぎるところは探さない
        file("deep/1/2/3/4/5/6/7/8/PSP/SAVEDATA/A/DATA.BIN")
        assertTrue(SaveLocator.find("psp", File(tmp.root, "deep"), maxDepth = 4).isEmpty())
        assertTrue(SaveLocator.supports("psp") && SaveLocator.supports("nds") && !SaveLocator.supports("x"))
    }
}
