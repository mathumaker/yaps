/*
 * Copyright 2026 YAPS Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.mathumaker.yaps.core.pdf

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

/**
 * Compact, crash-safe binary serializer for cached encoded pages (`<cacheDir>/<pageId>.pgstream`).
 *
 * Binary layout (big-endian):
 * - `magic` (4B): `0x46535047` ("FSPG")
 * - `version` (1B): `1`
 * - `payloadType` (1B): 1=Jpeg, 2=FlateLossless, 3=CcittG4, 4=Mrc2Layer, 5=Mrc3Layer
 * - `pipelineHash` (2B len + UTF-8 bytes)
 * - `configHash` (2B len + UTF-8 bytes)
 * - `pageWidthPt` (4B Float), `pageHeightPt` (4B Float)
 * - Type-specific dimensions & byte arrays
 * - `crc32` (4B Int): CRC-32 checksum over all preceding bytes
 *
 * Writes use atomic temp-file-then-move semantics so process termination mid-write can never
 * leave a silently corrupted cache file.
 */
object PageStreamSerializer {

    private const val MAGIC: Int = 0x46535047 // "FSPG"
    private const val FORMAT_VERSION: Byte = 1

    private const val TYPE_JPEG: Byte = 1
    private const val TYPE_FLATE: Byte = 2
    private const val TYPE_CCITT_G4: Byte = 3
    private const val TYPE_MRC_2LAYER: Byte = 4
    private const val TYPE_MRC_3LAYER: Byte = 5
    private const val TYPE_FLATE_COMPRESSED: Byte = 6

    private const val MAX_HASH_BYTES = 256
    private const val MAX_BLOB_BYTES = 256 * 1024 * 1024 // 256 MiB safety guard

    const val FILE_EXTENSION: String = ".pgstream"

    data class CachedPageRecord(
        val payload: PdfPagePayload,
        val pipelineHash: String,
        val configHash: String,
    )

    fun cacheFileFor(cacheDir: File, pageId: String): File {
        val safeName = sanitizePageId(pageId)
        return File(cacheDir, "$safeName$FILE_EXTENSION")
    }

    /**
     * Atomically writes [payload] to [targetFile] with an embedded CRC-32 footer.
     * Returns the final file size in bytes.
     */
    fun writeAtomic(
        targetFile: File,
        payload: PdfPagePayload,
        pipelineHash: String = "",
        configHash: String = "",
    ): Long {
        targetFile.parentFile?.mkdirs()
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.${System.nanoTime()}.tmp")
        try {
            val crc = CRC32()
            FileOutputStream(tempFile).use { fos ->
                val bos = BufferedOutputStream(fos, 32 * 1024)
                val cos = CheckedOutputStream(bos, crc)
                val dos = DataOutputStream(cos)

                dos.writeInt(MAGIC)
                dos.writeByte(FORMAT_VERSION.toInt())
                dos.writeByte(payloadTypeTag(payload).toInt())
                writeShortUtf8(dos, pipelineHash)
                writeShortUtf8(dos, configHash)
                dos.writeFloat(payload.pageWidthPt)
                dos.writeFloat(payload.pageHeightPt)

                when (payload) {
                    is PdfPagePayload.JpegPage -> {
                        dos.writeInt(payload.pixelWidth)
                        dos.writeInt(payload.pixelHeight)
                        dos.writeByte(payload.colorSpace.ordinal)
                        writeByteArray(dos, payload.jpegBytes)
                    }

                    is PdfPagePayload.FlateLosslessPage -> {
                        dos.writeInt(payload.pixelWidth)
                        dos.writeInt(payload.pixelHeight)
                        dos.writeByte(payload.components)
                        val pre = payload.precompressedFlateBytes
                        if (pre != null) {
                            writeByteArray(dos, pre)
                        } else {
                            writeByteArray(dos, payload.rgbOrGrayBytes)
                        }
                    }

                    is PdfPagePayload.CcittG4BilevelPage -> {
                        dos.writeInt(payload.pixelWidth)
                        dos.writeInt(payload.pixelHeight)
                        writeByteArray(dos, payload.g4Bytes)
                    }

                    is PdfPagePayload.Mrc2LayerPage -> {
                        dos.writeInt(payload.bgWidth)
                        dos.writeInt(payload.bgHeight)
                        dos.writeInt(payload.maskWidth)
                        dos.writeInt(payload.maskHeight)
                        writeByteArray(dos, payload.bgJpegBytes)
                        writeByteArray(dos, payload.maskG4Bytes)
                    }

                    is PdfPagePayload.Mrc3LayerPage -> {
                        dos.writeInt(payload.bgWidth)
                        dos.writeInt(payload.bgHeight)
                        dos.writeInt(payload.fgWidth)
                        dos.writeInt(payload.fgHeight)
                        dos.writeInt(payload.maskWidth)
                        dos.writeInt(payload.maskHeight)
                        writeByteArray(dos, payload.bgJpegBytes)
                        writeByteArray(dos, payload.fgJpegBytes)
                        writeByteArray(dos, payload.maskG4Bytes)
                    }
                }
                dos.flush()

                // Write CRC-32 directly to buffered stream (not through CheckedOutputStream).
                val checksum = crc.value.toInt()
                val footerDos = DataOutputStream(bos)
                footerDos.writeInt(checksum)
                footerDos.flush()
            }

            moveAtomically(tempFile, targetFile)
            return targetFile.length()
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    /**
     * Reads and CRC-32 verifies a `.pgstream` file. Throws [IOException] if missing or corrupt.
     */
    fun readRecord(file: File): CachedPageRecord {
        if (!file.isFile || file.length() < 20L) {
            throw IOException("Invalid or missing page stream file: ${file.absolutePath}")
        }
        val crc = CRC32()
        FileInputStream(file).use { fis ->
            val bis = BufferedInputStream(fis, 32 * 1024)
            val cis = CheckedInputStream(bis, crc)
            val dis = DataInputStream(cis)

            val magic = dis.readInt()
            if (magic != MAGIC) {
                throw IOException("Invalid page stream magic: 0x${Integer.toHexString(magic)}")
            }
            val version = dis.readByte()
            if (version != FORMAT_VERSION) {
                throw IOException("Unsupported page stream version: $version")
            }
            val payloadType = dis.readByte()
            val pipelineHash = readShortUtf8(dis)
            val configHash = readShortUtf8(dis)
            val pageWidthPt = dis.readFloat()
            val pageHeightPt = dis.readFloat()

            val payload: PdfPagePayload = when (payloadType) {
                TYPE_JPEG -> {
                    val w = dis.readInt()
                    val h = dis.readInt()
                    val csOrd = dis.readByte().toInt()
                    val cs = PdfColorSpace.entries.getOrNull(csOrd)
                        ?: throw IOException("Invalid colorSpace ordinal: $csOrd")
                    val jpeg = readByteArray(dis)
                    PdfPagePayload.JpegPage(
                        jpegBytes = jpeg,
                        pixelWidth = w,
                        pixelHeight = h,
                        colorSpace = cs,
                        pageWidthPt = pageWidthPt,
                        pageHeightPt = pageHeightPt,
                    )
                }

                TYPE_FLATE -> {
                    val w = dis.readInt()
                    val h = dis.readInt()
                    val components = dis.readByte().toInt()
                    val raw = readByteArray(dis)
                    PdfPagePayload.FlateLosslessPage(
                        rgbOrGrayBytes = raw,
                        pixelWidth = w,
                        pixelHeight = h,
                        components = components,
                        pageWidthPt = pageWidthPt,
                        pageHeightPt = pageHeightPt,
                    )
                }

                TYPE_FLATE_COMPRESSED -> {
                    val w = dis.readInt()
                    val h = dis.readInt()
                    val components = dis.readByte().toInt()
                    val compressed = readByteArray(dis)
                    PdfPagePayload.FlateLosslessPage(
                        rgbOrGrayBytes = ByteArray(0),
                        pixelWidth = w,
                        pixelHeight = h,
                        components = components,
                        pageWidthPt = pageWidthPt,
                        pageHeightPt = pageHeightPt,
                        precompressedFlateBytes = compressed,
                    )
                }

                TYPE_CCITT_G4 -> {
                    val w = dis.readInt()
                    val h = dis.readInt()
                    val g4 = readByteArray(dis)
                    PdfPagePayload.CcittG4BilevelPage(
                        g4Bytes = g4,
                        pixelWidth = w,
                        pixelHeight = h,
                        pageWidthPt = pageWidthPt,
                        pageHeightPt = pageHeightPt,
                    )
                }

                TYPE_MRC_2LAYER -> {
                    val bgW = dis.readInt()
                    val bgH = dis.readInt()
                    val maskW = dis.readInt()
                    val maskH = dis.readInt()
                    val bg = readByteArray(dis)
                    val mask = readByteArray(dis)
                    PdfPagePayload.Mrc2LayerPage(
                        bgJpegBytes = bg,
                        bgWidth = bgW,
                        bgHeight = bgH,
                        maskG4Bytes = mask,
                        maskWidth = maskW,
                        maskHeight = maskH,
                        pageWidthPt = pageWidthPt,
                        pageHeightPt = pageHeightPt,
                    )
                }

                TYPE_MRC_3LAYER -> {
                    val bgW = dis.readInt()
                    val bgH = dis.readInt()
                    val fgW = dis.readInt()
                    val fgH = dis.readInt()
                    val maskW = dis.readInt()
                    val maskH = dis.readInt()
                    val bg = readByteArray(dis)
                    val fg = readByteArray(dis)
                    val mask = readByteArray(dis)
                    PdfPagePayload.Mrc3LayerPage(
                        bgJpegBytes = bg,
                        bgWidth = bgW,
                        bgHeight = bgH,
                        fgJpegBytes = fg,
                        fgWidth = fgW,
                        fgHeight = fgH,
                        maskG4Bytes = mask,
                        maskWidth = maskW,
                        maskHeight = maskH,
                        pageWidthPt = pageWidthPt,
                        pageHeightPt = pageHeightPt,
                    )
                }

                else -> throw IOException("Unknown page stream payload type: $payloadType")
            }

            val computedCrc = crc.value.toInt()
            // Read footer CRC directly from bis (bypassing CheckedInputStream).
            val footerDis = DataInputStream(bis)
            val storedCrc = footerDis.readInt()
            if (computedCrc != storedCrc) {
                throw IOException(
                    "CRC-32 mismatch in ${file.name}: expected 0x${Integer.toHexString(storedCrc)}, " +
                        "computed 0x${Integer.toHexString(computedCrc)}",
                )
            }
            if (bis.read() != -1) {
                throw IOException("Unexpected trailing bytes in ${file.name}")
            }

            return CachedPageRecord(
                payload = payload,
                pipelineHash = pipelineHash,
                configHash = configHash,
            )
        }
    }

    fun read(file: File): PdfPagePayload = readRecord(file).payload

    fun readOrNull(
        file: File,
        expectedPipelineHash: String? = null,
        expectedConfigHash: String? = null,
    ): PdfPagePayload? {
        if (!file.isFile) return null
        return try {
            val record = readRecord(file)
            if (expectedPipelineHash != null && record.pipelineHash != expectedPipelineHash) {
                return null
            }
            if (expectedConfigHash != null && record.configHash != expectedConfigHash) {
                return null
            }
            record.payload
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Validates that [file] exists, matches the expected [expectedPipelineHash] and
     * [expectedConfigHash], and passes full CRC-32 integrity verification without retaining
     * decoded payload arrays in memory.
     */
    fun hasValidCache(
        file: File,
        expectedPipelineHash: String? = null,
        expectedConfigHash: String? = null,
    ): Boolean {
        val fileLen = file.length()
        if (!file.isFile || fileLen < 20L) return false
        return try {
            val crc = CRC32()
            FileInputStream(file).use { fis ->
                val bis = BufferedInputStream(fis, 32 * 1024)
                val cis = CheckedInputStream(bis, crc)
                val dis = DataInputStream(cis)

                val magic = dis.readInt()
                if (magic != MAGIC) return false
                val version = dis.readByte()
                if (version != FORMAT_VERSION) return false
                val payloadType = dis.readByte()
                if (payloadType !in TYPE_JPEG..TYPE_FLATE_COMPRESSED) return false

                val pipelineHash = readShortUtf8(dis)
                if (expectedPipelineHash != null && pipelineHash != expectedPipelineHash) return false
                val configHash = readShortUtf8(dis)
                if (expectedConfigHash != null && configHash != expectedConfigHash) return false

                // Stream remaining body bytes (all bytes up to final 4-byte CRC) through CRC32.
                val headerConsumed = 4L + 1L + 1L +
                    2L + pipelineHash.toByteArray(StandardCharsets.UTF_8).size +
                    2L + configHash.toByteArray(StandardCharsets.UTF_8).size
                var remaining = fileLen - headerConsumed - 4L
                if (remaining < 8L) return false

                val scratch = ByteArray(16 * 1024)
                while (remaining > 0L) {
                    val toRead = minOf(scratch.size.toLong(), remaining).toInt()
                    val n = cis.read(scratch, 0, toRead)
                    if (n < 0) return false
                    remaining -= n.toLong()
                }

                val computedCrc = crc.value.toInt()
                val storedCrc = DataInputStream(bis).readInt()
                computedCrc == storedCrc && bis.read() == -1
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun payloadTypeTag(payload: PdfPagePayload): Byte = when (payload) {
        is PdfPagePayload.JpegPage -> TYPE_JPEG
        is PdfPagePayload.FlateLosslessPage -> if (payload.precompressedFlateBytes != null) {
            TYPE_FLATE_COMPRESSED
        } else {
            TYPE_FLATE
        }
        is PdfPagePayload.CcittG4BilevelPage -> TYPE_CCITT_G4
        is PdfPagePayload.Mrc2LayerPage -> TYPE_MRC_2LAYER
        is PdfPagePayload.Mrc3LayerPage -> TYPE_MRC_3LAYER
    }

    private fun writeShortUtf8(dos: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= MAX_HASH_BYTES) { "Hash string too long (${bytes.size} bytes)" }
        dos.writeShort(bytes.size)
        dos.write(bytes)
    }

    private fun readShortUtf8(dis: DataInputStream): String {
        val len = dis.readUnsignedShort()
        if (len > MAX_HASH_BYTES) throw IOException("Corrupt hash length: $len")
        val bytes = ByteArray(len)
        dis.readFully(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun writeByteArray(dos: DataOutputStream, bytes: ByteArray) {
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun readByteArray(dis: DataInputStream): ByteArray {
        val len = dis.readInt()
        if (len <= 0 || len > MAX_BLOB_BYTES) {
            throw IOException("Corrupt blob length: $len")
        }
        val bytes = ByteArray(len)
        try {
            dis.readFully(bytes)
        } catch (eof: EOFException) {
            throw IOException("Truncated page stream blob (expected $len bytes)", eof)
        }
        return bytes
    }

    private fun sanitizePageId(pageId: String): String {
        require(pageId.isNotBlank()) { "pageId must not be blank" }
        return buildString(pageId.length) {
            for (c in pageId) {
                if (c.isLetterOrDigit() || c == '-' || c == '_') {
                    append(c)
                } else {
                    append('_')
                }
            }
        }
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: IOException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}
