package com.songguomusic.app.data.remote.catalog

import com.songguomusic.app.data.model.MusicSource
import com.songguomusic.app.data.model.Song
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class QqPlaylistPlaybackTest {
    private fun track(raw: String) = requireNotNull(parseQqCatalogSong(Json.parseToJsonElement(raw).jsonObject))

    @Test fun playlistAndSearchKeepTheSameAudioFileAndDuration() {
        val playlist = track("""{"songid":42,"songmid":"003TrackABC","songname":"Song","strMediaMid":"002AudioXYZ","interval":0,"playtime":214,"pay":{"payplay":1}}""")
        val search = track("""{"id":42,"mid":"003TrackABC","name":"Song","file":{"media_mid":"002AudioXYZ"},"interval":214,"pay":{"pay_play":1}}""")
        assertEquals(search.stableKey, playlist.stableKey)
        assertEquals("002AudioXYZ", playlist.platformData["media_mid"])
        assertEquals(search.platformData["media_mid"], playlist.platformData["media_mid"])
        assertEquals(214_000L, playlist.durationMs)
        assertEquals(search.platformData["pay_play"], playlist.platformData["pay_play"])
    }

    @Test fun missingFileIsKeptDistinctFromTheSongMid() {
        val playlist = track("""{"songid":42,"songmid":"003TrackABC","songname":"Song","file":{"media_mid":"0"}}""")
        assertNull(playlist.platformData["media_mid"])
    }

    private val numericQueueRow = Song(
        id = 9_001L, title = "Song", artist = "Saved artist", album = "Saved album", albumId = 71L,
        durationMs = 0L, path = null, dateAddedSec = 123L, track = 3, source = MusicSource.QQ,
        remoteId = "42", remoteArtworkUrl = "https://example.invalid/cover", isTrial = true,
        platformData = mapOf("songmid" to "42", "album_mid" to "001SavedAlbum"),
    )
    private val legacyFileRow = numericQueueRow.copy(
        remoteId = "003TrackABC", durationMs = 180_000L,
        platformData = mapOf("songid" to "42", "songmid" to "003TrackABC", "media_mid" to "003TrackABC", "songtype" to "1"),
    )
    private val requests = mutableListOf<JsonObject>()

    private fun detailProvider(trackInfo: String): QqCatalogProvider {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            requireNotNull(request.body).writeTo(buffer)
            requests += Json.parseToJsonElement(buffer.readUtf8()).jsonObject.getValue("req").jsonObject
            val body = """{"code":0,"req":{"code":0,"data":{"track_info":$trackInfo}}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return QqCatalogProvider(CatalogHttp(client, Json))
    }

    private fun assertDetailRequests(vararg params: String) {
        val expected = params.map { param ->
            Json.parseToJsonElement("""{"module":"music.pf_song_detail_svr","method":"get_song_detail_yqq","param":$param}""")
        }
        assertEquals(expected, requests)
    }

    @Test fun legacyFileMidCopiedFromSongMidTriggersLookupByOriginalMid() = runBlocking {
        val provider = detailProvider("""{"id":42,"mid":"003TrackABC","name":"Song","file":{"media_mid":"002AudioXYZ"},"interval":214}""")
        val result = provider.playbackMetadata(legacyFileRow)
        assertDetailRequests("""{"song_mid":"003TrackABC","song_type":1}""")
        assertEquals("002AudioXYZ", result.qqFileMid)
        assertEquals(214_000L, result.durationMs)
    }

    @Test fun numericLookupKeepsTheOriginalQueueRowAndAddsPlaybackFields() = runBlocking {
        val provider = detailProvider("""{"id":42,"mid":"003TrackABC","name":"Updated title","file":{"media_mid":"002AudioXYZ"},"interval":214}""")
        val result = provider.playbackMetadata(numericQueueRow)
        assertDetailRequests("""{"song_id":42,"song_type":0}""")
        assertEquals(numericQueueRow.stableKey, result.stableKey)
        assertEquals(numericQueueRow, result.copy(durationMs = numericQueueRow.durationMs, platformData = numericQueueRow.platformData))
        assertEquals("001SavedAlbum", result.platformData["album_mid"])
        assertEquals("003TrackABC", result.qqTrackMid)
        assertEquals("002AudioXYZ", result.qqFileMid)
        assertEquals(214_000L, result.durationMs)
    }

    @Test fun sameTitleAndNumericIdCannotSubstituteAnotherSongMid() {
        val provider = detailProvider("""{"id":42,"mid":"004OtherMID","name":"Song","file":{"media_mid":"002OtherFile"},"interval":214}""")
        assertThrows(CatalogLoadException::class.java) { runBlocking { provider.playbackMetadata(legacyFileRow) } }
        assertDetailRequests("""{"song_mid":"003TrackABC","song_type":1}""")
    }

    @Test fun conflictingNumericIdIsRejectedForBothLookupForms() {
        val provider = detailProvider("""{"id":43,"mid":"003TrackABC","name":"Song","file":{"media_mid":"002OtherFile"},"interval":214}""")
        for (row in listOf(numericQueueRow, legacyFileRow)) {
            assertThrows(CatalogLoadException::class.java) { runBlocking { provider.playbackMetadata(row) } }
        }
        assertDetailRequests("""{"song_id":42,"song_type":0}""", """{"song_mid":"003TrackABC","song_type":1}""")
    }

    @Test fun completeRowsIncludingExplicitlyEqualMidsSkipDetailRequests() = runBlocking {
        val provider = detailProvider("{}")
        for (fileMid in listOf("002AudioXYZ", "003TrackABC")) {
            val row = track("""{"id":42,"mid":"003TrackABC","name":"Song","file":{"media_mid":"$fileMid"},"interval":214}""")
            val result = provider.playbackMetadata(row)
            assertEquals(row, result)
            assertEquals(fileMid, result.qqFileMid)
        }
        assertDetailRequests()
    }
}
