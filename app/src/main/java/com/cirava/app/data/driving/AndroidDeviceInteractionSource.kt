package com.cirava.app.data.driving

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.cirava.app.domain.driving.DeviceInteractionSource
import com.cirava.app.domain.driving.InteractionKind
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The only class that listens to the screen. `ACTION_SCREEN_ON` needs no permission and
 * cannot be declared in the manifest, so the receiver exists exactly as long as the
 * flow is collected: registered on collection, unregistered on cancellation — which
 * the driving service does when a session ends (docs/adr/0026). Nothing about *what*
 * is on the screen is observable here, and nothing is: a count is all that leaves.
 *
 * [registrations] is exposed so a test can prove the receiver is gone.
 */
@Singleton
class AndroidDeviceInteractionSource @Inject constructor(
    @param:ApplicationContext private val context: Context
) : DeviceInteractionSource {

    private val registrationsMutable = MutableStateFlow(0)
    val registrations: StateFlow<Int> = registrationsMutable.asStateFlow()

    override fun interactions(): Flow<InteractionKind> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_ON) trySend(InteractionKind.ScreenOn)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        // Not exported: only the system's own screen broadcasts (exempt from the export flag) reach it.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        registrationsMutable.update { it + 1 }
        awaitClose {
            runCatching { context.unregisterReceiver(receiver) }
            registrationsMutable.update { it - 1 }
        }
    }
}
