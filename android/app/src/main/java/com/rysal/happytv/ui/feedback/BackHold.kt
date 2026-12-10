package com.rysal.happytv.ui.feedback

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.Window
import com.rysal.happytv.crash.PlaybackDiagnostics
import com.rysal.happytv.ui.player.HostMode
import com.rysal.happytv.ui.player.LongBackDecision
import com.rysal.happytv.ui.player.LongBackSequence
import com.rysal.happytv.ui.player.PREVIEW_HOLD_MILLIS
import com.rysal.happytv.ui.player.REPORT_HOLD_MILLIS
import java.util.WeakHashMap

/**
 * #267: hold Back for 3 seconds, on any screen, to save a playback report. One shared piece for
 * every activity instead of per-activity copies:
 *
 * - [BackHoldInstaller] is registered once in `HappyTvApp`. For each activity it wraps the window
 *   callback so a [BackHoldController] sees Back key events before the activity does.
 * - The two activities that host a player (`LiveTvActivity`, `PlayerActivity`) add a
 *   [BackHoldDelegate] with [registerBackHold]; their hold rules (release stops, a 2 second hold
 *   in the preview returns to full screen while held) live in [LongBackSequence], not in the activities.
 * - Every other activity needs nothing: Back passes through untouched until the 3 second mark.
 *
 * A short Back is never touched. Once the report fires, the rest of that key sequence is swallowed
 * so it cannot also act as a Back.
 */
internal interface BackHoldDelegate {
    /** The player host's mode, or null when this screen has no player. */
    val mode: HostMode?

    /** A hold in full screen was released before 3 seconds: stop playback. */
    fun stop()

    /** Back was held in the preview for 2 seconds (#294): back to full screen, key still down. */
    fun returnToFull()
}

/** A one-shot timer the controller starts on Back down. The real one posts to the main looper. */
internal interface HoldTimer {
    fun start(delayMillis: Long, task: () -> Unit)
    fun cancel()
}

internal class HandlerHoldTimer : HoldTimer {
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null

    override fun start(delayMillis: Long, task: () -> Unit) {
        cancel()
        val r = Runnable { pending = null; task() }
        pending = r
        handler.postDelayed(r, delayMillis)
    }

    override fun cancel() {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
    }
}

/** Turns Back key events into the [LongBackSequence] decisions and carries them out. */
internal class BackHoldController(
    private val timer: HoldTimer,
    private val onReport: () -> Unit,
    private val sequence: LongBackSequence = LongBackSequence(),
) {
    var delegate: BackHoldDelegate? = null
    private var previewArmed = false

    /**
     * Returns true when the event is consumed and must not reach the activity. Every Back key-down
     * and repeat is held back; a release before the 3 second mark calls [replay] once (a short Back,
     * delivered to the activity's own callback without passing through here again), so a short Back
     * acts on release and a 3 second hold never reaches the screen at all.
     */
    fun dispatch(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        longPress: Boolean,
        downTime: Long,
        eventTime: Long,
        replay: () -> Unit = {},
    ): Boolean {
        if (keyCode != KeyEvent.KEYCODE_BACK) return false
        val mode = delegate?.mode
        val held = (eventTime - downTime).coerceAtLeast(0L)
        val decision = when (action) {
            KeyEvent.ACTION_DOWN -> {
                val d = sequence.onDown(mode, repeatCount, longPress, held)
                // The timer covers the usual remote that sends no repeats; the repeat check above
                // covers a late timer.
                // #294: in the preview the timer is the shorter return-to-full hold; once that fires the
                // press is spent, so the report never follows it.
                if (repeatCount == 0 && !longPress) {
                    previewArmed = mode == HostMode.Preview
                    timer.start(if (previewArmed) PREVIEW_HOLD_MILLIS else REPORT_HOLD_MILLIS, ::onTimeout)
                }
                d
            }
            KeyEvent.ACTION_UP -> {
                timer.cancel()
                sequence.onUp(mode, held)
            }
            else -> LongBackDecision.Pass
        }
        if (decision == LongBackDecision.Replay) {
            replay()
            return true
        }
        return apply(decision)
    }

    /** The window lost focus or the activity paused mid-press: no replay and no report for it. */
    fun cancelSequence() {
        timer.cancel()
        sequence.cancel()
    }

    private fun onTimeout() {
        apply(if (previewArmed) sequence.onPreviewTimeout(delegate?.mode) else sequence.onReportTimeout())
    }

    private fun apply(decision: LongBackDecision): Boolean = when (decision) {
        LongBackDecision.Pass -> false
        LongBackDecision.Consume, LongBackDecision.Replay -> true
        LongBackDecision.FireStop -> delegate?.let { it.stop(); true } ?: false
        LongBackDecision.FireReturn -> {
            timer.cancel()
            delegate?.let { it.returnToFull(); true } ?: false
        }
        LongBackDecision.FireReport -> {
            timer.cancel()
            onReport()
            true
        }
    }

    /** The activity is going away: drop a pending timer. */
    fun cancel() = timer.cancel()
}

/** Registers the activity's player-host rules with its controller. Call from `onCreate`. */
internal fun Activity.registerBackHold(delegate: BackHoldDelegate) {
    BackHoldInstaller.controllerFor(this).delegate = delegate
}

/** Installs a [BackHoldController] on every activity of the app. */
internal object BackHoldInstaller : Application.ActivityLifecycleCallbacks {

    private val controllers = WeakHashMap<Activity, BackHoldController>()

    fun register(app: Application) {
        app.registerActivityLifecycleCallbacks(this)
    }

    fun controllerFor(activity: Activity): BackHoldController = synchronized(controllers) {
        controllers.getOrPut(activity) {
            BackHoldController(
                timer = HandlerHoldTimer(),
                onReport = { saveReport(activity) },
            )
        }
    }

    private fun saveReport(activity: Activity) {
        PlaybackDiagnostics.event("back held ${REPORT_HOLD_MILLIS / 1000}s on ${activity.javaClass.simpleName}")
        // At once, in the same pill; saving (logcat) can take a second or more. The result replaces it.
        TransientLine.show(activity, REPORT_SAVING, TransientLine.SAVING_MILLIS)
        PlaybackDiagnostics.saveManual { saved ->
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    TransientLine.show(activity, if (saved) REPORT_SAVED else REPORT_NOT_SAVED)
                }
            }
        }
    }

    const val REPORT_SAVING = "Saving report…"
    const val REPORT_SAVED = "Report saved"
    const val REPORT_NOT_SAVED = "Report not saved"

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        val controller = controllerFor(activity)
        val window = activity.window ?: return
        val original = window.callback ?: return
        if (original is BackHoldWindowCallback) return
        window.callback = BackHoldWindowCallback(original, controller)
    }

    override fun onActivityDestroyed(activity: Activity) {
        synchronized(controllers) { controllers.remove(activity) }?.cancel()
    }

    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) {
        synchronized(controllers) { controllers[activity] }?.cancelSequence()
    }
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

/**
 * Forwards everything to the activity's own callback, except that Back key events go to the
 * [controller] first. Written out member by member: Kotlin's `by` does not reliably forward the
 * Java default methods of [Window.Callback] across API levels.
 */
internal class BackHoldWindowCallback(
    private val original: Window.Callback,
    private val controller: BackHoldController,
) : Window.Callback {

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val consumed = try {
            controller.dispatch(
                keyCode = event.keyCode,
                action = event.action,
                repeatCount = event.repeatCount,
                longPress = event.isLongPress,
                downTime = event.downTime,
                eventTime = event.eventTime,
                replay = { replayShortBack(event) },
            )
        } catch (e: Throwable) {
            false
        }
        return consumed || original.dispatchKeyEvent(event)
    }

    /**
     * A short Back, held back until its release: a fresh down then the real release's time, handed
     * straight to the activity's own callback (never to [controller] again).
     */
    private fun replayShortBack(up: KeyEvent) {
        val down = KeyEvent(
            up.downTime, up.downTime, KeyEvent.ACTION_DOWN, up.keyCode, 0, up.metaState,
            up.deviceId, up.scanCode, up.flags and KeyEvent.FLAG_LONG_PRESS.inv(), up.source,
        )
        val release = KeyEvent(
            up.downTime, up.eventTime, KeyEvent.ACTION_UP, up.keyCode, 0, up.metaState,
            up.deviceId, up.scanCode, up.flags and KeyEvent.FLAG_LONG_PRESS.inv(), up.source,
        )
        original.dispatchKeyEvent(down)
        original.dispatchKeyEvent(release)
    }

    override fun dispatchKeyShortcutEvent(event: KeyEvent) = original.dispatchKeyShortcutEvent(event)
    override fun dispatchTouchEvent(event: android.view.MotionEvent) = original.dispatchTouchEvent(event)
    override fun dispatchTrackballEvent(event: android.view.MotionEvent) = original.dispatchTrackballEvent(event)
    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent) = original.dispatchGenericMotionEvent(event)
    override fun dispatchPopulateAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent) =
        original.dispatchPopulateAccessibilityEvent(event)
    override fun onCreatePanelView(featureId: Int) = original.onCreatePanelView(featureId)
    override fun onCreatePanelMenu(featureId: Int, menu: android.view.Menu) = original.onCreatePanelMenu(featureId, menu)
    override fun onPreparePanel(featureId: Int, view: android.view.View?, menu: android.view.Menu) =
        original.onPreparePanel(featureId, view, menu)
    override fun onMenuOpened(featureId: Int, menu: android.view.Menu) = original.onMenuOpened(featureId, menu)
    override fun onMenuItemSelected(featureId: Int, item: android.view.MenuItem) = original.onMenuItemSelected(featureId, item)
    override fun onWindowAttributesChanged(attrs: android.view.WindowManager.LayoutParams?) =
        original.onWindowAttributesChanged(attrs)
    override fun onContentChanged() = original.onContentChanged()
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        // A press cut off by focus loss (a dialog, the keyboard, another window) is dropped.
        if (!hasFocus) controller.cancelSequence()
        original.onWindowFocusChanged(hasFocus)
    }
    override fun onAttachedToWindow() = original.onAttachedToWindow()
    override fun onDetachedFromWindow() = original.onDetachedFromWindow()
    override fun onPanelClosed(featureId: Int, menu: android.view.Menu) = original.onPanelClosed(featureId, menu)
    override fun onSearchRequested() = original.onSearchRequested()
    override fun onSearchRequested(searchEvent: android.view.SearchEvent?) = original.onSearchRequested(searchEvent)
    override fun onWindowStartingActionMode(callback: android.view.ActionMode.Callback?) =
        original.onWindowStartingActionMode(callback)
    override fun onWindowStartingActionMode(callback: android.view.ActionMode.Callback?, type: Int) =
        original.onWindowStartingActionMode(callback, type)
    override fun onActionModeStarted(mode: android.view.ActionMode?) = original.onActionModeStarted(mode)
    override fun onActionModeFinished(mode: android.view.ActionMode?) = original.onActionModeFinished(mode)
    override fun onProvideKeyboardShortcuts(
        data: MutableList<android.view.KeyboardShortcutGroup>?,
        menu: android.view.Menu?,
        deviceId: Int,
    ) = original.onProvideKeyboardShortcuts(data, menu, deviceId)
    override fun onPointerCaptureChanged(hasCapture: Boolean) = original.onPointerCaptureChanged(hasCapture)
}
