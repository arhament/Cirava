package com.cirava.app.data.push

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import android.content.Context
import com.cirava.app.BuildConfig
import com.cirava.app.domain.notification.PushWakeUp
import com.cirava.contract.v1.PushKeys
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Firebase on this build (docs/adr/0036): initialised by hand from the four values the
 * Firebase console shows for the Android app, read from local.properties into
 * BuildConfig — no `google-services.json` in the tree and no Google services Gradle
 * plugin. Absent, nothing Firebase is ever touched and push reports itself unavailable.
 * The Android API key is not a secret (every APK carries it) but it is restricted to
 * this package and certificate in the console (SECURITY.md).
 */
object FirebaseSetup {
    val NOT_CONFIGURED: UiText = res(R.string.push_not_configured)

    val isConfigured: Boolean
        get() = listOf(BuildConfig.FIREBASE_PROJECT_ID, BuildConfig.FIREBASE_APP_ID, BuildConfig.FIREBASE_API_KEY, BuildConfig.FIREBASE_SENDER_ID).all { it.isNotBlank() }

    /** Idempotent: the default app exists after the first call. */
    fun ensureInitialized(context: Context): Boolean {
        if (!isConfigured) return false
        if (FirebaseApp.getApps(context).isNotEmpty()) return true
        FirebaseApp.initializeApp(
            context,
            FirebaseOptions.Builder()
                .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
                .setApplicationId(BuildConfig.FIREBASE_APP_ID)
                .setApiKey(BuildConfig.FIREBASE_API_KEY)
                .setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID)
                .build()
        )
        return true
    }
}

/** The token Firebase issued to this install, and every rotation of it; the failure to get one, honestly. */
@Singleton
class FirebaseTokenSource @Inject constructor(@dagger.hilt.android.qualifiers.ApplicationContext private val context: Context) : PushTokenSource {
    private val mutableToken = MutableStateFlow<String?>(null)
    private val mutableFailure = MutableStateFlow<UiText?>(null)
    override val token: StateFlow<String?> = mutableToken.asStateFlow()
    override val failure: StateFlow<UiText?> = mutableFailure.asStateFlow()

    override fun start() {
        if (!FirebaseSetup.ensureInitialized(context)) { mutableFailure.value = FirebaseSetup.NOT_CONFIGURED; return }
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { onToken(it) }
            .addOnFailureListener { mutableFailure.value = res(R.string.push_play_services_failed) }
    }

    fun onToken(token: String) { mutableFailure.value = null; mutableToken.value = token }
}

/**
 * Firebase's entry into the app. A wake-up is fetched right here, on the platform's
 * thread and within the time it grants, so the fact is in the cache — and any
 * notification posted — before the process may be put to sleep again. The last step to a
 * notification is an event stream, so a moment is left for it after the work returns.
 */
@AndroidEntryPoint
class CiravaMessagingService : FirebaseMessagingService() {
    @Inject lateinit var gateway: PushGateway
    @Inject lateinit var tokens: PushTokenSource

    override fun onNewToken(token: String) {
        (tokens as? FirebaseTokenSource)?.onToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val wakeUp = parse(message.data) ?: return
        runBlocking { withTimeoutOrNull(FETCH_BUDGET_MILLIS) { gateway.deliver(wakeUp); kotlinx.coroutines.delay(SETTLE_MILLIS) } }
    }

    companion object {
        /** Firebase grants a background handler about ten seconds; the fetch keeps well inside it. */
        const val FETCH_BUDGET_MILLIS = 8_000L

        /** Local event delivery, policy and posting, after the fact is in the cache. */
        const val SETTLE_MILLIS = 400L

        /** Only a well-formed identifiers-only wake-up is acted on; anything else is ignored, not guessed at. */
        fun parse(data: Map<String, String>): PushWakeUp? {
            val eventId = data[PushKeys.EVENT_ID]?.takeIf { it.length in 1..64 } ?: return null
            val targetType = data[PushKeys.TARGET_TYPE]?.takeIf { it.length in 1..32 } ?: return null
            val targetId = data[PushKeys.TARGET_ID]?.takeIf { it.length in 1..64 } ?: return null
            return PushWakeUp(eventId, targetType, targetId)
        }
    }
}
