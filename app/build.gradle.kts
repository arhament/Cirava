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
        versionCode = 6
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // The Maps key lives in local.properties (git-ignored) as MAPS_API_KEY and reaches
        // the manifest only through this placeholder. Absent or empty, the app renders an
        // honest "Map isn't configured on this build" state and never initialises Maps.
        // An Android API key is not a server secret, but it is billable and must be
        // restricted to this package and signing certificate (SECURITY.md).
        manifestPlaceholders["mapsApiKey"] = localProperty("MAPS_API_KEY")

        // The backend address is set per build type below. Empty means "no backend": sign-in
        // reports NoBackend honestly.

        // Firebase (push only, docs/adr/0036): the four values the console shows for the Android app,
        // from local.properties, so no google-services.json and no Google services plugin are needed.
        // All four empty means "no push on this build": the app says updates arrive when it is opened.
        for ((field, key) in listOf("FIREBASE_PROJECT_ID" to "CIRAVA_FIREBASE_PROJECT_ID", "FIREBASE_APP_ID" to "CIRAVA_FIREBASE_APP_ID", "FIREBASE_API_KEY" to "CIRAVA_FIREBASE_API_KEY", "FIREBASE_SENDER_ID" to "CIRAVA_FIREBASE_SENDER_ID")) {
            buildConfigField("String", field, "\"${localProperty(key)}\"")
        }
    }

    // Release signing is the owner's key and never lives in this repository. When local.properties (or
    // the environment) names a keystore, release builds are signed with it; otherwise they stay unsigned
    // and cannot be installed, which is the honest state of a build nobody has signed.
    val releaseStore = localProperty("CIRAVA_RELEASE_STORE_FILE").ifEmpty { System.getenv("CIRAVA_RELEASE_STORE_FILE").orEmpty() }
    if (releaseStore.isNotEmpty()) {
        signingConfigs.create("release") {
            storeFile = file(releaseStore)
            storePassword = localProperty("CIRAVA_RELEASE_STORE_PASSWORD").ifEmpty { System.getenv("CIRAVA_RELEASE_STORE_PASSWORD").orEmpty() }
            keyAlias = localProperty("CIRAVA_RELEASE_KEY_ALIAS").ifEmpty { System.getenv("CIRAVA_RELEASE_KEY_ALIAS").orEmpty() }
            keyPassword = localProperty("CIRAVA_RELEASE_KEY_PASSWORD").ifEmpty { System.getenv("CIRAVA_RELEASE_KEY_PASSWORD").orEmpty() }
        }
    }

    // A release build talks to a hosted backend over HTTPS, from its own setting; the developer's LAN
    // address (CIRAVA_BACKEND_BASE_URL) never reaches it. A non-HTTPS release address fails the build
    // here rather than the app at its first launch, which is what it used to do.
    val releaseBackend = localProperty("CIRAVA_RELEASE_BACKEND_BASE_URL")
    require(releaseBackend.isEmpty() || releaseBackend.startsWith("https://")) { "CIRAVA_RELEASE_BACKEND_BASE_URL must be an https:// origin" }
    val devBackend = localProperty("CIRAVA_BACKEND_BASE_URL")
    // Play requires the privacy policy inside the app as well as on the listing. Every build type links the
    // published page on the hosted server (infra/selfhost/site); no hosted server means no link.
    val privacyPolicy = if (releaseBackend.isEmpty()) "" else releaseBackend.trimEnd('/') + "/privacy"
    defaultConfig.buildConfigField("String", "PRIVACY_POLICY_URL", "\"$privacyPolicy\"")
    // The terms of use (2026-11-29): bundled in the app as text, and published beside the privacy policy.
    val termsOfUse = if (releaseBackend.isEmpty()) "" else releaseBackend.trimEnd('/') + "/terms"
    defaultConfig.buildConfigField("String", "TERMS_URL", "\"$termsOfUse\"")

    buildTypes {
        debug {
            buildConfigField("String", "BACKEND_BASE_URL", "\"$devBackend\"")
            buildConfigField("boolean", "CLEARTEXT_BACKEND_ALLOWED", "true")
        }
        release {
            // Code and resource optimization (R8). Cirava ships location and identity
            // handling; release builds must be shrunk and obfuscated. Project keep
            // rules live in src/main/keepRules/.
            optimization {
                enable = true
            }
            buildConfigField("String", "BACKEND_BASE_URL", "\"$releaseBackend\"")
            buildConfigField("boolean", "CLEARTEXT_BACKEND_ALLOWED", "false")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        // The release build exactly as shipped — R8, the same keep rules — but installable beside the
        // debug app (its own package), signed with the debug key and allowed to reach the developer's LAN
        // backend. It exists to prove on a phone that shrinking breaks nothing at run time.
        create("releaseCheck") {
            initWith(getByName("release"))
            applicationIdSuffix = ".releasecheck"
            versionNameSuffix = "-releasecheck"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            buildConfigField("String", "BACKEND_BASE_URL", "\"$devBackend\"")
            buildConfigField("boolean", "CLEARTEXT_BACKEND_ALLOWED", "true")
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
    // Patched versions of libraries other dependencies bring in (infra/local/osv-scan.mjs, 2026-10-30).
    constraints {
        implementation("com.google.guava:guava:33.7.2-android") { because("GHSA-xxph-c9ww-hj94") }
        implementation("com.google.protobuf:protobuf-javalite:3.25.5") { because("GHSA-735f-pc8j-v9w8") }
    }
    implementation(project(":shared"))
    webrtcAar(libs.webrtc.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.play.billing)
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
    testImplementation(libs.ktor.client.mock)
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
