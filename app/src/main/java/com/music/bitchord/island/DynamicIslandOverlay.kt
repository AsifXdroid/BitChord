package com.music.bitchord.island

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.music.bitchord.R
import java.net.URL
import java.util.concurrent.Executors

/**
 * Self-contained floating Dynamic Island overlay drawn directly by BitChord via
 * SYSTEM_ALERT_WINDOW (no separate bridge app, no duplicate media notification).
 *
 * Polished alignment & touch handling:
 * - Reads actual DisplayCutout bounds at runtime so the pill wraps symmetrically
 *   around the camera punch-hole with exact status-bar centering.
 * - Uses FLAG_WATCH_OUTSIDE_TOUCH when expanded so tapping anywhere outside collapses cleanly.
 * - Syncs WindowManager layout flags on every expand/collapse so touch targets stay exact.
 */
class DynamicIslandOverlay(
    private val context: Context,
    private val playerProvider: () -> Player?,
    private val isLikedProvider: (String?) -> Boolean,
    private val onToggleLike: () -> Unit,
    private val onOpenApp: () -> Unit,
    private val enabledProvider: () -> Boolean,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private var rootContainer: FrameLayout? = null
    private var wmLayoutParams: WindowManager.LayoutParams? = null
    private var pillCard: LinearLayout? = null
    private var collapsedRow: LinearLayout? = null
    private var cutoutSpacer: View? = null
    private var expandedCol: LinearLayout? = null
    private var queueStrip: LinearLayout? = null

    private var miniArt: ImageView? = null
    private var miniWave: WaveformView? = null
    private var expArt: ImageView? = null
    private var expWave: WaveformView? = null
    private var titleView: TextView? = null
    private var artistView: TextView? = null
    private var curTimeView: TextView? = null
    private var remTimeView: TextView? = null
    private var seekBar: SeekBar? = null
    private var btnStar: ImageButton? = null
    private var btnPlayPause: ImageButton? = null
    private var btnChevron: ImageButton? = null

    private var expanded = false
    private var queueExpanded = false
    private var userSeeking = false
    private var appInForeground = false
    private var lastArtUri: String? = null
    private var lastMediaId: String? = null
    private var currentAccent: Int = 0xFFFA2D48.toInt()
    private val artCache = object : LinkedHashMap<String, Bitmap>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>) = size > 12
    }

    private var attached = false
    private var lifecycleRegistered = false

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        private var startedCount = 0
        override fun onActivityStarted(activity: Activity) {
            startedCount++
            appInForeground = startedCount > 0
            updateVisibility()
        }
        override fun onActivityStopped(activity: Activity) {
            startedCount = (startedCount - 1).coerceAtLeast(0)
            appInForeground = startedCount > 0
            updateVisibility()
        }
        override fun onActivityCreated(a: Activity, b: Bundle?) {}
        override fun onActivityResumed(a: Activity) {}
        override fun onActivityPaused(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
        override fun onActivityDestroyed(a: Activity) {}
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!attached) return
            syncState()
            val delay = if (playerProvider()?.isPlaying == true) 500L else 1500L
            main.postDelayed(this, delay)
        }
    }

    fun start() {
        val app = context.applicationContext as? Application
        if (app != null && !lifecycleRegistered) {
            app.registerActivityLifecycleCallbacks(lifecycleCallbacks)
            lifecycleRegistered = true
        }
        main.post {
            ensureAttached()
            updateVisibility()
            main.removeCallbacks(tickRunnable)
            main.post(tickRunnable)
        }
    }

    fun refresh() {
        main.post {
            ensureAttached()
            updateVisibility()
            syncState()
        }
    }

    fun stop() {
        main.removeCallbacks(tickRunnable)
        val app = context.applicationContext as? Application
        if (app != null && lifecycleRegistered) {
            runCatching { app.unregisterActivityLifecycleCallbacks(lifecycleCallbacks) }
            lifecycleRegistered = false
        }
        main.post { detach() }
    }

    private fun canOverlay(): Boolean =
        Settings.canDrawOverlays(context) && enabledProvider()

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        context.resources.displayMetrics,
    ).toInt()

    private fun roundBg(radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(Color.BLACK)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke((context.resources.displayMetrics.density * 0.75f).toInt().coerceAtLeast(1), 0x26FFFFFF)
    }

    /**
     * Reads the exact physical display cutout bounds when available so the pill
     * aligns vertically and horizontally around the camera punch-hole.
     * Returns Pair(topYpx, cutoutSpacerWidthPx).
     */
    private fun measureCutoutMetrics(): Pair<Int, Int> {
        val fallbackHeight = dp(31)
        val fallbackSpacer = dp(38)
        val statusBarH = run {
            val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) context.resources.getDimensionPixelSize(resId) else dp(38)
        }
        val cutoutRect: Rect? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val bounds = wm.currentWindowMetrics.windowInsets.displayCutout?.boundingRectTop
                if (bounds != null && !bounds.isEmpty) bounds else null
            }.getOrNull()
        } else {
            null
        }
        val pillH = fallbackHeight
        val centerY = if (cutoutRect != null) {
            // Cutout rect starts at 0 and includes top margin down past the lens; center slightly below mid.
            (cutoutRect.top + cutoutRect.bottom) / 2 + dp(3)
        } else {
            statusBarH / 2
        }
        val topY = (centerY - pillH / 2).coerceAtLeast(dp(4))
        val spacerW = if (cutoutRect != null) {
            (cutoutRect.width() + dp(10)).coerceIn(dp(36), dp(52))
        } else {
            fallbackSpacer
        }
        return topY to spacerW
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureAttached() {
        if (attached || !canOverlay()) return
        val (collapsedTopY, spacerW) = measureCutoutMetrics()

        val container = FrameLayout(context).apply {
            setOnTouchListener { _, event ->
                if (expanded && event.action == MotionEvent.ACTION_OUTSIDE) {
                    collapse()
                    true
                } else {
                    false
                }
            }
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(999)
            elevation = dp(8).toFloat()
            clipChildren = true
            clipToPadding = true
            isClickable = true
            isFocusable = false
            setPadding(dp(6), dp(4), dp(7), dp(4))
            setOnClickListener { toggleExpanded() }
        }

        // --- COLLAPSED PILL (tight, centered directly on camera punch-hole) ---
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(23)
        }
        val mArt = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF222222.toInt())
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
        }
        col.addView(mArt, LinearLayout.LayoutParams(dp(21), dp(21)))

        val spacer = View(context)
        col.addView(spacer, LinearLayout.LayoutParams(spacerW, dp(1)))

        val mWave = WaveformView(context)
        col.addView(mWave, LinearLayout.LayoutParams(dp(21), dp(14)))
        card.addView(col, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // --- EXPANDED CARD ---
        val exp = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        // Row 1: Artwork + Title/Artist + Song-accent Waveform
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val eArt = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF222222.toInt())
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(11).toFloat())
                }
            }
            clipToOutline = true
            setOnClickListener {
                collapse()
                onOpenApp()
            }
        }
        topRow.addView(eArt, LinearLayout.LayoutParams(dp(46), dp(46)))

        val metaCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            setOnClickListener {
                collapse()
                onOpenApp()
            }
        }
        val tvTitle = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val tvArtist = TextView(context).apply {
            setTextColor(0xA6FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        metaCol.addView(tvTitle)
        metaCol.addView(tvArtist)
        topRow.addView(metaCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val eWave = WaveformView(context)
        topRow.addView(eWave, LinearLayout.LayoutParams(dp(24), dp(18)))
        exp.addView(topRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Row 2: Seek bar + elapsed / remaining
        val seekRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        val tvCur = TextView(context).apply {
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            fontFeatureSettings = "tnum"
            text = "0:00"
        }
        val sb = SeekBar(context).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(0x3DFFFFFF)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = playerProvider()?.duration?.coerceAtLeast(0L) ?: 0L
                        val target = dur * p / 1000L
                        tvCur.text = formatTime(target)
                        remTimeView?.text = "-${formatTime((dur - target).coerceAtLeast(0L))}"
                    }
                }
                override fun onStartTrackingTouch(s: SeekBar?) { userSeeking = true }
                override fun onStopTrackingTouch(s: SeekBar?) {
                    userSeeking = false
                    val p = playerProvider() ?: return
                    val dur = p.duration.coerceAtLeast(0L)
                    if (dur > 0L && s != null) {
                        p.seekTo(dur * s.progress / 1000L)
                    }
                }
            })
        }
        val tvRem = TextView(context).apply {
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            fontFeatureSettings = "tnum"
            text = "-0:00"
        }
        seekRow.addView(tvCur)
        seekRow.addView(sb, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        seekRow.addView(tvRem)
        exp.addView(seekRow)

        // Row 3: Mature iOS-style vector controls + compact corner chevron
        val ctrlRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), 0, dp(2))
        }
        val bStar = iconButton(R.drawable.island_ic_star_outline, 34) {
            onToggleLike()
            main.postDelayed({ syncState() }, 120L)
        }
        val bPrev = iconButton(R.drawable.island_ic_prev, 38) {
            playerProvider()?.seekToPreviousMediaItem()
        }
        val bPlay = iconButton(R.drawable.island_ic_pause, 42) {
            val p = playerProvider() ?: return@iconButton
            if (p.isPlaying) p.pause() else p.play()
        }
        val bNext = iconButton(R.drawable.island_ic_next, 38) {
            playerProvider()?.seekToNextMediaItem()
        }
        val bOut = iconButton(R.drawable.island_ic_output, 32) {
            openOutputSwitcher()
        }
        val bChev = iconButton(R.drawable.island_ic_chevron, 28) {
            toggleQueue()
        }

        ctrlRow.addView(bStar)
        ctrlRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        ctrlRow.addView(bPrev)
        ctrlRow.addView(View(context), LinearLayout.LayoutParams(dp(12), 1))
        ctrlRow.addView(bPlay)
        ctrlRow.addView(View(context), LinearLayout.LayoutParams(dp(12), 1))
        ctrlRow.addView(bNext)
        ctrlRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        ctrlRow.addView(bOut)
        ctrlRow.addView(bChev)
        exp.addView(ctrlRow)

        // Row 4: Folded-by-default compact 4-track Next Play strip (no header bar)
        val qStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, dp(2))
        }
        exp.addView(qStrip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        card.addView(exp, LinearLayout.LayoutParams(dp(320), LinearLayout.LayoutParams.WRAP_CONTENT))

        // No redundant topMargin — vertical position comes exclusively from wmLp.y!
        val cardLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        )
        container.addView(card, cardLp)

        val wmLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = collapsedTopY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        runCatching {
            wm.addView(container, wmLp)
            attached = true
            rootContainer = container
            wmLayoutParams = wmLp
            pillCard = card
            collapsedRow = col
            cutoutSpacer = spacer
            expandedCol = exp
            queueStrip = qStrip
            miniArt = mArt
            miniWave = mWave
            expArt = eArt
            expWave = eWave
            titleView = tvTitle
            artistView = tvArtist
            curTimeView = tvCur
            remTimeView = tvRem
            seekBar = sb
            btnStar = bStar
            btnPlayPause = bPlay
            btnChevron = bChev
        }
    }

    private fun applyWindowMode(isExpanded: Boolean) {
        val root = rootContainer ?: return
        val lp = wmLayoutParams ?: return
        val (collapsedTopY, _) = measureCutoutMetrics()
        lp.y = if (isExpanded) dp(8) else collapsedTopY
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (isExpanded) WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH else 0)
        runCatching { wm.updateViewLayout(root, lp) }
    }

    private fun iconButton(resId: Int, sizeDp: Int, onClick: () -> Unit): ImageButton =
        ImageButton(context).apply {
            setImageResource(resId)
            background = null
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            setOnClickListener { onClick() }
        }

    private fun toggleExpanded() {
        val root = rootContainer ?: return
        val card = pillCard ?: return
        TransitionManager.beginDelayedTransition(root, AutoTransition().apply { duration = 200L })
        expanded = !expanded
        if (expanded) {
            card.background = roundBg(26)
            card.setPadding(dp(14), dp(14), dp(14), dp(12))
            collapsedRow?.visibility = View.GONE
            expandedCol?.visibility = View.VISIBLE
            populateNextPlay()
        } else {
            collapseInternal(card)
        }
        applyWindowMode(expanded)
    }

    private fun collapse() {
        val card = pillCard ?: return
        if (!expanded) return
        expanded = false
        collapseInternal(card)
        applyWindowMode(false)
    }

    private fun collapseInternal(card: LinearLayout) {
        queueExpanded = false
        btnChevron?.rotation = 0f
        queueStrip?.visibility = View.GONE
        card.background = roundBg(999)
        card.setPadding(dp(6), dp(4), dp(7), dp(4))
        expandedCol?.visibility = View.GONE
        collapsedRow?.visibility = View.VISIBLE
    }

    private fun toggleQueue() {
        val root = rootContainer ?: return
        TransitionManager.beginDelayedTransition(root, AutoTransition().apply { duration = 180L })
        queueExpanded = !queueExpanded
        btnChevron?.animate()?.rotation(if (queueExpanded) 180f else 0f)?.setDuration(180L)?.start()
        if (queueExpanded) {
            populateNextPlay()
            queueStrip?.visibility = View.VISIBLE
        } else {
            queueStrip?.visibility = View.GONE
        }
        applyWindowMode(true)
    }

    private fun openOutputSwitcher() {
        runCatching {
            val intent = Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG")
                .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    private fun populateNextPlay() {
        val strip = queueStrip ?: return
        val p = playerProvider() ?: return
        strip.removeAllViews()
        val start = p.currentMediaItemIndex + 1
        var added = 0
        for (idx in start until p.mediaItemCount) {
            if (added >= 4) break
            val item: MediaItem = p.getMediaItemAt(idx)
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(3), 0, dp(3), 0)
                setOnClickListener {
                    p.seekTo(idx, 0L)
                    p.play()
                    syncState()
                }
            }
            val art = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF242424.toInt())
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(8).toFloat())
                    }
                }
                clipToOutline = true
            }
            val artUri = item.mediaMetadata.artworkUri?.toString()
            if (artUri != null) loadBitmapInto(artUri, art, extractAccent = false)
            val label = TextView(context).apply {
                text = item.mediaMetadata.title?.toString().orEmpty()
                setTextColor(0xBFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, 0)
            }
            col.addView(art, LinearLayout.LayoutParams(dp(64), dp(64)))
            col.addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            strip.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            added++
        }
        if (added == 0) {
            strip.visibility = View.GONE
        }
    }

    private fun updateVisibility() {
        val p = playerProvider()
        val hasTrack = p?.currentMediaItem != null &&
            (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING || p.isPlaying)
        val shouldShow = canOverlay() && hasTrack && !appInForeground
        if (shouldShow && !attached) ensureAttached()
        rootContainer?.visibility = if (shouldShow) View.VISIBLE else View.GONE
        if (!shouldShow) collapse()
    }

    private fun syncState() {
        updateVisibility()
        val p = playerProvider() ?: return
        val item = p.currentMediaItem ?: return
        val meta = p.mediaMetadata
        val playing = p.isPlaying

        titleView?.text = meta.title?.toString().orEmpty().ifEmpty { "BitChord" }
        artistView?.text = meta.artist?.toString().orEmpty()
        miniWave?.setPlaying(playing)
        expWave?.setPlaying(playing)
        btnPlayPause?.setImageResource(if (playing) R.drawable.island_ic_pause else R.drawable.island_ic_play)

        val liked = isLikedProvider(item.mediaId)
        btnStar?.setImageResource(if (liked) R.drawable.island_ic_star_filled else R.drawable.island_ic_star_outline)
        btnStar?.imageTintList = if (liked) ColorStateList.valueOf(currentAccent) else null

        if (!userSeeking) {
            val dur = p.duration.coerceAtLeast(0L)
            val pos = p.currentPosition.coerceIn(0L, if (dur > 0L) dur else Long.MAX_VALUE)
            curTimeView?.text = formatTime(pos)
            remTimeView?.text = "-${formatTime((dur - pos).coerceAtLeast(0L))}"
            seekBar?.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
        }

        val artUri = meta.artworkUri?.toString()
        if (artUri != null && artUri != lastArtUri) {
            lastArtUri = artUri
            loadBitmapInto(artUri, miniArt, extractAccent = true)
            loadBitmapInto(artUri, expArt, extractAccent = false)
        }
        if (item.mediaId != lastMediaId) {
            lastMediaId = item.mediaId
            if (expanded && queueExpanded) populateNextPlay()
        }
    }

    private fun loadBitmapInto(uriString: String, target: ImageView?, extractAccent: Boolean) {
        if (target == null) return
        val cached = artCache[uriString]
        if (cached != null && !cached.isRecycled) {
            target.setImageBitmap(cached)
            if (extractAccent) applyAccent(IslandAccentExtractor.extract(cached))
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
            main.post {
                artCache[uriString] = bmp
                target.setImageBitmap(bmp)
                if (extractAccent) applyAccent(IslandAccentExtractor.extract(bmp))
            }
        }
    }

    private fun applyAccent(color: Int) {
        currentAccent = color
        miniWave?.setAccentColor(color)
        expWave?.setAccentColor(color)
    }

    private fun detach() {
        val v = rootContainer ?: return
        runCatching { wm.removeView(v) }
        rootContainer = null
        wmLayoutParams = null
        pillCard = null
        attached = false
    }

    private fun formatTime(ms: Long): String {
        val total = ms / 1000L
        val m = total / 60L
        val s = total % 60L
        return "$m:${if (s < 10) "0$s" else "$s"}"
    }
}
