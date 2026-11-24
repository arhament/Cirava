package com.cirava.app.data.planner

import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The zone a gathering is shown in.
 *
 * Until 2026-11-23 the app used its own UTC clock's zone as the person's, so every gathering made before
 * then is stored as "Z" although nobody chose UTC: dinner at 8:30 pm in Lahore read "15:30, times shown in
 * Z". The moment is right; only the zone is a mistake. No place a person lives is called "Z" — London in
 * winter is Europe/London — so a bare UTC offset is read as the reader's own zone.
 */
object GatheringZones {
    private val NEVER_CHOSEN = setOf("Z", "UTC", "GMT", "Etc/UTC", "Etc/GMT", "+00:00")

    fun read(stored: String, readers: ZoneId): ZoneId {
        val zone = ZoneId.of(stored)
        return if (stored in NEVER_CHOSEN || zone == ZoneOffset.UTC) readers else zone
    }
}
