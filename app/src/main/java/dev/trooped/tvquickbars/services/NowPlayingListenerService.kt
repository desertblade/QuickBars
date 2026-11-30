package dev.trooped.tvquickbars.services

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import dev.trooped.tvquickbars.background.BackgroundHaConnectionManager
import dev.trooped.tvquickbars.background.HAStateStore
import dev.trooped.tvquickbars.ha.ConnectionState
import dev.trooped.tvquickbars.persistence.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Reads active Android media sessions and forwards their metadata to Home Assistant. */
class NowPlayingListenerService : NotificationListenerService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var connectionJob: Job? = null
    private var artworkJob: Job? = null
    private var positionJob: Job? = null
    private var snapshotRevision = 0L
    private var sessionManager: MediaSessionManager? = null
    private var listenerRegistered = false
    private var receiverRegistered = false
    private val controllers = mutableListOf<MediaController>()
    private val callbacks = mutableMapOf<MediaSession.Token, MediaController.Callback>()
    private var latestSnapshot: MediaSnapshot? = null
    private var lastSentSnapshot: MediaSnapshot? = null

    private val activeSessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { sessions ->
            updateSessions(sessions.orEmpty())
        }

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_REFRESH_MEDIA_SESSIONS) syncReportingState()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this,
            refreshReceiver,
            IntentFilter(ACTION_REFRESH_MEDIA_SESSIONS),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        syncReportingState()
    }

    private fun syncReportingState() {
        if (!AppPrefs.isNowPlayingReportingEnabled(this)) {
            snapshotRevision++
            artworkJob?.cancel()
            artworkJob = null
            positionJob?.cancel()
            positionJob = null
            removeSessionListener()
            connectionJob?.cancel()
            connectionJob = null
            latestSnapshot = null
            lastSentSnapshot = null
            return
        }

        if (connectionJob == null) {
            connectionJob = serviceScope.launch {
                HAStateStore.connection.collect { state ->
                    if (state is ConnectionState.Connected) {
                        latestSnapshot?.let { sendSnapshot(it, force = true) }
                    }
                }
            }
        }

        val manager = sessionManager ?: getSystemService(MediaSessionManager::class.java)
        sessionManager = manager
        if (manager != null && !listenerRegistered) {
            try {
                manager.addOnActiveSessionsChangedListener(
                    activeSessionsListener,
                    ComponentName(this, NowPlayingListenerService::class.java),
                    mainHandler
                )
                listenerRegistered = true
            } catch (error: SecurityException) {
                Log.e(TAG, "Unable to read active media sessions", error)
            } catch (error: IllegalStateException) {
                Log.e(TAG, "Media session listener is not ready", error)
            }
        }
        refreshSessions()
    }

    override fun onListenerDisconnected() {
        snapshotRevision++
        artworkJob?.cancel()
        artworkJob = null
        positionJob?.cancel()
        positionJob = null
        if (AppPrefs.isNowPlayingReportingEnabled(this)) {
            val stopped = (latestSnapshot ?: MediaSnapshot(state = STATE_STOPPED))
                .copy(state = STATE_STOPPED)
            sendSnapshot(stopped)
        }
        removeSessionListener()
        connectionJob?.cancel()
        connectionJob = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        snapshotRevision++
        artworkJob?.cancel()
        artworkJob = null
        positionJob?.cancel()
        positionJob = null
        removeSessionListener()
        if (receiverRegistered) {
            unregisterReceiver(refreshReceiver)
            receiverRegistered = false
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun refreshSessions() {
        if (!AppPrefs.isNowPlayingReportingEnabled(this)) return
        val manager = sessionManager ?: return
        try {
            val sessions = manager.getActiveSessions(
                ComponentName(this, NowPlayingListenerService::class.java)
            )
            updateSessions(sessions)
        } catch (error: SecurityException) {
            Log.e(TAG, "Notification access no longer allows reading media sessions", error)
        } catch (error: IllegalStateException) {
            Log.e(TAG, "Unable to refresh active media sessions", error)
        }
    }

    private fun updateSessions(sessions: List<MediaController>) {
        if (!AppPrefs.isNowPlayingReportingEnabled(this)) return

        val activeTokens = sessions.map { it.sessionToken }.toSet()
        callbacks.keys.filterNot { it in activeTokens }.toList().forEach { token ->
            val callback = callbacks.remove(token) ?: return@forEach
            controllers.firstOrNull { it.sessionToken == token }?.let { controller ->
                runCatching { controller.unregisterCallback(callback) }
            }
        }

        sessions.forEach { controller ->
            val token = controller.sessionToken
            if (token !in callbacks) {
                val callback = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: android.media.session.PlaybackState?) {
                        refreshSelectedSession()
                    }

                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        refreshSelectedSession()
                    }

                    override fun onSessionDestroyed() {
                        refreshSessions()
                    }
                }
                callbacks[token] = callback
                try {
                    controller.registerCallback(callback, mainHandler)
                } catch (error: RuntimeException) {
                    callbacks.remove(token)
                    Log.w(TAG, "Unable to observe a media session", error)
                }
            }
        }

        controllers.clear()
        controllers.addAll(sessions)
        refreshSelectedSession()
    }

    private fun refreshSelectedSession() {
        if (!AppPrefs.isNowPlayingReportingEnabled(this)) return
        val revision = ++snapshotRevision
        positionJob?.cancel()
        positionJob = null

        val selected = controllers.firstOrNull { controller ->
            val state = controller.playbackState?.state
            state in ACTIVE_PLAYBACK_STATES &&
                state != android.media.session.PlaybackState.STATE_PAUSED
        } ?: controllers.firstOrNull { controller ->
            controller.playbackState?.state == android.media.session.PlaybackState.STATE_PAUSED
        }

        if (selected == null) {
            artworkJob?.cancel()
            artworkJob = null
            val stopped = (latestSnapshot ?: MediaSnapshot(state = STATE_STOPPED))
                .copy(state = STATE_STOPPED)
            sendSnapshot(stopped)
            return
        }

        val playbackState = selected.playbackState
        if (playbackState == null) {
            artworkJob?.cancel()
            artworkJob = null
            return
        }
        val state = playbackState.state
        val metadata = selected.metadata
        val packageName = selected.packageName
        val durationMillis = metadata?.longValue(MediaMetadata.METADATA_KEY_DURATION)
        artworkJob?.cancel()
        artworkJob = serviceScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                MediaSnapshot(
                    state = when (state) {
                        android.media.session.PlaybackState.STATE_BUFFERING,
                        android.media.session.PlaybackState.STATE_CONNECTING -> "buffering"
                        android.media.session.PlaybackState.STATE_PAUSED -> "paused"
                        else -> "playing"
                    },
                    appPackage = packageName,
                    appName = packageName?.let(::getApplicationLabel),
                    title = metadata?.let(::getTitle),
                    subtitle = metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE).cleanOrNull(),
                    artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).cleanOrNull(),
                    albumName = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).cleanOrNull(),
                    albumArtist = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).cleanOrNull(),
                    mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).cleanOrNull(),
                    durationSeconds = durationMillis?.div(1000L),
                    positionSeconds = currentPositionMillis(playbackState, durationMillis)
                        ?.div(1000L),
                    seriesTitle = metadata?.getString(METADATA_KEY_SERIES_TITLE).cleanOrNull(),
                    season = metadata?.longValue(METADATA_KEY_SEASON_NUMBER),
                    episode = metadata?.longValue(METADATA_KEY_EPISODE_NUMBER),
                    artwork = getArtwork(metadata, packageName)
                )
            }
            if (revision == snapshotRevision) {
                sendSnapshot(snapshot)
                if (state in POSITION_ADVANCING_STATES) {
                    startPositionUpdates(selected)
                }
            }
        }
    }

    private fun startPositionUpdates(controller: MediaController) {
        positionJob?.cancel()
        positionJob = serviceScope.launch {
            while (true) {
                delay(POSITION_UPDATE_INTERVAL_MS)
                if (!AppPrefs.isNowPlayingReportingEnabled(this@NowPlayingListenerService)) break

                val playbackState = controller.playbackState ?: break
                if (playbackState.state !in POSITION_ADVANCING_STATES) break

                val snapshot = latestSnapshot ?: continue
                val durationMillis = controller.metadata
                    ?.longValue(MediaMetadata.METADATA_KEY_DURATION)
                val positionSeconds = currentPositionMillis(playbackState, durationMillis)
                    ?.div(1000L) ?: continue
                sendSnapshot(
                    snapshot.copy(
                        durationSeconds = durationMillis?.div(1000L) ?: snapshot.durationSeconds,
                        positionSeconds = positionSeconds
                    ),
                    includeArtwork = false
                )
            }
            positionJob = null
        }
    }

    private fun getArtwork(metadata: MediaMetadata?, packageName: String?): ArtworkPayload? {
        if (metadata != null) {
            val artworkUris = listOf(
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
                MediaMetadata.METADATA_KEY_ART_URI,
                MediaMetadata.METADATA_KEY_ALBUM_ART_URI
            )
            artworkUris.forEach { key ->
                val uri = metadata.getString(key).cleanOrNull() ?: return@forEach
                loadBitmapFromUri(uri)?.let { bitmap ->
                    encodeArtwork(bitmap, isProviderIcon = false)?.let { return it }
                }
            }

            val bitmapKeys = listOf(
                MediaMetadata.METADATA_KEY_DISPLAY_ICON,
                MediaMetadata.METADATA_KEY_ART,
                MediaMetadata.METADATA_KEY_ALBUM_ART
            )
            bitmapKeys.forEach { key ->
                runCatching { metadata.getBitmap(key) }.getOrNull()?.let { bitmap ->
                    encodeArtwork(bitmap, isProviderIcon = false)?.let { return it }
                }
            }
        }

        return packageName?.let(::getProviderIcon)
            ?.let { encodeArtwork(it, isProviderIcon = true) }
    }

    private fun currentPositionMillis(
        playbackState: android.media.session.PlaybackState,
        durationMillis: Long?
    ): Long? {
        val position = playbackState.position
        if (position < 0L) return null

        val advancesPosition = playbackState.state in setOf(
            android.media.session.PlaybackState.STATE_PLAYING,
            android.media.session.PlaybackState.STATE_FAST_FORWARDING,
            android.media.session.PlaybackState.STATE_REWINDING
        )
        val lastUpdateTime = playbackState.lastPositionUpdateTime
        val speed = playbackState.playbackSpeed
        val currentPosition = if (
            advancesPosition && lastUpdateTime > 0L && speed.isFinite()
        ) {
            val elapsedMillis = (SystemClock.elapsedRealtime() - lastUpdateTime).coerceAtLeast(0L)
            (position.toDouble() + elapsedMillis.toDouble() * speed).toLong()
        } else {
            position
        }
        val nonNegativePosition = currentPosition.coerceAtLeast(0L)
        return durationMillis?.takeIf { it > 0L }
            ?.let { nonNegativePosition.coerceAtMost(it) }
            ?: nonNegativePosition
    }

    private fun loadBitmapFromUri(rawUri: String): Bitmap? {
        return try {
            val uri = Uri.parse(rawUri)
            if (uri.scheme !in setOf("content", "file", "android.resource")) return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val boundsStream = contentResolver.openInputStream(uri) ?: return null
            boundsStream.use { input -> BitmapFactory.decodeStream(input, null, bounds) }

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sampleSize = 1
            while (maxOf(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize) > MAX_IMAGE_DIMENSION) {
                sampleSize *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, options)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getProviderIcon(packageName: String): Bitmap? = try {
        val drawable = packageManager.getApplicationIcon(packageName)
        Bitmap.createBitmap(
            MAX_IMAGE_DIMENSION,
            MAX_IMAGE_DIMENSION,
            Bitmap.Config.ARGB_8888
        ).also { bitmap ->
            drawable.setBounds(0, 0, bitmap.width, bitmap.height)
            drawable.draw(Canvas(bitmap))
        }
    } catch (_: Exception) {
        null
    }

    private fun encodeArtwork(bitmap: Bitmap, isProviderIcon: Boolean): ArtworkPayload? {
        return try {
            val source = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                bitmap
            }

            if (source == null) {
                null
            } else {
                var targetDimension = MAX_IMAGE_DIMENSION
                var result: ArtworkPayload? = null
                while (targetDimension >= MIN_IMAGE_DIMENSION && result == null) {
                    val scaled = scaleToFit(source, targetDimension)
                    val output = ByteArrayOutputStream()
                    val contentType = if (isProviderIcon) "image/png" else "image/jpeg"
                    val compressed = if (isProviderIcon) {
                        scaled.compress(Bitmap.CompressFormat.PNG, 100, output)
                    } else {
                        val quality = if (targetDimension == MAX_IMAGE_DIMENSION) 82 else 72
                        scaled.compress(Bitmap.CompressFormat.JPEG, quality, output)
                    }

                    val bytes = output.toByteArray()
                    if (compressed && bytes.size <= MAX_ARTWORK_BYTES) {
                        val hash = MessageDigest.getInstance("SHA-256")
                            .digest(bytes)
                            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
                        result = ArtworkPayload(
                            base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                            contentType = contentType,
                            hash = hash
                        )
                    } else {
                        targetDimension /= 2
                    }
                }
                result
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun scaleToFit(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val longestSide = maxOf(bitmap.width, bitmap.height)
        if (longestSide <= maxDimension) return bitmap
        val scale = maxDimension.toFloat() / longestSide
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun getApplicationLabel(packageName: String): String? = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0))
            .toString().cleanOrNull()
    } catch (_: Exception) {
        null
    }

    private fun getTitle(metadata: MediaMetadata): String? =
        metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).cleanOrNull()
            ?: metadata.getString(MediaMetadata.METADATA_KEY_TITLE).cleanOrNull()
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION).cleanOrNull()

    private fun sendSnapshot(
        snapshot: MediaSnapshot,
        force: Boolean = false,
        includeArtwork: Boolean = true
    ) {
        if (!AppPrefs.isNowPlayingReportingEnabled(this)) return
        latestSnapshot = snapshot
        if (!force && snapshot == lastSentSnapshot) return

        val client = BackgroundHaConnectionManager.getClient() ?: return
        if (client.fireEvent(EVENT_TYPE, snapshot.toEventData(includeArtwork))) {
            lastSentSnapshot = snapshot
        }
    }

    private fun removeSessionListener() {
        if (listenerRegistered) {
            runCatching { sessionManager?.removeOnActiveSessionsChangedListener(activeSessionsListener) }
            listenerRegistered = false
        }
        callbacks.forEach { (token, callback) ->
            controllers.firstOrNull { it.sessionToken == token }?.let { controller ->
                runCatching { controller.unregisterCallback(callback) }
            }
        }
        callbacks.clear()
        controllers.clear()
        sessionManager = null
    }

    private fun String?.cleanOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    private fun MediaMetadata.longValue(key: String): Long? =
        if (containsKey(key)) getLong(key).takeIf { it >= 0L } else null

    private data class MediaSnapshot(
        val state: String,
        val appPackage: String? = null,
        val appName: String? = null,
        val title: String? = null,
        val subtitle: String? = null,
        val artist: String? = null,
        val albumName: String? = null,
        val albumArtist: String? = null,
        val mediaId: String? = null,
        val durationSeconds: Long? = null,
        val positionSeconds: Long? = null,
        val seriesTitle: String? = null,
        val season: Long? = null,
        val episode: Long? = null,
        val artwork: ArtworkPayload? = null
    ) {
        fun toEventData(includeArtwork: Boolean = true): JSONObject = JSONObject().apply {
            put("state", state)
            putOptional("app_package", appPackage)
            putOptional("app_name", appName)
            putOptional("media_title", title)
            putOptional("media_subtitle", subtitle)
            putOptional("media_artist", artist)
            putOptional("media_album_name", albumName)
            putOptional("media_album_artist", albumArtist)
            putOptional("media_id", mediaId)
            putOptional("media_duration", durationSeconds)
            putOptional("media_position", positionSeconds)
            putOptional("media_series_title", seriesTitle)
            putOptional("media_season", season)
            putOptional("media_episode", episode)
            if (includeArtwork) {
                putOptional("media_artwork_base64", artwork?.base64)
                putOptional("media_artwork_content_type", artwork?.contentType)
                putOptional("media_artwork_hash", artwork?.hash)
            }
        }

        private fun JSONObject.putOptional(key: String, value: Any?) {
            if (value != null) put(key, value)
        }
    }

    private data class ArtworkPayload(
        val base64: String,
        val contentType: String,
        val hash: String
    )

    companion object {
        private const val TAG = "NowPlayingListener"
        private const val EVENT_TYPE = "quickbars_now_playing"
        private const val ACTION_REFRESH_MEDIA_SESSIONS =
            "dev.trooped.tvquickbars.action.REFRESH_MEDIA_SESSIONS"
        private const val STATE_STOPPED = "stopped"
        private const val MAX_IMAGE_DIMENSION = 512
        private const val MIN_IMAGE_DIMENSION = 128
        private const val MAX_ARTWORK_BYTES = 384 * 1024
        private const val POSITION_UPDATE_INTERVAL_MS = 10_000L
        private const val METADATA_KEY_SERIES_TITLE = "android.media.metadata.SERIES_TITLE"
        private const val METADATA_KEY_SEASON_NUMBER = "android.media.metadata.SEASON_NUMBER"
        private const val METADATA_KEY_EPISODE_NUMBER = "android.media.metadata.EPISODE_NUMBER"

        private val POSITION_ADVANCING_STATES = setOf(
            android.media.session.PlaybackState.STATE_PLAYING,
            android.media.session.PlaybackState.STATE_FAST_FORWARDING,
            android.media.session.PlaybackState.STATE_REWINDING
        )

        private val ACTIVE_PLAYBACK_STATES = setOf(
            android.media.session.PlaybackState.STATE_PLAYING,
            android.media.session.PlaybackState.STATE_FAST_FORWARDING,
            android.media.session.PlaybackState.STATE_REWINDING,
            android.media.session.PlaybackState.STATE_BUFFERING,
            android.media.session.PlaybackState.STATE_CONNECTING,
            android.media.session.PlaybackState.STATE_PAUSED,
            android.media.session.PlaybackState.STATE_SKIPPING_TO_NEXT,
            android.media.session.PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
            android.media.session.PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM
        )

        fun requestRefresh(context: Context) {
            context.sendBroadcast(
                Intent(ACTION_REFRESH_MEDIA_SESSIONS).setPackage(context.packageName)
            )
        }
    }
}
