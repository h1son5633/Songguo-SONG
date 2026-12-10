package com.songguomusic.app.data.remote.catalog

import com.songguomusic.app.data.model.CatalogAlbum
import com.songguomusic.app.data.model.CatalogAlbumDetail
import com.songguomusic.app.data.model.CatalogArtist
import com.songguomusic.app.data.model.CatalogArtistDetail
import com.songguomusic.app.data.model.CatalogPage
import com.songguomusic.app.data.model.MusicSource
import com.songguomusic.app.data.model.Song
import com.songguomusic.app.data.model.SongCatalogReferences
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Public QQ Music metadata only. Song playback and membership checks stay in the player. */
@Singleton
class QqCatalogProvider @Inject constructor(private val http: CatalogHttp) : CatalogProvider {
    override val source = MusicSource.QQ

    override suspend fun searchArtists(query: String, offset: Int, limit: Int): CatalogPage<CatalogArtist> {
        val keyword = query.trim()
        if (keyword.isEmpty()) return CatalogPage(emptyList(), total = 0)
        val start = offset.coerceAtLeast(0)
        val size = limit.coerceIn(1, 100)
        val data = request("music.search.SearchCgiService", "DoSearchForQQMusicDesktop", buildJsonObject {
            put("query", keyword)
            put("num_per_page", size)
            put("page_num", start / size + 1)
            put("search_type", 1)
        }, search = true)
        return parseQqArtistSearchPage(data, start, size)
    }

    override suspend fun searchAlbums(query: String, offset: Int, limit: Int): CatalogPage<CatalogAlbum> {
        val keyword = query.trim()
        if (keyword.isEmpty()) return CatalogPage(emptyList(), total = 0)
        val start = offset.coerceAtLeast(0)
        val size = limit.coerceIn(1, 100)
        val data = request("music.search.SearchCgiService", "DoSearchForQQMusicDesktop", buildJsonObject {
            put("query", keyword)
            put("num_per_page", size)
            put("page_num", start.toLong() / size + 1L)
            put("search_type", 2)
        }, search = true)
        return parseQqAlbumSearchPage(data, start, size)
    }

    override suspend fun getArtist(artist: CatalogArtist): CatalogArtistDetail {
        requireArtist(artist)
        return parseQqArtistDetail(artistData(artist, 0, 1), artist)
    }

    override suspend fun getArtistSongs(artist: CatalogArtist, offset: Int, limit: Int): CatalogPage<Song> {
        requireArtist(artist)
        val start = offset.coerceAtLeast(0)
        val size = limit.coerceIn(1, 100)
        val data = artistData(artist, start, size)
        parseQqArtistDetail(data, artist) // Do not accept a different/default singer from the server.
        return parseQqCatalogSongPage(data, "songlist", "total_song", start, size)
    }

    override suspend fun getArtistAlbums(
        artist: CatalogArtist,
        offset: Int,
        limit: Int,
    ): CatalogPage<CatalogAlbum> {
        requireArtist(artist)
        val start = offset.coerceAtLeast(0)
        val size = limit.coerceIn(1, 100)
        val data = request("music.musichallAlbum.AlbumListServer", "GetAlbumList", buildJsonObject {
            put("singerMid", artist.id)
            put("order", 0) // Official newest-first order, not popularity order.
            put("begin", start)
            put("num", size)
            put("songNumTag", 1)
        })
        val rows = data.qqArray("albumList") ?: throw qqInvalidCatalog()
        val albums = rows.mapNotNull { (it as? JsonObject)?.let { item -> parseQqCatalogAlbum(item, listOf(artist)) } }
        qqRequireParsedRows(rows, albums)
        return qqCatalogPage(albums.distinctBy { it.stableKey }, start, rows.size, size, data.qqCount("total"))
    }

    override suspend fun getAlbum(album: CatalogAlbum): CatalogAlbumDetail = coroutineScope {
        requireAlbum(album)
        // Numeric legacy references first resolve their canonical MID from the album itself.
        // MID references can load metadata and tracks concurrently without an extra request.
        val tracks = if (qqMid(album.id) != null) async { getAlbumSongs(album, 0, 100) } else null
        val (parsed, description) = albumMetadata(album)
        val page = tracks?.await() ?: getAlbumSongs(parsed, 0, 100)
        CatalogAlbumDetail(
            album = parsed.copy(songCount = page.total ?: parsed.songCount),
            songs = page,
            description = description,
        )
    }

    override suspend fun getAlbumSongs(album: CatalogAlbum, offset: Int, limit: Int): CatalogPage<Song> {
        requireAlbum(album)
        val target = if (qqMid(album.id) != null) album else albumMetadata(album).first
        val start = offset.coerceAtLeast(0)
        val size = limit.coerceIn(1, 100)
        val data = request("music.musichallAlbum.AlbumSongList", "GetAlbumSongList", buildJsonObject {
            put("albumMid", target.id)
            target.secondaryId?.toLongOrNull()?.takeIf { it > 0 }?.let { put("albumID", it) }
            put("begin", start)
            put("num", size)
            put("order", 2) // Album track order, including multi-disc order supplied by QQ.
        })
        data.qqText("albumMid")?.takeIf { it != target.id }?.let { throw qqInvalidCatalog() }
        return parseQqCatalogSongPage(data, "songList", "totalNum", start, size)
    }

    override suspend fun resolveSongReferences(song: Song): SongCatalogReferences {
        if (song.source != source) throw CatalogLoadException("这首歌曲不属于 QQ 音乐")
        val existingArtists = song.catalogArtists.filter { it.source == source && qqMid(it.id) != null }
        val existingAlbum = song.catalogAlbum?.takeIf { it.source == source && qqAlbumIdentity(it.id) != null }
        if (existingArtists.isNotEmpty() && existingAlbum != null) {
            return SongCatalogReferences(existingArtists, existingAlbum)
        }
        if (song.qqTrackMid == null && song.qqTrackNumber == null) {
            if (existingArtists.isNotEmpty() || existingAlbum != null) return SongCatalogReferences(existingArtists, existingAlbum)
            throw CatalogLoadException("这首 QQ 音乐歌曲缺少平台标识，暂时无法查看歌手或专辑")
        }
        val parsed = trackDetail(song)
        return SongCatalogReferences(parsed.catalogArtists.ifEmpty { existingArtists }, parsed.catalogAlbum ?: existingAlbum)
    }

    internal suspend fun playbackMetadata(song: Song): Song {
        if (song.qqTrackMid != null && song.qqFileMid != null && song.durationMs > 0) return song
        val detail = trackDetail(song)
        // Keep the queue and favorites keys, including numeric IDs from older playlists.
        return song.copy(
            platformData = song.platformData + detail.platformData,
            durationMs = detail.durationMs.takeIf { it > 0 } ?: song.durationMs,
        )
    }

    private suspend fun trackDetail(song: Song): Song {
        val mid = song.qqTrackMid
        val number = song.qqTrackNumber
        if (song.source != source || (mid == null && number == null)) throw qqInvalidCatalog()
        val data = request("music.pf_song_detail_svr", "get_song_detail_yqq", buildJsonObject {
            if (mid != null) put("song_mid", mid) else put("song_id", requireNotNull(number))
            put("song_type", song.platformData["songtype"]?.toIntOrNull() ?: 0)
        })
        val parsed = data.qqObj("track_info")?.let(::parseQqCatalogSong) ?: throw qqInvalidCatalog()
        if (mid != null && parsed.qqTrackMid != mid) throw qqInvalidCatalog()
        if (number != null && (mid == null || parsed.qqTrackNumber != null) && parsed.qqTrackNumber != number) throw qqInvalidCatalog()
        return parsed
    }

    private suspend fun artistData(artist: CatalogArtist, offset: Int, limit: Int): JsonObject =
        request("music.web_singer_info_svr", "get_singer_detail_info", buildJsonObject {
            put("sort", 5)
            put("singermid", artist.id)
            put("sin", offset)
            put("num", limit)
        })

    private suspend fun albumMetadata(album: CatalogAlbum): Pair<CatalogAlbum, String> {
        val mid = qqMid(album.id)
        val data = request("music.musichallAlbum.AlbumInfoServer", "GetAlbumDetail", buildJsonObject {
            if (mid != null) put("albumMid", mid) else put("albumID", album.id.toLong())
        })
        val info = data.qqObj("basicInfo") ?: throw qqInvalidCatalog()
        val artists = data.qqObj("singer")?.qqArray("singerList").orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(::parseQqCatalogArtist) }
        val parsed = parseQqCatalogAlbum(info, artists) ?: throw qqInvalidCatalog()
        if (qqMid(parsed.id) == null ||
            (mid != null && parsed.id != mid) ||
            (mid == null && parsed.secondaryId?.toLongOrNull() != album.id.toLongOrNull())
        ) throw qqInvalidCatalog()
        return parsed to qqCatalogText(info.qqText("desc").orEmpty())
    }

    private suspend fun request(module: String, method: String, param: JsonObject, search: Boolean = false): JsonObject {
        val root = http.postJson(QQ_CATALOG_URL, buildJsonObject {
            put("comm", buildJsonObject {
                put("ct", if (search) 19 else 24)
                put("cv", if (search) 1859 else 0)
                put("uin", 0)
            })
            put("req", buildJsonObject {
                put("module", module)
                put("method", method)
                put("param", param)
            })
        }, referer = "https://y.qq.com/", headers = mapOf("User-Agent" to QQ_CATALOG_USER_AGENT))
        return qqCatalogResponseData(root)
    }

    private fun requireArtist(artist: CatalogArtist) {
        if (artist.source != source || qqMid(artist.id) == null) throw CatalogLoadException("缺少有效的 QQ 音乐歌手标识")
    }

    private fun requireAlbum(album: CatalogAlbum) {
        if (album.source != source || qqAlbumIdentity(album.id) == null) throw CatalogLoadException("缺少有效的 QQ 音乐专辑标识")
    }
}

internal val Song.qqTrackMid: String?
    get() = sequenceOf(platformData["songmid"], remoteId).firstNotNullOfOrNull(::qqMid)

private val Song.qqTrackNumber: Long?
    get() = sequenceOf(platformData["songid"], remoteId, platformData["songmid"])
        .firstNotNullOfOrNull { it?.toLongOrNull()?.takeIf { number -> number > 0 } }

// Older cached rows filled a missing file MID with the song MID. Only QQ can confirm that pair.
private const val QQ_EXPLICIT_FILE_MID = "qq_explicit_file_mid"
internal val Song.qqFileMid: String?
    get() = qqMid(platformData["media_mid"])?.takeIf { it != qqTrackMid || platformData[QQ_EXPLICIT_FILE_MID] == "1" }

/** Song metadata shared by QQ playlists, search, album and artist tracks. */
internal fun parseQqCatalogSong(raw: JsonObject): Song? {
    val item = raw.qqObj("songInfo") ?: raw.qqObj("track_info") ?: raw.qqObj("Track") ?: raw.qqObj("musicData") ?: raw
    val mid = qqMid(item.qqText("songmid")) ?: qqMid(item.qqText("mid"))
    val numericId = item.qqPositiveId("songid", "id", "songmid", "mid")
    val remoteId = mid ?: numericId ?: return null
    val title = qqCatalogText(item.qqFirstText("name", "songname", "title").orEmpty())
    if (title.isBlank()) return null
    val artists = item.qqArray("singer").orEmpty().mapNotNull { (it as? JsonObject)?.let(::parseQqCatalogArtist) }
        .distinctBy { it.stableKey }
    val displayArtists = item.qqArray("singer").orEmpty().mapNotNull { (it as? JsonObject)?.qqFirstText("name", "singerName", "title") }
    val artistName = qqCatalogText(displayArtists.joinToString("/").ifBlank {
        item.qqFirstText("singername", "singer").orEmpty()
    })
    val nestedAlbum = item.qqObj("album")
    val albumMid = qqMid(nestedAlbum?.qqFirstText("mid", "albumMid") ?: item.qqFirstText("albummid", "diskid"))
    val albumNumericId = nestedAlbum?.qqPositiveId("id", "albumID") ?: item.qqPositiveId("albumid", "albumID")
    val albumName = qqCatalogText(nestedAlbum?.qqFirstText("name", "title", "albumName")
        ?: item.qqFirstText("albumname", "diskname").orEmpty())
    val album = (albumMid ?: albumNumericId)?.let {
        CatalogAlbum(
            source = MusicSource.QQ, id = it, name = albumName, artistName = artistName,
            artworkUrl = (nestedAlbum?.qqText("pmid") ?: albumMid)?.let(::qqAlbumArtwork),
            secondaryId = albumNumericId, releaseDate = nestedAlbum?.qqFirstText("time_public", "publishDate"),
            artists = artists,
        )
    }
    val file = item.qqObj("file")
    val mediaMid = sequenceOf(
        file?.qqText("media_mid"), file?.qqText("mediaMid"),
        item.qqText("strMediaMid"), item.qqText("media_mid"), item.qqText("mediaMid"),
    ).firstNotNullOfOrNull(::qqMid)
    // The legacy directory wrapper's type describes its row format. The track's own type
    // is available beside file on the newer track schema.
    val songType = item.qqCount("songtype") ?: item.qqCount("song_type")
        ?: if (file != null) item.qqCount("type") else null
    val seconds = item.qqPositiveId("interval", "playtime")?.toLongOrNull() ?: 0L
    val payPlay = item.qqObj("pay")?.qqFirstText("pay_play", "payplay") ?: item.qqFirstText("pay_play", "payplay")
    return Song(
        id = numericId?.toLongOrNull() ?: qqStableId("QQ:$remoteId"),
        title = title, artist = artistName, album = albumName,
        albumId = albumNumericId?.toLongOrNull() ?: qqStableId("QQ_ALBUM:${albumMid.orEmpty()}"),
        durationMs = seconds.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L,
        path = null, dateAddedSec = 0L, track = item.qqCount("index_album") ?: 0,
        source = MusicSource.QQ, remoteId = remoteId, remoteArtworkUrl = album?.artworkUrl,
        platformData = buildMap {
            mid?.let { put("songmid", it) }
            numericId?.let { put("songid", it) }
            mediaMid?.let {
                put("media_mid", it)
                if (it == mid) put(QQ_EXPLICIT_FILE_MID, "1")
            }
            songType?.let { put("songtype", it.toString()) }
            albumMid?.let { put("album_mid", it) }
            albumNumericId?.let { put("album_id", it) }
            payPlay?.toLongOrNull()?.let { put("pay_play", it.toString()) }
        },
        catalogArtists = artists, catalogAlbum = album,
    )
}

internal fun parseQqCatalogArtist(item: JsonObject): CatalogArtist? {
    val mid = qqMid(item.qqFirstText("singerMID", "singerMid", "mid")) ?: return null
    val name = qqCatalogText(item.qqFirstText("singerName", "name", "title").orEmpty())
    if (name.isBlank()) return null
    val image = item.qqFirstText("singerPic", "pic", "picurl")?.let(::qqHttpsUrl)
        ?: qqArtistArtwork(item.qqText("pmid") ?: mid)
    return CatalogArtist(
        MusicSource.QQ, mid, name, image, item.qqPositiveId("singerID", "singerId", "id"),
        songCount = item.qqCount("songNum"), albumCount = item.qqCount("albumNum"),
        aliases = listOfNotNull(item.qqFirstText("transName", "other_name")?.let(::qqCatalogText)?.takeIf { it != name && it.isNotBlank() }),
    )
}

internal fun parseQqCatalogAlbum(item: JsonObject, artists: List<CatalogArtist> = emptyList()): CatalogAlbum? {
    val mid = qqMid(item.qqFirstText("albumMid", "albumMID", "albummid", "mid"))
    val numericId = item.qqPositiveId("albumID", "albumid", "id")
    val id = mid ?: numericId ?: return null
    val name = qqCatalogText(item.qqFirstText("albumName", "albumname", "name", "title").orEmpty())
    if (name.isBlank()) return null
    return CatalogAlbum(
        source = MusicSource.QQ, id = id, name = name,
        artistName = qqCatalogText(item.qqFirstText("singerName", "singername").orEmpty())
            .ifBlank { artists.joinToString("/") { it.name } },
        artworkUrl = (item.qqText("pmid") ?: mid)?.let(::qqAlbumArtwork),
        secondaryId = numericId,
        releaseDate = item.qqFirstText("publishDate", "time_public"),
        songCount = item.qqCount("totalNum") ?: item.qqCount("songNum"), artists = artists,
    )
}

internal fun parseQqArtistDetail(data: JsonObject, requested: CatalogArtist): CatalogArtistDetail {
    val info = data.qqObj("singer_info")?.let(::parseQqCatalogArtist) ?: throw qqInvalidCatalog()
    if (info.id != requested.id) throw qqInvalidCatalog()
    return CatalogArtistDetail(
        info.copy(
            artworkUrl = requested.artworkUrl ?: info.artworkUrl,
            songCount = data.qqCount("total_song") ?: requested.songCount,
            albumCount = data.qqCount("total_album") ?: requested.albumCount,
            aliases = (info.aliases + requested.aliases).distinct(),
        ),
        description = qqCatalogText(data.qqText("singer_brief").orEmpty()),
    )
}

internal fun parseQqArtistSearchPage(data: JsonObject, offset: Int, limit: Int): CatalogPage<CatalogArtist> {
    val rows = data.qqObj("body")?.qqObj("singer")?.qqArray("list") ?: throw qqInvalidCatalog()
    val size = limit.coerceIn(1, 100)
    val start = offset.coerceAtLeast(0)
    val selected = rows.drop(start % size)
    val artists = selected.mapNotNull { (it as? JsonObject)?.let(::parseQqCatalogArtist) }
    qqRequireParsedRows(selected, artists)
    return qqCatalogPage(artists.distinctBy { it.stableKey }, start, selected.size, size, data.qqObj("meta")?.qqCount("sum"))
}

internal fun parseQqAlbumSearchPage(data: JsonObject, offset: Int, limit: Int): CatalogPage<CatalogAlbum> {
    val rows = data.qqObj("body")?.qqObj("album")?.qqArray("list") ?: throw qqInvalidCatalog()
    val size = limit.coerceIn(1, 100)
    val start = offset.coerceAtLeast(0)
    val selected = rows.drop(start % size)
    val albums = selected.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val artists = (item.qqArray("singerList") ?: item.qqArray("singer_list") ?: item.qqArray("singer"))
            .orEmpty().mapNotNull { (it as? JsonObject)?.let(::parseQqCatalogArtist) }
            .ifEmpty {
                // Search can flatten the singer's genuine MID/name beside albumMID.
                val mid = qqMid(item.qqFirstText("singerMID", "singerMid"))
                val name = item.qqFirstText("singerName", "singername")?.let(::qqCatalogText)
                if (mid != null && !name.isNullOrBlank()) listOf(CatalogArtist(MusicSource.QQ, mid, name,
                    artworkUrl = qqArtistArtwork(mid), secondaryId = item.qqPositiveId("singerID", "singerId")))
                else emptyList()
            }.distinctBy(CatalogArtist::stableKey)
        parseQqCatalogAlbum(item, artists)
    }
    qqRequireParsedRows(selected, albums)
    val total = data.qqObj("meta")?.qqCount("sum")
    val end = start.toLong() + selected.size
    val more = selected.isNotEmpty() && (total?.let { end < it } ?: (rows.size >= size))
    return CatalogPage(albums.distinctBy(CatalogAlbum::stableKey),
        end.takeIf { more && it <= Int.MAX_VALUE }?.toInt(), total)
}

internal fun parseQqCatalogSongPage(
    data: JsonObject,
    listKey: String,
    totalKey: String,
    offset: Int,
    limit: Int,
): CatalogPage<Song> {
    val rows = data.qqArray(listKey) ?: throw qqInvalidCatalog()
    val songs = rows.mapNotNull { (it as? JsonObject)?.let(::parseQqCatalogSong) }
    qqRequireParsedRows(rows, songs)
    // Keep album order and distinct track versions; repeated rows still consume server positions.
    return qqCatalogPage(songs.distinctBy { it.stableKey }, offset, rows.size, limit, data.qqCount(totalKey))
}

internal fun qqCatalogResponseData(root: JsonObject): JsonObject {
    if (root.qqText("code")?.toIntOrNull() != 0) throw CatalogLoadException("QQ 音乐资料暂时不可用，请稍后重试")
    val response = root.qqObj("req") ?: throw qqInvalidCatalog()
    if (response.qqText("code")?.toIntOrNull() != 0) throw CatalogLoadException("QQ 音乐暂未开放这项资料，请稍后重试")
    val data = response.qqObj("data") ?: throw qqInvalidCatalog()
    data.qqText("code")?.toIntOrNull()?.takeIf { it != 0 }?.let {
        throw CatalogLoadException("QQ 音乐资料暂时不可用，请稍后重试")
    }
    return data
}

internal fun <T> qqCatalogPage(items: List<T>, offset: Int, consumed: Int, limit: Int, total: Int?): CatalogPage<T> {
    val next = offset.toLong() + consumed
    val hasMore = consumed > 0 && next <= Int.MAX_VALUE &&
        (total?.let { next < it } ?: (consumed >= limit))
    return CatalogPage(items, next.toInt().takeIf { hasMore }, total)
}

private fun qqRequireParsedRows(rows: List<*>, parsed: List<*>) {
    if (rows.isNotEmpty() && parsed.isEmpty()) throw qqInvalidCatalog()
}

private fun JsonObject.qqObj(key: String) = this[key] as? JsonObject
private fun JsonObject.qqArray(key: String) = this[key] as? JsonArray
private fun JsonObject.qqText(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.qqFirstText(vararg keys: String) = keys.firstNotNullOfOrNull { qqText(it)?.trim()?.takeIf(String::isNotEmpty) }
private fun JsonObject.qqPositiveId(vararg keys: String) = keys.firstNotNullOfOrNull {
    qqText(it)?.toLongOrNull()?.takeIf { id -> id > 0 }?.toString()
}
private fun JsonObject.qqCount(key: String) = qqText(key)?.toIntOrNull()?.takeIf { it >= 0 }
private fun qqMid(value: String?): String? = value?.trim()?.takeIf {
    it.isNotEmpty() && it.length <= 64 && it.all { char -> char.isLetterOrDigit() && char.code < 128 } && it.any(Char::isLetter)
}
private fun qqAlbumIdentity(value: String?): String? = qqMid(value)
    ?: value?.toLongOrNull()?.takeIf { it > 0 }?.toString()
private fun qqImageId(value: String) = value.takeIf { it.isNotBlank() && it.length <= 96 && it.all { char -> char.isLetterOrDigit() || char == '_' } }
private fun qqArtistArtwork(mid: String) = qqImageId(mid)?.let { "https://y.gtimg.cn/music/photo_new/T001R500x500M000$it.jpg" }
private fun qqAlbumArtwork(mid: String) = qqImageId(mid)?.let { "https://y.gtimg.cn/music/photo_new/T002R500x500M000$it.jpg" }
private fun qqHttpsUrl(value: String): String? = when {
    value.startsWith("https://") -> value
    value.startsWith("http://") -> "https://${value.removePrefix("http://")}"
    value.startsWith("//") -> "https:$value"
    else -> null
}
private val QQ_EM_TAG_REGEX = Regex("(?i)</?em(?:\\s[^>]*)?>")

private fun qqCatalogText(value: String): String = value
    .replace(QQ_EM_TAG_REGEX, "")
    .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
    .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&amp;", "&").trim()
private fun qqStableId(value: String): Long {
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    var id = 0L
    for (index in 0 until 8) id = (id shl 8) or (bytes[index].toLong() and 0xff)
    return id and Long.MAX_VALUE
}
private fun qqInvalidCatalog() = CatalogLoadException("QQ 音乐返回的资料不完整，请稍后重试")
private const val QQ_CATALOG_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg"
private const val QQ_CATALOG_USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
