package com.cirava.app.data.location.cloud

import com.cirava.app.core.text.res
import com.cirava.app.R
import android.content.Context
import com.cirava.app.data.security.KeystoreRecordFile
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.cloud.RemoteLocation
import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.app.domain.map.MemberLocation
import com.cirava.app.domain.map.MemberLocationSource
import com.cirava.app.domain.permission.Basis
import com.cirava.app.domain.permission.Decision
import com.cirava.app.features.location.LocationCopy
import com.cirava.contract.v1.CircleLocationsResponse
import com.cirava.contract.v1.MemberLocationDto
import com.cirava.contract.v1.RealtimeServerFrame
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/** A member of a circle who cannot be shown, and the one reason the viewer is entitled to. */
data class UnavailableMember(val account: AccountId, val reason: RemoteLocationUnavailableReason)

/** What this device knows about one circle's members' locations, and how current that knowledge is. */
data class CircleLocations(
    val circleId: CircleId,
    val visible: Map<AccountId, RemoteLocation>,
    val unavailable: List<UnavailableMember>,
    val version: String?,
    val etag: String?,
    /** When the server last confirmed this picture; null means never (whatever is here came from a cache). */
    val confirmedAt: Instant?,
    /** Why the last attempt to confirm failed, if it did. */
    val problem: RemoteLocationUnavailableReason?
)

/** Where the cache lives; pluggable so the JVM tests use memory and the phone uses the Keystore. */
interface RemoteLocationCacheStore {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
    fun clear()
}

class KeystoreRemoteLocationCacheStore(context: Context) : RemoteLocationCacheStore {
    private val record = KeystoreRecordFile(context, "locations", "latest.bin", "cirava.locations.cache.v1", "cirava.locations.cache.v1")
    override fun read(): ByteArray? = record.read()
    override fun write(bytes: ByteArray) = record.write(bytes)
    override fun clear() = record.clear()
}

/**
 * Other people's latest locations as the server last told this device (docs/adr/0038
 * §83–84): only members the server said may be seen, only their latest point, encrypted
 * at rest, account-scoped, invalidated the moment a grant, a membership or the session
 * ends. A snapshot replaces a circle's picture; a realtime event updates one member
 * under the monotonic rule, so an old packet never moves anyone backwards. Nothing here
 * decides authorization — the server did, and a `visibility: Ended` frame or a snapshot
 * without the member is how this cache learns it.
 */
@Singleton
class RemoteLocationRepository(
    private val store: RemoteLocationCacheStore,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val freshness: FreshnessPolicy = FreshnessPolicy.InitialDefaults
) : MemberLocationSource {

    @Inject
    constructor(@ApplicationContext context: Context, clock: Clock, scope: CoroutineScope) : this(KeystoreRemoteLocationCacheStore(context), clock, scope)

    /** The on-disk shape, built by hand: the app module carries no serialization plugin, and the members reuse the wire DTO. */
    private class Persisted(val owner: String, val circles: List<PersistedCircle>) {
        fun encode(): String = buildJsonObject {
            put("owner", owner)
            put("circles", JsonArray(circles.map { c ->
                buildJsonObject {
                    put("circleId", c.circleId); c.etag?.let { put("etag", it) }; c.version?.let { put("version", it) }; c.confirmedAtEpochMs?.let { put("confirmedAtEpochMs", it) }
                    put("visible", JsonArray(c.visible.map { json.encodeToJsonElement(MemberLocationDto.serializer(), it) }))
                }
            }))
        }.toString()

        companion object {
            fun decode(text: String): Persisted? = runCatching {
                val o = json.parseToJsonElement(text).jsonObject
                Persisted(o["owner"]!!.jsonPrimitive.content, o["circles"]!!.jsonArray.map { e ->
                    val c = e.jsonObject
                    PersistedCircle(c["circleId"]!!.jsonPrimitive.content, c["visible"]!!.jsonArray.map { json.decodeFromJsonElement(MemberLocationDto.serializer(), it) },
                        c["etag"]?.jsonPrimitive?.content, c["version"]?.jsonPrimitive?.content, c["confirmedAtEpochMs"]?.jsonPrimitive?.content?.toLongOrNull())
                })
            }.getOrNull()
        }
    }

    private class PersistedCircle(val circleId: String, val visible: List<MemberLocationDto>, val etag: String?, val version: String?, val confirmedAtEpochMs: Long?)

    private val circles = MutableStateFlow<Map<CircleId, CircleLocations>>(emptyMap())
    private val owner = MutableStateFlow<AccountId?>(null)
    private val mutex = Mutex()
    private var loaded = false

    val state: StateFlow<Map<CircleId, CircleLocations>> = circles.asStateFlow()

    // ---- ownership ----------------------------------------------------------------------------------------------

    /** The account whose view this cache is. A different account than the one on disk empties it first. */
    suspend fun bind(account: AccountId): Unit = mutex.withLock {
        if (!loaded) {
            loaded = true
            val bytes: ByteArray? = store.read()
            val persisted: Persisted? = bytes?.let { b -> Persisted.decode(b.decodeToString()) }
            if (persisted != null && persisted.owner == account.value) {
                circles.value = persisted.circles.associate { c ->
                    val id = CircleId(c.circleId)
                    id to CircleLocations(id, c.visible.mapNotNull { it.toRemote() }.associateBy { it.subject }, emptyList(), c.version, c.etag, c.confirmedAtEpochMs?.let(Instant::ofEpochMilli), null)
                }
            } else if (persisted != null) store.clear()
        }
        if (owner.value != null && owner.value != account) { circles.value = emptyMap(); store.clear() }
        owner.value = account
    }

    /** Sign-out, revocation, deletion: nothing about anyone survives. */
    suspend fun clear(): Unit = mutex.withLock {
        circles.value = emptyMap(); owner.value = null; loaded = true
        store.clear()
    }

    // ---- writes -------------------------------------------------------------------------------------------------

    suspend fun applySnapshot(response: CircleLocationsResponse, etag: String?): Unit = mutex.withLock {
        val id = CircleId(response.circleId)
        val visible = response.visible.mapNotNull { it.toRemote() }.associateBy { it.subject }
        val unavailable = response.unavailable.map { UnavailableMember(AccountId(it.accountId), if (it.reason == "NeverPublished") RemoteLocationUnavailableReason.NeverPublished else RemoteLocationUnavailableReason.NotAuthorized) }
        circles.update { it + (id to CircleLocations(id, visible, unavailable, response.version, etag, clock.instant(), null)) }
        persist()
    }

    /** The server confirmed nothing changed: the picture is current as of now. */
    suspend fun confirmUnchanged(circleId: CircleId): Unit = mutex.withLock {
        circles.update { m -> m[circleId]?.let { m + (circleId to it.copy(confirmedAt = clock.instant(), problem = null)) } ?: m }
    }

    suspend fun markProblem(circleId: CircleId, reason: RemoteLocationUnavailableReason): Unit = mutex.withLock {
        circles.update { m -> (m[circleId] ?: CircleLocations(circleId, emptyMap(), emptyList(), null, null, null, null)).let { m + (circleId to it.copy(problem = reason)) } }
    }

    /**
     * A realtime point: applied only if newer than what is held (docs/adr/0038 §74–76). Returns false when the point
     * was held back because this member's sharing had ended here: the caller asks the server for a snapshot, which
     * decides. (Two phones, 2026-11-28: after a pause and a resume nothing told an open viewer that sharing was back,
     * so every new point was dropped and the viewer said "Stopped sharing" until the app was reopened.)
     */
    suspend fun applyEvent(frame: RealtimeServerFrame.Location): Boolean = mutex.withLock {
        val id = CircleId(frame.circleId)
        val remote = frame.member.toRemote() ?: return@withLock true
        var heldBack = false
        circles.update { m ->
            val c = m[id] ?: return@update m // not a circle this device follows: nothing to update
            // A member whose sharing ended stays gone until a snapshot says otherwise: a frame already in flight
            // when the revocation landed must not bring the marker back.
            if (c.unavailable.any { it.account == remote.subject && it.reason == RemoteLocationUnavailableReason.SharingEnded }) { heldBack = true; return@update m }
            val current = c.visible[remote.subject]
            if (!remote.isNewerThan(current)) return@update m
            m + (id to c.copy(visible = c.visible + (remote.subject to remote), unavailable = c.unavailable.filter { it.account != remote.subject }, confirmedAt = clock.instant()))
        }
        persist()
        !heldBack
    }

    /** Visibility changed: "Ended" drops the member now; "Granted" is followed by a snapshot, which fills it in. */
    suspend fun applyVisibility(frame: RealtimeServerFrame.Visibility): Unit = mutex.withLock {
        val id = CircleId(frame.circleId); val subject = AccountId(frame.subject)
        if (frame.state != "Ended") return@withLock
        circles.update { m -> m[id]?.let { c -> m + (id to c.copy(visible = c.visible - subject, unavailable = c.unavailable.filter { it.account != subject } + UnavailableMember(subject, RemoteLocationUnavailableReason.SharingEnded))) } ?: m }
        persist()
    }

    /** The circle is gone for this person (left, removed, dissolved): everything about it goes. */
    suspend fun forget(circleId: CircleId): Unit = mutex.withLock {
        circles.update { it - circleId }
        persist()
    }

    private fun persist() {
        val account = owner.value ?: return
        val snapshot = circles.value
        scope.launch {
            val persisted = Persisted(account.value, snapshot.values.map { c ->
                PersistedCircle(c.circleId.value, c.visible.values.map { it.toDto() }, c.etag, c.version, c.confirmedAt?.toEpochMilli())
            })
            runCatching { store.write(persisted.encode().encodeToByteArray()) }
        }
    }

    // ---- reads ----------------------------------------------------------------------------------------------------

    fun observe(circleId: CircleId): Flow<CircleLocations?> = circles.map { it[circleId] }.distinctUntilChanged()

    /** Every circle this device follows, with its unavailable members and confirmation state; the map scopes over this. */
    fun observeAll(): Flow<Map<CircleId, CircleLocations>> = circles

    /**
     * Every visible member across the circles this device follows, as the map wants them:
     * with a freshness that keeps moving while the flow is observed (a marker must go
     * stale on its own, not wait for a network event).
     */
    override fun observe(subject: AccountId): Flow<List<MemberLocation>> = combine(circles, ticker()) { m, _ ->
        val now = clock.instant()
        m.values.flatMap { it.visible.values }.filter { it.subject != subject }.distinctBy { it.subject }.map { r -> MemberLocation(r.subject, present(r, now), Decision.Allowed(Basis.LocationGrant), readingOf(r), batteryOf(r)) }
    }.distinctUntilChanged()


    /**
     * Their activity as a reading, or null when the server sent none.
     *
     * Built here rather than in the presenter because the three columns travel together or not at
     * all (V014's own CHECK), and the domain refuses the two pairs that would be a lie — a confident
     * `Cycling`, and an `Unknown` that claims to be more than a guess. A reading the domain will not
     * accept is dropped rather than coerced: no activity is a true statement, and a corrected one
     * would not be.
     */
    /** Their battery, when their phone sent one (2026-11-29). */
    private fun batteryOf(r: RemoteLocation): com.cirava.app.domain.map.BatteryReading? {
        val percent = r.batteryPercent ?: return null
        val at = r.batteryAt ?: return null
        return com.cirava.app.domain.map.BatteryReading(percent, r.charging, at)
    }

    private fun readingOf(r: RemoteLocation): com.cirava.app.domain.activity.ActivityReading? {
        val kind = r.activity ?: return null
        val certainty = r.activityCertainty ?: return null
        val at = r.activityAt ?: return null
        return runCatching {
            com.cirava.app.domain.activity.ActivityReading(kind, certainty, at, speedMps = r.speedMps)
        }.getOrNull()
    }

    private fun ticker(): Flow<Long> = flow { var i = 0L; while (true) { emit(i++); delay(15_000) } }

    /** The presentation contract of Phase 5, filled from a remote point: nothing is drawn without its age and mode. */
    fun present(r: RemoteLocation, now: Instant): LocationPresentationModel {
        val f = r.freshness(now, freshness)
        val age = LocationCopy.age(r.age(now))
        val headline = when (f) {
            LocationFreshness.Live, LocationFreshness.Recent -> res(R.string.remote_location_updated, age)
            LocationFreshness.Aging -> res(R.string.remote_location_last_updated, age)
            LocationFreshness.Stale -> res(R.string.remote_location_last_seen, age)
        }
        val caveats = buildList {
            if (r.mocked) add(res(R.string.remote_location_mocked))
            if (r.precision == LocationPrecision.Approximate) add(res(R.string.remote_location_approximate))
        }
        return LocationPresentationModel(
            headline = headline, detail = r.accuracyMeters?.let { res(R.string.remote_location_accuracy, it.toInt()) }, remediation = null, coordinate = r.coordinate,
            accuracyRadiusMeters = r.accuracyMeters, accuracyMode = r.accuracyMode, freshness = f, ageLabel = age, capturedAt = r.capturedAt, source = r.source,
            isLastKnown = f == LocationFreshness.Stale, isCollecting = false, caveats = caveats
        )
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

        fun MemberLocationDto.toRemote(): RemoteLocation? = runCatching {
            // An activity the client does not recognise is dropped rather than failing the member:
            // a newer server naming a sixth kind must not cost this reader the position as well.
            // The pair is taken only when both halves parse, because a kind with no certainty would
            // be rendered as a confident one (docs/adr/0046).
            val kind = runCatching { activity?.let { com.cirava.app.domain.activity.ActivityKind.valueOf(it) } }.getOrNull()
            val certainty = runCatching { activityCertainty?.let { com.cirava.app.domain.activity.ActivityCertainty.valueOf(it) } }.getOrNull()
            val both = kind != null && certainty != null
            RemoteLocation(AccountId(accountId), Coordinate(latitude, longitude), capturedAt, serverReceivedAt, accuracyMeters, LocationPrecision.valueOf(precision),
                runCatching { LocationSource.valueOf(source) }.getOrDefault(LocationSource.Unknown), mocked, speedMps, bearingDegrees, deviceSeq,
                activity = if (both) kind else null,
                activityCertainty = if (both) certainty else null,
                activityAt = if (both) activityAt else null,
                // A battery outside 0–100 is dropped, not the member.
                batteryPercent = batteryPercent?.takeIf { it in 0..100 },
                charging = batteryPercent?.takeIf { it in 0..100 }?.let { charging },
                batteryAt = batteryPercent?.takeIf { it in 0..100 }?.let { batteryAt })
        }.getOrNull()

        fun RemoteLocation.toDto() = MemberLocationDto(
            subject.value, coordinate.latitude, coordinate.longitude, capturedAt, serverReceivedAt, accuracyMeters, precision.name, source.name,
            mocked, speedMps, bearingDegrees, deviceSeq, "", activity?.name, activityCertainty?.name, activityAt,
            batteryPercent = batteryPercent, charging = charging, batteryAt = batteryAt
        )
    }
}
