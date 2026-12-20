package com.tollgate.app.blocker

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.tollgate.app.R
import com.tollgate.app.blocker.detection.ShortFeedDetector
import com.tollgate.app.blocker.stats.UsageStatsTracker

/**
 * The blocking engine. Scoped by `res/xml/accessibility_service_config.xml` to the
 * packages we support, so the OS never hands us events from any other app.
 *
 * On a blocked surface we do the least invasive thing possible: press Back and leave.
 * The same events also feed [UsageStatsTracker], which is why the Stats screen needs
 * no extra permission.
 *
 * Battery: the ticker interval adapts to what is actually happening (see
 * [nextTickMs]) and stops entirely while the screen is off, so an idle phone costs
 * this service a couple of wakeups a minute at most.
 */
class ShortVideoBlockerService : AccessibilityService() {

    private var lastBlockAt = 0L
    private var lastContentAnalyzeAt = 0L
    private var screenOn = true

    private val handler = Handler(Looper.getMainLooper())
    private var statsTickerRunning = false

    private val statsTicker = object : Runnable {
        override fun run() {
            val service = this@ShortVideoBlockerService
            val sessionActive = UsageStatsTracker.onTick(service, activePackageName())

            // End a break that the clock or the budget has run out of, and keep the
            // pinned "you're unblocked" notice alive while one is running.
            val breakActive = UnblockSchedule.isUnblockActive(service)
            val changed = UnblockSchedule.enforce(service)
            if (changed) BlockerEvents.emit(BlockerController(service).currentState())
            if (changed || breakActive) KeepAliveService.refresh(service)

            handler.postDelayed(this, nextTickMs(sessionActive))
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Nothing can happen while the screen is off: commit the running
                    // session and stop ticking until the screen returns. A break's
                    // countdown is wall-clock and survives without us.
                    screenOn = false
                    UsageStatsTracker.flush(this@ShortVideoBlockerService)
                    handler.removeCallbacks(statsTicker)
                }

                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    if (statsTickerRunning) handler.post(statsTicker)
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        startStatsTracking()
        BlockerEvents.emit(BlockerController(this).currentState())
        if (BlockerPrefs.isMasterEnabled(this)) KeepAliveService.start(this)
    }

    private fun startStatsTracking() {
        if (statsTickerRunning) return
        statsTickerRunning = true
        UsageStatsTracker.prune(this)
        UnblockSchedule.prune(this)
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        handler.post(statsTicker)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val eventType = event.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return

        // Stats are counted before the blocking checks so they keep working even when
        // the master switch (i.e. blocking) is paused.
        UsageStatsTracker.onAccessibilityEvent(this, event.packageName?.toString(), eventType)

        if (!BlockerPrefs.isMasterEnabled(this)) return

        // A break is running (and allowed): leave the user alone.
        if (UnblockSchedule.isUnblockActive(this)) return

        val packageName = event.packageName?.toString() ?: return
        val target = SupportedTargets.forPackage(packageName) ?: return
        if (!BlockerPrefs.isTargetEnabled(this, target.id)) return

        // TYPE_WINDOW_STATE_CHANGED is rare (a window switch) and is the actual
        // "player opened" signal, so it is always analysed. TYPE_WINDOW_CONTENT_CHANGED
        // fires many times a second while scrolling; walking the tree for each one
        // would burn CPU and battery, so cap the rate hard.
        val now = SystemClock.uptimeMillis()
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (now - lastContentAnalyzeAt < CONTENT_ANALYZE_INTERVAL_MS) return
            lastContentAnalyzeAt = now
        }

        // A single navigation fires a storm of events. Without this, chained Back
        // presses would overshoot and exit the app entirely.
        if (now - lastBlockAt < BLOCK_COOLDOWN_MS) return

        val root = resolveRoot(event) ?: return
        val metrics = resources.displayMetrics
        if (!ShortFeedDetector.isBlockedFeed(root, target, metrics.widthPixels, metrics.heightPixels)) return

        lastBlockAt = now
        performGlobalAction(GLOBAL_ACTION_BACK)
        UsageStatsTracker.onBlocked(this, target.id)
        Toast.makeText(this, getString(R.string.blocked_toast, target.displayName), Toast.LENGTH_SHORT).show()
    }

    /**
     * How long to sleep before the next tick. Fast only when there is something to
     * measure: while a monitored app is in the foreground the poll keeps the session
     * alive (a video plays without firing events) and notices the user leaving;
     * during a break it only drives the countdown; with nothing happening, a slow
     * heartbeat is enough — sessions start from accessibility events, not the poll.
     */
    private fun nextTickMs(sessionActive: Boolean): Long = when {
        sessionActive -> ACTIVE_TICK_MS
        UnblockSchedule.isUnblockActive(this) -> BREAK_TICK_MS
        else -> IDLE_TICK_MS
    }

    /** Package of the currently focused window, or null if it can't be read. */
    private fun activePackageName(): String? = try {
        windows.firstOrNull { it.isActive }?.root?.packageName?.toString()
    } catch (e: Exception) {
        null
    }

    /**
     * `rootInActiveWindow` is frequently null mid-transition, which is exactly when a
     * player opens. Prefer the event source and climb to its root.
     */
    private fun resolveRoot(event: AccessibilityEvent): AccessibilityNodeInfo? {
        var node: AccessibilityNodeInfo? = event.source
        var guard = 0
        while (node != null && guard++ < 50) {
            if (node.parent == null) return node
            node = node.parent
        }
        return rootInActiveWindow
    }

    override fun onInterrupt() {
        UsageStatsTracker.flush(this)
    }

    override fun onDestroy() {
        UsageStatsTracker.flush(this)
        handler.removeCallbacks(statsTicker)
        if (statsTickerRunning) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (e: Exception) {
                // Already unregistered; nothing to do.
            }
            statsTickerRunning = false
        }
        super.onDestroy()
    }

    companion object {
        /** Scroll-storm analysis cap; window switches are always analysed. */
        private const val CONTENT_ANALYZE_INTERVAL_MS = 300L

        private const val BLOCK_COOLDOWN_MS = 700L

        /** A monitored app is in the foreground: keep the session accurate. */
        private const val ACTIVE_TICK_MS = 5_000L

        /** Only the break countdown needs attention. */
        private const val BREAK_TICK_MS = 15_000L

        /** Nothing happening: a near-zero heartbeat. */
        private const val IDLE_TICK_MS = 60_000L
    }
}
