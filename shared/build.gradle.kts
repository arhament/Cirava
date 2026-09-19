plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
}

// The portable core (docs/adr/0031): ids, value objects, state machines, policies and the
// one PermissionEvaluator, compiled once for the Android app and the Ktor backend.
// Nothing here may import android.*, androidx.*, a database, a transport or a DI
// framework; the build verifies that (see the `verifyPortable` task).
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
    // The `/v1` wire contract (com.cirava.contract.v1) is data both sides compile against;
    // kotlinx-serialization is multiplatform and carries no platform or transport code.
    api(libs.kotlinx.serialization.core)
    // The golden authorization table lives in test fixtures so the backend's tests can run
    // the very same cases against contexts built from its database (docs/adr/0031).
    testFixturesImplementation(project(":shared"))
    testImplementation(libs.junit)
}

val verifyPortable by tasks.registering {
    description = "Fails if the shared core imports a platform, transport, persistence or DI framework."
    val sources = layout.projectDirectory.dir("src/main/kotlin")
    inputs.dir(sources)
    doLast {
        val forbidden = listOf("android.", "androidx.", "javax.inject", "dagger.", "io.ktor", "kotlinx.coroutines", "java.sql", "javax.sql", "org.jetbrains.exposed")
        val offenders = sources.asFileTree.matching { include("**/*.kt") }.files.flatMap { file ->
            file.readLines().withIndex().filter { (_, line) ->
                line.startsWith("import ") && forbidden.any { line.removePrefix("import ").startsWith(it) }
            }.map { (n, line) -> "${file.relativeTo(sources.asFile)}:${n + 1}: $line" }
        }
        if (offenders.isNotEmpty()) throw GradleException("shared/ is not portable:\n" + offenders.joinToString("\n"))
    }
}
tasks.named("check") { dependsOn(verifyPortable) }
