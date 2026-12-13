// Android code shared by the TV app (:app) and the phone player (:phone).
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "lmstv.shared"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false }
}
dependencies {
    api(project(":slimproto"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
