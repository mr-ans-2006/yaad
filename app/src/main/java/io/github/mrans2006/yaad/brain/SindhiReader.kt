package io.github.mrans2006.yaad.brain

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import io.github.mrans2006.yaad.core.OcrLine
import io.github.mrans2006.yaad.core.SindhiOcr
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reads Sindhi/Urdu text with the Hello Sindh Sindhi-OCR models (MIT license),
 * exported to int8 ONNX and bundled in assets. Two small models:
 *   sindhi-linedet-int8.onnx  finds the text lines on the screenshot
 *   sindhi-reader-int8.onnx   reads one line at a time (32 px tall)
 * Everything runs on the phone with the ONNX Runtime Yaad already ships.
 * Ported from github.com/Hellosindh/sindhi-ocr (linedet/detect.py, ocr_page.py).
 */
class SindhiReader(private val context: Context) {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var detector: OrtSession? = null
    private var reader: OrtSession? = null
    private var charset: SindhiOcr.Charset? = null

    @Synchronized
    private fun load() {
        if (detector != null) return
        fun session(asset: String): OrtSession {
            val bytes = context.assets.open(asset).use { it.readBytes() }
            return OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(4)
                env.createSession(bytes, opts)
            }
        }
        detector = session("model/sindhi-linedet-int8.onnx")
        reader = session("model/sindhi-reader-int8.onnx")
        charset = SindhiOcr.Charset(
            context.assets.open("model/sindhi-charset.txt").bufferedReader().readLines(),
        )
    }

    /** Sindhi/Urdu lines in [bitmap], top to bottom. Must NOT be called on the UI thread. */
    @Synchronized
    fun read(bitmap: Bitmap): List<OcrLine> {
        load()
        val gray = toGray(bitmap)
        val boxes = SindhiOcr.joinRowPieces(detect(gray, bitmap.width, bitmap.height))
            .sortedBy { it.y0 }
        val cs = charset!!
        return boxes.mapNotNull { box ->
            val text = SindhiOcr.normalizeHeh(SindhiOcr.toLogical(readLine(gray, bitmap.width, bitmap.height, box), cs))
            if (text.isBlank()) null
            else OcrLine(text, (box.y1 - box.y0).toFloat(), box.y0.toFloat(), -1)
        }
    }

    /** Grayscale pixels, inverted when the screenshot is dark-mode (dark background). */
    private fun toGray(bitmap: Bitmap): FloatArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val gray = FloatArray(w * h)
        val samples = mutableListOf<Float>()
        for (i in pixels.indices) {
            val p = pixels[i]
            val g = 0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)
            gray[i] = g
            if (i % 997 == 0) samples.add(g)
        }
        samples.sort()
        if (samples.isNotEmpty() && samples[samples.size / 2] < 110f) {
            for (i in gray.indices) gray[i] = 255f - gray[i]
        }
        return gray
    }

    /** Bilinear resize of a gray image. */
    private fun resize(gray: FloatArray, w: Int, h: Int, nw: Int, nh: Int): FloatArray {
        if (nw == w && nh == h) return gray
        val out = FloatArray(nw * nh)
        val xScale = w.toFloat() / nw
        val yScale = h.toFloat() / nh
        for (y in 0 until nh) {
            val srcY = (y + 0.5f) * yScale - 0.5f
            val y0 = srcY.toInt().coerceIn(0, h - 1)
            val y1 = min(y0 + 1, h - 1)
            val fy = (srcY - y0).coerceIn(0f, 1f)
            for (x in 0 until nw) {
                val srcX = (x + 0.5f) * xScale - 0.5f
                val x0 = srcX.toInt().coerceIn(0, w - 1)
                val x1 = min(x0 + 1, w - 1)
                val fx = (srcX - x0).coerceIn(0f, 1f)
                val top = gray[y0 * w + x0] * (1 - fx) + gray[y0 * w + x1] * fx
                val bottom = gray[y1 * w + x0] * (1 - fx) + gray[y1 * w + x1] * fx
                out[y * nw + x] = top * (1 - fy) + bottom * fy
            }
        }
        return out
    }

    /** Find line boxes with the detector (long side read at 1600 px, like upstream). */
    private fun detect(gray: FloatArray, w: Int, h: Int): List<SindhiOcr.LineBox> {
        var side = 1600
        var lines = linesAt(gray, w, h, side)
        if (lines.isNotEmpty()) {
            val scale = side.toFloat() / max(w, h)
            val typical = lines.map { it.height }.sorted()[lines.size / 2] * scale
            if (typical < 13f && side < 3200) {
                side = min(3200, (side * 13f * 1.6f / max(typical, 1f)).toInt())
                lines = linesAt(gray, w, h, side)
            }
        }
        return lines
    }

    private fun linesAt(gray: FloatArray, w: Int, h: Int, side: Int): List<SindhiOcr.LineBox> {
        val scale = side.toFloat() / max(w, h)
        val sw = max(1, (w * scale).roundToInt())
        val sh = max(1, (h * scale).roundToInt())
        val small = resize(gray, w, h, sw, sh)
        val pw = ceil(sw / 64.0).toInt() * 64
        val ph = ceil(sh / 64.0).toInt() * 64
        val padded = FloatArray(pw * ph) { 255f }
        for (y in 0 until sh) System.arraycopy(small, y * sw, padded, y * pw, sw)

        val tensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(padded), longArrayOf(1, 1, ph.toLong(), pw.toLong()),
        )
        val maps: Array<Array<Array<FloatArray>>> = try {
            detector!!.run(mapOf("gray" to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                result[0].value as Array<Array<Array<FloatArray>>>
            }
        } finally {
            tensor.close()
        }
        // maps[0]: [7][ph/2][pw/2] = core prob, log height, 5 type probs
        val core = maps[0][0]
        val logH = maps[0][1]
        val mh = min(core.size, (sh + 1) / 2)
        val mw = min(core[0].size, (sw + 1) / 2)

        // Connected components of core > 0.5 (8-connectivity), like cv2 in upstream.
        val label = IntArray(mw * mh)
        val lines = mutableListOf<SindhiOcr.LineBox>()
        val stack = ArrayDeque<Int>()
        for (start in 0 until mw * mh) {
            if (label[start] != 0 || core[start / mw][start % mw] <= 0.5f) continue
            val pts = mutableListOf<Int>()
            stack.add(start)
            label[start] = 1
            while (stack.isNotEmpty()) {
                val cur = stack.removeLast()
                pts.add(cur)
                val cx = cur % mw
                val cy = cur / mw
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = cx + dx
                    val ny = cy + dy
                    if (nx in 0 until mw && ny in 0 until mh) {
                        val n = ny * mw + nx
                        if (label[n] == 0 && core[ny][nx] > 0.5f) {
                            label[n] = 1
                            stack.add(n)
                        }
                    }
                }
            }
            if (pts.size < 3) continue
            val heights = pts.map { logH[it / mw][it % mw] }.sorted()
            val height = exp(heights[heights.size / 2].toDouble()).toFloat() // detector pixels
            var fxMin = Float.MAX_VALUE
            var fxMax = -Float.MAX_VALUE
            var wSum = 0f
            var fySum = 0f
            for (p in pts) {
                val fx = (p % mw) * 2f + 1f
                val fy = (p / mw) * 2f + 1f
                val weight = core[p / mw][p % mw]
                if (fx < fxMin) fxMin = fx
                if (fx > fxMax) fxMax = fx
                wSum += weight
                fySum += weight * fy
            }
            val reach = 0.25f * height + 2f
            val cy = fySum / max(wSum, 1e-6f)
            lines.add(
                SindhiOcr.LineBox(
                    x0 = max(0, ((fxMin - reach) / scale).toInt()),
                    y0 = max(0, ((cy - height / 2) / scale).toInt()),
                    x1 = min(w, ceil((fxMax + reach) / scale).toInt()),
                    y1 = min(h, ceil((cy + height / 2) / scale).toInt()),
                    height = height / scale,
                    score = wSum / pts.size,
                ),
            )
        }
        return lines
    }

    /** Read one line crop with the reader model. Returns visual-order text. */
    private fun readLine(gray: FloatArray, w: Int, h: Int, box: SindhiOcr.LineBox): String {
        val gy = max(2, (box.height * 0.12f).toInt())
        val gx = max(2, (box.height * 0.3f).toInt())
        val x0 = max(0, box.x0 - gx)
        val x1 = min(w, box.x1 + gx)
        val y0 = max(0, box.y0 - gy)
        val y1 = min(h, box.y1 + gy)
        if (x1 <= x0 + 2 || y1 <= y0 + 2) return ""
        // Crop with an 8 px white border (keeps dots and vowel marks near the edge).
        val cw = (x1 - x0) + 16
        val ch = (y1 - y0) + 16
        var crop = FloatArray(cw * ch) { 255f }
        for (y in y0 until y1) {
            System.arraycopy(gray, y * w + x0, crop, (y - y0 + 8) * cw + 8, x1 - x0)
        }
        var cropW = cw
        var cropH = ch
        if (cropH < 48) {
            val s = 48f / cropH
            val nw = max(8, (cropW * s).roundToInt())
            crop = resize(crop, cropW, cropH, nw, 48)
            cropW = nw
            cropH = 48
        }
        val readerH = 32
        val nw = (max(8, (cropW * readerH.toFloat() / cropH).roundToInt()) + 3) / 4 * 4
        val small = resize(crop, cropW, cropH, nw, readerH)
        val input = FloatArray(small.size) { 1f - small[it] / 255f } // ink is high
        val tensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(input), longArrayOf(1, 1, readerH.toLong(), nw.toLong()),
        )
        val logProbs: Array<Array<FloatArray>> = try {
            reader!!.run(mapOf("image" to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                (result[0].value as Array<Array<FloatArray>>)
            }
        } finally {
            tensor.close()
        }
        return SindhiOcr.greedy(logProbs[0], charset!!)
    }
}
