package jp.co.soramitsu.common.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.resources.ResourceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Draws the wallet's QR codes as on iPhone: dark modules joined into round shapes on a white field, lit from the
 * brand badge in the middle. Scanners read the centre of each module and the contrast to the field, so every module
 * keeps its place and size, every colour is far darker than the field, and the quiet zone is part of the image.
 */
class QrCodeGenerator(private val resourceManager: ResourceManager) {

    suspend fun generateQrBitmap(input: String): Bitmap = withContext(Dispatchers.Default) {
        val matrix = QrCodeMatrix.encode(input)
        val modules = matrix.size + 2 * QUIET_ZONE
        // Whole pixels per module keep every straight edge sharp.
        val unit = (IMAGE_SIZE / modules.toFloat()).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(unit * modules, unit * modules, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(resourceManager.getColor(R.color.fw_qr_field))

        // One unit is one module, with the origin at the code's top left corner.
        canvas.save()
        canvas.scale(unit.toFloat(), unit.toFloat())
        canvas.translate(QUIET_ZONE.toFloat(), QUIET_ZONE.toFloat())
        canvas.drawPath(matrix.toPath(), glow(matrix.size / 2f))
        canvas.restore()

        val diameter = (matrix.size * unit * BADGE_DIAMETER).roundToInt()
        val start = (bitmap.width - diameter) / 2
        resourceManager.getDrawable(R.drawable.fw_brand_badge_small).apply {
            setBounds(start, start, start + diameter, start + diameter)
            draw(canvas)
        }
        bitmap
    }

    /** The badge's own light on the code: pink next to it, through its plum, to ink at the corners. */
    private fun glow(center: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            center,
            center,
            center * sqrt(2f),
            intArrayOf(
                resourceManager.getColor(R.color.fw_fill_top),
                resourceManager.getColor(R.color.fw_brand_end),
                resourceManager.getColor(R.color.fw_brand_ink)
            ),
            floatArrayOf(0.32f, 0.66f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    /** All dark shapes as one path, so that touching modules join without a seam. */
    private fun QrCodeMatrix.toPath() = Path().apply {
        fillType = Path.FillType.EVEN_ODD
        for (row in 0 until size) {
            for (column in 0 until size) {
                if (!isDrawn(column, row)) continue
                val above = isDrawn(column, row - 1)
                val below = isDrawn(column, row + 1)
                val left = isDrawn(column - 1, row)
                val right = isDrawn(column + 1, row)
                // A corner is round wherever neither of its sides touches another module.
                addSquare(column.toFloat(), row.toFloat(), 1f, above || left, above || right, below || right, below || left)
            }
        }
        val far = (size - FINDER_SIZE).toFloat()
        for ((x, y) in listOf(0f to 0f, far to 0f, 0f to far)) {
            FINDER_RADII.forEachIndexed { inset, radius ->
                val side = (FINDER_SIZE - 2 * inset).toFloat()
                addRoundRect(RectF(x + inset, y + inset, x + inset + side, y + inset + side), radius, radius, Path.Direction.CW)
            }
        }
    }

    private fun Path.addSquare(x: Float, y: Float, side: Float, vararg joinedCorners: Boolean) {
        val radii = FloatArray(2 * joinedCorners.size) { if (joinedCorners[it / 2]) 0f else MODULE_RADIUS }
        addRoundRect(RectF(x, y, x + side, y + side), radii, Path.Direction.CW)
    }

    companion object {
        /** Light modules around the code, the width the QR standard asks for. */
        internal const val QUIET_ZONE = 4

        /** The badge's diameter as a part of the code's side. */
        internal const val BADGE_DIAMETER = 0.18f

        /** White between the badge and the nearest module, in modules. */
        internal const val BADGE_GAP = 0.6f

        internal const val FINDER_SIZE = 7

        private const val IMAGE_SIZE = 1024

        /** A free corner of a module. Half a module would make full circles, which lose more ink and scan worse. */
        private const val MODULE_RADIUS = 0.35f

        /** The corner eyes from the outside in, each shape one module inside the last: ring, hole, pupil. */
        private val FINDER_RADII = floatArrayOf(2f, 1.2f, 0.9f)
    }
}

/** The dark and light modules of one QR code, without a quiet zone. */
internal class QrCodeMatrix(val size: Int, private val dark: (column: Int, row: Int) -> Boolean) {

    /** Outside the code everything is light, as in the quiet zone. */
    fun isDark(column: Int, row: Int) = column in 0 until size && row in 0 until size && dark(column, row)

    /** The three 7×7 corner squares that scanners look for first. */
    fun isFinder(column: Int, row: Int): Boolean {
        val nearLeft = column < QrCodeGenerator.FINDER_SIZE
        val nearTop = row < QrCodeGenerator.FINDER_SIZE
        val far = size - QrCodeGenerator.FINDER_SIZE
        return (nearLeft && nearTop) || (nearLeft && row >= far) || (nearTop && column >= far)
    }

    /** True for modules left out so that the badge has a round clearing of its own. */
    fun isCleared(column: Int, row: Int): Boolean {
        val middle = size / 2f
        val radius = size * QrCodeGenerator.BADGE_DIAMETER / 2 + QrCodeGenerator.BADGE_GAP
        // The nearest point of the module's square, so that no module reaches into the clearing.
        val across = middle.coerceIn(column.toFloat(), column + 1f) - middle
        val down = middle.coerceIn(row.toFloat(), row + 1f) - middle
        return across * across + down * down < radius * radius
    }

    /** The modules drawn one by one; the finders have shapes of their own. */
    fun isDrawn(column: Int, row: Int) = isDark(column, row) && !isFinder(column, row) && !isCleared(column, row)

    companion object {
        /**
         * Level M restores about 15 % of the code and the badge takes about 5 %. Its modules are larger than those of
         * the higher levels, so the long SORA codes read from further away.
         */
        fun encode(input: String): QrCodeMatrix {
            val hints = mapOf(EncodeHintType.CHARACTER_SET to "UTF-8")
            val matrix = Encoder.encode(input, ErrorCorrectionLevel.M, hints).matrix
            return QrCodeMatrix(matrix.width) { column, row -> matrix.get(column, row).toInt() == 1 }
        }
    }
}
