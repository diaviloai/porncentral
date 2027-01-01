package com.yourname.aggregator.ui.player

import android.annotation.SuppressLint
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.yourname.aggregator.AppContainer
import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.NetworkClient
import java.io.ByteArrayInputStream
import kotlin.math.abs

private val BLOCKED_AD_HOSTS = listOf(
    "doubleclick.net",
    "googlesyndication.com",
    "adservice.google",
    "exoclick.com",
    "exosrv.com",
    "realsrv.com",
    "trafficjunky.net",
    "juicyads.com",
    "popads.net",
    "popcash.net",
    "propellerads.com",
    "adsterra.com",
    "hilltopads.net",
    "tsyndicate.com",
    "magsrv.com",
    "bidgear.com",
    "bongacams.com",
    "chaturbate.com",
    "livejasmin.com"
)

private val AD_STREAM_KEYWORDS = listOf(
    "preview", "thumb", "sprite", "banner", "preroll", "pre-roll",
    "vast", "promo", "commercial", "outstream", "adserver", "intro_ad",
    "loop", "widget", "teaser", "spot", "b-roll", "broll",
    "exoclick", "magsrv", "realsrv", "tsyndicate", "juicyads", "trafficjunky"
)

@kotlin.OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
    video: VideoItem,
    container: AppContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val viewModel: PlayerViewModel = viewModel(
        key = video.id,
        factory = PlayerViewModel.Factory(
            video = video,
            repository = container.videoRepository
        )
    )

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val ignoredStreamUrls by viewModel.ignoredStreamUrls.collectAsStateWithLifecycle()
    val isFavorite by viewModel.isFavorite.collectAsStateWithLifecycle()
    val reaction by viewModel.reaction.collectAsStateWithLifecycle()

    var manualWebViewLock by remember(video.id) { mutableStateOf(false) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = video.sourceName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                actions = {
                    if ((uiState as? PlayerUiState.Ready)?.source is StreamSource.DirectStream) {
                        IconButton(onClick = { viewModel.rejectCurrentStreamAndSniffNext() }) {
                            Icon(
                                imageVector = Icons.Filled.SkipNext,
                                contentDescription = "Skip ad / find next stream"
                            )
                        }
                        IconButton(onClick = {
                            manualWebViewLock = true
                            viewModel.switchToWebFallback()
                        }) {
                            Icon(
                                imageVector = Icons.Filled.Language,
                                contentDescription = "Open in WebView"
                            )
                        }
                    }
                    IconButton(onClick = { viewModel.rateVideo(1) }) {
                        Icon(
                            imageVector = if (reaction == 1) Icons.Filled.ThumbUp else Icons.Outlined.ThumbUp,
                            contentDescription = "Thumbs up",
                            tint = if (reaction == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(onClick = { viewModel.rateVideo(-1) }) {
                        Icon(
                            imageVector = if (reaction == -1) Icons.Filled.ThumbDown else Icons.Outlined.ThumbDown,
                            contentDescription = "Thumbs down",
                            tint = if (reaction == -1) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(onClick = { viewModel.toggleFavorite() }) {
                        Icon(
                            imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                            contentDescription = if (isFavorite) "Remove favorite" else "Add favorite",
                            tint = if (isFavorite) Color(0xFFFF4D6D) else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        when (val state = uiState) {
            PlayerUiState.Resolving -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = "Resolving stream...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            is PlayerUiState.Ready -> {
                when (val source = state.source) {
                    is StreamSource.DirectStream -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .verticalScroll(rememberScrollState())
                        ) {
                            DirectExoPlayerBox(
                                stream = source,
                                onPlaybackFailed = { viewModel.rejectCurrentStreamAndSniffNext() },
                                onShortAdFinished = { viewModel.rejectCurrentStreamAndSniffNext() }
                            )

                            VideoDetailsSection(video = video)
                        }
                    }

                    is StreamSource.WebFallback -> {
                        AdBlockingWebView(
                            pageUrl = source.pageUrl,
                            enableStreamSniffing = !manualWebViewLock && ignoredStreamUrls.size < 8,
                            ignoredUrls = ignoredStreamUrls,
                            onStreamSniffed = { streamUrl, headers ->
                                viewModel.promoteToDirectStream(streamUrl, headers)
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun DirectExoPlayerBox(
    stream: StreamSource.DirectStream,
    onPlaybackFailed: () -> Unit,
    onShortAdFinished: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val exoPlayer = remember(stream.url) {
        val dataSourceFactory = OkHttpDataSource.Factory(NetworkClient.okHttpClient)
            .setDefaultRequestProperties(stream.headers)

        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(stream.url))
                playWhenReady = true
                prepare()
            }
    }

    var playerWidthPx by remember { mutableFloatStateOf(1f) }
    var isDraggingSeek by remember { mutableStateOf(false) }
    var dragStartPositionMs by remember { mutableLongStateOf(0L) }
    var dragDeltaMs by remember { mutableLongStateOf(0L) }
    var dragTargetPositionMs by remember { mutableLongStateOf(0L) }
    var dragDurationMs by remember { mutableLongStateOf(0L) }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                onPlaybackFailed()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                    val durationMs = exoPlayer.duration
                    if (durationMs != C.TIME_UNSET && durationMs in 1L..29_999L) {
                        onShortAdFinished()
                    }
                }
            }
        }
        exoPlayer.addListener(listener)

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> exoPlayer.pause()
                Lifecycle.Event.ON_RESUME -> exoPlayer.play()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .background(Color.Black)
            .onSizeChanged { size ->
                if (size.width > 0) playerWidthPx = size.width.toFloat()
            }
            .pointerInput(exoPlayer) {
                var accumulatedDragPx = 0f
                detectHorizontalDragGestures(
                    onDragStart = {
                        val duration = exoPlayer.duration
                        if (duration != C.TIME_UNSET && duration > 0L) {
                            accumulatedDragPx = 0f
                            dragStartPositionMs = exoPlayer.currentPosition
                            dragTargetPositionMs = dragStartPositionMs
                            dragDeltaMs = 0L
                            dragDurationMs = duration
                            isDraggingSeek = true
                        }
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        if (!isDraggingSeek) return@detectHorizontalDragGestures
                        change.consume()
                        accumulatedDragPx += dragAmount
                        val rawDeltaMs = ((accumulatedDragPx / playerWidthPx) * 90_000f).toLong()
                        val target = (dragStartPositionMs + rawDeltaMs).coerceIn(0L, dragDurationMs)
                        dragTargetPositionMs = target
                        dragDeltaMs = target - dragStartPositionMs
                    },
                    onDragEnd = {
                        if (isDraggingSeek) {
                            exoPlayer.seekTo(dragTargetPositionMs)
                            isDraggingSeek = false
                        }
                    },
                    onDragCancel = {
                        isDraggingSeek = false
                    }
                )
            }
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = true
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
            },
            update = { view ->
                view.player = exoPlayer
            },
            modifier = Modifier.fillMaxSize()
        )

        if (isDraggingSeek) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color.Black.copy(alpha = 0.78f),
                modifier = Modifier.align(Alignment.Center)
            ) {
                val sign = if (dragDeltaMs >= 0L) "+" else "-"
                val deltaText = "$sign${formatPlaybackTime(abs(dragDeltaMs))}"
                Text(
                    text = "${formatPlaybackTime(dragTargetPositionMs)} / ${formatPlaybackTime(dragDurationMs)}  ($deltaText)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }
    }
}

private fun formatPlaybackTime(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format("%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format("%02d:%02d", minutes, seconds)
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VideoDetailsSection(video: VideoItem) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = video.title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        if (video.durationFormatted.isNotBlank()) {
            Text(
                text = "Duration: ${video.durationFormatted}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (video.tags.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                video.tags.forEach { tag ->
                    AssistChip(
                        onClick = { },
                        label = { Text(tag) }
                    )
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun AdBlockingWebView(
    pageUrl: String,
    enableStreamSniffing: Boolean,
    ignoredUrls: Set<String>,
    onStreamSniffed: (String, Map<String, String>) -> Unit,
    modifier: Modifier = Modifier
) {
    val allowedRootDomain = remember(pageUrl) {
        extractRootDomain(Uri.parse(pageUrl).host.orEmpty())
    }

    AndroidView(
        factory = { context ->
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )

                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    userAgentString = NetworkClient.DEFAULT_USER_AGENT
                    setSupportMultipleWindows(false)
                    javaScriptCanOpenWindowsAutomatically = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }

                webChromeClient = WebChromeClient()

                webViewClient = object : WebViewClient() {
                    private var handedOff = false

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val targetHost = request?.url?.host?.lowercase().orEmpty()
                        if (targetHost.isEmpty()) return false
                                                val isSameSite = allowedRootDomain.isNotEmpty() &&
                            (targetHost == allowedRootDomain || targetHost.endsWith(".$allowedRootDomain"))
                        return !isSameSite
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val rawUrl = request?.url?.toString().orEmpty()
                        val host = request?.url?.host?.lowercase().orEmpty()

                        val isBlockedAd = BLOCKED_AD_HOSTS.any { blocked ->
                            host == blocked || host.endsWith(".$blocked")
                        }

                        if (isBlockedAd) {
                            return WebResourceResponse(
                                "text/plain",
                                "utf-8",
                                204,
                                "No Content",
                                emptyMap(),
                                ByteArrayInputStream(ByteArray(0))
                            )
                        }

                        if (enableStreamSniffing && !handedOff && rawUrl !in ignoredUrls && isPlayableStreamUrl(rawUrl)) {
                            handedOff = true
                            val cookies = runCatching {
                                CookieManager.getInstance().getCookie(pageUrl)
                            }.getOrNull().orEmpty()

                            val headers = buildMap {
                                put("Referer", pageUrl)
                                put("User-Agent", NetworkClient.DEFAULT_USER_AGENT)
                                if (cookies.isNotBlank()) {
                                    put("Cookie", cookies)
                                }
                            }

                            view?.post {
                                onStreamSniffed(rawUrl, headers)
                            }
                        }

                        return super.shouldInterceptRequest(view, request)
                    }
                }

                loadUrl(pageUrl)
            }
        },
        modifier = modifier
    )
}
private fun isPlayableStreamUrl(url: String): Boolean {
    val lower = url.lowercase()
    if (!lower.startsWith("http")) return false
    if (AD_STREAM_KEYWORDS.any { keyword -> lower.contains(keyword) }) {
        return false
    }
    val path = lower.substringBefore("?")
    return path.endsWith(".m3u8") || path.endsWith(".mp4")
}

private fun extractRootDomain(host: String): String {
    val parts = host.lowercase().split(".").filter { it.isNotBlank() }
    return if (parts.size >= 2) {
        "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
    } else {
        host.lowercase()
    }
}
