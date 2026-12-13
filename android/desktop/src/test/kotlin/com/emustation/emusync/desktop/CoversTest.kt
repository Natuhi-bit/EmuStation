package com.emustation.emusync.desktop

import com.emustation.emusync.desktop.ui.Covers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

/** カバーは画面に出す大きさに縮めて持つ（元の大きさのままだと 1 枚 5MB 以上になる） */
class CoversTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun png(w: Int, h: Int): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = java.awt.Color.RED
        g.fillRect(0, 0, w / 2, h)
        g.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    @Test
    fun largeCover_isDownscaled_keepingAspect() {
        val tall = Covers.decode(png(1000, 1400))
        assertEquals(Covers.MAX_SIDE, tall.height)
        assertEquals(183, tall.width) // 1000 × 256 / 1400
        val wide = Covers.decode(png(640, 360))
        assertEquals(Covers.MAX_SIDE, wide.width)
        assertEquals(144, wide.height)
    }

    @Test
    fun smallImage_isKeptAsIs() {
        val icon = Covers.decode(png(144, 80)) // PSP の ICON0.PNG
        assertEquals(144, icon.width)
        assertEquals(80, icon.height)
    }

    @Test
    fun load_cachesByPath_andReloadsWhenFileChanges() {
        val f = File(tmp.root, "c.png").apply { writeBytes(png(600, 900)) }
        val a = Covers.load(f.path)!!
        assertSame(a, Covers.load(f.path))
        // 同じパスに描き直したら、新しい画像を読む
        f.writeBytes(png(300, 300))
        f.setLastModified(f.lastModified() + 5_000)
        val b = Covers.load(f.path)!!
        assertNotSame(a, b)
        assertEquals(256, b.width)
        assertNull(Covers.load(File(tmp.root, "missing.png").path))
        assertNull(Covers.load(null))
    }
}
