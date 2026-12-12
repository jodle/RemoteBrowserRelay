plugins {
    id("com.android.application") version "9.5.3" apply false
    // AGP 9 compiles Kotlin itself; this pins the Kotlin version it uses (GeckoView needs 2.4+).
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
}
