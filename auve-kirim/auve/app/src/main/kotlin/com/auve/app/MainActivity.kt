package com.auve.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auve.core.model.ListeningStats
import com.auve.core.model.ThemeMode
import com.auve.core.player.AuveEqualizerCoordinator
import com.auve.core.ui.components.AuveSplashIntroOverlay
import com.auve.core.ui.theme.AuveTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var isInPipMode by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = (application as AuveApplication).appContainer

        setContent {
            val scope = rememberCoroutineScope()
            val notifPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission(),
                onResult = {},
            )
            LaunchedEffect(Unit) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            val themeMode by container.preferencesRepository.themeMode
                .collectAsStateWithLifecycle(initialValue = ThemeMode.LIGHT)
            val appearance by container.preferencesRepository.appearanceSettings
                .collectAsStateWithLifecycle(initialValue = com.auve.core.model.UiAppearanceSettings())
            val audioSettings by container.preferencesRepository.audioSettings
                .collectAsStateWithLifecycle(initialValue = com.auve.core.model.AudioSettings())
            val listeningStats by container.historyRepository.observeListeningStats()
                .collectAsStateWithLifecycle(initialValue = ListeningStats())

            LaunchedEffect(audioSettings) {
                AuveEqualizerCoordinator.applySettings(
                    enabled = audioSettings.equalizerEnabled,
                    presetIndex = audioSettings.equalizerPresetIndex,
                )
            }

            val systemDark = isSystemInDarkTheme()
            val isDark = when (themeMode) {
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
                ThemeMode.SYSTEM -> systemDark
            }

            DisposableEffect(isDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (isDark) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                )
                onDispose {}
            }

            AuveTheme(
                themeMode = themeMode,
                palette = appearance.themePalette,
                hapticsEnabled = appearance.hapticsEnabled,
            ) {
                var showIntro by rememberSaveable { mutableStateOf(true) }
                Box(modifier = Modifier.fillMaxSize()) {
                    AuveAppShell(
                        container = container,
                        themeMode = themeMode,
                        listeningStats = listeningStats,
                        isInPictureInPicture = isInPipMode,
                        onThemeModeChange = { nextMode ->
                            scope.launch {
                                container.preferencesRepository.setThemeMode(nextMode)
                            }
                        },
                    )
                    if (showIntro && !isInPipMode) {
                        AuveSplashIntroOverlay(
                            onFinished = { showIntro = false },
                        )
                    }
                }
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipMode = isInPictureInPictureMode
    }
}
