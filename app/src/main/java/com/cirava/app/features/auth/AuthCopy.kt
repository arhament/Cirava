package com.cirava.app.features.auth

import com.cirava.app.domain.identity.AuthFailure
import com.cirava.contract.v1.PasskeyConfigurationProblems

/**
 * Every sentence the sign-in and account screens say about a failure, in one place (docs/adr/0046).
 *
 * One place because there were two: `AuthEntryScreen` had its own `when` and `AccountViewModel` had a
 * shorter one, so "this device can't create a Cirava passkey yet" and "passkeys aren't available on
 * this device yet" were the same cause worded twice — and both were wrong for most of the failures
 * that reached them. A single exhaustive `when` over [AuthFailure] means adding a cause is a compile
 * error until somebody writes what to say about it.
 *
 * Rules these sentences follow: say what happened, say whose problem it is, and say the next step.
 * Never expose a challenge, an origin, a credential id or anything cryptographic — §22 of the phase
 * brief, and plain decency: a person reading "SecurityError: origin mismatch" learns nothing they
 * can act on.
 */
object AuthCopy {

    /** The headline. Short, and never "Passkey failed". */
    fun headline(failure: AuthFailure): String = when (failure) {
        AuthFailure.InvalidEmail -> "That doesn't look like an email address"
        AuthFailure.InvalidCode -> "That code isn't right"
        AuthFailure.ExpiredCode -> "That code can't be used any more"
        AuthFailure.RateLimited -> "Too many tries for now"
        AuthFailure.AccountLocked -> "This account is paused"
        AuthFailure.NetworkUnavailable -> "Couldn't reach Cirava"
        AuthFailure.Unexpected -> "Sign-in didn't complete"

        AuthFailure.PasskeyCancelled -> "Passkey sign-in was cancelled"
        AuthFailure.PasskeyNoProvider -> "No passkey app on this phone"
        AuthFailure.PasskeyAppNotAssociated -> "This build can't use passkeys yet"
        AuthFailure.PasskeyScreenLockNeeded -> "This phone needs a screen lock first"
        AuthFailure.PasskeyAlreadyOnThisDevice -> "This phone already has a Cirava passkey"
        AuthFailure.PasskeyUnavailable -> "Passkeys aren't available on this phone"
        AuthFailure.PasskeyNotRegistered -> "No Cirava passkey on this phone"
        AuthFailure.PasskeyRevoked -> "That passkey was removed"
        AuthFailure.PasskeyChallengeExpired -> "That took too long"
        AuthFailure.PasskeyRejected -> "Cirava didn't accept that passkey"
        AuthFailure.PasskeyInterrupted -> "Something interrupted that"
    }

    /** What to do about it, or null when the headline is the whole story. */
    fun detail(failure: AuthFailure): String? = when (failure) {
        AuthFailure.InvalidEmail -> null
        AuthFailure.InvalidCode -> "Check the email and try again. After five wrong tries you'll need a new code."
        AuthFailure.ExpiredCode -> "Ask for a new code and use it within ten minutes."
        AuthFailure.RateLimited -> "Wait a few minutes before asking for another code."
        AuthFailure.AccountLocked -> null
        AuthFailure.NetworkUnavailable -> "Nothing was sent. Check your connection and try again."
        AuthFailure.Unexpected -> "Cirava answered in a way this app didn't expect. Try again in a moment."

        AuthFailure.PasskeyCancelled -> "Nothing was changed. Try again, or sign in with an email code."
        AuthFailure.PasskeyNoProvider ->
            "Passkeys need a password manager — Google Password Manager, or another one you've set up in " +
                "Android settings. Sign in with an email code for now."
        // The one failure that is Cirava's fault, and says so. A person who is told "your phone can't
        // do this" will go looking at their phone, which is the wrong place entirely.
        AuthFailure.PasskeyAppNotAssociated ->
            "This isn't your phone's fault: this build of Cirava isn't registered with its own server " +
                "yet, so your password manager won't make a passkey for it. Sign in with an email code."
        AuthFailure.PasskeyScreenLockNeeded ->
            "A passkey is protected by your fingerprint, face or PIN, so Android needs a screen lock set " +
                "up before it can make one."
        AuthFailure.PasskeyAlreadyOnThisDevice -> "There's nothing to add. You can sign in with it instead."
        AuthFailure.PasskeyUnavailable -> "Sign in with an email code; you can add a passkey later if this phone gains support."
        AuthFailure.PasskeyNotRegistered -> "Sign in with an email code, then add a passkey from your account."
        AuthFailure.PasskeyRevoked ->
            "It was removed from your Cirava account, so it can't sign you in any more. Sign in with an " +
                "email code and add a new one."
        AuthFailure.PasskeyChallengeExpired -> "Passkey sign-in has to finish within a few minutes. Start again."
        AuthFailure.PasskeyRejected -> "Nothing was signed in. Try again, or sign in with an email code."
        AuthFailure.PasskeyInterrupted -> "Nothing was changed. Try again."
    }

    /**
     * Whether this failure means an email code is the way in right now. Drives whether the screen
     * offers that as the next step rather than repeating a passkey button that will fail again.
     */
    fun emailCodeIsTheWayIn(failure: AuthFailure): Boolean = when (failure) {
        AuthFailure.PasskeyNoProvider,
        AuthFailure.PasskeyAppNotAssociated,
        AuthFailure.PasskeyUnavailable,
        AuthFailure.PasskeyNotRegistered,
        AuthFailure.PasskeyRevoked -> true
        else -> false
    }

    /**
     * What the **server's** relying-party configuration is missing, as a sentence for whoever is
     * running this build (docs/adr/0046). Surfaced in the account screen's diagnostics, never on the
     * sign-in path: it is a deployment fault, and the person signing in can only be told to use a code.
     */
    fun configurationProblem(code: String): String = when (code) {
        PasskeyConfigurationProblems.RP_ID_NOT_A_PUBLIC_HOST ->
            "The server's passkey host is not a public HTTPS host, so no password manager can verify it."
        PasskeyConfigurationProblems.ORIGIN_NOT_HTTPS ->
            "The server accepts a plain-HTTP origin. Passkeys need HTTPS."
        PasskeyConfigurationProblems.NO_ANDROID_ORIGIN ->
            "The server has no Android app origin configured, so this app can't be a caller."
        PasskeyConfigurationProblems.NO_CERTIFICATE_FINGERPRINT ->
            "The server publishes no signing-certificate fingerprint, so its app association file is absent."
        else -> "The server's passkey configuration is incomplete ($code)."
    }
}
