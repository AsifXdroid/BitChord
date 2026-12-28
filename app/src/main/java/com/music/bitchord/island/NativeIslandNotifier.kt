package com.music.bitchord.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import com.music.bitchord.R
import java.net.URL
import java.util.concurrent.Executors

/**
 * Native Vivo Origin Island integration via Android 16 Live Updates
 * (POST_PROMOTED_NOTIFICATIONS + Notification.ProgressStyle + shortCriticalText).
 *
 * Zero overlay, zero SYSTEM_ALERT_WINDOW needed, zero overlap with status bar icons:
 * Vivo SystemUI renders the pill directly on the camera cutout and hides the alarm icon.
 */
class NativeIslandNotifier(
    private val context: Context,
    private val playerProvider: () -> Player?,
    private val onOpenApp: () -> Unit,
) {
    companion object {
        private const val CHANNEL_ID = "bitchord_native_island"
        private const val NOTIF_ID = 7001
        private const val EXTRA_REQ_PROMOTED = "android.requestPromotedOngoing"
        const val ACTION_CTRL = "com.music.bitchord.ISLAND_CTRL"
        const val EXTRA_CMD = "cmd"

        @Volatile
        internal var activePlayerRef: (() -> Player?)? = null
    }

    private val nm = context.getSystemService(NotificationManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private var running = false
    private var lastArtUri: String? = null
    private var currentArt: Bitmap? = null
    private var currentAccent: Int = 0xFFFA2D48.toInt()
    private val artCache = object : LinkedHashMap<String, Bitmap>(10, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>) = size > 10
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            update()
            val delay = if (playerProvider()?.isPlaying == true) 1000L else 2500L
            main.postDelayed(this, delay)
        }
    }

    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return
        activePlayerRef = playerProvider
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "BitChord Live Island", NotificationManager.IMPORTANCE_LOW),
        )
        running = true
        main.removeCallbacks(tickRunnable)
        main.post(tickRunnable)
    }

    fun stop() {
        running = false
        main.removeCallbacks(tickRunnable)
        activePlayerRef = null
        runCatching { nm?.cancel(NOTIF_ID) }
    }

    private fun ctrlPi(code: Int, cmd: String): PendingIntent {
        val intent = Intent(context, ControlReceiver::class.java)
            .setAction(ACTION_CTRL)
            .putExtra(EXTRA_CMD, cmd)
        return PendingIntent.getBroadcast(
            context,
            code,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun openPi(): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context,
            0,
            launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun update() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return
        val manager = nm ?: return
        val p = playerProvider()
        val item = p?.currentMediaItem
        if (p == null || item == null ||
            (p.playbackState != Player.STATE_READY && p.playbackState != Player.STATE_BUFFERING && !p.isPlaying)
        ) {
            runCatching { manager.cancel(NOTIF_ID) }
            return
        }

        val meta = p.mediaMetadata
        val title = meta.title?.toString().orEmpty().ifEmpty { "BitChord" }
        val artist = meta.artist?.toString().orEmpty()
        val playing = p.isPlaying
        val durMs = p.duration.coerceAtLeast(0L)
        val posMs = p.currentPosition.coerceIn(0L, if (durMs > 0L) durMs else Long.MAX_VALUE)
        val pct = if (durMs > 0L) ((posMs * 100L) / durMs).toInt().coerceIn(0, 100) else 0
        val timeStr = formatTime(posMs)
        val chip = if (playing) timeStr else "Paused"

        val artUri = meta.artworkUri?.toString()
        if (artUri != null && artUri != lastArtUri) {
            lastArtUri = artUri
            fetchArt(artUri)
        }

        val extras = Bundle().apply {
            putBoolean(EXTRA_REQ_PROMOTED, true)
        }

        val segDone = pct.coerceAtLeast(1)
        val segLeft = (100 - pct).coerceAtLeast(1)
        val style = Notification.ProgressStyle()
            .setProgress(if (durMs > 0L) pct else 0)
            .addProgressSegment(Notification.ProgressStyle.Segment(segDone).setColor(currentAccent))
            .addProgressSegment(Notification.ProgressStyle.Segment(segLeft).setColor(0xFF444444.toInt()))

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.island_ic_play)
            .setContentTitle(title)
            .setContentText(if (artist.isNotEmpty()) "$artist · $timeStr" else "$timeStr / ${formatTime(durMs)}")
            .setSubText(if (playing) "BitChord" else "Paused")
            .setStyle(style)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setShortCriticalText(chip)
            .addExtras(extras)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.island_ic_prev),
                    "Prev",
                    ctrlPi(1, "prev"),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(
                        context,
                        if (playing) R.drawable.island_ic_pause else R.drawable.island_ic_play,
                    ),
                    if (playing) "Pause" else "Play",
                    ctrlPi(2, "toggle"),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.island_ic_next),
                    "Next",
                    ctrlPi(3, "next"),
                ).build(),
            )

        currentArt?.takeIf { !it.isRecycled }?.let { builder.setLargeIcon(it) }
        openPi()?.let { builder.setContentIntent(it) }

        runCatching { manager.notify(NOTIF_ID, builder.build()) }
    }

    private fun fetchArt(uriString: String) {
        val cached = artCache[uriString]
        if (cached != null && !cached.isRecycled) {
            currentArt = cached
            currentAccent = IslandAccentExtractor.extract(cached)
            return
        }
        io.execute {
            val bmp = runCatching {
                when {
                    uriString.startsWith("http://") || uriString.startsWith("https://") ->
                        URL(uriString).openStream().use(BitmapFactory::decodeStream)
                    else -> context.contentResolver.openInputStream(Uri.parse(uriString))
                        ?.use(BitmapFactory::decodeStream)
                }
            }.getOrNull() ?: return@execute
            val accent = IslandAccentExtractor.extract(bmp)
            main.post {
                artCache[uriString] = bmp
                if (lastArtUri == uriString) {
                    currentArt = bmp
                    currentAccent = accent
                    if (running) update()
                }
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val total = ms / 1000L
        val m = total / 60L
        val s = total % 60L
        return "$m:${if (s < 10) "0$s" else "$s"}"
    }

    class ControlReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val p = activePlayerRef?.invoke() ?: return
            when (intent.getStringExtra(EXTRA_CMD)) {
                "prev" -> p.seekToPreviousMediaItem()
                "next" -> p.seekToNextMediaItem()
                "toggle" -> if (p.isPlaying) p.pause() else p.play()
            }
        }
    }
}
