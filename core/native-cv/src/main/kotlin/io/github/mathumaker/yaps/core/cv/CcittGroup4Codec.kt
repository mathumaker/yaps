/*
 * YAPS — Exact ITU-T T.6 CCITT Group 4 Bit-Exact Codec & Verifier (Apache-2.0)
 *
 * Mirrors ccitt_mrc_engine.cpp's exact T.4/T.6 Modified Huffman tables and 2D coding state machine,
 * plus includes a strict ITU-T T.6 bitstream decoder for JVM roundtrip verification and fallback.
 */
package io.github.mathumaker.yaps.core.cv

import java.io.ByteArrayOutputStream

object CcittGroup4Codec {

    internal data class HuffCode(val bits: Int, val len: Int)

    // ITU-T Rec. T.4 / T.6 White Terminating Codes (0..63)
    internal val WHITE_TERM = arrayOf(
        HuffCode(0x35, 8), HuffCode(0x07, 6), HuffCode(0x07, 4), HuffCode(0x08, 4),
        HuffCode(0x0B, 4), HuffCode(0x0C, 4), HuffCode(0x0E, 4), HuffCode(0x0F, 4),
        HuffCode(0x13, 5), HuffCode(0x14, 5), HuffCode(0x07, 5), HuffCode(0x08, 5),
        HuffCode(0x08, 6), HuffCode(0x03, 6), HuffCode(0x34, 6), HuffCode(0x35, 6),
        HuffCode(0x2A, 6), HuffCode(0x2B, 6), HuffCode(0x27, 7), HuffCode(0x0C, 7),
        HuffCode(0x08, 7), HuffCode(0x17, 7), HuffCode(0x03, 7), HuffCode(0x04, 7),
        HuffCode(0x28, 7), HuffCode(0x2B, 7), HuffCode(0x13, 7), HuffCode(0x24, 7),
        HuffCode(0x18, 7), HuffCode(0x02, 8), HuffCode(0x03, 8), HuffCode(0x1A, 8),
        HuffCode(0x1B, 8), HuffCode(0x12, 8), HuffCode(0x13, 8), HuffCode(0x14, 8),
        HuffCode(0x15, 8), HuffCode(0x16, 8), HuffCode(0x17, 8), HuffCode(0x28, 8),
        HuffCode(0x29, 8), HuffCode(0x2A, 8), HuffCode(0x2B, 8), HuffCode(0x2C, 8),
        HuffCode(0x2D, 8), HuffCode(0x04, 8), HuffCode(0x05, 8), HuffCode(0x0A, 8),
        HuffCode(0x0B, 8), HuffCode(0x52, 8), HuffCode(0x53, 8), HuffCode(0x54, 8),
        HuffCode(0x55, 8), HuffCode(0x24, 8), HuffCode(0x25, 8), HuffCode(0x58, 8),
        HuffCode(0x59, 8), HuffCode(0x5A, 8), HuffCode(0x5B, 8), HuffCode(0x4A, 8),
        HuffCode(0x4B, 8), HuffCode(0x32, 8), HuffCode(0x33, 8), HuffCode(0x34, 8),
    )

    // ITU-T Rec. T.4 / T.6 White Make-Up Codes (64..1728, index k -> (k + 1) * 64)
    internal val WHITE_MAKEUP = arrayOf(
        HuffCode(0x1B, 5), HuffCode(0x12, 5), HuffCode(0x17, 6), HuffCode(0x37, 7),
        HuffCode(0x36, 8), HuffCode(0x37, 8), HuffCode(0x64, 8), HuffCode(0x65, 8),
        HuffCode(0x68, 8), HuffCode(0x67, 8), HuffCode(0xCC, 9), HuffCode(0xCD, 9),
        HuffCode(0xD2, 9), HuffCode(0xD3, 9), HuffCode(0xD4, 9), HuffCode(0xD5, 9),
        HuffCode(0xD6, 9), HuffCode(0xD7, 9), HuffCode(0xD8, 9), HuffCode(0xD9, 9),
        HuffCode(0xDA, 9), HuffCode(0xDB, 9), HuffCode(0x98, 9), HuffCode(0x99, 9),
        HuffCode(0x9A, 9), HuffCode(0x18, 6), HuffCode(0x9B, 9),
    )

    // ITU-T Rec. T.4 / T.6 Black Terminating Codes (0..63)
    internal val BLACK_TERM = arrayOf(
        HuffCode(0x37, 10), HuffCode(0x02, 3), HuffCode(0x03, 2), HuffCode(0x02, 2),
        HuffCode(0x03, 3), HuffCode(0x03, 4), HuffCode(0x02, 4), HuffCode(0x03, 5),
        HuffCode(0x05, 6), HuffCode(0x04, 6), HuffCode(0x04, 7), HuffCode(0x05, 7),
        HuffCode(0x07, 7), HuffCode(0x04, 8), HuffCode(0x07, 8), HuffCode(0x18, 9),
        HuffCode(0x17, 10), HuffCode(0x18, 10), HuffCode(0x08, 10), HuffCode(0x67, 11),
        HuffCode(0x68, 11), HuffCode(0x6C, 11), HuffCode(0x37, 11), HuffCode(0x28, 11),
        HuffCode(0x17, 11), HuffCode(0x18, 11), HuffCode(0xCA, 12), HuffCode(0xCB, 12),
        HuffCode(0xCC, 12), HuffCode(0xCD, 12), HuffCode(0x68, 12), HuffCode(0x69, 12),
        HuffCode(0x6A, 12), HuffCode(0x6B, 12), HuffCode(0xD2, 12), HuffCode(0xD3, 12),
        HuffCode(0xD4, 12), HuffCode(0xD5, 12), HuffCode(0xD6, 12), HuffCode(0xD7, 12),
        HuffCode(0x6C, 12), HuffCode(0x6D, 12), HuffCode(0xDA, 12), HuffCode(0xDB, 12),
        HuffCode(0x54, 12), HuffCode(0x55, 12), HuffCode(0x56, 12), HuffCode(0x57, 12),
        HuffCode(0x64, 12), HuffCode(0x65, 12), HuffCode(0x52, 12), HuffCode(0x53, 12),
        HuffCode(0x24, 12), HuffCode(0x37, 12), HuffCode(0x38, 12), HuffCode(0x27, 12),
        HuffCode(0x28, 12), HuffCode(0x58, 12), HuffCode(0x59, 12), HuffCode(0x2B, 12),
        HuffCode(0x2C, 12), HuffCode(0x5A, 12), HuffCode(0x66, 12), HuffCode(0x67, 12),
    )

    // ITU-T Rec. T.4 / T.6 Black Make-Up Codes (64..1728, index k -> (k + 1) * 64)
    internal val BLACK_MAKEUP = arrayOf(
        HuffCode(0x0F, 10), HuffCode(0xC8, 12), HuffCode(0xC9, 12), HuffCode(0x5B, 12),
        HuffCode(0x33, 12), HuffCode(0x34, 12), HuffCode(0x35, 12), HuffCode(0x6C, 13),
        HuffCode(0x6D, 13), HuffCode(0x4A, 13), HuffCode(0x4B, 13), HuffCode(0x4C, 13),
        HuffCode(0x4D, 13), HuffCode(0x72, 13), HuffCode(0x73, 13), HuffCode(0x74, 13),
        HuffCode(0x75, 13), HuffCode(0x76, 13), HuffCode(0x77, 13), HuffCode(0x52, 13),
        HuffCode(0x53, 13), HuffCode(0x54, 13), HuffCode(0x55, 13), HuffCode(0x5A, 13),
        HuffCode(0x5B, 13), HuffCode(0x64, 13), HuffCode(0x65, 13),
    )

    // Shared Extended Make-Up Codes (1792..2560)
    internal val EXTENDED_MAKEUP = arrayOf(
        HuffCode(0x08, 11), HuffCode(0x0C, 11), HuffCode(0x0D, 11), HuffCode(0x12, 12),
        HuffCode(0x13, 12), HuffCode(0x14, 12), HuffCode(0x15, 12), HuffCode(0x16, 12),
        HuffCode(0x17, 12), HuffCode(0x1C, 12), HuffCode(0x1D, 12), HuffCode(0x1E, 12),
        HuffCode(0x1F, 12),
    )

    private class TrieNode {
        var zero: TrieNode? = null
        var one: TrieNode? = null
        var runLength: Int = -1
        var isMakeup: Boolean = false
    }

    private val whiteRoot: TrieNode by lazy { buildRunTrie(isBlack = false) }
    private val blackRoot: TrieNode by lazy { buildRunTrie(isBlack = true) }

    private fun buildRunTrie(isBlack: Boolean): TrieNode {
        val root = TrieNode()
        val term = if (isBlack) BLACK_TERM else WHITE_TERM
        val makeup = if (isBlack) BLACK_MAKEUP else WHITE_MAKEUP
        for (i in term.indices) insertCode(root, term[i], i, isMakeup = false)
        for (i in makeup.indices) insertCode(root, makeup[i], (i + 1) * 64, isMakeup = true)
        for (i in EXTENDED_MAKEUP.indices) insertCode(root, EXTENDED_MAKEUP[i], 1792 + i * 64, isMakeup = true)
        return root
    }

    private fun insertCode(root: TrieNode, code: HuffCode, runLen: Int, isMakeup: Boolean) {
        var node = root
        for (bitPos in code.len - 1 downTo 0) {
            val bit = (code.bits ushr bitPos) and 1
            if (node.runLength >= 0) {
                error("Prefix collision inserting runLen=$runLen into Huffman tree!")
            }
            node = if (bit == 0) {
                node.zero ?: TrieNode().also { node.zero = it }
            } else {
                node.one ?: TrieNode().also { node.one = it }
            }
        }
        if (node.runLength >= 0 || node.zero != null || node.one != null) {
            error("Duplicate or prefix-colliding Huffman code for runLen=$runLen!")
        }
        node.runLength = runLen
        node.isMakeup = isMakeup
    }

    /**
     * Pure-Kotlin ITU-T T.6 encoder matching `ccitt_mrc_engine.cpp` bit-for-bit.
     */
    fun encode(
        packed1BitMask: ByteArray,
        width: Int,
        height: Int,
        emitEofb: Boolean = true,
    ): ByteArray {
        val rowBytes = (width + 7) / 8
        require(width > 0 && height > 0) { "Dimensions must be positive" }
        require(packed1BitMask.size >= rowBytes * height) { "Packed mask too small" }

        val out = ByteArrayOutputStream(maxOf(128, packed1BitMask.size / 4))
        var acc = 0
        var bitCount = 0

        fun writeBits(code: Int, len: Int) {
            acc = (acc shl len) or (code and ((1 shl len) - 1))
            bitCount += len
            while (bitCount >= 8) {
                bitCount -= 8
                out.write((acc ushr bitCount) and 0xFF)
            }
        }

        fun writeRun(initialRun: Int, isBlack: Boolean) {
            var run = initialRun
            while (run >= 2560) {
                val c = EXTENDED_MAKEUP[12]
                writeBits(c.bits, c.len)
                run -= 2560
            }
            if (run >= 1792) {
                val idx = (run - 1792) / 64
                val c = EXTENDED_MAKEUP[idx]
                writeBits(c.bits, c.len)
                run -= (1792 + idx * 64)
            } else if (run >= 64) {
                val idx = (run / 64) - 1
                val c = if (isBlack) BLACK_MAKEUP[idx] else WHITE_MAKEUP[idx]
                writeBits(c.bits, c.len)
                run -= (idx + 1) * 64
            }
            val tc = if (isBlack) BLACK_TERM[run] else WHITE_TERM[run]
            writeBits(tc.bits, tc.len)
        }

        var refLine = IntArray(width)
        var curLine = IntArray(width)

        for (y in 0 until height) {
            val rowOff = y * rowBytes
            for (x in 0 until width) {
                val b = packed1BitMask[rowOff + (x ushr 3)].toInt() and 0xFF
                curLine[x] = if ((b and (0x80 ushr (x and 7))) != 0) 1 else 0
            }

            var a0 = -1
            var a0Color = 0
            while (a0 < width) {
                val oppColor = a0Color xor 1
                val searchStart = if (a0 < 0) 0 else (a0 + 1)

                val a1 = findFirstDiff(curLine, width, searchStart, a0Color)
                val b1 = findNextChange(refLine, width, searchStart, oppColor)
                val b2 = if (b1 < width) findFirstDiff(refLine, width, b1 + 1, oppColor) else width

                if (b2 < a1) {
                    writeBits(0x1, 4) // Pass
                    a0 = b2
                } else {
                    val diff = a1 - b1
                    if (diff in -3..3) {
                        when (diff) {
                            0 -> writeBits(0x1, 1)
                            1 -> writeBits(0x3, 3)
                            2 -> writeBits(0x3, 6)
                            3 -> writeBits(0x3, 7)
                            -1 -> writeBits(0x2, 3)
                            -2 -> writeBits(0x2, 6)
                            -3 -> writeBits(0x2, 7)
                        }
                        a0 = a1
                        a0Color = oppColor
                    } else {
                        val a2 = if (a1 < width) findFirstDiff(curLine, width, a1 + 1, oppColor) else width
                        val run1 = a1 - if (a0 < 0) 0 else a0
                        val run2 = a2 - a1
                        writeBits(0x1, 3) // Horizontal
                        writeRun(run1, a0Color != 0)
                        writeRun(run2, oppColor != 0)
                        a0 = a2
                    }
                }
            }
            val tmp = refLine
            refLine = curLine
            curLine = tmp
        }

        if (emitEofb) {
            writeBits(0x001, 12)
            writeBits(0x001, 12)
        }
        if (bitCount > 0) {
            out.write((acc shl (8 - bitCount)) and 0xFF)
        }
        return out.toByteArray()
    }

    /**
     * Strict ITU-T T.6 CCITT Group 4 bitstream decoder returning packed 1-bit MSB-first bitmap
     * (`(width + 7) / 8` bytes per row, bit 1 = black, bit 0 = white).
     */
    fun decode(encoded: ByteArray, width: Int, height: Int): ByteArray {
        val rowBytes = (width + 7) / 8
        val out = ByteArray(rowBytes * height)
        var bytePos = 0
        var bitPos = 0

        fun readBit(): Int {
            if (bytePos >= encoded.size) error("Unexpected EOF in CCITT G4 stream")
            val bit = ((encoded[bytePos].toInt() and 0xFF) ushr (7 - bitPos)) and 1
            bitPos++
            if (bitPos == 8) {
                bitPos = 0
                bytePos++
            }
            return bit
        }

        fun readRun(isBlack: Boolean): Int {
            val root = if (isBlack) blackRoot else whiteRoot
            var total = 0
            while (true) {
                var node: TrieNode? = root
                while (node != null && node.runLength < 0) {
                    val b = readBit()
                    node = if (b == 0) node.zero else node.one
                }
                val leaf = node ?: error("Invalid Huffman code in CCITT G4 stream (isBlack=$isBlack)")
                total += leaf.runLength
                if (!leaf.isMakeup) return total
            }
        }

        var refLine = IntArray(width)
        var curLine = IntArray(width)

        for (y in 0 until height) {
            curLine.fill(0)
            var a0 = -1
            var a0Color = 0

            while (a0 < width) {
                val oppColor = a0Color xor 1
                val searchStart = if (a0 < 0) 0 else (a0 + 1)
                val b1 = findNextChange(refLine, width, searchStart, oppColor)
                val b2 = if (b1 < width) findFirstDiff(refLine, width, b1 + 1, oppColor) else width

                val b0 = readBit()
                if (b0 == 1) {
                    // V(0)
                    fillSpan(curLine, if (a0 < 0) 0 else a0, b1, a0Color)
                    a0 = b1
                    a0Color = oppColor
                } else {
                    val b1Bit = readBit()
                    if (b1Bit == 1) {
                        val dir = readBit()
                        val target = if (dir == 1) b1 + 1 else b1 - 1 // VR(1) / VL(1)
                        fillSpan(curLine, if (a0 < 0) 0 else a0, target, a0Color)
                        a0 = target
                        a0Color = oppColor
                    } else {
                        val b2Bit = readBit()
                        if (b2Bit == 1) {
                            // Horizontal mode 001
                            val startX = if (a0 < 0) 0 else a0
                            val r1 = readRun(a0Color != 0)
                            val r2 = readRun(oppColor != 0)
                            fillSpan(curLine, startX, startX + r1, a0Color)
                            fillSpan(curLine, startX + r1, startX + r1 + r2, oppColor)
                            a0 = startX + r1 + r2
                        } else {
                            val b3Bit = readBit()
                            if (b3Bit == 1) {
                                // Pass mode 0001
                                fillSpan(curLine, if (a0 < 0) 0 else a0, b2, a0Color)
                                a0 = b2
                            } else {
                                val b4Bit = readBit()
                                if (b4Bit == 1) {
                                    // VR(2) 000011 or VL(2) 000010
                                    val dir = readBit()
                                    val target = if (dir == 1) b1 + 2 else b1 - 2
                                    fillSpan(curLine, if (a0 < 0) 0 else a0, target, a0Color)
                                    a0 = target
                                    a0Color = oppColor
                                } else {
                                    val b5Bit = readBit()
                                    if (b5Bit == 1) {
                                        // VR(3) 0000011 or VL(3) 0000010
                                        val dir = readBit()
                                        val target = if (dir == 1) b1 + 3 else b1 - 3
                                        fillSpan(curLine, if (a0 < 0) 0 else a0, target, a0Color)
                                        a0 = target
                                        a0Color = oppColor
                                    } else {
                                        error("Unexpected 000000 prefix (EOFB or invalid code) before line end at row $y")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Pack decoded row MSB-first
            val rowOff = y * rowBytes
            for (x in 0 until width) {
                if (curLine[x] != 0) {
                    out[rowOff + (x ushr 3)] = (out[rowOff + (x ushr 3)].toInt() or (0x80 ushr (x and 7))).toByte()
                }
            }
            val tmp = refLine
            refLine = curLine
            curLine = tmp
        }

        return out
    }

    private fun fillSpan(line: IntArray, from: Int, to: Int, color: Int) {
        val lo = from.coerceIn(0, line.size)
        val hi = to.coerceIn(lo, line.size)
        for (i in lo until hi) line[i] = color
    }

    private fun findNextChange(line: IntArray, width: Int, startX: Int, targetColor: Int): Int {
        for (x in maxOf(0, startX) until width) {
            val prev = if (x == 0) 0 else line[x - 1]
            if (line[x] == targetColor && prev != targetColor) return x
        }
        return width
    }

    private fun findFirstDiff(line: IntArray, width: Int, startX: Int, curColor: Int): Int {
        for (x in maxOf(0, startX) until width) {
            if (line[x] != curColor) return x
        }
        return width
    }
}
