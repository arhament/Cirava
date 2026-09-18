package com.cirava.app.domain.identity

/**
 * How a session was established. Recorded on the session so the user can see it in a
 * device list ("signed in with a passkey on 12 Sep") and so recovery flows can reason
 * about what the user still has access to.
 *
 * Strategy and sequencing are in docs/adr/0004-authentication-strategy.md. There is
 * deliberately no Password entry.
 */
enum class AuthenticationMethod {
    Passkey,
    EmailCode,
    Google
}
