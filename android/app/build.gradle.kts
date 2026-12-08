plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
 namespace = "com.networkrelay.app"
 compileSdk = 35
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
 defaultConfig { applicationId = "com.networkrelay.app.v4"; minSdk = 29; targetSdk = 35; versionCode = 5; versionName = "4.2-demo" }
}
