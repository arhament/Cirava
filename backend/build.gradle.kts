plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktor)
}

// The Cirava backend (docs/adr/0032): one deployable Ktor application, modular by package,
// on PostgreSQL/PostGIS and Redis, sharing the domain core with the Android app through
// :shared and never depending on :app.
group = "com.cirava"
version = "0.1.0"

application {
    mainClass.set("com.cirava.backend.ApplicationKt")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":shared"))

    // Patched versions of libraries other dependencies bring in (infra/local/osv-scan.mjs, 2026-10-30).
    // Constraints are minimums: a newer version anywhere in the graph still wins.
    implementation(platform("io.netty:netty-bom:4.2.16.Final")) // DNS cache poisoning, decoder leak
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.18.11")) // via the Anthropic SDK: DoS, validator bypasses
    constraints {
        implementation("tools.jackson.core:jackson-core:3.2.3") { because("GHSA-7hhh-6rmp-j9qf, GHSA-p6pp-m3f8-5c89") }
        implementation("tools.jackson.core:jackson-databind:3.2.3") { because("GHSA-cxp5-3px4-pw24, GHSA-q4xh-88c3-wmh7, GHSA-wv8q-qhhj-9h54 and others") }
        implementation("org.apache.httpcomponents.client5:httpclient5:5.6.3") { because("GHSA-hjcp-jmpx-g3qm") }
        implementation("org.apache.httpcomponents.core5:httpcore5:5.4.3") { because("GHSA-hf6x-8p5f-cgmf") }
        implementation("org.apache.httpcomponents.core5:httpcore5-h2:5.4.3") { because("GHSA-v3jc-474w-2wm6") }
    }

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.id)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.default.headers)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.config.yaml)
    // Realtime location stream (docs/adr/0039).
    implementation(libs.ktor.server.websockets)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    // Outbound HTTP to the hosted providers (FCM, email); the mock engine scripts them in tests.
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)

    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.postgresql.jdbc)
    implementation(libs.hikaricp)
    implementation(libs.lettuce.core)
    implementation(libs.webauthn4j.core)
    // The assistant's provider (docs/adr/0049). Used only when a deployment configures it.
    implementation(libs.anthropic.java)

    implementation(libs.opentelemetry.api)
    implementation(libs.opentelemetry.sdk)
    implementation(libs.opentelemetry.exporter.otlp)
    implementation(libs.opentelemetry.ktor)
    implementation(libs.logback.classic)
    implementation(libs.logstash.logback.encoder)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.client.mock)
    // The load baseline's client: the engine the app itself uses, with real connection reuse.
    testImplementation(libs.ktor.client.okhttp)
    testImplementation(libs.ktor.client.websockets)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(testFixtures(project(":shared")))
    testImplementation(libs.webauthn4j.test)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Integration tests need Docker (Testcontainers). They fail loudly, never skip, when it is absent.
    systemProperty("cirava.test.requireDocker", System.getProperty("cirava.test.requireDocker", "true"))
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// The generated Windows start script lists every jar on one `set CLASSPATH=` line, which
// exceeds cmd.exe's line limit for this dependency set. A wildcard classpath is equivalent.
tasks.named<CreateStartScripts>("startScripts") {
    doLast {
        val script = windowsScript
        script.writeText(script.readText().replace(Regex("set CLASSPATH=.*"), Regex.escapeReplacement("set CLASSPATH=%APP_HOME%\\lib\\*")))
    }
}

// The unit and integration suite never runs the load baseline; that task includes the tag itself.
tasks.named<Test>("test") { useJUnitPlatform { excludeTags("load", "live") } }

// The live provider check (docs/adr/0036): one real email through Brevo to a real inbox, run by
// hand during an integration gate. It needs no Docker and no database, and it is excluded from
// `test` because it spends a real send and depends on an external account. Credentials come from
// the environment (infra/local/local.env), never from this file.
tasks.register<Test>("routesLive") {
    group = "verification"
    description = "Calls Google Routes API once with CIRAVA_ROUTES_API_KEY and checks the answer decodes to a shape."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("live") }
    filter { includeTestsMatching("*RoutesLiveTest*") }
    systemProperty("cirava.test.requireDocker", "false")
    outputs.upToDateWhen { false }
    testLogging { events("passed", "failed"); showStandardStreams = true }
}

tasks.register<Test>("brevoLive") {
    group = "verification"
    description = "Sends one real sign-in email through Brevo to CIRAVA_TEST_INBOX and checks Brevo's event log."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("live") }
    filter { includeTestsMatching("*BrevoLiveTest*") }
    systemProperty("cirava.test.requireDocker", "false")
    outputs.upToDateWhen { false }
    testLogging { events("passed", "failed"); showStandardStreams = true }
}

// The load baseline (docs/ops/load-baseline.md): the real engine over the containers, run on
// purpose, never with the unit suite. `./gradlew :backend:loadBaseline -Dcirava.load.vus=100`
tasks.register<Test>("loadBaseline") {
    description = "Runs the backend load baseline and writes docs/ops/load-baseline.md"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("load") }
    outputs.upToDateWhen { false }
    for (k in listOf("cirava.load.vus", "cirava.load.seconds", "cirava.load.thinkMillis")) System.getProperty(k)?.let { systemProperty(k, it) }
    systemProperty("cirava.load.report", rootProject.file("docs/ops/load-baseline.md").absolutePath)
    filter { includeTestsMatching("com.cirava.backend.load.LoadBaseline") }
    testLogging { showStandardStreams = true; events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// The location load baseline (docs/ops/location-load-baseline.md): families publishing, polling and streaming.
tasks.register<Test>("locationLoadBaseline") {
    description = "Runs the location load baseline and writes docs/ops/location-load-baseline.md"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("load") }
    filter { includeTestsMatching("com.cirava.backend.load.LocationLoadBaseline") }
    outputs.upToDateWhen { false }
    for (k in listOf("cirava.load.families", "cirava.load.seconds")) System.getProperty(k)?.let { systemProperty(k, it) }
    systemProperty("cirava.load.report", rootProject.file("docs/ops/location-load-baseline.md").absolutePath)
    testLogging { showStandardStreams = true; events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
