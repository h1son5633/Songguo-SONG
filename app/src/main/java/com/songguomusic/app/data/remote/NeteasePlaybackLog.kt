package com.songguomusic.app.data.remote

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.SecureRandom
import java.util.UUID

/**
 * NCBL 客户端日志协议的纯 Kotlin 移植（源实现：Coda 的 NeteasePlaybackLog.swift；
 * wire format 出自 NeteaseCloudMusicApiEnhanced/api-enhanced 984cc021，MIT）。
 * 全程纯代码：ChaCha20 手写、zstd 用 raw-block 帧（不需要原生 zstd 库）、
 * RSA wrap 用 BigInteger modPow。协议细节逐项对齐源实现：
 * - 元数据用 PC 档案（appver 3.1.35.205293 / os=pc），与 Cookie 头同一套值；
 * - 记录体 = "<unix秒>\u0001<_plv|_pld>\u0001" + 排序键 JSON；
 * - 包体 = "NCBL" + LE u32 3 + LE u16 (74+元数据长) + 16B identifier + 32B wrapped key
 *   + LE u32 base + LE u32 (base+帧数-1) + LE u32 帧总长 + LE u16 0x4343
 *   + LE u16 加密元数据长 + 加密元数据（ChaCha20，key= wrapped key）+ 帧序列；
 * - 每帧 = LE u16 密文长 + LE u32 (base+帧序号) + ChaCha20 切片（key=原始 key，
 *   每帧都用同一个 counter——这是源实现的原样行为，照抄不改）；
 * - counter = LE32(identifier[12..16]) ushr 2，nonce = identifier[0..12]。
 */
internal object NeteasePlaybackLog {
    data class Song(
        val id: Long,
        val sourceId: Long,
        val durationSec: Int,
        val quality: String?,
        val fee: Int,
        val bitrateKbps: Int? = null,
    )

    enum class Event(val wire: String) { START("_plv"), FINISH("_pld") }

    class Upload(
        val body: ByteArray,
        val filename: String,
        val contentType: String,
        val cookieHeader: String,
    )

    private val random = SecureRandom()

    fun buildUpload(
        song: Song,
        event: Event,
        seconds: Int,
        completed: Boolean,
        cookies: Map<String, String>,
        deviceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Upload {
        require(song.id > 0 && !cookies["MUSIC_U"].isNullOrEmpty()) { "NCBL 缺少登录态" }
        val version = "3.1.35"
        // 与 Coda 同一张 PC 档案表：加密元数据与 Cookie 头共用，绝不混入其他客户端档案。
        val metadata = linkedMapOf(
            "JSESSIONID-WYYY" to (cookies["JSESSIONID-WYYY"] ?: ""),
            "MUSIC_U" to cookies.getValue("MUSIC_U"),
            "__csrf" to (cookies["__csrf"] ?: ""),
            "NMTID" to (cookies["NMTID"] ?: ""),
            "WEVNSM" to "1.0.0",
            "WNMCID" to (cookies["WNMCID"] ?: "${deviceId.take(6).lowercase()}.$nowMs.01.0"),
            "_iuqxldmzr_" to "33",
            "_ntes_nnid" to (cookies["_ntes_nnid"] ?: ","),
            "_ntes_nuid" to (cookies["_ntes_nuid"] ?: ""),
            "appver" to "$version.205293",
            "channel" to "netease",
            "clientSign" to (cookies["clientSign"] ?: ""),
            "deviceId" to deviceId,
            "mode" to "",
            "ntes_kaola_ad" to "1",
            "os" to "pc",
            "osver" to "Microsoft-Windows-10-Professional-build-19045-64bit",
        )
        val record = record(song, event, seconds, completed, nowMs, cookies["vipType"] ?: "")
        val metadataJson = JSONObject()
        metadata.forEach { (key, value) -> metadataJson.put(key, value) }
        val packet = encode(metadataJson.toString().toByteArray(Charsets.UTF_8), record)
        val filename = "op_${10_000 + random.nextInt(90_000)}_0_${(random.nextLong() and 0xFFFF_FFFFL).coerceAtLeast(1)}"
        val boundary = UUID.randomUUID().toString().replace("-", "").lowercase()
        val body = ByteArrayOutputStream().apply {
            write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\nContent-Type: multipart/form-data\r\n\r\n".toByteArray(Charsets.UTF_8))
            write(packet)
            write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        val headerCookies = metadata + ("__remember_me" to "true")
        val cookieHeader = headerCookies.keys.sorted().joinToString("; ") { "$it=${headerCookies[it]}" }
        return Upload(body, filename, "multipart/form-data; boundary=$boundary", cookieHeader)
    }

    internal fun record(
        song: Song,
        event: Event,
        seconds: Int,
        completed: Boolean,
        nowMs: Long,
        vipType: String,
    ): ByteArray {
        val fields = JSONObject()
            .put("mode", "circulation").put("download", 0).put("alg", "").put("status", "front")
            .put("id", song.id.toString()).put("type", "song").put("is_listentogether", 0)
            .put("source", "list").put("is_heart", 0).put("resource_ratio", "")
            .put("resource_time", maxOf(0, song.durationSec)).put("musiceffect_id", "")
            .put("app_mode", if (event == Event.START) 2 else 1)
            .put("vipType", vipType).put("fee", song.fee)
            .put("file", 4).put("rightSource", 0).put("sourceId", song.sourceId.toString())
            .put("sourcetype", "track").put("libra_abt", "").put("channel", "netease").put("curStartChannel", "")
        // 不伪造码率/会员/来源：未知就不写（与源实现一致）。
        song.quality?.let { fields.put("bitrate_level", it) }
        song.bitrateKbps?.takeIf { it > 0 }?.let { fields.put("bitrate", it) }
        if (event == Event.FINISH) {
            val elapsed = if (song.durationSec > 0) seconds.coerceIn(0, song.durationSec) else maxOf(0, seconds)
            fields.put("time", elapsed).put("realtime", elapsed)
            fields.put("end", if (completed) "playend" else "interrupt")
        }
        val prefix = "${nowMs / 1000}\u0001${event.wire}\u0001".toByteArray(Charsets.UTF_8)
        return prefix + fields.toString().toByteArray(Charsets.UTF_8)
    }

    internal fun encode(
        metadata: ByteArray,
        body: ByteArray,
        keyOverride: ByteArray? = null,
        uuidOverride: ByteArray? = null,
        sequenceOverride: Int? = null,
        compressedOverride: ByteArray? = null,
    ): ByteArray {
        val key = (keyOverride ?: randomBytes(32)).copyOf()
        require(key.size == 32 && metadata.size <= 65_535 - 74 && body.size <= 1_048_576) { "NCBL 输入不合法" }
        if ((key[0].toInt() and 0xFF) >= 0xa3) key[0] = 0xa2.toByte()
        val identifier = (uuidOverride ?: randomBytes(16)).copyOf()
        require(identifier.size == 16) { "NCBL identifier 不合法" }
        if (uuidOverride == null) {
            identifier[6] = ((identifier[6].toInt() and 0x0f) or 0x40).toByte()
            identifier[8] = ((identifier[8].toInt() and 0x3f) or 0x80).toByte()
        }
        val base = sequenceOverride ?: (little32(randomBytes(4), 0) and 0xFFFF)
        val wrapped = rsaWrap(key)
        val counter = little32(identifier, 12) ushr 2
        val nonce = identifier.copyOfRange(0, 12)
        val encryptedMetadata = chacha20(metadata, wrapped, nonce, counter)
        val compressed = compressedOverride ?: zstdFrame(body)
        val frames = ByteArrayOutputStream()
        var count = 0
        var offset = 0
        while (offset < compressed.size) {
            val slice = compressed.copyOfRange(offset, minOf(offset + 0x8000, compressed.size))
            val cipher = chacha20(slice, key, nonce, counter)
            frames.writeLE16(cipher.size)
            frames.writeLE32(base + count)
            frames.write(cipher)
            count++
            offset += 0x8000
        }
        val out = ByteArrayOutputStream()
        out.write("NCBL".toByteArray(Charsets.US_ASCII))
        out.writeLE32(3)
        out.writeLE16(74 + metadata.size)
        out.write(identifier)
        out.write(wrapped)
        out.writeLE32(base)
        out.writeLE32(base + count - 1)
        out.writeLE32(frames.size())
        out.writeLE16(0x4343)
        out.writeLE16(encryptedMetadata.size)
        out.write(encryptedMetadata)
        out.write(frames.toByteArray())
        return out.toByteArray()
    }

    private fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    /**
     * 标准的 zstd 帧、raw block（不压缩）：小日志不需要熵编码，
     * raw block 避免引入原生 zstd 库，同时保持 NCBL 摄取端预期的帧格式。
     * 描述符：单段、4 字节内容长度、无字典/校验和。
     */
    internal fun zstdFrame(data: ByteArray): ByteArray {
        require(data.size <= 1_048_576)
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte(), 0xa0.toByte()))
        out.writeLE32(data.size)
        var offset = 0
        while (true) {
            val count = minOf(128 * 1024, data.size - offset)
            val last = offset + count == data.size
            val block = (count shl 3) or (if (last) 1 else 0)
            out.write(block and 0xFF)
            out.write((block ushr 8) and 0xFF)
            out.write((block ushr 16) and 0xFF)
            out.write(data, offset, count)
            offset += count
            if (last) break
        }
        return out.toByteArray()
    }

    internal fun little32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    internal fun chacha20(data: ByteArray, key: ByteArray, nonce: ByteArray, counter: Int): ByteArray {
        require(key.size == 32 && nonce.size == 12)
        fun rotate(value: Int, bits: Int): Int = (value shl bits) or (value ushr (32 - bits))
        fun round(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
            s[a] += s[b]; s[d] = rotate(s[d] xor s[a], 16)
            s[c] += s[d]; s[b] = rotate(s[b] xor s[c], 12)
            s[a] += s[b]; s[d] = rotate(s[d] xor s[a], 8)
            s[c] += s[d]; s[b] = rotate(s[b] xor s[c], 7)
        }
        val output = ByteArray(data.size)
        var offset = 0
        while (offset < data.size) {
            val state = IntArray(16)
            state[0] = 0x61707865; state[1] = 0x3320646e; state[2] = 0x79622d32; state[3] = 0x6b206574
            for (index in 0 until 8) state[4 + index] = little32(key, index * 4)
            state[12] = counter + offset / 64
            state[13] = little32(nonce, 0); state[14] = little32(nonce, 4); state[15] = little32(nonce, 8)
            val work = state.copyOf()
            repeat(10) {
                round(work, 0, 4, 8, 12); round(work, 1, 5, 9, 13)
                round(work, 2, 6, 10, 14); round(work, 3, 7, 11, 15)
                round(work, 0, 5, 10, 15); round(work, 1, 6, 11, 12)
                round(work, 2, 7, 8, 13); round(work, 3, 4, 9, 14)
            }
            val blockLength = minOf(64, data.size - offset)
            for (index in 0 until blockLength) {
                val word = work[index / 4] + state[index / 4]
                output[offset + index] =
                    (data[offset + index].toInt() xor ((word ushr ((index % 4) * 8)) and 0xFF)).toByte()
            }
            offset += 64
        }
        return output
    }

    /**
     * 固定 256 位模数、指数 65537 的 RSA wrap。
     * 从源实现的 limb 算术推导：base 就是 key 字节的大端整数（limb 顺序与 BigInteger(1, key) 等价），
     * 结果为 32 字节大端。key[0] < 0xa3 的前置条件由 encode 保证（base 恒小于模数）。
     */
    internal fun rsaWrap(key: ByteArray): ByteArray {
        require(key.size == 32 && (key[0].toInt() and 0xFF) < 0xa3)
        val result = BigInteger(1, key).modPow(BigInteger.valueOf(65_537), RSA_MODULUS)
        val raw = result.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size < 32 -> ByteArray(32 - raw.size) + raw
            else -> raw.copyOfRange(raw.size - 32, raw.size)
        }
    }

    private val RSA_MODULUS: BigInteger = run {
        val limbs = longArrayOf(
            0x5cb4139d, 0x89b31c1d, 0xfa5d7aab, 0x5c564879,
            0xf263b90d, 0x3fec2fbc, 0x6ff9bc8a, 0xfd90bd46,
        )
        var value = BigInteger.ZERO
        for (index in 7 downTo 0) value = value.shiftLeft(32).or(BigInteger.valueOf(limbs[index]))
        value
    }

    private fun ByteArrayOutputStream.writeLE16(value: Int) {
        write(value and 0xFF); write((value ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeLE32(value: Int) {
        write(value and 0xFF); write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF); write((value ushr 24) and 0xFF)
    }
}
