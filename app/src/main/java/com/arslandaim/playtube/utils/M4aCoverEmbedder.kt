package com.arslandaim.playtube.utils

import android.content.Context
import android.media.MediaScannerConnection
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

object M4aCoverEmbedder {

    fun embedCoverFromUrl(
        context: Context,
        client: OkHttpClient,
        m4aFile: File,
        thumbnailUrl: String?,
        videoId: String
    ): Boolean {
        if (!m4aFile.exists() || !m4aFile.extension.equals("m4a", ignoreCase = true)) return false

        val candidates = buildList {
            if (!thumbnailUrl.isNullOrBlank()) add(thumbnailUrl)
            if (videoId.isNotBlank()) {
                add("https://i.ytimg.com/vi/$videoId/maxresdefault.jpg")
                add("https://i.ytimg.com/vi/$videoId/hqdefault.jpg")
            }
        }.distinct()

        var imageBytes: ByteArray? = null
        var isPng = false

        for (url in candidates) {
            val bytes = downloadBytes(client, url) ?: continue
            if (bytes.size > 512) {
                imageBytes = bytes
                isPng = bytes.size >= 8 &&
                    bytes[0] == 0x89.toByte() &&
                    bytes[1] == 0x50.toByte() &&
                    bytes[2] == 0x4E.toByte() &&
                    bytes[3] == 0x47.toByte()
                break
            }
        }

        if (imageBytes == null) return false

        val tempOut = File(m4aFile.parentFile, "${m4aFile.nameWithoutExtension}_cover_tmp.m4a")
        return try {
            injectCovrAtom(m4aFile, tempOut, imageBytes, isPng)
            if (tempOut.exists() && tempOut.length() > m4aFile.length() / 2) {
                if (!tempOut.renameTo(m4aFile)) {
                    tempOut.copyTo(m4aFile, overwrite = true)
                    tempOut.delete()
                }
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(m4aFile.absolutePath),
                    arrayOf("audio/mp4"),
                    null
                )
                true
            } else {
                tempOut.delete()
                false
            }
        } catch (e: Exception) {
            PTLog.e("M4aCoverEmbedder", "Failed to embed cover into ${m4aFile.name}", e)
            tempOut.delete()
            false
        }
    }

    private fun downloadBytes(client: OkHttpClient, url: String): ByteArray? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", Constants.DEFAULT_USER_AGENT)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun injectCovrAtom(src: File, dst: File, imageBytes: ByteArray, isPng: Boolean) {
        val typeCode = if (isPng) 14 else 13
        val dataPayload = ByteArrayOutputStream().apply {
            write(intToBytes(typeCode))
            write(ByteArray(4))
            write(imageBytes)
        }.toByteArray()

        val dataAtom = box("data", dataPayload)
        val covrAtom = box("covr", dataAtom)

        RandomAccessFile(src, "r").use { raf ->
            val fileLen = raf.length()
            var pos = 0L
            var moovOffset = -1L
            var moovSize = 0L

            while (pos + 8 <= fileLen) {
                raf.seek(pos)
                val header = ByteArray(8)
                raf.readFully(header)
                var size = bytesToInt(header, 0).toLong() and 0xFFFFFFFFL
                val type = String(header, 4, 4, StandardCharsets.ISO_8859_1)
                if (size == 1L && pos + 16 <= fileLen) {
                    val ext = ByteArray(8)
                    raf.readFully(ext)
                    size = bytesToLong(ext, 0)
                }
                if (size < 8L || pos + size > fileLen) break
                if (type == "moov") {
                    moovOffset = pos
                    moovSize = size
                    break
                }
                pos += size
            }

            dst.outputStream().use { out ->
                if (moovOffset < 0L) {
                    src.inputStream().use { it.copyTo(out) }
                    return
                }
                raf.seek(0)
                copyRange(raf, out, moovOffset)

                val moovBytes = ByteArray(moovSize.toInt())
                raf.seek(moovOffset)
                raf.readFully(moovBytes)

                val patchedMoov = appendCovrToMoov(moovBytes, covrAtom)
                out.write(patchedMoov)

                val afterMoov = moovOffset + moovSize
                if (afterMoov < fileLen) {
                    raf.seek(afterMoov)
                    copyRange(raf, out, fileLen - afterMoov)
                }
            }
        }
    }

    private fun appendCovrToMoov(moov: ByteArray, covrAtom: ByteArray): ByteArray {
        val udtaInfo = findChildBox(moov, 8, moov.size, "udta")
        if (udtaInfo != null) {
            val (udtaStart, udtaSize) = udtaInfo
            val metaInfo = findChildBox(moov, udtaStart + 8, udtaStart + udtaSize, "meta")
            if (metaInfo != null) {
                val (metaStart, metaSize) = metaInfo
                val ilstInfo = findChildBox(moov, metaStart + 12, metaStart + metaSize, "ilst")
                if (ilstInfo != null) {
                    val (ilstStart, ilstSize) = ilstInfo
                    val newIlstSize = (ilstSize + covrAtom.size).toInt()
                    val delta = covrAtom.size
                    val out = ByteArrayOutputStream(moov.size + delta)
                    out.write(moov, 0, ilstStart)
                    out.write(intToBytes(newIlstSize))
                    out.write(moov, ilstStart + 4, ilstSize - 4)
                    out.write(covrAtom)
                    out.write(moov, ilstStart + ilstSize, moov.size - (ilstStart + ilstSize))
                    val updated = out.toByteArray()
                    addDeltaToSize(updated, metaStart, delta)
                    addDeltaToSize(updated, udtaStart, delta)
                    addDeltaToSize(updated, 0, delta)
                    return updated
                }
            }
        }

        val ilstBox = box("ilst", covrAtom)
        val hdlrPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4))
            write(ByteArray(4))
            write("mdir".toByteArray(StandardCharsets.ISO_8859_1))
            write("appl".toByteArray(StandardCharsets.ISO_8859_1))
            write(ByteArray(8))
            write(0)
        }.toByteArray()
        val hdlrBox = box("hdlr", hdlrPayload)
        val metaPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4))
            write(hdlrBox)
            write(ilstBox)
        }.toByteArray()
        val metaBox = box("meta", metaPayload)
        val udtaBox = box("udta", metaBox)

        val delta = udtaBox.size
        val out = ByteArrayOutputStream(moov.size + delta)
        out.write(moov)
        out.write(udtaBox)
        val updated = out.toByteArray()
        addDeltaToSize(updated, 0, delta)
        return updated
    }

    private fun findChildBox(buf: ByteArray, start: Int, end: Int, targetType: String): Pair<Int, Int>? {
        var p = start
        while (p + 8 <= end) {
            val sz = bytesToInt(buf, p)
            if (sz < 8 || p + sz > end) break
            val tp = String(buf, p + 4, 4, StandardCharsets.ISO_8859_1)
            if (tp == targetType) return p to sz
            p += sz
        }
        return null
    }

    private fun addDeltaToSize(buf: ByteArray, boxOffset: Int, delta: Int) {
        val oldSize = bytesToInt(buf, boxOffset)
        val newBytes = intToBytes(oldSize + delta)
        for (i in 0..3) buf[boxOffset + i] = newBytes[i]
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        return ByteArrayOutputStream(total).apply {
            write(intToBytes(total))
            write(type.toByteArray(StandardCharsets.ISO_8859_1))
            write(payload)
        }.toByteArray()
    }

    private fun copyRange(raf: RandomAccessFile, out: java.io.OutputStream, length: Long) {
        val buf = ByteArray(64 * 1024)
        var rem = length
        while (rem > 0) {
            val toRead = minOf(rem, buf.size.toLong()).toInt()
            val read = raf.read(buf, 0, toRead)
            if (read <= 0) break
            out.write(buf, 0, read)
            rem -= read
        }
    }

    private fun intToBytes(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte()
    )

    private fun bytesToInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun bytesToLong(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFFL) shl 56) or
            ((b[off + 1].toLong() and 0xFFL) shl 48) or
            ((b[off + 2].toLong() and 0xFFL) shl 40) or
            ((b[off + 3].toLong() and 0xFFL) shl 32) or
            ((b[off + 4].toLong() and 0xFFL) shl 24) or
            ((b[off + 5].toLong() and 0xFFL) shl 16) or
            ((b[off + 6].toLong() and 0xFFL) shl 8) or
            (b[off + 7].toLong() and 0xFFL)
}
