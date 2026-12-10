package com.songguomusic.app.ui.components

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.songguomusic.app.R
import com.songguomusic.app.data.model.MusicSource
import com.songguomusic.app.data.model.Song

private fun builtinSource(selection: String?): MusicSource? {
    val name = selection?.takeIf { it.startsWith("builtin:") }?.substringAfter(':') ?: return null
    return MusicSource.entries.firstOrNull { it.name == name }
}

internal fun musicSourceMarkLabel(selection: String?, pluginLabel: String?): String? =
    builtinSource(selection)?.displayName
        ?: selection?.takeIf { it.startsWith("plugin:") }?.let { pluginLabel ?: it.substringAfter(':') }

internal fun musicSourceMarkSelection(source: MusicSource, pluginId: String? = null): String =
    if (source == MusicSource.PLUGIN) "plugin:${pluginId.orEmpty()}" else "builtin:${source.name}"

internal fun transparentMusicSourceResource(selection: String?): Int? =
    when (builtinSource(selection) ?: MusicSource.NETEASE.takeIf { selection == "plugin:netease" }) {
        MusicSource.NETEASE -> R.drawable.netease_cloud_music_logo
        MusicSource.KUGOU -> R.drawable.kugou_music_mark
        MusicSource.QQ -> R.drawable.qq_music_mark
        MusicSource.QISHUI -> R.drawable.qishui_music_mark
        MusicSource.SPOTIFY -> R.drawable.spotify_music_logo
        MusicSource.LOCAL -> R.drawable.local_music_source_mark
        MusicSource.PLUGIN, null -> null
    }

@Composable
internal fun MusicSourceMark(
    selection: String?,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    tint: Color = SoftLiquidPearlWhite,
    transparentBackground: Boolean = false,
) {
    val platform = builtinSource(selection)
        ?: MusicSource.NETEASE.takeIf { selection == "plugin:netease" }
    val mark = if (transparentBackground) transparentMusicSourceResource(selection)
    else null
    when {
        mark != null -> Image(painterResource(mark), contentDescription, modifier)
        platform != null -> PlatformLogo(platform, modifier, contentDescription)
        selection?.startsWith("plugin:") == true ->
            SoftLiquidIcon(SoftLiquidGlyph.LIBRARY, tint, contentDescription, modifier)
        else -> SoftLiquidIcon(SoftLiquidGlyph.USER, tint, contentDescription, modifier)
    }
}

@Composable
internal fun CatalogCollectionSourceMark(
    source: MusicSource,
    modifier: Modifier = Modifier,
    selection: String = musicSourceMarkSelection(source),
    label: String = source.displayName,
) {
    // Keep one common slot while compensating for the marks' different internal padding.
    val markSize = if (source == MusicSource.QQ) 18.dp else 16.dp
    val markOffset = if (source == MusicSource.KUGOU) (-1.3).dp else 0.dp
    Box(modifier.size(21.dp), contentAlignment = Alignment.Center) {
        MusicSourceMark(
            selection = selection,
            modifier = Modifier.absoluteOffset(x = markOffset).size(markSize),
            contentDescription = "${label}来源",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            transparentBackground = true,
        )
    }
}

@Composable
internal fun MusicSourceAccountMark(
    selection: String?,
    avatarUrl: String?,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    tint: Color = SoftLiquidPearlWhite,
    testTagPrefix: String = "source_account",
    fillsDock: Boolean = false,
) {
    val avatar = remember(avatarUrl) { avatarUrl?.takeIf(String::isNotBlank)?.let(Uri::parse) }
    val local = selection == "builtin:LOCAL"
    var avatarLoaded by remember(selection, avatar) { mutableStateOf(false) }
    Box(
        modifier.then(if (fillsDock) Modifier.fillMaxSize() else Modifier.size(44.dp)).then(
            if (contentDescription == null) Modifier
            else Modifier.semantics { this.contentDescription = contentDescription },
        ),
        contentAlignment = Alignment.Center,
    ) {
        val avatarSize = if (fillsDock) Modifier.fillMaxSize().padding(3.dp)
            else Modifier.align(Alignment.TopStart).size(39.dp)
        if (local) {
            Image(painterResource(R.drawable.song_local_account_avatar), contentDescription = null,
                modifier = avatarSize.clip(CircleShape).testTag("${testTagPrefix}_avatar"))
        } else if (avatar != null) key(selection, avatar) {
            ArtworkImage(
                avatar,
                avatarSize.clip(CircleShape)
                    .graphicsLayer { alpha = if (avatarLoaded) 1f else 0f }
                    .then(if (avatarLoaded) Modifier.testTag("${testTagPrefix}_avatar") else Modifier),
                cornerRadius = 20.dp,
                onLoadSuccess = { avatarLoaded = true },
            )
        }
        if (local || avatarLoaded) {
            val badgeSize = if (fillsDock) Modifier.padding(end = 7.dp, bottom = 7.dp).size(15.dp)
                else Modifier.size(19.dp)
            MusicSourceMark(
                selection, Modifier.align(Alignment.BottomEnd).then(badgeSize)
                    .testTag("${testTagPrefix}_badge"),
                tint = tint, transparentBackground = true,
            )
        } else {
            MusicSourceMark(selection, Modifier.size(34.dp), tint = tint, transparentBackground = true)
        }
    }
}

@Composable
internal fun PlaybackMusicSourceMark(song: Song, modifier: Modifier = Modifier) {
    val actualProvider = song.platformData["pluginActualSource"]?.takeIf(String::isNotBlank)
        ?.takeIf { song.source == MusicSource.PLUGIN }
    when {
        actualProvider.equals("YouTube Music", ignoreCase = true) -> Image(
            painterResource(R.drawable.youtube_music_source_mark), actualProvider, modifier,
        )
        actualProvider != null -> {
            val platform = MusicSource.entries.firstOrNull { it.displayName.equals(actualProvider, ignoreCase = true) }
            val selection = platform?.let { "builtin:${it.name}" } ?: "plugin:actual-audio-provider"
            MusicSourceMark(selection, modifier, actualProvider, transparentBackground = true)
        }
        else -> {
            val selection = if (song.source == MusicSource.PLUGIN) {
                "plugin:${song.pluginId ?: song.platformData["pluginId"].orEmpty()}"
            } else "builtin:${song.source.name}"
            MusicSourceMark(selection, modifier, song.sourceDisplayName, transparentBackground = true)
        }
    }
}
