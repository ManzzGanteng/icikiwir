package com.auve.core.player

/**
 * Phase 1 module anchor for :core-player.
 * Phase 4 will implement ExoPlayer + MediaSessionService,
 * notification/lock-screen/Bluetooth controls, audio focus,
 * and real playback state synchronization here.
 */
object PlayerEngineDefaults {
    const val NOTIFICATION_CHANNEL_ID = "auve_playback"
    const val MEDIA_SESSION_TAG = "auve_media_session"
}
