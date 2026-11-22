package com.cirava.app.features.auth

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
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
    fun headline(failure: AuthFailure): UiText = when (failure) {
        AuthFailure.InvalidEmail -> res(R.string.auth_copy_headline_invalid_email)
        AuthFailure.InvalidCode -> res(R.string.auth_copy_headline_invalid_code)
        AuthFailure.ExpiredCode -> res(R.string.auth_copy_headline_expired_code)
        AuthFailure.RateLimited -> res(R.string.auth_copy_headline_rate_limited)
        AuthFailure.AccountLocked -> res(R.string.auth_copy_headline_account_locked)
        AuthFailure.NetworkUnavailable -> res(R.string.auth_copy_headline_network_unavailable)
        AuthFailure.Unexpected -> res(R.string.auth_copy_headline_unexpected)

        AuthFailure.PasskeyCancelled -> res(R.string.auth_copy_headline_passkey_cancelled)
        AuthFailure.PasskeyNoProvider -> res(R.string.auth_copy_headline_passkey_no_provider)
        AuthFailure.PasskeyAppNotAssociated -> res(R.string.auth_copy_headline_passkey_app_not_associated)
        AuthFailure.PasskeyScreenLockNeeded -> res(R.string.auth_copy_headline_passkey_screen_lock_needed)
        AuthFailure.PasskeyAlreadyOnThisDevice -> res(R.string.auth_copy_headline_passkey_already_on_this_device)
        AuthFailure.PasskeyUnavailable -> res(R.string.auth_copy_headline_passkey_unavailable)
        AuthFailure.PasskeyNotRegistered -> res(R.string.auth_copy_headline_passkey_not_registered)
        AuthFailure.PasskeyRevoked -> res(R.string.auth_copy_headline_passkey_revoked)
        AuthFailure.PasskeyChallengeExpired -> res(R.string.auth_copy_headline_passkey_challenge_expired)
        AuthFailure.PasskeyRejected -> res(R.string.auth_copy_headline_passkey_rejected)
        AuthFailure.PasskeyInterrupted -> res(R.string.auth_copy_headline_passkey_interrupted)
    }

    /** What to do about it, or null when the headline is the whole story. */
    fun detail(failure: AuthFailure): UiText? = when (failure) {
        AuthFailure.InvalidEmail -> null
        AuthFailure.InvalidCode -> res(R.string.auth_copy_detail_invalid_code)
        AuthFailure.ExpiredCode -> res(R.string.auth_copy_detail_expired_code)
        AuthFailure.RateLimited -> res(R.string.auth_copy_detail_rate_limited)
        AuthFailure.AccountLocked -> null
        AuthFailure.NetworkUnavailable -> res(R.string.auth_copy_detail_network_unavailable)
        AuthFailure.Unexpected -> res(R.string.auth_copy_detail_unexpected)

        AuthFailure.PasskeyCancelled -> res(R.string.auth_copy_detail_passkey_cancelled)
        AuthFailure.PasskeyNoProvider ->
            res(R.string.auth_copy_detail_passkeys_need_a_password_manager)
        // The one failure that is Cirava's fault, and says so. A person who is told "your phone can't
        // do this" will go looking at their phone, which is the wrong place entirely.
        AuthFailure.PasskeyAppNotAssociated ->
            res(R.string.auth_copy_detail_this_isn_t_your_phone)
        AuthFailure.PasskeyScreenLockNeeded ->
            res(R.string.auth_copy_detail_a_passkey_is_protected_by)
        AuthFailure.PasskeyAlreadyOnThisDevice -> res(R.string.auth_copy_detail_passkey_already_on_this_device)
        AuthFailure.PasskeyUnavailable -> res(R.string.auth_copy_detail_passkey_unavailable)
        AuthFailure.PasskeyNotRegistered -> res(R.string.auth_copy_detail_passkey_not_registered)
        AuthFailure.PasskeyRevoked ->
            res(R.string.auth_copy_detail_it_was_removed_from_your)
        AuthFailure.PasskeyChallengeExpired -> res(R.string.auth_copy_detail_passkey_challenge_expired)
        AuthFailure.PasskeyRejected -> res(R.string.auth_copy_detail_passkey_rejected)
        AuthFailure.PasskeyInterrupted -> res(R.string.auth_copy_detail_passkey_interrupted)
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
    fun configurationProblem(code: String): UiText = when (code) {
        PasskeyConfigurationProblems.RP_ID_NOT_A_PUBLIC_HOST ->
            res(R.string.auth_copy_configuration_problem_the_server_s_passkey_host)
        PasskeyConfigurationProblems.ORIGIN_NOT_HTTPS ->
            res(R.string.auth_copy_configuration_problem_the_server_accepts_a_plain)
        PasskeyConfigurationProblems.NO_ANDROID_ORIGIN ->
            res(R.string.auth_copy_configuration_problem_the_server_has_no_android)
        PasskeyConfigurationProblems.NO_CERTIFICATE_FINGERPRINT ->
            res(R.string.auth_copy_configuration_problem_the_server_publishes_no_signing)
        else -> res(R.string.auth_copy_configuration_problem_else, code)
    }
}
