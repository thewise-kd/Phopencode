package io.github.thewisekd.phopencode.connection

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionSignals

/**
 * Tells [signals] when the app comes to the foreground: when the first of its activities starts
 * while none was started. It counts started activities through the application's activity
 * lifecycle callbacks, which run on the main thread. An activity that stops only to be made again
 * for a configuration change, such as a rotation, is not a trip to the background.
 *
 * The application calls [start] once, for the life of the process; a second call does nothing.
 */
class ForegroundSignalSource(private val signals: ConnectionSignals) : Application.ActivityLifecycleCallbacks {
    /** Main thread only. */
    private var registered = false
    private var started = 0

    // A visible relaunch stops and starts in the same main-thread transaction. If it finishes
    // stopped, the next start is a real return from the background, not the missing replacement.
    private val main = Handler(Looper.getMainLooper())
    private var recreating = false
    private val endRelaunch = Runnable { recreating = false }

    fun start(application: Application) {
        if (registered) return
        registered = true
        application.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        started++
        if (started != 1) return
        if (recreating) {
            main.removeCallbacks(endRelaunch)
            recreating = false
        } else {
            signals.appForegrounded()
        }
    }

    override fun onActivityStopped(activity: Activity) {
        if (started == 0) return
        started--
        if (started == 0 && activity.isChangingConfigurations) {
            recreating = true
            // A return transaction may already be queued. Only a start in this transaction
            // continues the visible activity, so reset before even an already queued return.
            main.postAtFrontOfQueue(endRelaunch)
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}
