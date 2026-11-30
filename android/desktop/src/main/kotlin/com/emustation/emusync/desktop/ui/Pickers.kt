package com.emustation.emusync.desktop.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.emustation.emusync.desktop.platform.isWindows
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.net.URI
import javax.swing.JFileChooser
import kotlin.math.roundToInt

/** ファイル・フォルダを選ぶ画面と、エクスプローラー・ブラウザーで開く操作 */
interface Picker {
    fun file(title: String, extensions: Set<String>?): File?
    fun folder(title: String, start: String?): File?
    fun open(dir: File)
    fun browse(url: String)
}

/** 画面から使う入口。テスト（モンキーテストなど）では [impl] を差し替える（本物はモーダルで止まるため） */
object Pickers : Picker {
    @Volatile
    var impl: Picker = SystemPicker

    override fun file(title: String, extensions: Set<String>?): File? = impl.file(title, extensions)
    override fun folder(title: String, start: String?): File? = impl.folder(title, start)
    override fun open(dir: File) = impl.open(dir)
    override fun browse(url: String) = impl.browse(url)
}

/** Windows の標準の画面 */
object SystemPicker : Picker {
    override fun file(title: String, extensions: Set<String>?): File? {
        val d = FileDialog(null as Frame?, title, FileDialog.LOAD)
        if (extensions != null) {
            // Windows の FileDialog は FilenameFilter が効かないので、ファイル名の欄にパターンを入れる
            if (isWindows) d.file = extensions.joinToString(";") { "*.$it" }
            else d.setFilenameFilter { _, name -> name.substringAfterLast('.').lowercase() in extensions }
        }
        d.isVisible = true
        return d.file?.let { File(d.directory, it) }
    }

    override fun folder(title: String, start: String?): File? {
        val c = JFileChooser(start?.let { File(it) }).apply {
            dialogTitle = title
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        }
        return if (c.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) c.selectedFile else null
    }

    override fun open(dir: File) {
        runCatching { Desktop.getDesktop().open(dir) }
    }

    override fun browse(url: String) {
        runCatching { Desktop.getDesktop().browse(URI(url)) }
    }
}

/** カバー画像を読む（読めなければ null）。同じパスは使い回す */
object Covers {
    /**
     * 画面に出す大きさ（一番大きくて 88dp）に縮めて持つ。元の画像（1000×1400 などで 1 枚 5MB 以上）のままだと、
     * ゲームの数だけメモリを使うため。200〜300% の表示倍率でもぼやけない大きさ
     */
    const val MAX_SIDE = 256

    /** 持っておく枚数（古く使ったものから捨てる）。256px なら 1 枚 200KB ほど */
    private const val MAX_ENTRIES = 300

    private val cache = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>) = size > MAX_ENTRIES
    }

    fun load(path: String?): ImageBitmap? {
        if (path.isNullOrBlank()) return null
        val f = File(path)
        // 同じパスに描き直したとき（カバーの差し替え）に古い画像を出さないよう、更新時刻も見る
        val key = path + "|" + f.lastModified()
        synchronized(cache) { cache[key]?.let { return it } }
        val img = runCatching { decode(f.readBytes()) }.getOrNull() ?: return null
        synchronized(cache) {
            cache.keys.removeAll { it.substringBeforeLast('|') == path }
            cache[key] = img
        }
        return img
    }

    /** 読んで、大きければ縮める（縦横の比は保つ） */
    fun decode(bytes: ByteArray, maxSide: Int = MAX_SIDE): ImageBitmap {
        // toComposeImageBitmap は画素を写し取るので、元の画像はすぐ閉じてよい（GC を待たずにネイティブのメモリを返す）
        return Image.makeFromEncoded(bytes).use { src ->
            if (maxOf(src.width, src.height) <= maxSide) src.toComposeImageBitmap()
            else downscale(src, maxSide).use { it.toComposeImageBitmap() }
        }
    }

    private fun downscale(src: Image, maxSide: Int): Image {
        val scale = maxSide.toFloat() / maxOf(src.width, src.height)
        val w = (src.width * scale).roundToInt().coerceAtLeast(1)
        val h = (src.height * scale).roundToInt().coerceAtLeast(1)
        return Surface.makeRasterN32Premul(w, h).use { s ->
            s.canvas.drawImageRect(src, Rect.makeWH(src.width.toFloat(), src.height.toFloat()), Rect.makeWH(w.toFloat(), h.toFloat()), SamplingMode.CATMULL_ROM, null, true)
            s.makeImageSnapshot()
        }
    }
}
