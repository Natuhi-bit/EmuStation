package com.emustation.emusync.ui.target

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.emustation.emusync.testing.MonkeyApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** フォルダを選んだら、その中からセーブのフォルダを探して、データフォルダと相対パスを入れる */
@RunWith(AndroidJUnit4::class)
@Config(application = MonkeyApp::class)
class SaveFolderSearchTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val treeRoot = "content://com.android.externalstorage.documents/tree/primary%3A"

    private fun vm(): TargetEditViewModel {
        val app = ApplicationProvider.getApplicationContext<MonkeyApp>()
        return TargetEditViewModel(app, app.container, null)
    }

    private fun waitFor(cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!cond() && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(cond())
    }

    /** メッセージを受け取る（メインスレッドを回しながら待つ。止めると探索の処理が進まない） */
    private fun nextMessage(vm: TargetEditViewModel): com.emustation.emusync.ui.common.UiText {
        var got: com.emustation.emusync.ui.common.UiText? = null
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { got = vm.messages.first() }
        waitFor { got != null }
        return got!!
    }

    @Test
    fun pickStorageRoot_findsPspSaveFolder() {
        val storage = tmp.newFolder("storage")
        File(storage, "PSP/SAVEDATA/ULJM05800").mkdirs()
        File(storage, "PSP/SAVEDATA/ULJM05800/DATA.BIN").writeText("x")
        File(storage, "DCIM/Camera").mkdirs()
        val vm = vm()
        vm.selectPreset("psp")
        vm.onTreePicked(treeRoot, storage.path) // ストレージ全体を選んだ
        waitFor { vm.state.value.form.dataDir == File(storage, "PSP").path }
        assertEquals("SAVEDATA", vm.state.value.form.relSubdir)
        val msg = nextMessage(vm)
        assertTrue(msg.args.single().toString().endsWith("PSP/SAVEDATA"))
    }

    @Test
    fun pick3dsUserFolder_fillsRelativePath() {
        val storage = tmp.newFolder("s")
        val id = "0123456789abcdef0123456789abcdef"
        File(storage, "Azahar/sdmc/Nintendo 3DS/$id/$id/title").mkdirs()
        val vm = vm()
        vm.selectPreset("3ds")
        vm.onTreePicked(treeRoot + "Azahar", storage.path)
        waitFor { vm.state.value.form.relSubdir == "sdmc/Nintendo 3DS/$id/$id" }
        assertEquals(File(storage, "Azahar").path, vm.state.value.form.dataDir)
    }

    @Test
    fun notFound_keepsPickedFolder() {
        val storage = tmp.newFolder("t")
        File(storage, "Other").mkdirs()
        val vm = vm()
        vm.selectPreset("wii")
        vm.onTreePicked(treeRoot + "Other", storage.path)
        val msg = nextMessage(vm)
        assertEquals(com.emustation.emusync.R.string.save_search_none, msg.id)
        assertEquals(File(storage, "Other").path, vm.state.value.form.dataDir)
        assertEquals("Wii/title/00010000", vm.state.value.form.relSubdir) // プリセットのまま
    }
}
