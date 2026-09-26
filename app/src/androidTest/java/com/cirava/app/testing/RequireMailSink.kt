package com.cirava.app.testing

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.fail

/**
 * The guard that stops a device suite sending real email.
 *
 * Four device tests sign in for real, which means the backend they point at actually delivers a
 * sign-in code. Against a backend configured with a real provider that is a real message to a
 * real inbox — and the test then fails anyway, because there is no local sink to read the code
 * back from. The failure arrives *after* the send, which is the wrong order: by the time the
 * suite goes red, the mail has gone.
 *
 * `/v1/_local/mail` is registered **only** when the backend is running the in-memory sink
 * (`AuthRoutes`), so asking for it is an exact answer rather than a guess. Every sign-in helper
 * asks first, and a suite pointed at a real-mail backend stops before the first send with an
 * instruction instead of an inbox full of codes.
 *
 * This was written because it happened twice in one session.
 *
 * **Only one direction of this is demonstrated.** The pass-through is exercised on every run
 * against the sink. The refusal is not: reproducing it means pointing a suite at a real-mail
 * backend and trusting this code to stop the send, which is the outcome it exists to prevent. It
 * rests on `AuthRoutes` registering the route only for the sink, and on that backend answering
 * unregistered paths with 404. If you are the first to run a suite against a real provider,
 * this is the line that should stop you — check that it did.
 */
object RequireMailSink {

    /**
     * Fails the test — before anything is sent — unless [baseUrl] is a backend on the mail sink.
     *
     * A missing route means a real provider is configured. Anything else unreachable is reported
     * as what it is, so "the backend is down" never reads as "the backend sends real mail".
     */
    fun orFail(http: HttpClient, baseUrl: String) {
        if (baseUrl.isEmpty()) return // The caller's own assumeTrue already skipped the suite.
        val response: HttpResponse = runBlocking {
            runCatching { http.get("$baseUrl/v1/_local/mail?to=guard@cirava.invalid") }.getOrNull()
        } ?: run {
            fail("The backend at $baseUrl is not reachable, so this suite cannot run.")
            return
        }
        if (response.status == HttpStatusCode.NotFound) {
            fail(
                "The backend at $baseUrl is NOT using the in-memory mail sink, so signing in here " +
                    "would send real email. Restart it with CIRAVA_EMAIL_PROVIDER=local " +
                    "(infra/local/run-backend.sh says so on start-up) and run this suite again."
            )
        }
    }
}
