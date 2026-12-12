package com.dormpanel.phone

import android.app.Application
import android.app.Activity
import android.os.Bundle
import com.dormpanel.app.schedule.ScheduleCommitSignals

class PhoneApplication : Application() {
    internal val agents by lazy { PhoneAgents(this) }

    override fun onCreate() {
        super.onCreate()
        PhoneProductivity.initialize(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (activity !is AgentWidgetConfiguration) agents.acquire()
            }
            override fun onActivityStopped(activity: Activity) {
                if (activity !is AgentWidgetConfiguration) agents.release()
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        ProductivityWidgets.request(this)
        ScheduleCommitSignals.changed = {
            TodayWidgetUpdates.request(this)
            CourseNotificationCoordinator.request(this)
        }
        CourseNotificationCoordinator.request(this)
    }
}
