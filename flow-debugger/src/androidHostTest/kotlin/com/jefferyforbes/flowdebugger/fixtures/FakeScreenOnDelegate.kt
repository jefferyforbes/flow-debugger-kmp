package com.jefferyforbes.flowdebugger.fixtures

import android.app.Activity
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher

/** Standalone fake [PlatformDispatcher.ScreenOnDelegate] recording keep-screen-on events. */
class FakeScreenOnDelegate : PlatformDispatcher.ScreenOnDelegate {
    val setKeepScreenOnCalls = mutableListOf<Pair<Activity, Boolean>>()
    val removedActivities = mutableListOf<Activity>()
    var disableAllCallCount: Int = 0
    var clearCallCount: Int = 0
    var callCount: Int = 0

    override fun setKeepScreenOn(activity: Activity, enabled: Boolean) {
        callCount++
        setKeepScreenOnCalls.add(activity to enabled)
    }

    override fun disableAll() {
        callCount++
        disableAllCallCount++
    }

    override fun removeActivity(activity: Activity) {
        callCount++
        removedActivities.add(activity)
    }

    override fun clear() {
        callCount++
        clearCallCount++
    }
}
