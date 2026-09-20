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

    implementation(libs.opentelemetry.api)
    implementation(libs.opentelemetry.sdk)
    implementation(libs.opentelemetry.exporter.otlp)
    implementation(libs.opentelemetry.ktor)
    implementation(libs.logback.classic)
    implementation(libs.logstash.logback.encoder)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.client.mock)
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
