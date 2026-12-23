package io.github.mrans2006.yaad.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SindhiOcrTest {

    private val charset: SindhiOcr.Charset by lazy {
        val f = listOf(
            File("../app/src/main/assets/model/sindhi-charset.txt"),
            File("app/src/main/assets/model/sindhi-charset.txt"),
        ).first { it.exists() }
        SindhiOcr.Charset(f.readLines())
    }

    @Test
    fun charsetLoads() {
        assertEquals(267, charset.chars.size)
        assertTrue(charset.isSindhi('ڪ'))
        assertFalse(charset.isSindhi('A'))
    }

    @Test
    fun hehNormalizationMatchesUpstreamCases() {
        val cases = mapOf(
            "نه" to "نہ", "ته" to "تہ", "به" to "بہ", "نہ" to "نہ",
            "جهنگ" to "جهنگ", "گهر" to "گهر", "سمجه" to "سمجه", "سگه" to "سگه",
            "واه" to "واھ", "واھ" to "واھ", "شاه" to "شاھ", "ھٿ" to "ھٿ",
            "سھڻو" to "سھڻو", "ڪجھه" to "ڪجهہ", "ڪجهہ" to "ڪجهہ",
            "ھميشه" to "ھميشہ", "ڳاله" to "ڳالہ",
        )
        for ((src, want) in cases) assertEquals(want, SindhiOcr.normalizeHeh(src))
    }

    @Test
    fun greedyDecodeDropsBlanksAndRepeats() {
        // frames argmax: 5,5,0,5,7,7 -> ids 5,5,7 (blank separates the repeat)
        fun frame(best: Int) = FloatArray(267) { if (it == best) 1f else 0f }
        val text = SindhiOcr.greedy(arrayOf(frame(5), frame(5), frame(0), frame(5), frame(7), frame(7)), charset)
        assertEquals(charset.decode(listOf(5, 5, 7)), text)
    }

    @Test
    fun visualToLogicalRoundTrips() {
        val lines = listOf(
            "سنڌي ٻولي اسان جي سڃاڻپ آهي",
            "اڄ اسڪول ۾ امتحان آهي، تياري ڪريو",
            "منهنجو نالو علي نواز آهي",
            "ڳوٺ ۾ لائبريري کولڻ جو منصوبو",
        )
        for (line in lines) {
            assertEquals(line, SindhiOcr.toLogical(SindhiOcr.visualOf(line), charset))
        }
    }

    @Test
    fun joinRowPiecesJoinsShortPieceOnly() {
        val a = SindhiOcr.LineBox(0, 0, 500, 40, 40f)
        val sliver = SindhiOcr.LineBox(520, 2, 560, 38, 36f) // short, small gap -> join
        val farColumn = SindhiOcr.LineBox(700, 0, 1200, 40, 40f) // long, real gap -> keep
        val joined = SindhiOcr.joinRowPieces(listOf(a, sliver, farColumn))
        assertEquals(2, joined.size)
        assertTrue(joined.any { it.x0 == 0 && it.x1 == 560 })
    }

    @Test
    fun routingAndMerge() {
        assertTrue(SindhiOcr.shouldRunSindhi(emptyList(), alwaysCheck = false))
        assertTrue(SindhiOcr.shouldRunSindhi(listOf(OcrLine("Hello world this is English text")), alwaysCheck = true))
        assertFalse(SindhiOcr.shouldRunSindhi(listOf(OcrLine("Hello world this is English text")), alwaysCheck = false))

        val ml = listOf(OcrLine("Hello", 40f, 0f, 0))
        val sd = listOf(OcrLine("Hello", 40f, 2f), OcrLine("سنڌي", 40f, 100f))
        val merged = SindhiOcr.mergeLines(ml, sd)
        assertEquals(listOf("Hello", "سنڌي"), merged.map { it.text })
    }
}
