plugins {
    alias(libs.plugins.android.library)
}
android {
    namespace = "com.dormpanel.agent.core"
    compileSdk = 37
    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions.unitTests.all {
        it.systemProperty("agent.repo", rootProject.projectDir.absolutePath)
        it.inputs.dir(rootProject.file("test-vectors/agent-v1"))
        System.getenv("DORMPANEL_AGENT_PYTHON")?.let { python ->
            it.environment("DORMPANEL_AGENT_PYTHON", python)
            it.inputs.dir(rootProject.file("agent-bridge/dormpanel_agent"))
            it.inputs.dir(rootProject.file("agent-bridge/tests"))
            it.inputs.file(rootProject.file("agent-bridge/uv.lock"))
        }
    }
}
dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("org.json:json:20240303")
    testImplementation(libs.junit)
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation(libs.androidx.junit)
}
