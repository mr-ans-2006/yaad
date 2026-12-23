package io.github.mrans2006.yaad.core

/**
 * Pure logic for the Sindhi/Urdu OCR models by Hello Sindh (MIT license):
 * character set, CTC greedy decode, visual->logical order, heh normalization,
 * joining line pieces, and merging with ML Kit lines. The models themselves
 * run in the app module (SindhiReader); everything here is unit-testable.
 * Ported from github.com/Hellosindh/sindhi-ocr (model/decode.py, model/order.py,
 * model/heh_normalize.py, linedet/detect.py join_row_pieces).
 */
object SindhiOcr {

    /** Index 0 is the CTC blank. [groups] tells which script each character is. */
    class Charset(lines: List<String>) {
        val chars: List<Char>
        private val groups: Map<Char, String>

        init {
            val cs = mutableListOf('\u0000')
            val gs = mutableMapOf<Char, String>()
            for (line in lines) {
                if (line.isBlank() || line.startsWith("#") || line.startsWith("index\t")) continue
                val parts = line.split("\t")
                val index = parts[0].toInt()
                val char = parts[3].substring(2).toInt(16).toChar()
                require(index == cs.size) { "charset index $index out of order" }
                cs.add(char)
                gs[char] = parts[1]
            }
            chars = cs
            groups = gs
        }

        fun isSindhi(char: Char): Boolean = groups[char] in setOf("sindhi", "urdu", "diacritic")
        fun decode(ids: List<Int>): String = ids.filter { it != 0 }.map { chars[it] }.joinToString("")
    }

    /** CTC greedy decode: argmax per frame, drop blanks and repeats. [logProbs] is [time][classes]. */
    fun greedy(logProbs: Array<FloatArray>, charset: Charset): String {
        val ids = mutableListOf<Int>()
        var previous = 0
        for (frame in logProbs) {
            var best = 0
            for (i in frame.indices) if (frame[i] > frame[best]) best = i
            if (best != 0 && best != previous) ids.add(best)
            previous = best
        }
        return charset.decode(ids)
    }

    // ---- visual (drawing) order -> logical (typing) order, port of model/order.py ----

    private fun bidi(char: Char): Byte = Character.getDirectionality(char)

    private fun hasSindhi(text: String, charset: Charset) = text.any { charset.isSindhi(it) }
    private fun hasLtr(text: String) = text.any {
        bidi(it) == Character.DIRECTIONALITY_LEFT_TO_RIGHT ||
            bidi(it) == Character.DIRECTIONALITY_EUROPEAN_NUMBER ||
            bidi(it) == Character.DIRECTIONALITY_ARABIC_NUMBER
    }

    private val mirrored = mapOf(
        '(' to ')', ')' to '(', '[' to ']', ']' to '[', '{' to '}', '}' to '{',
        '<' to '>', '>' to '<', '«' to '»', '»' to '«',
    )

    private fun reverseDigitGroups(island: String): String {
        val out = StringBuilder()
        val group = StringBuilder()
        fun flush() { if (group.isNotEmpty()) { out.append(group.reversed()); group.clear() } }
        for (char in island) {
            val k = bidi(char)
            if (k == Character.DIRECTIONALITY_EUROPEAN_NUMBER || k == Character.DIRECTIONALITY_ARABIC_NUMBER) {
                group.append(char)
            } else { flush(); out.append(char) }
        }
        flush()
        return out.toString()
    }

    private fun restoreIsland(island: String, arabicBefore: Boolean): String {
        val hasLetter = island.any { bidi(it) == Character.DIRECTIONALITY_LEFT_TO_RIGHT }
        return if (hasLetter || !arabicBefore) island.reversed() else reverseDigitGroups(island)
    }

    private fun islandContinues(chars: List<Char>, index: Int): Int? {
        var look = index
        while (look < chars.size && bidi(chars[look]) == Character.DIRECTIONALITY_WHITESPACE) look++
        if (look < chars.size) {
            val k = bidi(chars[look])
            if (k == Character.DIRECTIONALITY_LEFT_TO_RIGHT ||
                k == Character.DIRECTIONALITY_EUROPEAN_NUMBER ||
                k == Character.DIRECTIONALITY_ARABIC_NUMBER
            ) return look
        }
        return null
    }

    private fun invertRtl(visual: String): String {
        val chars = visual.reversed().toList()
        val out = StringBuilder()
        var index = 0
        var seenArabic = false
        while (index < chars.size) {
            val kind = bidi(chars[index])
            if (kind == Character.DIRECTIONALITY_LEFT_TO_RIGHT ||
                kind == Character.DIRECTIONALITY_EUROPEAN_NUMBER ||
                kind == Character.DIRECTIONALITY_ARABIC_NUMBER
            ) {
                var end = index + 1
                while (end < chars.size) {
                    val nk = bidi(chars[end])
                    if (nk == Character.DIRECTIONALITY_LEFT_TO_RIGHT ||
                        nk == Character.DIRECTIONALITY_EUROPEAN_NUMBER ||
                        nk == Character.DIRECTIONALITY_ARABIC_NUMBER ||
                        nk == Character.DIRECTIONALITY_NONSPACING_MARK
                    ) { end++; continue }
                    if ((nk == Character.DIRECTIONALITY_EUROPEAN_NUMBER_SEPARATOR ||
                            nk == Character.DIRECTIONALITY_COMMON_NUMBER_SEPARATOR) &&
                        end + 1 < chars.size &&
                        bidi(chars[end + 1]) in listOf(
                            Character.DIRECTIONALITY_LEFT_TO_RIGHT,
                            Character.DIRECTIONALITY_EUROPEAN_NUMBER,
                            Character.DIRECTIONALITY_ARABIC_NUMBER,
                            Character.DIRECTIONALITY_EUROPEAN_NUMBER_SEPARATOR,
                            Character.DIRECTIONALITY_COMMON_NUMBER_SEPARATOR,
                        )
                    ) { end++; continue }
                    val continued = islandContinues(chars, end) ?: break
                    end = continued
                }
                out.append(restoreIsland(chars.subList(index, end).joinToString(""), seenArabic))
                index = end
                continue
            }
            if (kind == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
                kind == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
            ) seenArabic = true
            out.append(mirrored[chars[index]] ?: chars[index])
            index++
        }
        return out.toString()
    }

    private fun invertLtr(visual: String): String {
        val chars = visual.toList()
        val pieces = mutableListOf<String>()
        var span = mutableListOf<Char>()
        var index = 0
        fun flushSpan() {
            if (span.isNotEmpty()) { pieces.add(invertRtl(span.joinToString(""))); span = mutableListOf() }
        }
        while (index < chars.size) {
            val kind = bidi(chars[index])
            if (kind == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
                kind == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC ||
                (kind == Character.DIRECTIONALITY_NONSPACING_MARK && span.isNotEmpty())
            ) { span.add(chars[index]); index++; continue }
            if (span.isNotEmpty() &&
                kind in listOf(
                    Character.DIRECTIONALITY_WHITESPACE,
                    Character.DIRECTIONALITY_COMMON_NUMBER_SEPARATOR,
                    Character.DIRECTIONALITY_OTHER_NEUTRALS,
                ) && chars[index] !in mirrored
            ) {
                var look = index
                while (look < chars.size &&
                    bidi(chars[look]) in listOf(
                        Character.DIRECTIONALITY_WHITESPACE,
                        Character.DIRECTIONALITY_COMMON_NUMBER_SEPARATOR,
                        Character.DIRECTIONALITY_OTHER_NEUTRALS,
                    ) && chars[look] !in mirrored
                ) look++
                if (look < chars.size &&
                    bidi(chars[look]) in listOf(
                        Character.DIRECTIONALITY_RIGHT_TO_LEFT,
                        Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
                    )
                ) {
                    span.addAll(chars.subList(index, look)); index = look; continue
                }
            }
            flushSpan()
            pieces.add(chars[index].toString())
            index++
        }
        flushSpan()
        return pieces.joinToString("")
    }

    /** Typing order for a string the model read left to right. */
    fun toLogical(text: String, charset: Charset): String {
        if (text.isEmpty() || !hasSindhi(text, charset)) return text
        if (!hasLtr(text)) return invertRtl(text)
        val rtl = invertRtl(text)
        // Keep the RTL reading only if it is a real preimage of this drawing:
        // re-rendering it must give the visual text back. java.text.Bidi does the reorder.
        return if (visualOf(rtl) == text) rtl else invertLtr(text)
    }

    /** Display order of logical text (what the screen draws), via java.text.Bidi. */
    fun visualOf(logical: String): String {
        val bidi = java.text.Bidi(logical, java.text.Bidi.DIRECTION_DEFAULT_RIGHT_TO_LEFT)
        if (!bidi.isMixed && bidi.baseIsLeftToRight()) return logical
        val levels = ByteArray(logical.length) { bidi.getLevelAt(it).toByte() }
        val order = Array<Any>(logical.length) { it }
        java.text.Bidi.reorderVisually(levels, 0, order, 0, order.size)
        return order.map { logical[it as Int] }.joinToString("")
    }

    // ---- heh normalization, port of model/heh_normalize.py ----

    private const val HEH = 'ه'          // U+0647
    private const val DOACHASHMEE = 'ھ' // U+06BE
    private const val GOAL = 'ہ'         // U+06C1
    private val hehForms = setOf(HEH, DOACHASHMEE, GOAL)
    private val jeemGaf = setOf('ج', 'گ')
    private val alifFamily = setOf('ا', 'آ', 'أ', 'إ', 'ٱ')

    private fun isMark(char: Char) = Character.getType(char).toByte() in listOf(
        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK,
    )

    private fun isLetter(char: Char): Boolean {
        if (char in hehForms) return true
        if (Character.getType(char).toByte() != Character.OTHER_LETTER) return false
        val code = char.code
        return code in 0x0600..0x06FF || code in 0x0750..0x077F || code in 0x08A0..0x08FF ||
            code in 0xFB50..0xFDFF || code in 0xFE70..0xFEFF
    }

    private fun prevLetter(chars: List<Char>, index: Int): Char? {
        for (pos in index - 1 downTo 0) {
            if (isMark(chars[pos])) continue
            return if (isLetter(chars[pos])) chars[pos] else null
        }
        return null
    }

    private fun isWordFinalHeh(chars: List<Char>, index: Int): Boolean {
        for (pos in index + 1 until chars.size) {
            if (isMark(chars[pos])) continue
            return !isLetter(chars[pos])
        }
        return true
    }

    private fun normalizeHehWord(word: String): String {
        if (word.none { it in hehForms }) return word
        val chars = word.toList()
        return chars.mapIndexed { index, char ->
            if (char !in hehForms) char else {
                val prev = prevLetter(chars, index)
                val final = isWordFinalHeh(chars, index)
                when {
                    prev in jeemGaf -> HEH
                    final && prev in alifFamily -> DOACHASHMEE
                    final -> GOAL
                    else -> DOACHASHMEE
                }
            }
        }.joinToString("")
    }

    fun normalizeHeh(text: String): String {
        if (text.none { it in hehForms }) return text
        return text.split(Regex("(?<=\\s)|(?=\\s)")).joinToString("") {
            if (it.isBlank()) it else normalizeHehWord(it)
        }
    }

    // ---- line boxes: join pieces of one row (port of linedet join_row_pieces) ----

    data class LineBox(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val height: Float, val score: Float = 1f)

    fun joinRowPieces(lines: List<LineBox>): List<LineBox> {
        if (lines.size < 2) return lines
        val parent = IntArray(lines.size) { it }
        fun find(i: Int): Int {
            var r = i
            while (parent[r] != r) r = parent[r]
            var c = i
            while (parent[c] != r) { val n = parent[c]; parent[c] = r; c = n }
            return r
        }
        val order = lines.indices.sortedBy { lines[it].y0 }
        for (aPos in order.indices) {
            val a = lines[order[aPos]]
            for (bPos in aPos + 1 until order.size) {
                val b = lines[order[bPos]]
                if (b.y0 >= a.y1) break
                val shared = minOf(a.y1, b.y1) - maxOf(a.y0, b.y0)
                val height = minOf(a.y1 - a.y0, b.y1 - b.y0)
                if (shared < 0.5 * height) continue
                val gap = maxOf(b.x0, a.x0) - minOf(b.x1, a.x1)
                val lineH = minOf(a.height, b.height)
                val short = minOf(a.x1 - a.x0, b.x1 - b.x0) < 4.0 * lineH
                if (gap <= 0 || (short && gap < 2.0 * lineH)) parent[find(order[aPos])] = find(order[bPos])
            }
        }
        return lines.indices.groupBy { find(it) }.values.map { members ->
            if (members.size == 1) lines[members[0]] else LineBox(
                x0 = members.minOf { lines[it].x0 },
                y0 = members.minOf { lines[it].y0 },
                x1 = members.maxOf { lines[it].x1 },
                y1 = members.maxOf { lines[it].y1 },
                height = members.maxOf { lines[it].height },
                score = members.map { lines[it].score }.average().toFloat(),
            )
        }
    }

    // ---- routing + merge with ML Kit lines ----

    /** Run the Sindhi pipeline when ML Kit found little text, or always when the user asked. */
    fun shouldRunSindhi(mlKitLines: List<OcrLine>, alwaysCheck: Boolean): Boolean {
        if (alwaysCheck) return true
        val chars = mlKitLines.sumOf { it.text.count { c -> !c.isWhitespace() } }
        return chars < 20
    }

    /**
     * Merge ML Kit (English) and Sindhi lines top-to-bottom. A Sindhi line that
     * sits on the same row as an ML Kit line with mostly the same text is dropped
     * (the reader also reads English, so duplicates are expected on mixed shots).
     * ML Kit lines are never removed: good English text stays.
     */
    fun mergeLines(mlKit: List<OcrLine>, sindhi: List<OcrLine>): List<OcrLine> {
        fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        val kept = sindhi.filter { s ->
            s.text.isNotBlank() && mlKit.none { m ->
                val sameRow = kotlin.math.abs(m.top - s.top) < 0.6 * maxOf(m.height, s.height, 1f)
                sameRow && (norm(m.text) == norm(s.text) || norm(s.text).contains(norm(m.text)) && norm(m.text).length > 3)
            }
        }
        return (mlKit + kept).sortedBy { it.top }
    }
}
