import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.cirava.app"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.cirava.app"
        // 28 is the floor for passkeys via Credential Manager (docs/adr/0004). Android
        // 8.x devices are a negligible share and poorly suited to background location.
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // The Maps key lives in local.properties (git-ignored) as MAPS_API_KEY and reaches
        // the manifest only through this placeholder. Absent or empty, the app renders an
        // honest "Map isn't configured on this build" state and never initialises Maps.
        // An Android API key is not a server secret, but it is billable and must be
        // restricted to this package and signing certificate (SECURITY.md).
        manifestPlaceholders["mapsApiKey"] = localProperty("MAPS_API_KEY")

        // The backend address for this build, from local.properties as CIRAVA_BACKEND_BASE_URL
        // (the LAN address of the developer's machine for device tests; an https:// origin for
        // a hosted environment). Empty means "no backend": sign-in reports NoBackend honestly.
        buildConfigField("String", "BACKEND_BASE_URL", "\"${localProperty("CIRAVA_BACKEND_BASE_URL")}\"")

        // Firebase (push only, docs/adr/0036): the four values the console shows for the Android app,
        // from local.properties, so no google-services.json and no Google services plugin are needed.
        // All four empty means "no push on this build": the app says updates arrive when it is opened.
        for ((field, key) in listOf("FIREBASE_PROJECT_ID" to "CIRAVA_FIREBASE_PROJECT_ID", "FIREBASE_APP_ID" to "CIRAVA_FIREBASE_APP_ID", "FIREBASE_API_KEY" to "CIRAVA_FIREBASE_API_KEY", "FIREBASE_SENDER_ID" to "CIRAVA_FIREBASE_SENDER_ID")) {
            buildConfigField("String", field, "\"${localProperty(key)}\"")
        }
    }

    buildTypes {
        release {
            // Code and resource optimization (R8). Cirava ships location and identity
            // handling; release builds must be shrunk and obfuscated. Project keep
            // rules live in src/main/keepRules/.
            optimization {
                enable = true
            }
        }
    }
    compileOptions {
        // The Navigation SDK requires core library desugaring (its AAR metadata enforces it).
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// WebRTC and the Navigation SDK both bundle Chromium's `org.jni_zero` support classes, so the build
// refuses the duplicate. The two copies were compared class by class (javap, 2026-10-30): the same API in
// every class, Navigation's a superset (it adds `JniZeroJni`). WebRTC's copy is dropped here and
// Navigation's serves both; nothing else in the AAR is changed, and it has no transitive dependencies.
val webrtcAar: Configuration by configurations.creating { isTransitive = false }
val strippedWebrtcClasses = tasks.register<Jar>("strippedWebrtcClasses") {
    archiveFileName.set("classes.jar")
    destinationDirectory.set(layout.buildDirectory.dir("webrtc-stripped/classes"))
    from(provider { zipTree(zipTree(webrtcAar.singleFile).matching { include("classes.jar") }.singleFile) }) { exclude("org/jni_zero/**") }
}
val strippedWebrtcAar = tasks.register<Zip>("strippedWebrtcAar") {
    archiveFileName.set("webrtc-android-stripped.aar")
    destinationDirectory.set(layout.buildDirectory.dir("webrtc-stripped"))
    from(provider { zipTree(webrtcAar.singleFile) }) { exclude("classes.jar") }
    from(strippedWebrtcClasses)
}

dependencies {
    implementation(project(":shared"))
    webrtcAar(libs.webrtc.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)
    implementation(libs.kotlinx.coroutines.core)
    // Navigation SDK for Android (docs/adr/0043). It REPLACES the Maps SDK: Google states the
    // two cannot coexist, and this artifact ships com.google.android.gms.maps itself. Every
    // other Google dependency therefore excludes play-services-maps, so those classes have
    // exactly one source and Cirava's existing Compose map keeps working on top of them.
    implementation(libs.google.navigation)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(libs.maps.compose) {
        exclude(group = "com.google.android.gms", module = "play-services-maps")
    }
    // Places SDK (New): autocomplete and details behind the domain's PlaceSearchDataSource, bound only
    // when a Maps key is configured; the same restricted key serves the Android SDKs (docs/adr/0042).
    implementation(libs.google.places) {
        exclude(group = "com.google.android.gms", module = "play-services-maps")
    }
    implementation(libs.ktor.client.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services)
    // Push wake-ups only (docs/adr/0036): no analytics, no crash reporting, no other Firebase product.
    implementation(libs.firebase.messaging)
    // Fused location provider; selected at run time only when Play services are usable (docs/adr/0037).
    implementation(libs.play.services.location)
    // Calls (docs/adr/0050): peer-to-peer media; the server never carries any. The AAR is used with its
    // copy of `org.jni_zero` removed — see `strippedWebrtcAar` below.
    implementation(files(strippedWebrtcAar.flatMap { it.archiveFile }).builtBy(strippedWebrtcAar))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

/** Reads one key from the developer's local.properties; empty when absent. Never logged. */
fun localProperty(name: String): String {
    val file = rootProject.file("local.properties")
    if (!file.exists()) return ""
    val properties = Properties()
    file.inputStream().use { properties.load(it) }
    return properties.getProperty(name, "").trim()
}
