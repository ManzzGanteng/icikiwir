package com.auve.core.player

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.auve.core.util.AuveUrlSecurity
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * Native Media3 PlayerView surface (used for ad-free PeerTube / HLS / DASH / MP4 playback).
 * Leaves transport controls to our custom Liquid Glass overlay for a unified UX.
 */
@OptIn(UnstableApi::class)
@Composable
fun AuveExoPlayerSurface(
    controller: AuveVideoController,
    modifier: Modifier = Modifier,
    isInPictureInPicture: Boolean = false,
    resizeMode: Int = AspectRatioFrameLayout.RESIZE_MODE_FIT,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller, isInPictureInPicture) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !isInPictureInPicture) {
                controller.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            PlayerView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                useController = false
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                this.resizeMode = resizeMode
                this.player = controller.player
            }
        },
        update = { view ->
            if (view.player !== controller.player) {
                view.player = controller.player
            }
            if (view.resizeMode != resizeMode) {
                view.resizeMode = resizeMode
            }
        },
    )
}

/**
 * Official HTML5/IFrame WebView surface for providers requiring official embedded players
 * (YouTube IFrame, Vimeo Player, Twitch Embed). Honors provider ToS by pausing when backgrounded
 * unless currently inside Picture-in-Picture mode.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AuveOfficialEmbedWebView(
    embedUrl: String,
    isInPictureInPicture: Boolean,
    modifier: Modifier = Modifier,
    onWebFullscreenChanged: ((Boolean) -> Unit)? = null,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var lastLoadedUrl by remember { mutableStateOf("") }
    var customFullscreenView by remember { mutableStateOf<View?>(null) }
    var customViewCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }

    DisposableEffect(lifecycleOwner, isInPictureInPicture) {
        val observer = LifecycleEventObserver { _, event ->
            val webView = webViewRef ?: return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_PAUSE -> if (!isInPictureInPicture) webView.onPause()
                Lifecycle.Event.ON_RESUME -> webView.onResume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            customViewCallback?.onCustomViewHidden()
            customViewCallback = null
            customFullscreenView = null
            webViewRef?.let { webView ->
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            }
            webViewRef = null
        }
    }

    Box(modifier = modifier) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                WebView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        loadsImagesAutomatically = true
                        allowFileAccess = false
                        allowContentAccess = false
                        setGeolocationEnabled(false)
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            safeBrowsingEnabled = true
                        }
                    }
                    setBackgroundColor(android.graphics.Color.BLACK)

                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val targetUrl = request?.url?.toString().orEmpty()
                            if (AuveUrlSecurity.isAllowedEmbedNavigationUrl(targetUrl, extraAllowedUrl = embedUrl)) {
                                return false
                            }
                            if (AuveUrlSecurity.isSafeExternalHttpsUrl(targetUrl)) {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                                }
                            }
                            return true
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                            customFullscreenView = view
                            customViewCallback = callback
                            onWebFullscreenChanged?.invoke(true)
                        }

                        override fun onHideCustomView() {
                            customViewCallback?.onCustomViewHidden()
                            customFullscreenView = null
                            customViewCallback = null
                            onWebFullscreenChanged?.invoke(false)
                        }
                    }
                    // Official YouTube/Vimeo/Dailymotion Android WebView embeds require a valid HTTPS
                    // Referer header matching the app package ID to avoid Error 153 player rejection.
                    val embedHeaders = mapOf("Referer" to "https://${context.packageName}")
                    if (AuveUrlSecurity.isAllowedEmbedNavigationUrl(embedUrl, extraAllowedUrl = embedUrl)) {
                        lastLoadedUrl = embedUrl
                        loadUrl(embedUrl, embedHeaders)
                    }
                    webViewRef = this
                }
            },
            update = { view ->
                if (AuveUrlSecurity.isAllowedEmbedNavigationUrl(embedUrl, extraAllowedUrl = embedUrl) &&
                    lastLoadedUrl != embedUrl
                ) {
                    lastLoadedUrl = embedUrl
                    val embedHeaders = mapOf("Referer" to "https://${view.context.packageName}")
                    view.loadUrl(embedUrl, embedHeaders)
                }
            },
        )

        customFullscreenView?.let { fsView ->
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    FrameLayout(context).apply {
                        (fsView.parent as? ViewGroup)?.removeView(fsView)
                        addView(
                            fsView,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }
                },
            )
        }
    }
}
