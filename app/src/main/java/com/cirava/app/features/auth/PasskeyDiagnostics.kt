package com.cirava.app.features.auth

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.cirava.contract.v1.PasskeyConfigurationResponse
import java.security.MessageDigest
import java.util.Base64

/**
 * Why a passkey ceremony will or will not work on **this** build, against **this** server
 * (docs/adr/0046).
 *
 * This exists because the audit that found the real fault had to read the backend configuration, probe
 * two endpoints and compute a certificate hash by hand. None of that should be necessary: the app
 * knows its own package and signing certificate, the server will say what it accepts, and the one
 * question that matters — *is this build's certificate in the relying party's asset links?* — can only
 * be answered by putting those two together. Nothing here is a secret: a signing-certificate
 * fingerprint is exactly what `assetlinks.json` publishes.
 */
data class BuildSigning(
    val packageName: String,
    /** `AA:BB:…`, upper case, colon-separated — the form asset links and `keytool` both use. */
    val sha256Fingerprint: String,
    /** `android:apk-key-hash:<base64url, unpadded>` — the WebAuthn origin a native caller presents. */
    val apkKeyHashOrigin: String
)

/** What is wrong, as codes. [AuthCopy] owns the wording, and only some of these are Cirava's fault. */
enum class PasskeyReadinessProblem {
    /** The server's relying-party id is not a public HTTPS host. */
    ServerRelyingPartyNotUsable,

    /** The server accepts a plain-HTTP origin. */
    ServerOriginNotHttps,

    /** The server publishes no signing-certificate fingerprint, so there is no app association at all. */
    ServerPublishesNoCertificate,

    /** The server has no `android:apk-key-hash:` origin, so no Android build can be a caller. */
    ServerHasNoAndroidOrigin,

    /** The server expects a different package than this build. */
    PackageMismatch,

    /**
     * The server publishes fingerprints, and **this build's certificate is not one of them.** The
     * debug/release distinction made concrete: a build signed with the debug key against a server that
     * only published the release fingerprint fails here and nowhere else.
     */
    ThisBuildCertificateNotPublished,

    /** The app could not read its own signing certificate, so nothing can be concluded. */
    SigningUnreadable
}

/**
 * The verdict. `ready` means every check that can be made from here passed — it does not promise the
 * credential provider will agree, because only it can fetch the asset-links file and only the device
 * knows whether a screen lock exists.
 */
data class PasskeyReadiness(
    val ready: Boolean,
    val problems: List<PasskeyReadinessProblem>,
    val serverProblemCodes: List<String>,
    val relyingParty: String?,
    val signing: BuildSigning?
) {
    companion object {
        /**
         * Pure, so it is testable without a device. [signing] is null when the app could not read its
         * own certificate, which is itself a reported problem rather than a silent pass.
         */
        fun of(config: PasskeyConfigurationResponse, signing: BuildSigning?): PasskeyReadiness {
            val problems = buildList {
                if (!config.rpIsUsable) add(PasskeyReadinessProblem.ServerRelyingPartyNotUsable)
                if (config.problems.contains(com.cirava.contract.v1.PasskeyConfigurationProblems.ORIGIN_NOT_HTTPS)) {
                    add(PasskeyReadinessProblem.ServerOriginNotHttps)
                }
                if (config.certificateFingerprints.isEmpty()) add(PasskeyReadinessProblem.ServerPublishesNoCertificate)
                if (config.androidOriginCount == 0) add(PasskeyReadinessProblem.ServerHasNoAndroidOrigin)
                if (signing == null) {
                    add(PasskeyReadinessProblem.SigningUnreadable)
                } else {
                    if (signing.packageName != config.androidPackage) add(PasskeyReadinessProblem.PackageMismatch)
                    // Only meaningful when the server published something to compare against; otherwise
                    // ServerPublishesNoCertificate already says it, and two problems for one cause is noise.
                    val published = config.certificateFingerprints.map { it.replace(":", "").uppercase() }
                    val mine = signing.sha256Fingerprint.replace(":", "").uppercase()
                    if (published.isNotEmpty() && mine !in published) add(PasskeyReadinessProblem.ThisBuildCertificateNotPublished)
                }
            }
            return PasskeyReadiness(
                ready = problems.isEmpty(),
                problems = problems,
                serverProblemCodes = config.problems,
                relyingParty = config.rpId,
                signing = signing
            )
        }
    }
}

object PasskeySigning {

    /**
     * This build's package and signing certificate. Null when it cannot be read, which is reported
     * rather than assumed away.
     *
     * `GET_SIGNING_CERTIFICATES` needs API 28, which is this app's minimum, so there is no legacy
     * branch. A rotated key reports every certificate in its history, and any of them may be the one
     * the relying party published, so the **first match wins** rather than the newest only.
     */
    fun of(context: Context): BuildSigning? = runCatching {
        val pm = context.packageManager
        val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signing = info.signingInfo ?: return null
        val certs = if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory
        val cert = certs?.firstOrNull() ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.toByteArray())
        BuildSigning(
            packageName = context.packageName,
            sha256Fingerprint = digest.joinToString(":") { "%02X".format(it) },
            apkKeyHashOrigin = "android:apk-key-hash:" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        )
    }.getOrNull()

    /** For the diagnostics screen: whether this is a debug-signed build, which changes which fingerprint applies. */
    fun isDebugBuild(context: Context): Boolean =
        (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Android release name, for a diagnostics line that has to be pasted into a bug report. */
    fun androidRelease(): String = Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString()
}
