package com.songguomusic.app.ui.screens.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import com.songguomusic.app.ui.components.GlassSwitch as Switch
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.SwitchDefaults
import com.songguomusic.app.ui.theme.SongText as Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.songguomusic.app.BuildConfig
import com.songguomusic.app.ui.components.LiquidGlassDialogFrame
import com.songguomusic.app.ui.components.LiquidGlassDropdownMenu
import com.songguomusic.app.ui.components.LocalGlassMenuExit
import com.songguomusic.app.ui.components.LocalRootCardSlotBridge
import com.songguomusic.app.ui.components.rememberGlassDialogSiblingOverlayHost
import com.songguomusic.app.ui.components.GlassInPlaceBackGesture
import com.songguomusic.app.ui.components.LocalSettingsDetailStyle
import com.songguomusic.app.ui.components.settingsDetailSurface
import com.songguomusic.app.ui.components.SettingsReferenceGlassInk
import com.songguomusic.app.ui.components.SettingsReferenceGlassSecondaryInk
import com.songguomusic.app.ui.components.SettingsReferenceGlassBackground
import com.songguomusic.app.ui.components.GlassMaterialTheme
import com.songguomusic.app.ui.components.LocalGlassDarkInk
import com.songguomusic.app.ui.components.LocalGlassPanelMotion
import com.songguomusic.app.ui.components.SettingsReferenceGlassColorScheme
import com.songguomusic.app.ui.components.PageCardMetrics
import com.songguomusic.app.ui.components.LocalPlaybackGlassOptics
import com.songguomusic.app.ui.glass.rememberDemoGlassShape
import com.songguomusic.app.ui.motion.SettingsCardSourceKey
import com.songguomusic.app.ui.motion.LocalSongMotion
import com.songguomusic.app.ui.motion.LocalSurfaceSource
import com.songguomusic.app.ui.motion.armSurfaceVisualOnTouch
import com.songguomusic.app.ui.motion.rememberSurfaceVisual
import com.songguomusic.app.ui.motion.surfaceControlSource
import com.songguomusic.app.ui.motion.surfaceReturnTarget
import com.songguomusic.app.update.rememberUpdateBackupActionsContent
import com.songguomusic.app.update.UpdateActionButton
import com.songguomusic.app.update.UpdateDialogSourceKey
import com.songguomusic.app.update.UpdateViewModel
import com.songguomusic.app.data.listening.ListeningRecordRepository
import com.songguomusic.app.data.model.MusicSource
import com.songguomusic.app.data.plugins.MusicPluginRepository
import com.songguomusic.app.data.prefs.SettingsRepository
import com.songguomusic.app.data.prefs.AnimationSpeed
import com.songguomusic.app.data.prefs.DEFAULT_NEIGHBOR_PREFETCH_COUNT
import com.songguomusic.app.data.prefs.FontColorPreference
import com.songguomusic.app.data.prefs.MAX_NEIGHBOR_PREFETCH_COUNT
import com.songguomusic.app.data.prefs.PlaybackInterruptionSettings
import com.songguomusic.app.data.remote.PrivatePlaybackAccounts
import com.songguomusic.app.ui.screens.home.ListeningCardPalette
import com.songguomusic.app.ui.screens.home.animateListeningCardPalette
import com.songguomusic.app.ui.screens.home.deriveAmbientCollectionPalette
import com.songguomusic.app.ui.screens.plugins.PluginManagementSection
import com.songguomusic.app.ui.screens.plugins.PluginManagementViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

internal data class ListeningCalendarSourceSettings(
    val names: Map<String, String>,
    val excludedSources: Set<String>,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val privateAccounts: PrivatePlaybackAccounts,
    records: ListeningRecordRepository,
    plugins: MusicPluginRepository,
) : ViewModel() {
    val animationSpeed: StateFlow<AnimationSpeed?> = settingsRepository.animationSpeed
        .map<AnimationSpeed, AnimationSpeed?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    fun setAnimationSpeed(speed: AnimationSpeed) {
        viewModelScope.launch { settingsRepository.setAnimationSpeed(speed) }
    }

    val fontColor: StateFlow<FontColorPreference?> = settingsRepository.fontColor
        .map<FontColorPreference, FontColorPreference?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    fun setFontColor(preference: FontColorPreference) {
        viewModelScope.launch { settingsRepository.setFontColor(preference) }
    }

    val privatePlaybackEnabled = settingsRepository.privatePlaybackAccountEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)
    val privatePlaybackSources = privateAccounts.configuredSources
    fun setPrivatePlaybackEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setPrivatePlaybackAccountEnabled(enabled && privatePlaybackSources.isNotEmpty()) }
    }
    val playbackInterruptionSettings = settingsRepository.playbackInterruptionSettings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), PlaybackInterruptionSettings())

    fun setResumeAfterInterruption(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setResumeAfterInterruption(enabled) }
    }

    fun setAllowConcurrentPlayback(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAllowConcurrentPlayback(enabled) }
    }

    val neighborPrefetchCount: StateFlow<Int> = settingsRepository.neighborPrefetchCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), DEFAULT_NEIGHBOR_PREFETCH_COUNT)

    fun setNeighborPrefetchCount(value: Int) {
        viewModelScope.launch { settingsRepository.setNeighborPrefetchCount(value) }
    }

    val autoAdaptQualityByNetwork: StateFlow<Boolean> = settingsRepository.autoAdaptQualityByNetwork
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), true)

    fun setAutoAdaptQualityByNetwork(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAutoAdaptQualityByNetwork(enabled) }
    }

    val onlyLoggedInSearchSources: StateFlow<Boolean> = settingsRepository.onlyLoggedInSearchSources
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    fun setOnlyLoggedInSearchSources(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setOnlyLoggedInSearchSources(enabled) }
    }

    fun resetOnboardingGuides() {
        viewModelScope.launch { settingsRepository.resetOnboardingScenes() }
    }

    val archiveIncludeShortPreviews: StateFlow<Boolean> = settingsRepository.archiveIncludeShortPreviews
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    fun setArchiveIncludeShortPreviews(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setArchiveIncludeShortPreviews(enabled) }
    }

    val ncblListenSyncEnabled: StateFlow<Boolean> = settingsRepository.ncblListenSyncEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), true)

    fun setNcblListenSyncEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setNcblListenSyncEnabled(enabled) }
    }

    internal val listeningCalendarSources: Flow<ListeningCalendarSourceSettings?> = combine(
        settingsRepository.listeningCalendarExcludedSources,
        records.observeRecordedPluginSources(),
        plugins.store.plugins.onStart {
            try {
                plugins.initialize()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The stored selection and history are still usable if the plugin registry cannot load.
            }
        },
    ) { excludedSources, recordedPluginSources, installedPlugins ->
        val installedNames = installedPlugins.associate { "PLUGIN:${it.manifest.id}" to it.manifest.name }
        val pluginSources = (recordedPluginSources + installedNames.keys + excludedSources)
            .filter { it.startsWith("PLUGIN:") }
            .sorted()
        val names = buildMap {
            MusicSource.entries.filter { it != MusicSource.PLUGIN }.forEach { put(it.name, it.displayName) }
            pluginSources.forEach { source ->
                val name = installedNames[source]?.takeIf(String::isNotBlank) ?: source.removePrefix("PLUGIN:")
                put(source, if (name.isBlank()) "插件" else "${name}（插件）")
            }
        }
        ListeningCalendarSourceSettings(names, excludedSources)
    }

    fun setListeningCalendarSourceIncluded(source: String, included: Boolean) {
        viewModelScope.launch { settingsRepository.setListeningCalendarSourceIncluded(source, included) }
    }
}

@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun SettingsScreen(
    updateViewModel: UpdateViewModel,
    playbackGlassColor: Color = Color(0xFF33573E),
    viewModel: SettingsViewModel = hiltViewModel(),
    onDismiss: () -> Unit,
    onTopWindowReady: (Boolean) -> Unit = {},
    inputHandoff: com.songguomusic.app.ui.components.GlassPanelInputHandoff? = null,
    entryHandoff: com.songguomusic.app.ui.motion.SurfaceHandoff? = null,
    exitTransferTarget: com.songguomusic.app.ui.components.GlassPanelExitTransferTarget? = null,
    reopenInputAllowed: Boolean = true,
    topLevelPage: Boolean = false,
    pageActive: Boolean = true,
    pageRetained: Boolean = pageActive,
    contentBottomPadding: Dp = 176.dp,
    onScrollAtTopChanged: (Boolean) -> Unit = {},
    topLevelOverviewIdle: MutableState<State<Boolean>?>? = null,
) {
    val context = LocalContext.current
    val rootCardSlot = LocalRootCardSlotBridge.current.takeUnless { topLevelPage }
    val rootCardInteractive = if (topLevelPage) pageActive else rootCardSlot?.active != false
    // Reuse the live ViewRoot instead of starting a second renderer for each opening.
    val settingsOverlayHost = if (topLevelPage) null else rememberGlassDialogSiblingOverlayHost()
    val activeGlassColor = remember { mutableStateOf(playbackGlassColor) }
    if (rootCardInteractive) {
        activeGlassColor.value = playbackGlassColor
    }
    var wasInteractive by remember { mutableStateOf(rootCardInteractive) }
    val animatePalette = rootCardInteractive && wasInteractive
    SideEffect { wasInteractive = rootCardInteractive }
    val palette = animateListeningCardPalette(
        target = remember(activeGlassColor.value) { deriveAmbientCollectionPalette(activeGlassColor.value) },
        animate = animatePalette,
    )
    val glassShape = RoundedCornerShape(22.dp)
    val updateButtonContainerColor = palette.accent.copy(alpha = 0.14f)
    val updateButtonBorderColor = palette.accentMuted.copy(alpha = 0.50f)
    // These labels are captured outside the Dialog, so match its material explicitly.
    val downloadsInk = SettingsReferenceGlassInk
    val downloadsMuted = SettingsReferenceGlassSecondaryInk

    val expansion = rememberSettingsCategoryExpansion()
    val category = expansion.category
    val pluginViewModel: PluginManagementViewModel = hiltViewModel(key = "settings-plugin-management")
    val pluginState by pluginViewModel.state.collectAsStateWithLifecycle()
    val pluginOwnsBack = category == SettingsCategory.PLUGINS && pluginState.canGoBack
    val navigateSettingsBack = {
        if (pluginOwnsBack) pluginViewModel.back() else expansion.close()
    }
    val appearancePrepared = rememberSettingsCategoryVisited(category == SettingsCategory.APPEARANCE)
    val listeningPrepared = rememberSettingsCategoryVisited(category == SettingsCategory.LISTENING)
    val backupPrepared = rememberSettingsCategoryVisited(category == SettingsCategory.BACKUP)
    val updatesPrepared = rememberSettingsCategoryVisited(category == SettingsCategory.UPDATES)
    var readyCategory by remember { mutableStateOf<SettingsCategory?>(null) }
    val categoryListScroll = remember { ScrollState(0) }
    if (topLevelPage && topLevelOverviewIdle != null) {
        val active = rememberUpdatedState(pageActive)
        val overviewIdle = remember(expansion, categoryListScroll) {
            derivedStateOf {
                active.value && expansion.category == null && expansion.progress == 0f &&
                    !expansion.isDragging && !expansion.isBackPreview && !categoryListScroll.isScrollInProgress
            }
        }
        DisposableEffect(topLevelOverviewIdle, overviewIdle) {
            topLevelOverviewIdle.value = overviewIdle
            onDispose {
                if (topLevelOverviewIdle.value === overviewIdle) topLevelOverviewIdle.value = null
            }
        }
    }
    LaunchedEffect(topLevelPage, pageRetained) {
        if (topLevelPage && !pageRetained) {
            expansion.reset()
            pluginViewModel.resetNavigation()
            categoryListScroll.scrollTo(0)
        }
    }
    SettingsScrollAtTop(categoryListScroll, topLevelPage && pageActive && category == null, onScrollAtTopChanged)
    DisposableEffect(Unit) { onDispose { onTopWindowReady(false) } }
    Box(Modifier.fillMaxSize().then(if (topLevelPage) Modifier else Modifier.zIndex(100f))) {
        // Prepare a category only when first visited. Once prepared, its controllers and
        // result registrations stay at page scope even when the detail returns to the menu.
        val appearanceDialogsAllowed = rootCardInteractive && expansion.isDetailInteractive &&
            category == SettingsCategory.APPEARANCE && readyCategory == category
        val homeBackgroundContent: @Composable () -> Unit = if (appearancePrepared) rememberHomeBackgroundSectionContent(
            updateButtonContainerColor, updateButtonBorderColor,
            showDialogs = appearanceDialogsAllowed)
            else ({})
        val fontColorContent: @Composable () -> Unit = if (appearancePrepared) {
            val fontColor by viewModel.fontColor.collectAsStateWithLifecycle()
            rememberFontColorSectionContent(
                preference = fontColor,
                onChange = viewModel::setFontColor,
                glassColor = palette.accent,
                buttonContainerColor = updateButtonContainerColor,
                buttonBorderColor = updateButtonBorderColor,
                showDialogs = appearanceDialogsAllowed,
            )
        } else ({})
        val animationSpeedContent: @Composable () -> Unit = if (appearancePrepared) {
            val savedAnimationSpeed by viewModel.animationSpeed.collectAsStateWithLifecycle()
            val animationSpeed = savedAnimationSpeed ?: AnimationSpeed.entries.first {
                it.multiplier == LocalSongMotion.current.normalizedAnimationSpeed
            }
            rememberAnimationSpeedSettingContent(
                animationSpeed, viewModel::setAnimationSpeed, appearanceDialogsAllowed)
        } else ({})
        val listeningRecordContent: @Composable () -> Unit = if (listeningPrepared) rememberListeningRecordSectionContent(
            palette, updateButtonContainerColor, updateButtonBorderColor)
            else ({})
        val dataBackupContent: @Composable () -> Unit = if (backupPrepared) rememberDataBackupSectionContent(
            updateButtonContainerColor, updateButtonBorderColor,
            showDialogs = rootCardInteractive && expansion.isDetailInteractive && category == SettingsCategory.BACKUP && readyCategory == category)
            else ({})
        val backupDownloadsContent: @Composable () -> Unit = if (updatesPrepared) rememberUpdateBackupActionsContent(
            modifier = Modifier.fillMaxWidth().settingsDetailSurface(glassShape)
                .padding(horizontal = 18.dp, vertical = 16.dp),
            ink = downloadsInk, muted = downloadsMuted,
            buttonContainerColor = updateButtonContainerColor,
            buttonBorderColor = updateButtonBorderColor)
            else ({})
        val windowOverlay: @Composable BoxScope.() -> Unit = {
            DisposableEffect(category, rootCardInteractive) {
                val activeCategory = category
                if (rootCardInteractive) readyCategory = activeCategory
                onTopWindowReady(rootCardInteractive)
                onDispose { if (readyCategory == activeCategory) readyCategory = null }
            }
        }
        val settingsContent: @Composable () -> Unit = {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            val outerPanel = com.songguomusic.app.ui.components.LocalGlassPanelMotion.current
            val liveCategoryInputAllowed = {
                (!topLevelPage || pageActive) && rootCardSlot?.active != false &&
                    reopenInputAllowed && inputHandoff?.returningToBrowse != true &&
                    outerPanel?.closing != true && outerPanel?.parentBackGestureActive != true
            }
            val categoryInputAllowed = liveCategoryInputAllowed()
            SideEffect { expansion.updateLiveInputAllowed(liveCategoryInputAllowed) }
            SettingsCategoryExpansion(expansion, if (topLevelPage) Modifier.fillMaxWidth()
                else Modifier.fillMaxWidth().heightIn(min = 440.dp, max = 540.dp),
                inputEnabled = categoryInputAllowed, returnDragEnabled = !pluginOwnsBack,
                wrapDetailHeight = topLevelPage, menu = {
            Column(Modifier.fillMaxWidth()
                .semantics { testTagsAsResourceId = true }
                .verticalScroll(categoryListScroll).testTag("settings_card")
                .padding(vertical = 8.dp)) {
                SettingsCategoryMenu(onRowPositioned = expansion::recordRow) {
                    if (liveCategoryInputAllowed()) expansion.open(it)
                }
                Text("松果 SONG · ${BuildConfig.VERSION_NAME}",
                    Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            }, detail = { selectedCategory ->
            CompositionLocalProvider(LocalSettingsDetailStyle provides true) {
            key(selectedCategory) {
        val scroll = rememberScrollState()
        SettingsScrollAtTop(scroll, topLevelPage && pageActive && selectedCategory != SettingsCategory.PLUGINS,
            onScrollAtTopChanged)
        Box(Modifier.fillMaxWidth().semantics { testTagsAsResourceId = true }) {
        if (selectedCategory == SettingsCategory.PLUGINS) {
            PluginManagementSection(pluginViewModel, Modifier.fillMaxWidth(),
                showDialogs = rootCardInteractive && expansion.isDetailInteractive && readyCategory == category)
        } else Column(
            modifier = Modifier.fillMaxWidth()
                .then(if (topLevelPage) Modifier else Modifier.heightIn(max = 540.dp))
                .verticalScroll(scroll)
                .testTag("settings_scroll_${selectedCategory.name}")
                .padding(vertical = 8.dp),
        ) {
            settingsSection(selectedCategory, "home-background", 12.dp) {
                homeBackgroundContent()
            }
            settingsSection(selectedCategory, "font-color", 12.dp) {
                fontColorContent()
            }
            settingsSection(selectedCategory, "animation-speed", 12.dp) {
                animationSpeedContent()
            }
            settingsSection(selectedCategory, "private-playback", 12.dp) {
                val privatePlaybackEnabled by viewModel.privatePlaybackEnabled.collectAsStateWithLifecycle()
                PlaybackSettingSwitch(
                    title = "神奇的松果之力",
                    checked = privatePlaybackEnabled && viewModel.privatePlaybackSources.isNotEmpty(),
                    tag = "settings_private_playback_account",
                    palette = palette,
                    onChange = viewModel::setPrivatePlaybackEnabled,
                    enabled = viewModel.privatePlaybackSources.isNotEmpty(),
                )
            }
            if (selectedCategory == SettingsCategory.PLAYBACK) {
                val playbackSettings by viewModel.playbackInterruptionSettings.collectAsStateWithLifecycle()
                settingsSection(selectedCategory, "auto-adapt-quality", 12.dp) {
                    val autoAdaptQuality by viewModel.autoAdaptQualityByNetwork.collectAsStateWithLifecycle()
                    PlaybackSettingSwitch(
                        title = "根据网络自动调节音质",
                        description = "弱网或移动网络波动时自动降低在线音质，优先保证流畅",
                        checked = autoAdaptQuality,
                        tag = "settings_auto_adapt_quality_by_network",
                        palette = palette,
                        onChange = viewModel::setAutoAdaptQualityByNetwork,
                    )
                }
                settingsSection(selectedCategory, "resume-after-interruption", 12.dp) {
                    PlaybackSettingSwitch(
                        title = "打断后自动续播",
                        checked = playbackSettings.resumeAfterInterruption,
                        tag = "settings_resume_after_interruption",
                        palette = palette,
                        onChange = viewModel::setResumeAfterInterruption,
                    )
                }
                settingsSection(selectedCategory, "concurrent-playback", 12.dp) {
                    PlaybackSettingSwitch(
                        title = "允许与其他应用同时播放",
                        checked = playbackSettings.allowConcurrentPlayback,
                        tag = "settings_concurrent_playback",
                        palette = palette,
                        onChange = viewModel::setAllowConcurrentPlayback,
                    )
                }
                settingsSection(selectedCategory, "neighbor-prefetch", 12.dp) {
                    val count by viewModel.neighborPrefetchCount.collectAsStateWithLifecycle()
                    NeighborPrefetchSetting(
                        count = count,
                        onSelect = viewModel::setNeighborPrefetchCount,
                        enabled = rootCardInteractive && expansion.isDetailInteractive && readyCategory == category,
                    )
                }
            }
            settingsSection(selectedCategory, "background-playback", 24.dp) {
                Box(
                    Modifier.fillMaxWidth().settingsDetailSurface(glassShape)
                        .testTag("settings_background_playback")
                        .clickable(role = Role.Button) {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}")))
                        }
                        .padding(horizontal = 18.dp, vertical = 13.dp),
                ) {
                    Text("后台运行设置 ›", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                }
            }
            settingsSection(selectedCategory, "logged-in-sources", 24.dp) {
                val onlyLoggedInSearchSources by viewModel.onlyLoggedInSearchSources.collectAsStateWithLifecycle()
                PlaybackSettingSwitch(
                    title = "仅显示已登录搜索源",
                    description = "本地音乐始终显示",
                    checked = onlyLoggedInSearchSources,
                    tag = "settings_only_logged_in_search_sources",
                    palette = palette,
                    onChange = viewModel::setOnlyLoggedInSearchSources,
                )
            }
            settingsSection(selectedCategory, "listening-record", 12.dp) {
                listeningRecordContent()
            }
            settingsSection(selectedCategory, "ncbl-listen-sync", 24.dp) {
                val ncblListenSyncEnabled by viewModel.ncblListenSyncEnabled.collectAsStateWithLifecycle()
                PlaybackSettingSwitch(
                    title = "同步聆听时长到网易云",
                    description = "计入网易云官方听歌时长",
                    checked = ncblListenSyncEnabled,
                    tag = "settings_ncbl_listen_sync",
                    palette = palette,
                    onChange = viewModel::setNcblListenSyncEnabled,
                )
            }
            settingsSection(selectedCategory, "archive-short-previews", 24.dp) {
                val archiveIncludeShortPreviews by viewModel.archiveIncludeShortPreviews.collectAsStateWithLifecycle()
                PlaybackSettingSwitch(
                    title = "藏馆计入短试听",
                    description = "含不足 45 秒的聆听",
                    checked = archiveIncludeShortPreviews,
                    tag = "settings_archive_include_short_previews",
                    palette = palette,
                    onChange = viewModel::setArchiveIncludeShortPreviews,
                )
            }
            settingsSection(selectedCategory, "listening-calendar-sources", 0.dp) {
                val sources by viewModel.listeningCalendarSources.collectAsStateWithLifecycle(initialValue = null)
                ListeningCalendarSourceSection(sources, palette, viewModel::setListeningCalendarSourceIncluded)
            }
            settingsSection(selectedCategory, "data-backup", 24.dp) {
                dataBackupContent()
            }
            settingsSection(selectedCategory, "version-update", 12.dp) {
                val updateState by updateViewModel.state.collectAsStateWithLifecycle()
                val updateSource = LocalSurfaceSource.current
                Column(
                    Modifier.fillMaxWidth().settingsDetailSurface(glassShape)
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("当前版本", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(BuildConfig.VERSION_NAME, style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold)
                        }
                        UpdateActionButton(
                            label = "检查更新",
                            onClick = {
                                updateSource.returnAnchor(UpdateDialogSourceKey)?.let { anchor ->
                                    updateSource.recordAnchor(anchor) { updateSource.returnAnchor(UpdateDialogSourceKey) }
                                }
                                updateViewModel.check(manual = true)
                            },
                            enabled = rootCardInteractive && !updateState.dialogVisible,
                            modifier = Modifier.weight(1f).testTag(UpdateDialogSourceKey)
                                .surfaceReturnTarget(UpdateDialogSourceKey, enabled = rootCardInteractive, cornerRadius = 14.dp),
                            containerColor = updateButtonContainerColor,
                            borderColor = updateButtonBorderColor,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            settingsSection(selectedCategory, "backup-downloads", 0.dp) {
                // Keep the quieter card in the same artwork-derived color family as the primary card.
                backupDownloadsContent()
            }
            settingsSection(selectedCategory, "app-statement", 0.dp) {
                AppStatementSettingsContent(
                    glassShape = glassShape,
                    onResetOnboarding = viewModel::resetOnboardingGuides,
                )
            }
        }
        }
        }
        }
            })
            }
        }
        if (topLevelPage) {
            SettingsTopLevelFrame(expansion, pluginOwnsBack, pageActive, contentBottomPadding,
                navigateSettingsBack, onDismiss, windowOverlay, settingsContent)
        } else {
            LiquidGlassDialogFrame(
                title = category?.title ?: "设置", song = null, glassColor = playbackGlassColor,
                onDismiss = onDismiss, showBackdropReplay = false,
                dismissEnabled = true,
                inputHandoff = inputHandoff,
                entryHandoff = entryHandoff,
                exitTransferTarget = exitTransferTarget,
                reopenInputAllowed = reopenInputAllowed,
                buttonGlassExpansion = true,
                overlayHost = settingsOverlayHost,
                inlineInHostWindow = true,
                overlayTag = "settings_same_window_overlay",
                motionSourceKey = SettingsCardSourceKey,
                dimBackdrop = false,
                onNavigateBack = navigateSettingsBack,
                childOwnsNextBack = { expansion.ownsBack },
                inPlaceBackGesture = if (pluginOwnsBack) null else GlassInPlaceBackGesture(
                    expansion::beginBackPreview, expansion::previewBack, expansion::cancelBackPreview,
                    onCommitted = expansion::commitBackPreview),
                headerContent = { close, enabled ->
                    SettingsNavigationHeader(category, { expansion.headingProgress }, close, enabled)
                },
                windowOverlay = windowOverlay,
            ) { settingsContent() }
        }
    }
}

@Composable
private fun SettingsTopLevelFrame(
    expansion: SettingsCategoryExpansionState,
    pluginOwnsBack: Boolean,
    pageActive: Boolean,
    contentBottomPadding: Dp,
    onNavigateBack: () -> Unit,
    onDismiss: () -> Unit,
    windowOverlay: @Composable BoxScope.() -> Unit,
    content: @Composable () -> Unit,
) {
    BackHandler(enabled = pageActive && !expansion.ownsBack, onBack = onDismiss)
    BackHandler(enabled = pageActive && expansion.ownsBack && pluginOwnsBack, onBack = onNavigateBack)
    PredictiveBackHandler(enabled = pageActive && expansion.ownsBack && !pluginOwnsBack) { events ->
        expansion.beginBackPreview()
        try {
            events.collect { expansion.previewBack(it.progress) }
            expansion.commitBackPreview()
        } catch (_: CancellationException) {
            expansion.cancelBackPreview()
        }
    }
    CompositionLocalProvider(LocalRootCardSlotBridge provides null, LocalGlassPanelMotion provides null,
        LocalGlassDarkInk provides true, LocalPlaybackGlassOptics provides false) {
        GlassMaterialTheme(colorScheme = SettingsReferenceGlassColorScheme) {
            val cardShape = rememberDemoGlassShape(26f, .8125f)
            Box(Modifier.fillMaxSize().testTag("settings_page")) {
                Column(Modifier.fillMaxSize().statusBarsPadding()
                    .padding(start = PageCardMetrics.HorizontalPadding, end = PageCardMetrics.HorizontalPadding,
                        bottom = contentBottomPadding)) {
                    SettingsNavigationHeader(expansion.category, { expansion.headingProgress },
                        onDismiss = {}, enabled = pageActive, showDismiss = false, pageHeader = true)
                    Box(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("settings_liquid_card")) {
                        SettingsReferenceGlassBackground(
                            cardShape, Modifier.matchParentSize().settingsCategoryGlassRebound(expansion),
                            preferOpticalOutline = true,
                        )
                        Box(Modifier.fillMaxWidth().clip(cardShape)) { content() }
                    }
                }
                windowOverlay()
            }
        }
    }
}

@Composable
private fun SettingsScrollAtTop(
    scroll: androidx.compose.foundation.ScrollState,
    enabled: Boolean,
    onChanged: (Boolean) -> Unit,
) {
    val currentOnChanged by rememberUpdatedState(onChanged)
    LaunchedEffect(scroll, enabled) {
        if (enabled) snapshotFlow { scroll.value == 0 }.collect { currentOnChanged(it) }
    }
}

/** First access is synchronous; later returns retain launchers until this settings owner is disposed. */
@Composable
private fun rememberSettingsCategoryVisited(selected: Boolean): Boolean {
    var visited by rememberSaveable { mutableStateOf(false) }
    SideEffect { if (selected && !visited) visited = true }
    return selected || visited
}

/** Group rows by breathing room within the shared surface. */
@Composable
private fun ColumnScope.settingsSection(category: SettingsCategory, key: String, gapAfter: Dp, content: @Composable () -> Unit) {
    if (key !in category.sectionKeys) return
    content()
    if (gapAfter > 0.dp) Spacer(Modifier.height(if (LocalSettingsDetailStyle.current) minOf(gapAfter, 6.dp) else gapAfter))
}

@Composable
private fun NeighborPrefetchSetting(count: Int, onSelect: (Int) -> Unit, enabled: Boolean) {
    var expanded by remember { mutableStateOf(false) }
    val sourceKey = remember { "settings-neighbor-prefetch:${java.util.UUID.randomUUID()}" }
    val visual = rememberSurfaceVisual(recordOnDemand = true)
    val choice = neighborPrefetchLabel(count)
    val ink = MaterialTheme.colorScheme.onSurface
    val valueStyle = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum")
    val menuWidth = 120.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.5f)
    SideEffect { visual.foreground = visual }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }

    Box(Modifier.fillMaxWidth().settingsDetailSurface(RoundedCornerShape(22.dp))) {
        Row(
            Modifier.fillMaxWidth().armSurfaceVisualOnTouch(visual).testTag("settings_player_artwork_prefetch")
                .semantics { stateDescription = if (count == 0) choice else "前后各 $choice" }
                .clickable(enabled = enabled, role = Role.Button) { expanded = true }
                .heightIn(min = 52.dp)
                .padding(start = 18.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("相邻歌曲预加载", Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Spacer(Modifier.width(10.dp))
            Text(choice, Modifier.testTag("settings_player_artwork_prefetch_value"),
                style = valueStyle, color = ink, maxLines = 1, softWrap = false)
            Box(Modifier.size(36.dp).surfaceControlSource(visual, listOf(sourceKey), 18.dp, embeddedIcon = true),
                contentAlignment = Alignment.Center) {
                SettingsChoiceChevrons(visual, ink.copy(alpha = .64f))
            }
        }
        LiquidGlassDropdownMenu(
            expanded = enabled && expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.width(menuWidth).testTag("settings_player_artwork_prefetch_menu")
                .semantics { testTagsAsResourceId = true },
            returnTargetKey = sourceKey,
            ownerInline = true,
            songRowFluidMorph = true,
            paneTitle = "相邻歌曲预加载",
            alignToAnchorEnd = true,
            anchorToReturnTarget = true,
            anchorOpensDown = true,
            verticalContentPadding = SettingsChoiceMenuVerticalPadding,
        ) {
            val requestExit = LocalGlassMenuExit.current
            Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp).selectableGroup()) {
                for (option in 0..MAX_NEIGHBOR_PREFETCH_COUNT) {
                    val selected = count == option
                    Row(
                        Modifier.fillMaxWidth().height(SettingsChoiceHeight).clip(RoundedCornerShape(11.dp))
                            .testTag("settings_player_artwork_prefetch_option_$option")
                            .selectable(selected = selected, role = Role.RadioButton, onClick = {
                                val select = {
                                    onSelect(option)
                                    expanded = false
                                }
                                if (requestExit == null) select() else requestExit(select)
                            })
                            .padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(neighborPrefetchLabel(option), Modifier.weight(1f),
                            style = valueStyle, color = ink, maxLines = 1, softWrap = false)
                        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                            if (selected) Icon(Icons.Filled.Check, contentDescription = null, tint = ink)
                        }
                    }
                }
            }
        }
    }
}

private fun neighborPrefetchLabel(count: Int): String = if (count == 0) "关闭" else "$count 首"

@Composable
private fun ListeningCalendarSourceSection(
    settings: ListeningCalendarSourceSettings?,
    palette: ListeningCardPalette,
    onChange: (String, Boolean) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("聆听日历计入音源", Modifier.semantics { heading() },
            style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        Text("日历、趋势和当天明细只统计已选音源。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (settings == null) return
    settings.names.forEach { (source, name) ->
        key(source) {
            PlaybackSettingSwitch(
                title = name,
                checked = source !in settings.excludedSources,
                tag = "settings_listening_calendar_source_${source.replace(':', '_')}",
                palette = palette,
                onChange = { included -> onChange(source, included) },
            )
        }
    }
}

@Composable
internal fun PlaybackSettingSwitch(
    title: String,
    description: String? = null,
    checked: Boolean,
    tag: String,
    palette: ListeningCardPalette,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(22.dp)
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth().settingsDetailSurface(shape)
            .testTag(tag).toggleable(value = checked, interactionSource = interaction,
                indication = null, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            if (!description.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(description, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(10.dp))
        Switch(checked = checked, enabled = enabled, onCheckedChange = null, interactionSource = interaction,
            settingsStyle = true,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFFFFFCF7), checkedTrackColor = palette.accent,
                checkedBorderColor = palette.todayOutline,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .74f),
                uncheckedTrackColor = palette.comparisonTrack,
                uncheckedBorderColor = palette.accentMuted.copy(alpha = .72f),
            ))
    }
}
