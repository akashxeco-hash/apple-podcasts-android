package com.applepodcasts.web

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Foreground Media Service that keeps Apple Podcasts WebView audio playing
 * reliably in the background and exposes lock-screen / notification shade
 * MediaSession controls (Play/Pause, Rewind 15s, Forward 30s).
 *
 * Also manages AudioFocus (pauses on calls/navigation prompts) and
 * ACTION_AUDIO_BECOMING_NOISY (pauses when Bluetooth or wired headphones unplug).
 */
class PodcastPlaybackService : Service() {

    interface PlaybackCommandListener {
        fun onCommandPlay()
        fun onCommandPause()
        fun onCommandRewind15()
        fun onCommandForward30()
        fun onCommandSeekTo(positionMs: Long)
        fun onCommandStop()
    }

    companion object {
        const val CHANNEL_ID = "apple_podcasts_playback_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_UPDATE_STATE = "com.applepodcasts.web.action.UPDATE_STATE"
        const val ACTION_PLAY_PAUSE = "com.applepodcasts.web.action.PLAY_PAUSE"
        const val ACTION_REWIND_15 = "com.applepodcasts.web.action.REWIND_15"
        const val ACTION_FORWARD_30 = "com.applepodcasts.web.action.FORWARD_30"
        const val ACTION_STOP = "com.applepodcasts.web.action.STOP"

        const val EXTRA_IS_PLAYING = "extra_is_playing"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_ARTIST = "extra_artist"
        const val EXTRA_ARTWORK_URL = "extra_artwork_url"
        const val EXTRA_POSITION_MS = "extra_position_ms"
        const val EXTRA_DURATION_MS = "extra_duration_ms"

        private const val WAKELOCK_TAG = "ApplePodcasts::PlaybackWakeLock"

        @Volatile
        var commandListener: PlaybackCommandListener? = null

        @Volatile
        var isServicePlaying: Boolean = false
            private set

        fun updatePlaybackState(
            context: Context,
            isPlaying: Boolean,
            title: String,
            artist: String,
            artworkUrl: String,
            positionMs: Long,
            durationMs: Long
        ) {
            val intent = Intent(context, PodcastPlaybackService::class.java).apply {
                action = ACTION_UPDATE_STATE
                putExtra(EXTRA_IS_PLAYING, isPlaying)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_ARTIST, artist)
                putExtra(EXTRA_ARTWORK_URL, artworkUrl)
                putExtra(EXTRA_POSITION_MS, positionMs)
                putExtra(EXTRA_DURATION_MS, durationMs)
            }
            if (isPlaying) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, PodcastPlaybackService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager

    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var resumeOnFocusGain = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var isForegroundStarted = false
    private var noisyReceiverRegistered = false

    private var currentTitle: String = ""
    private var currentArtist: String = ""
    private var currentArtworkUrl: String = ""
    private var currentArtworkBitmap: Bitmap? = null
    private var currentPositionMs: Long = 0L
    private var currentDurationMs: Long = 0L
    private var isPlaying: Boolean = false

    private val artworkExecutor = Executors.newSingleThreadExecutor()

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    commandListener?.onCommandPlay()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                if (isPlaying) {
                    commandListener?.onCommandPause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                if (isPlaying) {
                    resumeOnFocusGain = true
                    commandListener?.onCommandPause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Keep podcast intelligible; pausing briefly is cleaner for spoken-word audio
                if (isPlaying) {
                    resumeOnFocusGain = true
                    commandListener?.onCommandPause()
                }
            }
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (isPlaying) {
                    resumeOnFocusGain = false
                    commandListener?.onCommandPause()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        currentTitle = getString(R.string.default_episode_title)
        currentArtist = getString(R.string.default_show_name)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        createNotificationChannel()
        initMediaSession()
        initWakeLock()
        registerNoisyReceiver()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Forward hardware / Bluetooth media button intents to MediaSessionCompat
        MediaButtonReceiver.handleIntent(mediaSession, intent)

        when (intent?.action) {
            ACTION_UPDATE_STATE -> {
                val newPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, false)
                val newTitle = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.default_episode_title)
                val newArtist = intent.getStringExtra(EXTRA_ARTIST)?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.default_show_name)
                val newArtworkUrl = intent.getStringExtra(EXTRA_ARTWORK_URL).orEmpty()
                val newPos = intent.getLongExtra(EXTRA_POSITION_MS, currentPositionMs).coerceAtLeast(0L)
                val newDur = intent.getLongExtra(EXTRA_DURATION_MS, currentDurationMs).coerceAtLeast(0L)

                isPlaying = newPlaying
                isServicePlaying = newPlaying
                currentTitle = newTitle
                currentArtist = newArtist
                currentPositionMs = newPos
                currentDurationMs = newDur

                if (newArtworkUrl.isNotEmpty() && newArtworkUrl != currentArtworkUrl) {
                    currentArtworkUrl = newArtworkUrl
                    fetchArtworkAsync(newArtworkUrl)
                }

                if (isPlaying) {
                    requestAudioFocus()
                    acquireWakeLock()
                } else {
                    releaseWakeLock()
                }

                updateMediaSessionMetadata()
                updateMediaSessionPlaybackState()
                promoteOrUpdateNotification()
            }

            ACTION_PLAY_PAUSE -> {
                if (isPlaying) {
                    resumeOnFocusGain = false
                    commandListener?.onCommandPause()
                } else {
                    requestAudioFocus()
                    commandListener?.onCommandPlay()
                }
            }

            ACTION_REWIND_15 -> commandListener?.onCommandRewind15()

            ACTION_FORWARD_30 -> commandListener?.onCommandForward30()

            ACTION_STOP -> {
                isPlaying = false
                isServicePlaying = false
                resumeOnFocusGain = false
                abandonAudioFocus()
                releaseWakeLock()
                commandListener?.onCommandStop()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                isForegroundStarted = false
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isServicePlaying = false
        abandonAudioFocus()
        releaseWakeLock()
        unregisterNoisyReceiver()
        artworkExecutor.shutdownNow()
        mediaSession.isActive = false
        mediaSession.release()
        super.onDestroy()
    }

    private fun initMediaSession() {
        mediaSession = MediaSessionCompat(this, "ApplePodcastsSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    requestAudioFocus()
                    commandListener?.onCommandPlay()
                }

                override fun onPause() {
                    resumeOnFocusGain = false
                    commandListener?.onCommandPause()
                }

                override fun onRewind() {
                    commandListener?.onCommandRewind15()
                }

                override fun onSkipToPrevious() {
                    commandListener?.onCommandRewind15()
                }

                override fun onFastForward() {
                    commandListener?.onCommandForward30()
                }

                override fun onSkipToNext() {
                    commandListener?.onCommandForward30()
                }

                override fun onSeekTo(pos: Long) {
                    commandListener?.onCommandSeekTo(pos.coerceAtLeast(0L))
                }

                override fun onStop() {
                    isPlaying = false
                    isServicePlaying = false
                    resumeOnFocusGain = false
                    abandonAudioFocus()
                    releaseWakeLock()
                    commandListener?.onCommandStop()
                    ServiceCompat.stopForeground(
                        this@PodcastPlaybackService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                    isForegroundStarted = false
                    stopSelf()
                }
            })
            isActive = true
        }
    }

    private fun updateMediaSessionMetadata() {
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, currentArtist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, getString(R.string.app_name))
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, currentDurationMs)

        currentArtworkBitmap?.let { bitmap ->
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bitmap)
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, bitmap)
        }

        mediaSession.setMetadata(builder.build())
    }

    private fun updateMediaSessionPlaybackState() {
        val state = if (isPlaying) {
            PlaybackStateCompat.STATE_PLAYING
        } else {
            PlaybackStateCompat.STATE_PAUSED
        }

        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_REWIND or
            PlaybackStateCompat.ACTION_FAST_FORWARD or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_STOP

        val playbackState = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(state, currentPositionMs, if (isPlaying) 1.0f else 0.0f)
            .build()

        mediaSession.setPlaybackState(playbackState)
    }

    private fun buildNotification(): Notification {
        val contentIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val rewindPendingIntent = serviceActionPendingIntent(ACTION_REWIND_15, 1)
        val playPausePendingIntent = serviceActionPendingIntent(ACTION_PLAY_PAUSE, 2)
        val forwardPendingIntent = serviceActionPendingIntent(ACTION_FORWARD_30, 3)
        val stopPendingIntent = serviceActionPendingIntent(ACTION_STOP, 4)

        val playPauseIcon = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        val playPauseLabel = if (isPlaying) {
            getString(R.string.action_pause)
        } else {
            getString(R.string.action_play)
        }

        val mediaStyle = MediaStyle()
            .setMediaSession(mediaSession.sessionToken)
            .setShowActionsInCompactView(0, 1, 2)
            .setShowCancelButton(true)
            .setCancelButtonIntent(stopPendingIntent)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(currentTitle)
            .setContentText(currentArtist)
            .setSubText(getString(R.string.app_name))
            .setSmallIcon(R.drawable.ic_stat_podcast)
            .setColor(ContextCompat.getColor(this, R.color.podcasts_purple))
            .setContentIntent(contentPendingIntent)
            .setDeleteIntent(stopPendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(isPlaying)
            .setStyle(mediaStyle)
            .addAction(
                R.drawable.ic_replay_15,
                getString(R.string.action_rewind_15),
                rewindPendingIntent
            )
            .addAction(
                playPauseIcon,
                playPauseLabel,
                playPausePendingIntent
            )
            .addAction(
                R.drawable.ic_forward_30,
                getString(R.string.action_forward_30),
                forwardPendingIntent
            )

        currentArtworkBitmap?.let { builder.setLargeIcon(it) }

        return builder.build()
    }

    private fun promoteOrUpdateNotification() {
        val notification = buildNotification()
        if (isPlaying) {
            if (!isForegroundStarted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                isForegroundStarted = true
            } else {
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
        } else {
            if (isForegroundStarted) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                isForegroundStarted = false
            }
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun serviceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, PodcastPlaybackService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(audioFocusChangeListener)
            .build()

        audioFocusRequest = focusRequest
        val result = audioManager.requestAudioFocus(focusRequest)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        hasAudioFocus = false
    }

    private fun initWakeLock() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            WAKELOCK_TAG
        ).apply {
            setReferenceCounted(false)
        }
    }

    private fun acquireWakeLock() {
        wakeLock?.let { lock ->
            if (!lock.isHeld) {
                // Safety timeout of 4 hours to prevent accidental permanent wake lock
                lock.acquire(4 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
            }
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(becomingNoisyReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(becomingNoisyReceiver, filter)
        }
        noisyReceiverRegistered = true
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: IllegalArgumentException) {
            // Receiver was already unregistered
        }
        noisyReceiverRegistered = false
    }

    private fun fetchArtworkAsync(artworkUrl: String) {
        artworkExecutor.execute {
            try {
                val connection = (URL(artworkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    doInput = true
                }
                connection.connect()
                if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                    val bitmap = connection.inputStream.use { BitmapFactory.decodeStream(it) }
                    if (bitmap != null && artworkUrl == currentArtworkUrl) {
                        currentArtworkBitmap = bitmap
                        updateMediaSessionMetadata()
                        promoteOrUpdateNotification()
                    }
                }
                connection.disconnect()
            } catch (_: Exception) {
                // Ignore artwork fetch failures; notification remains functional without artwork
            }
        }
    }
}
