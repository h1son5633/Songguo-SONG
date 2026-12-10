package com.songguomusic.app.data.remote

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KugouCookiesTest {
    private fun requestFields(header: String): Map<String, String> {
        val request = Request.Builder().url("https://example.invalid/").header("Cookie", header).build()
        return cookieMap(requireNotNull(request.header("Cookie")))
    }

    @Test
    fun savedLoginWithChineseOrEmojiUsesOnlyAccountAndDeviceFields() {
        val credentials = "userid=42; token=sample+key==; KG_MID=device; KG_DFID=registered"
        for (nickname in listOf("示例听众", "🎶", "%E7%A4%BA%E4%BE%8B", "ASCII")) {
            val stored = "$credentials; nickname=$nickname; pic=https://example.invalid/头像; signature=个人简介"
            val session = kugouSessionCookie(stored)
            assertEquals(nickname, cookieMap(session)["nickname"])
            assertEquals(kugouRequestCookie(credentials), kugouRequestCookie(session))
            val wire = requestFields(kugouRequestCookie(stored))
            assertEquals("42", wire["KugooID"])
            assertEquals("sample+key==", wire["t"])
            assertEquals("device", wire["mid"])
            assertEquals("registered", wire["dfid"])
            assertFalse(wire.keys.any { it in setOf("nickname", "pic", "signature") })
        }
    }

    @Test
    fun compoundWebLoginKeepsEscapesAndResolvesAliasesForBothEditions() {
        val compound = "uid%3D42%26t%3Dsample+key%3D"
        for (edition in KugouClientEdition.entries) {
            val stored = "KuGoo=$compound; ${KugouClientEdition.CookieKey}=${edition.storedValue}"
            val session = kugouSessionCookie(stored)
            val auth = kugouAuth(session)
            assertEquals(edition, auth.edition)
            assertEquals(edition, KugouClientEdition.fromCookie(session))
            assertEquals("42", auth.userId)
            assertEquals("sample+key=", auth.token)
            val wire = requestFields(kugouRequestCookie(stored))
            assertEquals(compound, wire["KuGoo"])
            assertEquals(auth.token, wire["token"])
            assertEquals(auth.token, wire["t"])
            assertTrue(auth.mid.matches(Regex("[a-f0-9]{32}")))
            assertEquals(auth.mid, wire["kg_mid"])
            assertEquals("-", wire["kg_dfid"])
            assertFalse(wire.containsKey(KugouClientEdition.CookieKey))
        }
    }

    @Test
    fun qrDeviceRequestsWorkBeforeLoginAndKeepMembershipFromTheResponse() {
        val device = mapOf("KUGOU_API_GUID" to "guid", "KUGOU_API_MID" to "mid", "KUGOU_API_MAC" to "mac", "KUGOU_API_DEV" to "dev")
        assertEquals(device, requestFields(kugouRequestCookie(device)))
        val membership = mapOf("vip_type" to "3", "vip_token" to "sample%2B+/=")
        val fields = device + membership + mapOf("userid" to "42", "token" to "sample", "nickname" to "示例🎶", "new_profile_field" to "显示资料")
        val expected = device + membership + mapOf("userid" to "42", "token" to "sample")
        assertEquals(expected, requestFields(kugouRequestCookie(fields)))
        val wire = requestFields(kugouRequestCookie(kugouQrSessionCookie(fields)))
        expected.forEach { (key, value) -> assertEquals(value, wire[key]) }
        assertFalse(wire.containsKey("new_profile_field"))
    }

    @Test
    fun qrProfileDelimitersAndLiteralPercentSurviveLocalStorage() {
        val nickname = "早场;晚场=现场 + 100% 🎶"
        val fields = mapOf("nickname" to nickname, "avatarUrl" to "https://example.invalid/图;片", "userid" to "42", "token" to "key")
        val stored = cookieMap(kugouSessionCookie(kugouQrSessionCookie(fields)))
        assertEquals(nickname, decodeKugouCookieValue(stored.getValue("nickname")))
        assertEquals(fields["avatarUrl"], decodeKugouCookieValue(stored.getValue("avatarUrl")))
        assertFalse(stored.containsKey("晚场"))
        assertEquals("key", requestFields(kugouRequestCookie(fields))["token"])
    }

    @Test
    fun freshQrProfileTreatsPercentEscapesAsLiteralTextAndLegacyProfilesStillDecode() {
        val profile = mapOf("nickname" to "现场%41 / %FF", "pic" to "https://example.invalid/art%2Flarge")
        val stored = cookieMap(kugouQrSessionCookie(profile + mapOf("vip_token" to "sample%2B")))
        profile.forEach { (key, text) -> assertEquals(text, decodeKugouCookieValue(stored.getValue(key))) }
        assertEquals("sample%2B", stored["vip_token"])
        assertEquals("示例+", decodeKugouCookieValue("%E7%A4%BA%E4%BE%8B+"))
    }

    @Test
    fun cookieValuesUseUtf8EscapesWithoutReencodingExistingEscapes() {
        val header = kugouRequestCookie(mapOf("viptoken" to "A%2F+中🎵; B", "备注" to "资料"))
        assertEquals(mapOf("viptoken" to "A%2F+%E4%B8%AD%F0%9F%8E%B5%3B%20B"), requestFields(header))
    }
}
