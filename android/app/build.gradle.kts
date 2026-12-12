import java.util.zip.ZipFile

plugins { id("com.android.application") }

// Optional bundled Chromium engine: put a Chromium WebView APK at this path
// (scripts/fetch-chromium-webview.sh downloads Cromite's build). Without it the
// "Bundled Chromium" choice is hidden and the APK stays smaller.
val bundledChromium = file("src/main/assets/chromium-webview.apk")

// CPU architecture to build for: arm64-v8a (phones, default) or x86_64 (emulators):
//   ./gradlew assembleDebug -Prelay.abi=x86_64
val abi = providers.gradleProperty("relay.abi").getOrElse("arm64-v8a")
require(abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64")) { "Unsupported relay.abi: $abi" }
// Offer Bundled Chromium only if the APK has native code for this architecture.
val chromiumUsable = bundledChromium.isFile && ZipFile(bundledChromium).use { zip ->
    zip.entries().asSequence().any { it.name.startsWith("lib/$abi/") }
}

android {
 namespace = "com.networkrelay.app"
 compileSdk { version = release(37) { minorApiLevel = 2 } }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 buildFeatures { buildConfig = true }
 defaultConfig {
  applicationId = "com.networkrelay.app.v4"; minSdk = 29; targetSdk = 35; versionCode = 7; versionName = "4.4-engines"
  buildConfigField("boolean", "BUNDLED_CHROMIUM", chromiumUsable.toString())
  buildConfigField("long", "BUNDLED_CHROMIUM_SIZE", "${if (chromiumUsable) bundledChromium.length() else 0}L")
  ndk { abiFilters += abi }
 }
 // Compress native libraries inside the APK (GeckoView's are large); Android extracts them on install.
 packaging { jniLibs { useLegacyPackaging = true } }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
 implementation("androidx.webkit:webkit:1.12.1")
 implementation("org.mozilla.geckoview:geckoview-$abi:162.0.20261204170453")
 implementation(project(":webviewup"))
}

// Leave the Chromium APK out of the app when it cannot be used (e.g. an x86_64 build).
if (!chromiumUsable) {
 android.androidResources.ignoreAssetsPatterns += "chromium-webview.apk"
}
