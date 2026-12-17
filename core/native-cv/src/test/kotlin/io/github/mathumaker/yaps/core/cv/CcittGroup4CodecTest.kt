/*
 * YAPS — ITU-T T.6 CCITT Group 4 Bit-Exactness & Huffman Integrity Tests (Apache-2.0)
 */
package io.github.mathumaker.yaps.core.cv

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.math.pow
import kotlin.random.Random

class CcittGroup4CodecTest {

    private fun verifyPrefixFreeAndKraftBound(
        term: Array<CcittGroup4Codec.HuffCode>,
        makeup: Array<CcittGroup4Codec.HuffCode>,
        extended: Array<CcittGroup4Codec.HuffCode>,
    ) {
        val all = mutableListOf<CcittGroup4Codec.HuffCode>()
        all.addAll(term)
        all.addAll(makeup)
        all.addAll(extended)
        // Add ITU-T EOL (000000000001, 12 bits) to ensure zero collisions with EOL/EOFB!
        all.add(CcittGroup4Codec.HuffCode(0x001, 12))

        // Build binary bitstring set & check strict prefix-freeness
        val bitStrings = all.map { code ->
            code.bits.toString(2).padStart(code.len, '0')
        }
        assertThat(bitStrings.toSet().size).isEqualTo(bitStrings.size)

        for (i in bitStrings.indices) {
            for (j in bitStrings.indices) {
                if (i != j) {
                    assertThat(bitStrings[j].startsWith(bitStrings[i])).isFalse()
                }
            }
        }

        // Kraft inequality: sum(2^(-len)) must be <= 1.0 and close to 1.0 (remaining is reserved 00000000... fill/invalid)
        val kraft = all.sumOf { 2.0.pow(-it.len) }
        assertThat(kraft).isAtMost(1.0 + 1e-12)
        assertThat(kraft).isAtLeast(0.99)
    }

    private fun packBits(width: Int, height: Int, pixelFn: (x: Int, y: Int) -> Boolean): ByteArray {
        val rowBytes = (width + 7) / 8
        val out = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            val rowOff = y * rowBytes
            for (x in 0 until width) {
                if (pixelFn(x, y)) {
                    out[rowOff + (x ushr 3)] = (out[rowOff + (x ushr 3)].toInt() or (0x80 ushr (x and 7))).toByte()
                }
            }
        }
        return out
    }

    private fun assertRoundtripExact(width: Int, height: Int, packed: ByteArray) {
        val encoded = CcittGroup4Codec.encode(packed, width, height, emitEofb = true)
        assertThat(encoded).isNotEmpty()
        val decoded = CcittGroup4Codec.decode(encoded, width, height)
        assertThat(decoded).isEqualTo(packed)
    }

    @Test
    fun whiteAndBlackHuffmanTablesAreStrictlyPrefixFreeAndValid() {
        verifyPrefixFreeAndKraftBound(
            CcittGroup4Codec.WHITE_TERM,
            CcittGroup4Codec.WHITE_MAKEUP,
            CcittGroup4Codec.EXTENDED_MAKEUP,
        )
        verifyPrefixFreeAndKraftBound(
            CcittGroup4Codec.BLACK_TERM,
            CcittGroup4Codec.BLACK_MAKEUP,
            CcittGroup4Codec.EXTENDED_MAKEUP,
        )
    }

    @Test
    fun roundtripAllWhiteAndAllBlackAcrossEdgeWidths() {
        for (w in listOf(1, 7, 8, 13, 63, 64, 127, 1728, 2600, 3100)) {
            val allWhite = packBits(w, 6) { _, _ -> false }
            val allBlack = packBits(w, 6) { _, _ -> true }
            assertRoundtripExact(w, 6, allWhite)
            assertRoundtripExact(w, 6, allBlack)
        }
    }

    @Test
    fun roundtripDiagonalStripesCheckerboardAndPassHorizontalVerticalModes() {
        // Diagonal shifts by -3..+3 heavily stress VL(1..3), VR(1..3), V(0), Pass, and Horizontal modes!
        val w = 259
        val h = 64
        val diagonal = packBits(w, h) { x, y -> ((x + y * 2) / 7) % 2 == 0 }
        assertRoundtripExact(w, h, diagonal)

        val checker = packBits(129, 32) { x, y -> ((x + y) and 1) == 0 }
        assertRoundtripExact(129, 32, checker)

        // Random sparse noise + horizontal bands (forces every Make-Up & Terminating code path)
        val rng = Random(2026)
        val randomBits = packBits(600, 48) { x, y ->
            when {
                y % 12 == 0 -> x in 10..580
                y % 12 == 1 -> x in 120..420
                else -> rng.nextFloat() < 0.18f
            }
        }
        assertRoundtripExact(600, 48, randomBits)
    }

    @Test
    fun simulated300DpiTextPageAchievesStrongLosslessCompression() {
        val w = 1200
        val h = 400
        val page = packBits(w, h) { x, y ->
            // 12 horizontal lines of simulated rectangular glyph strokes
            val lineBand = y % 32
            val inGlyphRow = lineBand in 8..20 && x in 80..(w - 80)
            inGlyphRow && ((x / 5) % 3 != 0) && (((x + y) % 7) != 0)
        }
        val encoded = CcittGroup4Codec.encode(page, w, h, emitEofb = true)
        val decoded = CcittGroup4Codec.decode(encoded, w, h)
        assertThat(decoded).isEqualTo(page)
        // Lossless G4 must compress simulated text cleanly (> 3x smaller than raw 1-bit bitmap)
        assertThat(encoded.size).isLessThan(page.size / 3)
    }
}
