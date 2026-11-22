package com.cirava.app.features.auth

import com.cirava.app.testing.en
import com.cirava.app.domain.identity.AuthFailure
import com.cirava.contract.v1.PasskeyConfigurationProblems
import com.cirava.contract.v1.PasskeyConfigurationResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the sign-in and account screens say when a passkey does not work, and what this build can work
 * out about why (docs/adr/0046).
 *
 * The point of these is the failure that motivated the phase: a relying party configured as `localhost`
 * with no published certificate, which used to produce *"Passkeys aren't available on this device yet"* —
 * a sentence that sends the person to look at their phone, which is the one place the fault is not.
 */
class PasskeyFailureCopyTest {

    @Test
    fun `every failure has its own headline, so no two causes read the same`() {
        val headlines = AuthFailure.entries.map { AuthCopy.headline(it).en() }
        assertEquals("a shared headline means two causes are indistinguishable", headlines.size, headlines.toSet().size)
        headlines.forEach { assertTrue("an empty headline", it.isNotBlank()) }
    }

    @Test
    fun `no failure message says only that something failed`() {
        // The message §22 forbids. A person who reads this learns nothing and can do nothing.
        AuthFailure.entries.forEach {
            val text = AuthCopy.headline(it).en() + " " + (AuthCopy.detail(it)?.en() ?: "")
            assertFalse("'$it' says only that it failed: $text", text.trim().equals("Passkey failed.", ignoreCase = true))
        }
    }

    @Test
    fun `a misconfigured app association is named as Cirava's fault, not the phone's`() {
        val detail = AuthCopy.detail(AuthFailure.PasskeyAppNotAssociated)?.en()
        assertNotNull(detail)
        // The distinction that matters: the person must not go looking at their own settings.
        assertTrue("does not exonerate the phone: $detail", detail!!.contains("isn't your phone's fault"))
        assertTrue("does not offer the way in: $detail", detail.contains("email code"))
        assertTrue(AuthCopy.emailCodeIsTheWayIn(AuthFailure.PasskeyAppNotAssociated))
    }

    @Test
    fun `a cancelled ceremony is not treated as a fault, and does not push the person elsewhere`() {
        assertFalse(AuthCopy.emailCodeIsTheWayIn(AuthFailure.PasskeyCancelled))
        assertTrue(AuthCopy.detail(AuthFailure.PasskeyCancelled)!!.en().contains("Nothing was changed"))
    }

    @Test
    fun `no failure message exposes anything cryptographic`() {
        val forbidden = listOf("challenge", "signature", "origin", "rpId", "assertion", "clientData", "COSE", "base64")
        AuthFailure.entries.forEach { f ->
            val text = (AuthCopy.headline(f).en() + " " + (AuthCopy.detail(f)?.en() ?: "")).lowercase()
            forbidden.forEach { word ->
                assertFalse("'$f' leaks '$word': $text", text.contains(word.lowercase()))
            }
        }
    }

    // ---- what this build can conclude about the server ------------------------------------------

    private fun config(
        rpId: String = "cirava-abc.a.run.app",
        usable: Boolean = true,
        androidOrigins: Int = 1,
        pkg: String = "com.cirava.app",
        fingerprints: List<String> = listOf("F7:C1:31:51:C3:2F:18:AD:5E:50:A1:5E:8D:15:6C:84:EA:6E:37:CF:88:02:5B:BC:59:74:A1:25:48:5E:A0:69"),
        problems: List<String> = emptyList()
    ) = PasskeyConfigurationResponse(
        rpId = rpId, rpName = "Cirava", rpIsUsable = usable, webOrigins = listOf("https://$rpId"),
        androidOriginCount = androidOrigins, androidPackage = pkg, certificateFingerprints = fingerprints,
        assetLinksPublished = fingerprints.isNotEmpty(), problems = problems
    )

    private fun signing(
        pkg: String = "com.cirava.app",
        fingerprint: String = "F7:C1:31:51:C3:2F:18:AD:5E:50:A1:5E:8D:15:6C:84:EA:6E:37:CF:88:02:5B:BC:59:74:A1:25:48:5E:A0:69"
    ) = BuildSigning(pkg, fingerprint, "android:apk-key-hash:98ExUcMvGK1eUKFejRVshOpuN8-IAlu8WXShJUheoGk")

    @Test
    fun `a correctly configured relying party with this build's certificate is ready`() {
        val readiness = PasskeyReadiness.of(config(), signing())
        assertTrue(readiness.problems.toString(), readiness.ready)
    }

    @Test
    fun `the configuration this project actually ran with reports every reason at once`() {
        // rpId=localhost, no android origin, no fingerprint: exactly what the LAN backend served.
        val readiness = PasskeyReadiness.of(
            config(
                rpId = "localhost", usable = false, androidOrigins = 0, fingerprints = emptyList(),
                problems = listOf(
                    PasskeyConfigurationProblems.RP_ID_NOT_A_PUBLIC_HOST,
                    PasskeyConfigurationProblems.NO_ANDROID_ORIGIN,
                    PasskeyConfigurationProblems.NO_CERTIFICATE_FINGERPRINT
                )
            ),
            signing()
        )
        assertFalse(readiness.ready)
        assertTrue(readiness.problems.contains(PasskeyReadinessProblem.ServerRelyingPartyNotUsable))
        assertTrue(readiness.problems.contains(PasskeyReadinessProblem.ServerHasNoAndroidOrigin))
        assertTrue(readiness.problems.contains(PasskeyReadinessProblem.ServerPublishesNoCertificate))
        // And not a false extra: with nothing published there is nothing for this build to be absent from.
        assertFalse(readiness.problems.contains(PasskeyReadinessProblem.ThisBuildCertificateNotPublished))
    }

    @Test
    fun `a debug build against a release-only server is told exactly that`() {
        // The §19 distinction, made concrete: everything else is right and the ceremony still fails.
        val readiness = PasskeyReadiness.of(
            config(fingerprints = listOf("11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00")),
            signing()
        )
        assertFalse(readiness.ready)
        assertEquals(listOf(PasskeyReadinessProblem.ThisBuildCertificateNotPublished), readiness.problems)
    }

    @Test
    fun `fingerprint comparison ignores formatting, because keytool and config disagree about colons`() {
        val readiness = PasskeyReadiness.of(
            config(fingerprints = listOf("f7c13151c32f18ad5e50a15e8d156c84ea6e37cf88025bbc5974a125485ea069")),
            signing()
        )
        assertTrue(readiness.problems.toString(), readiness.ready)
    }

    @Test
    fun `a package mismatch is its own problem`() {
        val readiness = PasskeyReadiness.of(config(pkg = "com.cirava.app.other"), signing())
        assertTrue(readiness.problems.contains(PasskeyReadinessProblem.PackageMismatch))
    }

    @Test
    fun `an unreadable signing certificate is reported rather than passing quietly`() {
        val readiness = PasskeyReadiness.of(config(), null)
        assertFalse(readiness.ready)
        assertEquals(listOf(PasskeyReadinessProblem.SigningUnreadable), readiness.problems)
    }

    @Test
    fun `every server problem code has a sentence`() {
        listOf(
            PasskeyConfigurationProblems.RP_ID_NOT_A_PUBLIC_HOST,
            PasskeyConfigurationProblems.ORIGIN_NOT_HTTPS,
            PasskeyConfigurationProblems.NO_ANDROID_ORIGIN,
            PasskeyConfigurationProblems.NO_CERTIFICATE_FINGERPRINT
        ).forEach {
            val text = AuthCopy.configurationProblem(it).en()
            assertTrue("$it fell through to the generic sentence: $text", !text.contains("($it)"))
        }
        // And an unknown code still says something rather than crashing.
        assertTrue(AuthCopy.configurationProblem("SomethingNew").en().contains("SomethingNew"))
    }

    // ---- the signal documents -------------------------------------------------------------------

    @Test
    fun `the unknown-credential signal uses the keys the platform requires`() {
        val json = PasskeyCeremonyRunner.unknownCredentialJson("cirava.example", "cred-1")
        // A wrong key name fails silently at runtime and leaves a stale credential on every device.
        assertTrue(json, json.contains("\"rpId\":\"cirava.example\""))
        assertTrue(json, json.contains("\"credentialId\":\"cred-1\""))
    }

    @Test
    fun `the accepted-ids signal carries the whole remaining set, including none`() {
        val json = PasskeyCeremonyRunner.acceptedIdsJson("cirava.example", "acct-1", emptyList())
        assertTrue(json, json.contains("\"userId\":\"acct-1\""))
        assertTrue(json, json.contains("\"allAcceptedCredentialIds\":[]"))
        val two = PasskeyCeremonyRunner.acceptedIdsJson("cirava.example", "acct-1", listOf("a", "b"))
        assertTrue(two, two.contains("\"allAcceptedCredentialIds\":[\"a\",\"b\"]"))
    }

    @Test
    fun `the relying party is read from the options document the server actually sent`() {
        // Registration options nest it under "rp"; authentication options use "rpId". Both are read,
        // so the app cannot signal against a host the server is not using.
        assertEquals("cirava.example", PasskeyCeremonyRunner.rpIdOf("""{"rp":{"id":"cirava.example","name":"Cirava"}}"""))
        assertEquals("cirava.example", PasskeyCeremonyRunner.rpIdOf("""{"rpId":"cirava.example"}"""))
        assertEquals(null, PasskeyCeremonyRunner.rpIdOf("""{"nothing":true}"""))
        assertEquals(null, PasskeyCeremonyRunner.rpIdOf("not json at all"))
    }
}
