plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
}

tasks.register("ciCheck") {
    group = "verification"
    description = "Run JVM tests, Debug lint and both Android builds without publishing."
    dependsOn(":app:testDebugUnitTest", ":app:lintDebug", ":app:assembleDebug", ":app:assembleRelease")
}
