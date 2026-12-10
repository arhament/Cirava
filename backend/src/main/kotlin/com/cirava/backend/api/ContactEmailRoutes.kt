package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.safety.ContactEmailChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.time.Duration

/**
 * The page behind "stop these emails" in every email Cirava sends an emergency contact (5 Dec 2026).
 *
 * Public: the people who reach it are not Cirava users. The token in the path is the whole authority, and it
 * grants exactly one thing: stopping or restarting Cirava's emergency emails to the address it was sent to.
 *
 * `GET` only shows the page and never changes anything, because mail scanners open links on their own; the
 * change is a `POST` from the button on it.
 */
fun Route.contactEmailRoutes(backend: Backend) {
    val channel = backend.contactEmail ?: return
    val policy = RateLimitPolicy("contact-email", 60, Duration.ofMinutes(10), failClosed = false)
    rateLimited(backend.rateLimiter, policy, backend.anonymousSubject) {
        get("/contact-email/{token}") {
            val token = call.parameters["token"].orEmpty()
            call.page(channel.state(token), changed = false)
        }
        post("/contact-email/{token}") {
            val token = call.parameters["token"].orEmpty()
            val action = runCatching { call.receiveParameters()["action"] }.getOrNull()
            val state = when (action) {
                "stop" -> channel.setStopped(token, stop = true)
                "resume" -> channel.setStopped(token, stop = false)
                else -> channel.state(token)
            }
            call.page(state, changed = action == "stop" || action == "resume")
        }
    }
}

private suspend fun ApplicationCall.page(state: ContactEmailChannel.LinkState, changed: Boolean) {
    val body = when (state) {
        ContactEmailChannel.LinkState.Active -> """
            <h1>Cirava emergency emails</h1>
            ${if (changed) "<p><strong>Emails are on again.</strong></p>" else ""}
            <p>Someone who trusts you listed this address as an emergency contact in Cirava. Cirava emails it only if they
            ask for help in the app or miss a safety check-in they set, never for anything else.</p>
            <p>If you stop these emails, Cirava will not email this address for <em>anyone</em> who lists it, and they will
            see in the app that you can't be reached this way.</p>
            <form method="post"><input type="hidden" name="action" value="stop">
            <button type="submit">Stop Cirava emergency emails</button></form>
        """
        ContactEmailChannel.LinkState.Stopped -> """
            <h1>Cirava emergency emails are stopped</h1>
            ${if (changed) "<p><strong>Done.</strong> Cirava won't email this address again.</p>" else "<p>Cirava doesn't email this address.</p>"}
            <p>Changed your mind? You can turn them back on.</p>
            <form method="post"><input type="hidden" name="action" value="resume">
            <button type="submit">Turn emergency emails back on</button></form>
        """
        ContactEmailChannel.LinkState.Unknown -> """
            <h1>This link has expired</h1>
            <p>It may be more than a year old, or mistyped. Use the link in a more recent email from Cirava.</p>
        """
    }
    response.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'")
    respondText(
        """<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
        <meta name="robots" content="noindex"><title>Cirava emergency emails</title>
        <style>body{font-family:system-ui,sans-serif;max-width:34rem;margin:2rem auto;padding:0 1rem;line-height:1.5;color:#1b1b1f}
        button{font-size:1rem;padding:.75rem 1.25rem;min-height:48px;border-radius:.5rem;border:1px solid #444;background:#fff;cursor:pointer}</style>
        </head><body>$body</body></html>""".trimIndent(),
        ContentType.Text.Html.withParameter("charset", "utf-8"),
        // 410, not 404: the API's 404 handler would replace this page with a JSON error a person can't read.
        if (state == ContactEmailChannel.LinkState.Unknown) HttpStatusCode.Gone else HttpStatusCode.OK
    )
}
