package com.dormpanel.app

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
internal annotation class CalendarUiTest(val supportsRestart: Boolean = false)

/** Wraps fixture rules and JUnit setup so a wrong target fails before any test writes. */
internal class CalendarUiTestRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement {
        val test = description.getAnnotation(CalendarUiTest::class.java) ?: return base
        return object : Statement() {
            override fun evaluate() {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val dailyPackage = "com.dormpanel.app"
                check(BuildConfig.BUILD_TYPE == "x08eTest" &&
                    context.packageName == BuildConfig.APPLICATION_ID &&
                    context.packageName.startsWith("$dailyPackage.")) {
                    "日历仪器测试需要独立应用 ID 的 x08eTest，当前为 ${BuildConfig.BUILD_TYPE} / ${context.packageName}。" +
                        " 请使用 :app:connectedX08eTestAndroidTest -Pdormpanel.testBuildType=x08eTest" +
                        " -Pandroid.experimental.androidTest.builtin_test_platform=true" +
                        "，可通过 -Pdormpanel.testSuffix=.calendarTest 指定独立后缀。"
                }
                val phase = if (test.supportsRestart) InstrumentationRegistry.getArguments().getString("calendarDisplayPhase") else null
                val prefs = context.getSharedPreferences("x08e_calendar_display", Context.MODE_PRIVATE)
                val keys = listOf("week", "courses")
                val previous = prefs.all.filterKeys { it in keys }
                if (phase != "verify") check(prefs.edit().apply { keys.forEach(::remove) }.commit())
                var passed = false
                try {
                    base.evaluate()
                    passed = true
                } finally {
                    if (phase != "seed" || !passed) check(prefs.edit().apply {
                        keys.forEach(::remove)
                        if (phase != "verify") previous.forEach { (key, value) -> putBoolean(key, value as Boolean) }
                    }.commit())
                }
            }
        }
    }
}
