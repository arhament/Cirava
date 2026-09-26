package com.cirava.app.data.identity

import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.BuildConfig
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthFailure
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.SessionState
import com.cirava.contract.v1.DeviceDescriptor
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.util.Optional

/**
 * The whole identity path from this phone to the developer's backend over the LAN
 * (infra/local/README.md): a real code sent to the local sink, a real session stored
 * under the Keystore, real refresh and sign-out. Needs `CIRAVA_BACKEND_BASE_URL` in
 * local.properties and the local stack running; without it the test is skipped and
 * the runner says so (a skipped run is not evidence of a working backend).
 */
class BackendIdentityDeviceTest {
    private val baseUrl = BuildConfig.BACKEND_BASE_URL.trim()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = KeystoreCredentialStore(context)
    private val api = KtorIdentityApi(baseUrl)
    private val http = KtorIdentityApi.defaultClient()
    private val email = "device-test-${System.currentTimeMillis()}@example.com"
    private val devices = object : DeviceDescriptorProvider {
        override fun describe(deviceId: String) = DeviceDescriptor(deviceId, "Instrumented Xiaomi", "android", "test")
    }

    private fun repository() = BackendIdentityRepository(store, Clock.systemUTC(), CoroutineScope(SupervisorJob() + Dispatchers.Default), Optional.of(api), devices)

    @Before
    fun requireBackend() {
        assumeTrue("CIRAVA_BACKEND_BASE_URL is not configured on this build", baseUrl.isNotEmpty())
        // Before anything signs in: a backend on a real provider would actually send the code.
        com.cirava.app.testing.RequireMailSink.orFail(http, baseUrl)
        runBlocking { store.clear() }
    }

    @After
    fun cleanUp(): Unit = runBlocking { store.clear() }

    /** What a person would read in their inbox: the last code the local sink holds for the address. */
    private suspend fun lastCode(): String {
        val body = http.get("$baseUrl/v1/_local/mail?to=$email").bodyAsText()
        val text = Json.parseToJsonElement(body).jsonArray.last().jsonObject["text"]!!.jsonPrimitive.content
        return Regex("code is (\\d{6})").find(text)!!.groupValues[1]
    }

    @Test
    fun emailCode_signsIn_storesUnderKeystore_refreshes_andSignsOut(): Unit = runBlocking {
        val repo = repository()
        assertEquals(SessionState.Unauthenticated, repo.awaitSessionState())

        val awaiting = repo.startEmailSignIn(email)
        assertTrue(awaiting.toString(), awaiting is AuthAttemptState.AwaitingCode)

        val code = lastCode()
        assertEquals(AuthAttemptState.Failed(AuthFailure.InvalidCode), repo.verifyEmailCode(if (code == "000000") "111111" else "000000"))
        assertEquals(AuthAttemptState.Idle, repo.verifyEmailCode(code))
        val signedIn = repo.sessionState.value as SessionState.Authenticated
        assertEquals(AuthenticationMethod.EmailCode, signedIn.session.method)

        // The credential is on disk under the Keystore, and a second repository over the same store sees the session.
        val stored = store.read()!!
        assertEquals(signedIn.session, stored.session)
        assertEquals(SessionState.Authenticated(signedIn.session), repository().awaitSessionState())

        val account = repo.account()
        assertTrue(account.toString(), account is AccountOutcome.Ok)
        assertEquals(email, (account as AccountOutcome.Ok).value.email)
        val sessions = (repo.sessions() as AccountOutcome.Ok).value
        assertEquals(1, sessions.count { it.current })
        assertEquals("Instrumented Xiaomi", sessions.single { it.current }.deviceName)

        repo.signOut()
        assertEquals(SessionState.Unauthenticated, repo.sessionState.value)
        assertEquals(null, store.read())
        // The server agrees: the old access token is dead.
        val dead = api.account(stored.accessToken)
        assertTrue(dead.toString(), dead is ApiResult.Refused && dead.status == 401)
    }

    @Test
    fun deletion_signsThisDeviceOut_andSigningInAgainKeepsTheAccount(): Unit = runBlocking {
        val repo = repository()
        repo.startEmailSignIn(email)
        assertEquals(AuthAttemptState.Idle, repo.verifyEmailCode(lastCode()))
        val accountId = (repo.sessionState.value as SessionState.Authenticated).session.accountId

        val scheduled = repo.requestDeletion()
        assertTrue(scheduled.toString(), scheduled is AccountOutcome.Ok)
        assertEquals(SessionState.RecoveryRequired, repo.sessionState.value)
        assertEquals(null, store.read())

        repo.startEmailSignIn(email)
        assertEquals(AuthAttemptState.Idle, repo.verifyEmailCode(lastCode()))
        assertEquals(accountId, (repo.sessionState.value as SessionState.Authenticated).session.accountId)
        assertEquals("Active", (repo.account() as AccountOutcome.Ok).value.state)
        repo.signOut()
    }
}
