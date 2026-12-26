package jp.co.soramitsu.common.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import jp.co.soramitsu.common.resources.ResourceManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/** The branded QR code must scan at least as well as a plain one: these tests read the drawn picture back. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QrCodeGeneratorTest {
    private val context = RuntimeEnvironment.getApplication()
    private val resources = mock(ResourceManager::class.java).also { resources ->
        `when`(resources.getColor(anyInt())).thenAnswer { context.getColor(it.getArgument(0)) }
        `when`(resources.getDrawable(anyInt())).thenAnswer { context.getDrawable(it.getArgument(0)) }
    }
    private val generator = QrCodeGenerator(resources)

    @Test
    fun everyPayloadReadsBackAtFullSizeAndFromFarAway() = runBlocking {
        for (payload in PAYLOADS) {
            val image = generator.generateQrBitmap(payload)
            assertEquals(payload, read(image))
            // A phone held away from the screen sees few, soft pixels for each module.
            val modules = QrCodeMatrix.encode(payload).size + 2 * QrCodeGenerator.QUIET_ZONE
            assertEquals("$modules modules at 3 px", payload, read(shrunk(image, modules * 3)))
        }
    }

    /** Reads the middle of every module: only the round clearing under the badge may differ from the plain code. */
    @Test
    fun everyModuleKeepsItsPlaceOutsideTheRoundClearing() = runBlocking {
        for (payload in PAYLOADS) {
            val image = generator.generateQrBitmap(payload)
            val matrix = QrCodeMatrix.encode(payload)
            val quiet = QrCodeGenerator.QUIET_ZONE
            assertEquals(image.width, image.height)
            assertEquals("Every module covers whole pixels", 0, image.width % (matrix.size + 2 * quiet))
            val unit = image.width / (matrix.size + 2 * quiet)
            var cleared = 0
            for (row in -quiet until matrix.size + quiet) {
                for (column in -quiet until matrix.size + quiet) {
                    if (row in 0 until matrix.size && column in 0 until matrix.size && matrix.isCleared(column, row)) {
                        cleared++
                        continue
                    }
                    val (x, y) = middle(column, row, matrix)
                    val pixel = image.getPixel(((x + quiet) * unit).toInt(), ((y + quiet) * unit).toInt())
                    if (matrix.isDark(column, row)) {
                        assertTrue("module $column,$row", Color.luminance(pixel) < 0.2f)
                    } else {
                        assertEquals("module $column,$row", Color.WHITE, pixel)
                    }
                }
            }
            val share = cleared / (matrix.size * matrix.size).toDouble()
            assertTrue("Level M restores about 15 %; the badge must stay far below that: $share", share < 0.06)
        }
    }

    @Test
    fun theClearingIsRoundAndCentred() {
        for (size in 21..97 step 4) {
            val matrix = QrCodeMatrix(size) { _, _ -> true }
            val across = (0 until size).filter { matrix.isCleared(it, size / 2) }
            assertEquals(across, (0 until size).filter { matrix.isCleared(size / 2, it) })
            assertEquals(across.first(), size - 1 - across.last())
            if (across.size >= 7) assertFalse("No square corners", matrix.isCleared(across.first(), across.first()))
        }
    }

    /** The rounded finder eyes cut into their four corner modules, so those are read a quarter module further in. */
    private fun middle(column: Int, row: Int, matrix: QrCodeMatrix): Pair<Float, Float> {
        fun inward(index: Int) = when (index) {
            0, matrix.size - QrCodeGenerator.FINDER_SIZE -> 0.25f
            QrCodeGenerator.FINDER_SIZE - 1, matrix.size - 1 -> -0.25f
            else -> null
        }
        val inside = row in 0 until matrix.size && column in 0 until matrix.size && matrix.isFinder(column, row)
        val right = if (inside) inward(column) else null
        val down = if (inside) inward(row) else null
        return if (right != null && down != null) (column + 0.5f + right) to (row + 0.5f + down) else (column + 0.5f) to (row + 0.5f)
    }

    private fun shrunk(image: Bitmap, side: Int): Bitmap {
        val small = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        // Halving first keeps the average of all pixels, as a lens does.
        var source = image
        while (source.width >= side * 2) source = Bitmap.createScaledBitmap(source, source.width / 2, source.height / 2, true)
        Canvas(small).drawBitmap(source, null, Rect(0, 0, side, side), Paint(Paint.FILTER_BITMAP_FLAG))
        return small
    }

    private fun read(image: Bitmap): String {
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        val source = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(image.width, image.height, pixels)))
        return MultiFormatReader().decode(source, mapOf(DecodeHintType.TRY_HARDER to true)).text
    }

    private companion object {
        const val SORA = "cnVkoGs3rEMqLqY27c2nfVXJRGdzNJk2ns78DcqtppaSRe8qm"
        val PAYLOADS = listOf(
            "1BoatSLRHtKNngkdXEeobR76b53LETtpyT",
            "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
            "0x1234567890abcdef1234567890abcdef12345678",
            "EQDtFpEwcFAEcRe5mLVh2N6C0x-_hJEM7W61_JLnSF74p4q2",
            "substrate:$SORA:0x${"bc".repeat(32)}:fearlessgoogle:0x02000c${"0".repeat(58)}:",
            "substrate:$SORA:0x${"bc".repeat(32)}:財布: savings 🦅:0x02000c${"0".repeat(58)}:123456.789012345678"
        )
    }
}
