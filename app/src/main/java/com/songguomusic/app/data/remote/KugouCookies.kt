package com.songguomusic.app.data.remote

import java.net.URLDecoder
import okio.ByteString.Companion.encodeUtf8

// QR responses also contain profile text. Only these session fields belong on the wire.
private val kugouRequestFields = setOf(
    "userid", "kugooid", "kugouid", "token", "t", "kugoo", "kugou",
    "kg_mid", "mid", "kg_dfid", "dfid", "kugou_api_mid", "kugou_api_guid", "kugou_api_mac", "kugou_api_dev",
    "vip_type", "viptype", "vip_token", "viptoken", "role",
)
private val cookieFieldName = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+")
private val strayPercent = Regex("%(?![A-Fa-f0-9]{2})")
private const val HEX = "0123456789ABCDEF"

internal fun cookieMap(cookie: String): Map<String, String> = cookie.split(';').mapNotNull { part ->
    val index = part.indexOf('=')
    if (index <= 0) null else part.substring(0, index).trim() to part.substring(index + 1).trim()
}.toMap()

internal fun decodeKugouCookieValue(value: String): String {
    if ('%' !in value) return value
    return URLDecoder.decode(strayPercent.replace(value, "%25").replace("+", "%2B"), "UTF-8")
}

internal class KugouAuth(val userId: String, val token: String, val mid: String, val dfid: String, val edition: KugouClientEdition)

private fun kugouIdentity(fields: Map<String, String>, requireAccount: Boolean): KugouAuth {
    val webCookie = fields["KuGoo"] ?: fields["kugou"] ?: fields["Kugou"]
    val web = webCookie?.let { cookieMap(decodeKugouCookieValue(it).replace('&', ';')) }.orEmpty()
    val userId = (fields["userid"] ?: fields["UserId"] ?: fields["KugooID"] ?: fields["kugouID"]
        ?: web["KugooID"] ?: web["kugouID"] ?: web["userid"] ?: web["uid"]).orEmpty().filter(Char::isDigit)
    val token = (fields["token"] ?: fields["Token"] ?: fields["t"] ?: fields["T"] ?: web["t"] ?: web["token"]).orEmpty()
    if (requireAccount) check(userId.isNotBlank() && token.isNotBlank()) { "酷狗登录缺少 userid/token" }
    val mid = fields["kg_mid"] ?: fields["KG_MID"] ?: fields["KUGOU_API_MID"] ?: fields["mid"]
        ?: userId.takeIf(String::isNotEmpty)?.let { "songguo-kugou:$it".encodeUtf8().md5().hex() }.orEmpty()
    val dfid = fields["kg_dfid"] ?: fields["KG_DFID"] ?: fields["dfid"] ?: fields["DFID"] ?: "-"
    return KugouAuth(userId, token, mid, dfid, KugouClientEdition.fromStoredValue(fields[KugouClientEdition.CookieKey]))
}

internal fun kugouAuth(cookie: String): KugouAuth = kugouIdentity(cookieMap(cookie), requireAccount = true)

private fun kugouSessionFields(cookie: String, requireAccount: Boolean): Map<String, String> {
    val fields = cookieMap(cookie).toMutableMap()
    val auth = kugouIdentity(fields, requireAccount)
    fun addAliases(value: String, first: String, second: String) {
        if (value.isNotBlank()) {
            fields.putIfAbsent(first, value)
            fields.putIfAbsent(second, value)
        }
    }
    addAliases(auth.userId, "userid", "KugooID")
    addAliases(auth.token, "token", "t")
    addAliases(auth.mid, "kg_mid", "mid")
    addAliases(auth.dfid, "kg_dfid", "dfid")
    return fields
}

/** In-process adapters also use the saved client edition to choose their API. */
internal fun kugouSessionCookie(cookie: String): String = kugouSessionFields(cookie, requireAccount = true)
    .entries.joinToString("; ") { (name, value) -> "$name=$value" }

internal fun kugouRequestCookie(cookie: String): String = kugouRequestCookie(kugouSessionFields(cookie, requireAccount = false))

/** QR creation and polling have device cookies before a user has signed in. */
internal fun kugouRequestCookie(fields: Map<String, String>): String = fields.entries.asSequence()
    .filter { (name, value) -> name.lowercase() in kugouRequestFields && cookieFieldName.matches(name) && value.isNotBlank() }
    .joinToString("; ") { (name, value) -> "$name=${encodeKugouCookieValue(value)}" }

/** Preserve QR profile values as individual fields in the existing encrypted session format. */
internal fun kugouQrSessionCookie(fields: Map<String, String>): String = fields.entries.asSequence()
    .filter { (name, value) -> cookieFieldName.matches(name) && value.isNotBlank() }
    .sortedBy { it.key }
    .joinToString("; ") { (name, value) ->
        // JSON profile strings are literal text, while opaque credentials may already contain escapes.
        val stored = if (name.lowercase() in kugouRequestFields) value else value.replace("%", "%25")
        "$name=${encodeKugouCookieValue(stored)}"
    }

private fun isCookieOctet(c: Int): Boolean = c in 0x21..0x7e && c != 0x22 && c != 0x2c && c != 0x3b && c != 0x5c

private fun encodeKugouCookieValue(value: String): String {
    if (value.all { isCookieOctet(it.code) }) return value
    return buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xff
            if (isCookieOctet(c)) append(c.toChar()) else {
                append('%')
                append(HEX[c ushr 4])
                append(HEX[c and 15])
            }
        }
    }
}
