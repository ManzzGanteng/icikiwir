package com.auve.app

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.auve.core.apps.MiniAppId
import com.auve.core.model.AudioSettings
import com.auve.core.model.ListeningStats
import com.auve.core.model.PlaybackState
import com.auve.core.model.ThemeMode
import com.auve.core.model.Track
import com.auve.core.model.UiAppearanceSettings
import com.auve.core.stats.AuveStatsEngine
import com.auve.core.stats.DetailedListeningStats
import com.auve.core.stats.StatsTimeRange
import com.auve.core.ui.components.AuveNavItem
import com.auve.core.ui.components.AuveUnifiedGlassDock
import com.auve.core.ui.components.LiquidGlassBackdropHost
import com.auve.core.ui.components.LiquidGlassBackground
import com.auve.core.ui.components.LocalGlassRenderQuality
import com.auve.core.ui.theme.AuveMotion
import com.auve.core.ui.theme.AuveTheme
import com.auve.feature.apps.AmbientStudyLoungeScreen
import com.auve.feature.apps.AppLauncherScreen
import com.auve.feature.apps.ClipsMakerScreen
import com.auve.feature.apps.DropCalendarScreen
import com.auve.feature.apps.MultiDeviceConnectScreen
import com.auve.feature.apps.MusicTriviaScreen
import com.auve.feature.apps.PodcastsScreen
import com.auve.feature.frame.FrameRoute
import com.auve.feature.home.HomeRoute
import com.auve.feature.importer.PlaylistImporterRoute
import com.auve.feature.library.LibraryRoute
import com.auve.feature.player.EqualizerScreen
import com.auve.feature.player.PlayerRoute
import com.auve.feature.profile.AlgorithmReaderRoute
import com.auve.feature.profile.HistoryScreen
import com.auve.feature.profile.ProfileRoute
import com.auve.feature.profile.RecapScreen
import com.auve.feature.profile.RecapStoryScreen
import com.auve.feature.profile.RecognizeMusicScreen
import com.auve.feature.profile.StatsScreen
import com.auve.feature.profile.TasteMatchScreen
import com.auve.feature.search.SearchRoute
import com.auve.feature.settings.SettingsRoute
import com.auve.core.util.AuveUrlSecurity
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

private object AuveRoutes {
    const val HOME = "home"
    const val SEARCH = "search"
    const val FRAME = "frame"
    const val LIBRARY = "library"
    const val PROFILE = "profile"
    const val TASTE_MATCH = "taste_match"
    const val ALGORITHM = "algorithm"
    const val SETTINGS = "settings"
    const val PLAYER = "player"
    const val STATS = "stats"
    const val RECAP = "recap"
    const val RECAP_STORY = "recap_story"
    const val HISTORY = "history"
    const val EQUALIZER = "equalizer"
    const val RECOGNIZE = "recognize"
    // Companion & Mini-App routes
    const val IMPORTER = "importer"
    const val APPS = "apps"
    const val AMBIENT = "ambient"
    const val PODCASTS = "podcasts"
    const val CLIPS = "clips"
    const val DROPS = "drops"
    const val TRIVIA = "trivia"
    const val CONNECT = "connect"
}

private val TopLevelNavItems = listOf(
    AuveNavItem(
        id = AuveRoutes.HOME,
        label = "Home",
        selectedIcon = Icons.Rounded.Home,
        unselectedIcon = Icons.Outlined.Home,
    ),
    AuveNavItem(
        id = AuveRoutes.SEARCH,
        label = "Search",
        selectedIcon = Icons.Rounded.Search,
        unselectedIcon = Icons.Outlined.Search,
    ),
    AuveNavItem(
        id = AuveRoutes.LIBRARY,
        label = "Library",
        selectedIcon = Icons.Rounded.LibraryMusic,
        unselectedIcon = Icons.Outlined.LibraryMusic,
    ),
    AuveNavItem(
        id = AuveRoutes.PROFILE,
        label = "You",
        selectedIcon = Icons.Rounded.Person,
        unselectedIcon = Icons.Outlined.Person,
    ),
)

private val TopLevelRouteSet = setOf(
    AuveRoutes.HOME,
    AuveRoutes.SEARCH,
    AuveRoutes.FRAME,
    AuveRoutes.LIBRARY,
    AuveRoutes.PROFILE,
)

@Composable
fun AuveAppShell(
    container: AuveAppContainer,
    themeMode: ThemeMode,
    listeningStats: ListeningStats,
    isInPictureInPicture: Boolean,
    onThemeModeChange: (ThemeMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: AuveRoutes.HOME
    val playbackState by container.playbackController.playbackState
        .collectAsStateWithLifecycle(initialValue = PlaybackState())
    val appearance by container.preferencesRepository.appearanceSettings
        .collectAsStateWithLifecycle(initialValue = UiAppearanceSettings())
    val audioSettings by container.preferencesRepository.audioSettings
        .collectAsStateWithLifecycle(initialValue = AudioSettings())
    val historyRecords by container.historyRepository.observeListeningHistory(1000)
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val likedTracks by container.libraryRepository.observeLikedTracks()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val importedPlaylists by container.importedPlaylistRepository.observeImportedPlaylists()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val coroutineScope = rememberCoroutineScope()

    var pendingFrameTrack by remember { mutableStateOf<Track?>(null) }
    var pendingImportUrl by remember { mutableStateOf<String?>(null) }
    var isDockCompacted by remember { mutableStateOf(false) }
    var accumulatedScrollY by remember { mutableFloatStateOf(0f) }
    var activeStoryStats by remember {
        mutableStateOf(DetailedListeningStats(StatsTimeRange.YEAR))
    }

    val sendTrackToFrame: (Track) -> Unit = { track ->
        pendingFrameTrack = track
        isDockCompacted = false
        navController.navigate(AuveRoutes.FRAME) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    val navigateTopLevel: (String) -> Unit = { route ->
        isDockCompacted = false
        accumulatedScrollY = 0f
        if (route != currentRoute) {
            navController.navigate(route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    val showBottomDock = !isInPictureInPicture && currentRoute in TopLevelRouteSet
    val showMiniPlayer = !isInPictureInPicture &&
        playbackState.hasActiveTrack &&
        currentRoute != AuveRoutes.PLAYER &&
        currentRoute != AuveRoutes.RECAP_STORY
    val reducedMotion = AuveTheme.isReducedMotion
    val fadeDuration = if (reducedMotion) 0 else AuveMotion.CROSSFADE_MS

    LaunchedEffect(currentRoute, showMiniPlayer) {
        if (!showMiniPlayer || currentRoute == AuveRoutes.FRAME) {
            isDockCompacted = false
            accumulatedScrollY = 0f
        }
    }

    // Smoothly compact the unified dock into a single mini-pill when scrolling downward.
    val dockScrollConnection = remember(showMiniPlayer, showBottomDock) {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (!showMiniPlayer || !showBottomDock || source != NestedScrollSource.UserInput) {
                    return Offset.Zero
                }
                if (consumed.y < -2f) {
                    accumulatedScrollY = (accumulatedScrollY + consumed.y).coerceAtLeast(-120f)
                    if (accumulatedScrollY <= -36f && !isDockCompacted) {
                        isDockCompacted = true
                    }
                } else if (consumed.y > 2f) {
                    accumulatedScrollY = (accumulatedScrollY + consumed.y).coerceAtMost(80f)
                    if (accumulatedScrollY >= 24f && isDockCompacted) {
                        isDockCompacted = false
                    }
                }
                return Offset.Zero
            }
        }
    }

    LaunchedEffect(container) {
        container.playbackController.prepare()
        runCatching { container.supabaseRealtimeBridge.connectIfConfigured() }
    }

    CompositionLocalProvider(
        LocalGlassRenderQuality provides appearance.glassRenderQuality,
    ) {
        LiquidGlassBackground(modifier = modifier) {
        LiquidGlassBackdropHost(
            intensity = appearance.glassRefractionIntensity,
            modifier = Modifier.fillMaxSize(),
            overlayContent = {
                AuveUnifiedGlassDock(
                    items = TopLevelNavItems,
                    selectedId = currentRoute,
                    onSelect = { item -> navigateTopLevel(item.id) },
                    playbackState = playbackState,
                    showMiniPlayer = showMiniPlayer,
                    showNavTabs = showBottomDock,
                    isCompacted = isDockCompacted,
                    onExpandDock = {
                        isDockCompacted = false
                        accumulatedScrollY = 0f
                    },
                    onOpenPlayer = { navController.navigate(AuveRoutes.PLAYER) },
                    onTogglePlayPause = { container.playbackController.togglePlayPause() },
                    onSkipNext = { container.playbackController.skipNext() },
                    onSkipPrevious = { container.playbackController.skipPrevious() },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(dockScrollConnection),
            ) {
                NavHost(
                    navController = navController,
                    startDestination = AuveRoutes.HOME,
                    enterTransition = { fadeIn(animationSpec = tween(fadeDuration)) },
                    exitTransition = { fadeOut(animationSpec = tween(fadeDuration)) },
                    popEnterTransition = { fadeIn(animationSpec = tween(fadeDuration)) },
                    popExitTransition = { fadeOut(animationSpec = tween(fadeDuration)) },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    composable(AuveRoutes.HOME) {
                        HomeRoute(
                            musicProvider = container.musicProvider,
                            libraryRepository = container.libraryRepository,
                            historyRepository = container.historyRepository,
                            playbackController = container.playbackController,
                            preferencesRepository = container.preferencesRepository,
                            onOpenSearch = { navigateTopLevel(AuveRoutes.SEARCH) },
                            onOpenProfile = { navigateTopLevel(AuveRoutes.PROFILE) },
                            onOpenAlgorithm = { navController.navigate(AuveRoutes.ALGORITHM) },
                            onSendToFrame = sendTrackToFrame,
                            onOpenStats = { navController.navigate(AuveRoutes.STATS) },
                            onOpenRecognize = { navController.navigate(AuveRoutes.RECOGNIZE) },
                            onOpenPodcasts = { navController.navigate(AuveRoutes.PODCASTS) },
                            onOpenAmbient = { navController.navigate(AuveRoutes.AMBIENT) },
                            onOpenTasteMatch = { navController.navigate(AuveRoutes.TASTE_MATCH) },
                        )
                    }
                    composable(AuveRoutes.FRAME) {
                        FrameRoute(
                            musicProvider = container.musicProvider,
                            libraryRepository = container.libraryRepository,
                            playbackController = container.playbackController,
                            dispatchers = container.dispatchers,
                            pendingTrackToAdd = pendingFrameTrack,
                            onConsumePendingTrack = { pendingFrameTrack = null },
                        )
                    }
                    composable(AuveRoutes.LIBRARY) {
                        LibraryRoute(
                            libraryRepository = container.libraryRepository,
                            historyRepository = container.historyRepository,
                            playbackController = container.playbackController,
                            musicProvider = container.musicProvider,
                            localDeviceProvider = container.localDeviceMusicProvider,
                            importedCount = importedPlaylists.size,
                            onOpenImporter = {
                                pendingImportUrl = null
                                navController.navigate(AuveRoutes.IMPORTER)
                            },
                        )
                    }
                    composable(AuveRoutes.SEARCH) {
                        SearchRoute(
                            musicProvider = container.musicProvider,
                            libraryRepository = container.libraryRepository,
                            historyRepository = container.historyRepository,
                            playbackController = container.playbackController,
                            onNavigateBack = { navController.popBackStack() },
                            onSendToFrame = sendTrackToFrame,
                            onOpenImporter = { url ->
                                pendingImportUrl = url
                                navController.navigate(AuveRoutes.IMPORTER)
                            },
                        )
                    }
                    composable(AuveRoutes.IMPORTER) {
                        PlaylistImporterRoute(
                            importedPlaylistRepository = container.importedPlaylistRepository,
                            musicProvider = container.musicProvider,
                            playbackController = container.playbackController,
                            onFetchPublicPlaylist = { url ->
                                container.publicPlaylistFetcher.fetchPublicPlaylist(url)
                            },
                            initialUrl = pendingImportUrl,
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.TASTE_MATCH) {
                        TasteMatchScreen(
                            history = historyRecords,
                            likedTracks = likedTracks,
                            onSendToFrame = sendTrackToFrame,
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.APPS) {
                        AppLauncherScreen(
                            preferencesRepository = container.preferencesRepository,
                            onOpenMiniApp = { appId ->
                                val dest = when (appId) {
                                    MiniAppId.AMBIENT -> AuveRoutes.AMBIENT
                                    MiniAppId.PODCASTS -> AuveRoutes.PODCASTS
                                    MiniAppId.CLIPS -> AuveRoutes.CLIPS
                                    MiniAppId.DROPS -> AuveRoutes.DROPS
                                    MiniAppId.TRIVIA -> AuveRoutes.TRIVIA
                                    MiniAppId.CONNECT -> AuveRoutes.CONNECT
                                }
                                navController.navigate(dest)
                            },
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.AMBIENT) {
                        AmbientStudyLoungeScreen(
                            onUpdateAmbientLevels = { levels ->
                                container.ambientAudioEngine.updateLevels(levels)
                            },
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.PODCASTS) {
                        PodcastsScreen(
                            podcastRepository = container.podcastRepository,
                            playbackController = container.playbackController,
                            onFetchFeed = { url -> container.podcastRssProvider.fetchFeed(url) },
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.CLIPS) {
                        ClipsMakerScreen(
                            playbackController = container.playbackController,
                            onSendToFrame = sendTrackToFrame,
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.DROPS) {
                        DropCalendarScreen(
                            dropAlertRepository = container.dropAlertRepository,
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.TRIVIA) {
                        MusicTriviaScreen(
                            libraryRepository = container.libraryRepository,
                            historyRepository = container.historyRepository,
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.CONNECT) {
                        MultiDeviceConnectScreen(
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.PROFILE) {
                        val detailedStats = remember(historyRecords) {
                            AuveStatsEngine.compute(history = historyRecords, range = StatsTimeRange.ALL_TIME)
                        }
                        ProfileRoute(
                            themeMode = themeMode,
                            themePalette = appearance.themePalette,
                            onThemeModeChange = onThemeModeChange,
                            onThemePaletteChange = { nextPalette ->
                                coroutineScope.launch {
                                    container.preferencesRepository.updateAppearanceSettings {
                                        it.copy(themePalette = nextPalette)
                                    }
                                }
                            },
                            onOpenSettings = { navController.navigate(AuveRoutes.SETTINGS) },
                            onNavigateBack = { navigateTopLevel(AuveRoutes.HOME) },
                            stats = listeningStats,
                            detailedStats = detailedStats,
                            onOpenAlgorithm = { navController.navigate(AuveRoutes.ALGORITHM) },
                            onOpenTasteMatch = { navController.navigate(AuveRoutes.TASTE_MATCH) },
                            onOpenStats = { navController.navigate(AuveRoutes.STATS) },
                            onOpenHistory = { navController.navigate(AuveRoutes.HISTORY) },
                            onOpenRecognize = { navController.navigate(AuveRoutes.RECOGNIZE) },
                            onOpenEqualizer = { navController.navigate(AuveRoutes.EQUALIZER) },
                            onOpenFrame = { navigateTopLevel(AuveRoutes.FRAME) },
                            onOpenAppLauncher = { navController.navigate(AuveRoutes.APPS) },
                            onOpenImporter = {
                                pendingImportUrl = null
                                navController.navigate(AuveRoutes.IMPORTER)
                            },
                        )
                    }
                    composable(AuveRoutes.STATS) {
                        StatsScreen(
                            history = historyRecords,
                            showStreakOnHome = appearance.showStreakOnHome,
                            onToggleStreakOnHome = { show ->
                                coroutineScope.launch {
                                    container.preferencesRepository.updateAppearanceSettings {
                                        it.copy(showStreakOnHome = show)
                                    }
                                }
                            },
                            onPlayTrack = { track, queue ->
                                container.playbackController.playTrack(track, queue)
                            },
                            onPlayPlaylist = { pl ->
                                if (pl.tracks.isNotEmpty()) {
                                    container.playbackController.playQueue(pl.tracks, 0)
                                }
                            },
                            onOpenRecap = { navController.navigate(AuveRoutes.RECAP) },
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.RECAP) {
                        RecapScreen(
                            history = historyRecords,
                            onWatchStory = { stats ->
                                activeStoryStats = stats
                                navController.navigate(AuveRoutes.RECAP_STORY)
                            },
                            onPlayMix = { mix ->
                                if (mix.isNotEmpty()) container.playbackController.playQueue(mix, 0)
                            },
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.RECAP_STORY) {
                        RecapStoryScreen(
                            stats = activeStoryStats,
                            onClose = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.HISTORY) {
                        HistoryScreen(
                            history = historyRecords,
                            activeTrackId = playbackState.currentTrack?.id,
                            onPlayTrack = { track, queue ->
                                container.playbackController.playTrack(track, queue)
                            },
                            onClearHistory = {
                                coroutineScope.launch { container.historyRepository.clearListeningHistory() }
                            },
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.EQUALIZER) {
                        EqualizerScreen(
                            equalizerController = container.equalizerController,
                            audioSettings = audioSettings,
                            onToggleEnabled = { enabled ->
                                coroutineScope.launch {
                                    container.preferencesRepository.updateAudioSettings {
                                        it.copy(equalizerEnabled = enabled)
                                    }
                                }
                            },
                            onSelectPreset = { idx ->
                                coroutineScope.launch {
                                    container.preferencesRepository.updateAudioSettings {
                                        it.copy(equalizerPresetIndex = idx, equalizerEnabled = true)
                                    }
                                }
                            },
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.RECOGNIZE) {
                        RecognizeMusicScreen(
                            musicProvider = container.musicProvider,
                            onPlayTrack = { track, queue ->
                                container.playbackController.playTrack(track, queue)
                            },
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }
                    composable(AuveRoutes.ALGORITHM) {
                        AlgorithmReaderRoute(
                            musicProvider = container.musicProvider,
                            libraryRepository = container.libraryRepository,
                            historyRepository = container.historyRepository,
                            preferencesRepository = container.preferencesRepository,
                            onNavigateBack = { navController.popBackStack() },
                            onPlayTrack = { track, queue ->
                                container.playbackController.playTrack(track, queue)
                            },
                        )
                    }
                    composable(AuveRoutes.SETTINGS) {
                        SettingsRoute(
                            preferencesRepository = container.preferencesRepository,
                            historyRepository = container.historyRepository,
                            onOpenEqualizer = { navController.navigate(AuveRoutes.EQUALIZER) },
                            onTestApiEndpoint = { rawUrl ->
                                withContext(container.dispatchers.io) {
                                    val cleanBase = AuveUrlSecurity.sanitizeBaseUrl(
                                        rawUrl = rawUrl,
                                        fallback = "",
                                        allowLocalLanHttp = true,
                                    )
                                    if (cleanBase.isBlank()) {
                                        "Invalid URL. Use https://... or local http://10.0.2.2:8080"
                                    } else {
                                        val probeUrls = listOf(
                                            "$cleanBase/api/search/songs?query=test&limit=1",
                                            "$cleanBase/search?q=test&filter=music_songs",
                                            "$cleanBase/api/v1/tracks/trending?limit=1",
                                        )
                                        var outcome = "Server reachable check failed — verify host URL."
                                        for (probe in probeUrls) {
                                            val result = runCatching {
                                                container.sharedHttpClient.newCall(
                                                    Request.Builder().url(probe).get().build(),
                                                ).execute().use { resp -> resp.code }
                                            }.getOrNull()
                                            if (result != null && result in 200..299) {
                                                outcome = "Connected (HTTP $result) at $cleanBase"
                                                break
                                            } else if (result != null) {
                                                outcome = "HTTP $result from $cleanBase"
                                            }
                                        }
                                        outcome
                                    }
                                }
                            },
                            onNavigateBack = { navController.popBackStack() },
                            appVersionName = BuildConfig.VERSION_NAME,
                        )
                    }
                    composable(AuveRoutes.PLAYER) {
                        PlayerRoute(
                            playbackController = container.playbackController,
                            libraryRepository = container.libraryRepository,
                            dispatchers = container.dispatchers,
                            lyricsProvider = container.lyricsProvider,
                            preferencesRepository = container.preferencesRepository,
                            onCollapse = { navController.popBackStack() },
                            onOpenAlgorithm = { navController.navigate(AuveRoutes.ALGORITHM) },
                            onSendToFrame = sendTrackToFrame,
                            onOpenEqualizer = { navController.navigate(AuveRoutes.EQUALIZER) },
                        )
                    }
                }
            }
        }
        }
    }
}
