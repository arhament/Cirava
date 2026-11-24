package com.cirava.app.features.planner

import com.cirava.app.core.text.UiText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import com.cirava.app.domain.planner.Birthday
import com.cirava.app.domain.planner.BirthdayId
import com.cirava.app.domain.planner.BirthdaySubject
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringView
import com.cirava.app.domain.planner.PendingOperation
import com.cirava.app.domain.planner.PlannerError
import com.cirava.app.domain.planner.PlannerGateway
import com.cirava.app.domain.planner.PlannerOutcome
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.ShoppingItem
import com.cirava.app.domain.planner.ShoppingItemId
import com.cirava.app.domain.planner.ShoppingList
import com.cirava.app.domain.planner.ShoppingListId
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import com.cirava.app.domain.planner.TimeWindow
import com.cirava.app.domain.planner.TodayAssembler
import com.cirava.app.domain.planner.UnavailablePlannerGateway
import com.cirava.app.domain.planner.Venue
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject

/**
 * Drives the planner (docs/adr/0044).
 *
 * Two habits are deliberate. **Every read is windowed** — Today asks for today and
 * tomorrow, the calendar asks for the month on screen — so opening the app never costs a
 * circle's whole history. And **nothing claims to be saved until the server says so**: a
 * change moves through [SyncState.Saving] and only reaches [SyncState.Saved] on a reply,
 * because a tick that silently failed is worse than one that visibly did.
 */
@HiltViewModel
class PlannerViewModel @Inject constructor(
    identity: IdentityRepository,
    private val circles: CircleRepository,
    private val gateway: PlannerGateway,
    private val cloud: com.cirava.app.data.location.cloud.LocationCloudService,
    private val outbox: com.cirava.app.domain.planner.PlannerOutbox,
    private val clock: Clock,
    /** The phone's own zone, read at each use: the injected clock is UTC (IdentityModule). */
    private val zones: com.cirava.app.domain.notification.ZoneSource
) : ViewModel(), PlannerHost {

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val myCircles: StateFlow<List<Circle>> = subject.filterNotNull()
        .flatMapLatest { circles.observeCirclesFor(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val chosen = MutableStateFlow<CircleId?>(null)
    private val content = MutableStateFlow(PlannerUi(available = gateway !== UnavailablePlannerGateway))

    override val state: StateFlow<PlannerUi> = combine(content, myCircles, chosen) { ui, all, picked ->
        val options = all
            .filter { CircleLifecyclePolicy.isActive(it, clock.instant()) }
            .map { PlannerCircle(it.id, it.displayName) }
        ui.copy(circles = options, selected = picked ?: options.firstOrNull()?.circleId, me = subject.value)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlannerUi(available = gateway !== UnavailablePlannerGateway))

    // Was `clock.zone`. The app's clock is Clock.systemUTC(), so every gathering was created in UTC and
    // shown in UTC (8:30 pm in Lahore read "15:30", "times shown in Z"), and Today's day boundaries were
    // UTC's: in Pakistan, anything between midnight and 5 am fell on the wrong day. Found on the phone,
    // 2026-11-23.
    private val zone: ZoneId get() = zones.current()

    init {
        // Somebody else changed something in this circle: go and look, through the ordinary
        // authorized read. The frame carries an id and a kind, never the object, so this is a
        // prompt to fetch rather than data to trust (docs/adr/0044).
        viewModelScope.launch {
            cloud.plannerChanges.collect { change ->
                if (change.circleId == state.value.selected) refresh()
            }
        }
        // The first circle that arrives is the one shown, so the screen is never empty while a
        // perfectly good circle exists.
        viewModelScope.launch {
            myCircles.collect { all ->
                if (chosen.value == null && all.isNotEmpty()) {
                    chosen.value = all.first().id
                    refresh()
                }
            }
        }
    }

    override fun selectCircle(circleId: CircleId) {
        if (chosen.value == circleId) return
        chosen.value = circleId
        // Nothing of the previous circle's may stand in for this one while it loads.
        content.value = content.value.copy(
            today = null, tasks = emptyList(), lists = emptyList(), items = emptyMap(),
            birthdays = emptyList(), announcements = emptyList(), calendar = emptyList(), loadProblem = null,
            recentlyDone = emptyList()
        )
        refresh()
    }

    /** The circle whose answers [content] currently holds, and the gatherings Today was built from. */
    private var loadedFor: CircleId? = null
    private var lastGatherings: List<GatheringView> = emptyList()

    override fun refresh() {
        val circleId = state.value.selected ?: chosen.value ?: return
        if (!content.value.available) return
        content.value = content.value.copy(loading = true)
        viewModelScope.launch {
            // Today needs today and tomorrow; the calendar needs the month on screen. Neither
            // asks for more, which is what keeps this cheap as a circle accumulates history.
            val now = clock.instant()
            val dayFrom = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()
            val dayTo = dayFrom.plusSeconds(2 * DAY_SECONDS)

            // Five independent questions, asked at once rather than one after another. Answering
            // them in series cost a round trip each, which on a phone is the difference between
            // a screen that appears and a screen that arrives in pieces.
            //
            // A read that fails keeps what this circle last showed rather than becoming an empty list:
            // offline, the planner used to say "Nothing planned today" and show every list empty, which
            // is a guess presented as an answer. The failure itself is said once, with a retry.
            val before = content.value.takeIf { loadedFor == circleId }
            val problems = mutableListOf<PlannerError>()
            fun <T> PlannerOutcome<T>.orKept(kept: T): T = when (this) {
                is PlannerOutcome.Ok -> value
                is PlannerOutcome.Err -> { problems += error; kept }
            }
            val todaysGatherings = before?.today?.let { lastGatherings } ?: emptyList()
            val gatherings: List<GatheringView>
            val tasks: List<Task>
            val birthdays: List<Birthday>
            val announcements: List<Announcement>
            val lists: List<ShoppingList>
            coroutineScope {
                val calendarAt = async { gateway.calendar(circleId, dayFrom, dayTo) }
                val tasksAt = async { gateway.tasks(circleId) }
                val birthdaysAt = async { gateway.birthdays(circleId) }
                val announcementsAt = async { gateway.announcements(circleId) }
                val listsAt = async { gateway.shoppingLists(circleId) }
                gatherings = calendarAt.await().orKept(todaysGatherings)
                tasks = tasksAt.await().orKept(before?.tasks.orEmpty())
                birthdays = birthdaysAt.await().orKept(before?.birthdays.orEmpty())
                announcements = announcementsAt.await().orKept(before?.announcements.orEmpty())
                lists = listsAt.await().orKept(before?.lists.orEmpty())
            }
            // The items depend on knowing the lists, so they are a second round — still one round
            // rather than one per list.
            val items = coroutineScope {
                lists.map { list -> list.id.value to async { gateway.shoppingItems(list.id) } }
                    .associate { (id, pending) -> id to pending.await().orKept(before?.items?.get(id).orEmpty()) }
            }
            // Another circle was chosen while this read was out: its answer is not this screen's.
            // `chosen` rather than `state`: the combined state only updates while something observes it.
            if (chosen.value.let { it != null && it != circleId }) return@launch
            lastGatherings = gatherings
            if (problems.isEmpty() || before == null) loadedFor = circleId

            // Who else is here, and whether this reader runs the circle: the invite list and the
            // right to take down a notice both come from live membership, never from a cached guess.
            val me = subject.value
            val memberships = runCatching { circles.getMemberships(circleId) }.getOrDefault(emptyList())
            val active = memberships.filter { it.state == com.cirava.app.domain.circle.MembershipState.Active }
            val mine = active.firstOrNull { it.accountId == me }
            drain()
            content.value = content.value.copy(
                canManage = mine?.role == com.cirava.app.domain.circle.Role.Owner || mine?.role == com.cirava.app.domain.circle.Role.Admin,
                members = active.map { it.accountId }.filter { it != me },
                today = TodayAssembler.assemble(
                    now = now, zone = zone, gatherings = gatherings, tasks = tasks,
                    birthdays = birthdays, announcements = announcements,
                    shoppingItems = items.values.flatten()
                ),
                tasks = tasks,
                lists = lists,
                items = items,
                birthdays = birthdays,
                announcements = announcements,
                loading = false,
                loadProblem = problems.firstOrNull()?.let { if (it == PlannerError.NoNetwork) PlannerCopy.OFFLINE_READING else wording(it) }
            )
            loadMonth(circleId, content.value.month)
            // A gathering open on screen is re-read too. The writes that trigger a refresh are
            // exactly the ones that change what it says — an answer, a sharing choice — and
            // leaving it on the version fetched before the write would show the person the
            // opposite of what they just did.
            content.value.open?.let { openGathering(it.gathering.id) }
        }
    }

    override fun focusOn(day: LocalDate) {
        content.value = content.value.copy(focus = day)
        showMonth(day)
    }

    override fun showMonth(month: LocalDate) {
        content.value = content.value.copy(month = month.withDayOfMonth(1))
        val circleId = state.value.selected ?: return
        viewModelScope.launch { loadMonth(circleId, content.value.month) }
    }

    private suspend fun loadMonth(circleId: CircleId, month: LocalDate) {
        val first = month.withDayOfMonth(1).atStartOfDay(zone).toInstant()
        val last = month.withDayOfMonth(1).plusMonths(1).atStartOfDay(zone).toInstant()
        when (val outcome = gateway.calendar(circleId, first, last)) {
            is PlannerOutcome.Ok -> content.value = content.value.copy(calendar = outcome.value, sync = SyncState.Saved)
            is PlannerOutcome.Err -> content.value = content.value.copy(message = readWording(outcome.error))
        }
    }

    // ---- writes ------------------------------------------------------------------------------------

    override fun createGathering(
        title: String,
        startsAt: Instant,
        endsAt: Instant?,
        allDay: Boolean,
        venue: Venue?,
        invite: List<String>,
        onSettled: (Boolean) -> Unit
    ) {
        val circleId = state.value.selected ?: return onSettled(false)
        val me = subject.value ?: return onSettled(false)
        val now = clock.instant()
        val draft = runCatching {
            Gathering(
                id = GatheringId(UUID.randomUUID().toString()), circleId = circleId, host = me,
                title = title.trim(),
                window = TimeWindow(startsAt, endsAt, zone, allDay),
                venue = venue, createdAt = now, updatedAt = now
            )
        }.getOrNull() ?: run {
            content.value = content.value.copy(message = PlannerCopy.INVALID_GATHERING)
            return onSettled(false)
        }
        mutate(onSettled = onSettled) { gateway.createGathering(circleId, draft, invite.map { AccountId(it) }) }
    }

    override fun editGathering(view: GatheringView) { draft.value = GatheringDraft.of(view) }

    override fun updateGathering(
        title: String, startsAt: Instant, endsAt: Instant?, allDay: Boolean, venue: Venue?, invite: List<String>,
        onSettled: (Boolean) -> Unit
    ) {
        val editing = draft.value
        val id = editing.editing ?: return onSettled(false)
        val window = runCatching { TimeWindow(startsAt, endsAt, editing.zone ?: zone, allDay) }.getOrNull() ?: run {
            content.value = content.value.copy(message = PlannerCopy.INVALID_GATHERING)
            return onSettled(false)
        }
        mutate(onSettled = onSettled) {
            val saved = gateway.updateGathering(
                id, title = title.trim(), window = window, venue = venue, ifUnchangedSince = editing.seen,
                clearVenue = venue == null && editing.hadVenue
            )
            if (saved is PlannerOutcome.Ok && invite.isNotEmpty()) gateway.invite(id, invite.map { AccountId(it) }) else saved
        }
    }

    // ---- the gathering draft (docs/adr/0046) ----------------------------------------------------

    private val draft = kotlinx.coroutines.flow.MutableStateFlow(GatheringDraft())
    override val gatheringDraft: kotlinx.coroutines.flow.StateFlow<GatheringDraft> = draft

    override fun startGatheringDraft() { draft.value = GatheringDraft() }

    // Choosing a venue used to replace the whole draft with `GatheringDraft(venue = venue)`.
    override fun chooseVenue(venue: Venue) { draft.value = draft.value.withVenue(venue) }

    override fun clearVenue() { draft.value = draft.value.withoutVenue() }

    override fun editGatheringDraft(draft: GatheringDraft) {
        // The venue and the map-picking state are the picker's to change, never the form's.
        this.draft.value = draft.copy(venue = this.draft.value.venue, pickingOnMap = this.draft.value.pickingOnMap, pickedPoint = this.draft.value.pickedPoint)
    }

    override fun beginPickingVenueOnMap() { draft.value = draft.value.copy(pickingOnMap = true, pickedPoint = null) }

    override fun stopPickingOnMap() { if (draft.value.pickingOnMap) draft.value = draft.value.copy(pickingOnMap = false) }

    /**
     * A point came back from the map.
     *
     * `pickingOnMap` goes false here so the map stops being a venue picker the moment it has answered
     * — otherwise a later long press, made for an entirely different reason, would silently change
     * somebody's gathering.
     */
    override fun venuePointPicked(coordinate: com.cirava.app.domain.location.Coordinate) {
        if (!draft.value.pickingOnMap) return
        draft.value = draft.value.copy(pickingOnMap = false, pickedPoint = coordinate)
    }

    override fun cancelGatheringDraft() { draft.value = GatheringDraft() }

    override fun respond(gatheringId: GatheringId, answer: Rsvp, shareArrival: Boolean) =
        mutate(PendingOperation.Respond(gatheringId, answer, shareArrival, clock.instant())) {
            gateway.respond(gatheringId, answer, shareArrival)
        }

    override fun cancelGathering(gatheringId: GatheringId) = mutate { gateway.cancelGathering(gatheringId) }

    override fun createTask(title: String, dueAt: Instant?, assignment: com.cirava.app.domain.planner.Assignment) {
        val circleId = state.value.selected ?: return
        val me = subject.value ?: return
        val now = clock.instant()
        val draft = runCatching {
            Task(
                id = TaskId(UUID.randomUUID().toString()), circleId = circleId, creator = me,
                title = title.trim(), assignment = assignment, dueAt = dueAt, createdAt = now, updatedAt = now
            )
        }.getOrNull() ?: run {
            content.value = content.value.copy(message = PlannerCopy.INVALID_TASK)
            return
        }
        mutate(PendingOperation.CreateTask(circleId, draft, now)) { gateway.createTask(circleId, draft) }
    }

    override fun setTaskCompleted(taskId: TaskId, completed: Boolean) {
        // The server lists open tasks only, so a ticked task vanished at once and an accidental tick could
        // not be taken back (found on the phone). It stays here, ticked, until the circle changes.
        content.value = content.value.copy(recentlyDone = RecentlyDone.after(content.value, taskId, completed, subject.value, clock.instant()))
        mutate(PendingOperation.SetTaskCompleted(taskId, completed, clock.instant())) {
            gateway.setTaskCompleted(taskId, completed)
        }
    }

    override fun assignTask(taskId: TaskId, assignment: com.cirava.app.domain.planner.Assignment) = mutate { gateway.assignTask(taskId, assignment) }

    override fun deleteTask(taskId: TaskId) {
        content.value = content.value.copy(recentlyDone = content.value.recentlyDone.filterNot { it.id == taskId })
        mutate { gateway.deleteTask(taskId) }
    }

    override fun removeBirthday(birthdayId: com.cirava.app.domain.planner.BirthdayId) = mutate { gateway.removeBirthday(birthdayId) }

    override fun removeAnnouncement(announcementId: com.cirava.app.domain.planner.AnnouncementId) = mutate { gateway.removeAnnouncement(announcementId) }

    override fun createShoppingList(title: String) {
        val circleId = state.value.selected ?: return
        val me = subject.value ?: return
        val now = clock.instant()
        val draft = runCatching {
            ShoppingList(
                id = ShoppingListId(UUID.randomUUID().toString()), circleId = circleId, creator = me,
                title = title.trim(), createdAt = now, updatedAt = now
            )
        }.getOrNull() ?: run {
            content.value = content.value.copy(message = PlannerCopy.INVALID_LIST)
            return
        }
        mutate { gateway.createShoppingList(circleId, draft) }
    }

    override fun renameShoppingList(listId: ShoppingListId, title: String) {
        if (title.isBlank() || title.trim().length > ShoppingList.MAX_TITLE_LENGTH) {
            content.value = content.value.copy(message = PlannerCopy.INVALID_LIST)
            return
        }
        mutate { gateway.renameShoppingList(listId, title.trim()) }
    }

    override fun deleteShoppingList(listId: ShoppingListId) = mutate { gateway.deleteShoppingList(listId) }

    override fun addShoppingItem(listId: ShoppingListId, name: String, quantity: String?) {
        val me = subject.value ?: return
        val now = clock.instant()
        val draft = runCatching {
            ShoppingItem(
                id = ShoppingItemId(UUID.randomUUID().toString()), listId = listId, name = name.trim(),
                quantity = quantity?.trim()?.takeIf { it.isNotEmpty() },
                addedBy = me, createdAt = now, updatedAt = now
            )
        }.getOrNull() ?: run {
            content.value = content.value.copy(message = PlannerCopy.INVALID_ITEM)
            return
        }
        mutate(PendingOperation.AddShoppingItem(listId, draft, now)) { gateway.addShoppingItem(listId, draft) }
    }

    override fun setItemCompleted(itemId: ShoppingItemId, completed: Boolean) =
        mutate(PendingOperation.SetItemCompleted(itemId, completed, clock.instant())) {
            gateway.setItemCompleted(itemId, completed)
        }

    override fun removeShoppingItem(itemId: ShoppingItemId) =
        mutate(PendingOperation.RemoveShoppingItem(itemId, clock.instant())) {
            gateway.removeShoppingItem(itemId)
        }

    override fun addBirthday(name: String, month: Int, day: Int, year: Int?) {
        val circleId = state.value.selected ?: return
        val me = subject.value ?: return
        val now = clock.instant()
        val draft = runCatching {
            Birthday(
                id = BirthdayId(UUID.randomUUID().toString()), circleId = circleId,
                subject = BirthdaySubject.Person(name.trim()),
                day = MonthDay.of(month, day), year = year,
                addedBy = me, createdAt = now, updatedAt = now
            )
        }.getOrNull() ?: run {
            content.value = content.value.copy(message = PlannerCopy.INVALID_BIRTHDAY)
            return
        }
        mutate { gateway.addBirthday(circleId, draft) }
    }

    override fun postAnnouncement(body: String, expiresAt: Instant?, onSettled: (Boolean) -> Unit) {
        val circleId = state.value.selected ?: return onSettled(false)
        val me = subject.value ?: return onSettled(false)
        val now = clock.instant()
        val draft = runCatching {
            Announcement(
                id = AnnouncementId(UUID.randomUUID().toString()), circleId = circleId, author = me,
                body = body.trim(), postedAt = now, expiresAt = expiresAt
            )
        }.getOrNull() ?: run {
            content.value = content.value.copy(message = PlannerCopy.INVALID_ANNOUNCEMENT)
            return onSettled(false)
        }
        mutate(PendingOperation.PostAnnouncement(circleId, draft, now), onSettled) { gateway.postAnnouncement(circleId, draft) }
    }

    /**
     * Loads one gathering and who is coming. The attendee read is separate and separately
     * authorized: seeing that something is on does not entitle anyone to the guest list.
     */
    override fun openGathering(gatheringId: GatheringId) {
        if (!content.value.available) return
        viewModelScope.launch {
            when (val outcome = gateway.gathering(gatheringId)) {
                is PlannerOutcome.Ok -> {
                    val attendees = gateway.attendees(gatheringId).valueOr(emptyList())
                    content.value = content.value.copy(open = outcome.value, openAttendees = attendees)
                }
                is PlannerOutcome.Err ->
                    content.value = content.value.copy(open = null, openAttendees = emptyList(), message = readWording(outcome.error))
            }
        }
    }

    override fun closeGathering() {
        content.value = content.value.copy(open = null, openAttendees = emptyList())
    }

    override fun clearMessage() {
        content.value = content.value.copy(message = null)
    }

    /**
     * Runs a write and reports honestly what happened to it. The screen is told *Saving*
     * while it is in flight and *Saved* only once the server has answered; a refusal sets
     * [SyncState.Failed] and says why, rather than leaving the change looking accepted.
     */
    private fun mutate(
        queued: PendingOperation? = null,
        /** Told true once the change is saved or safely queued, false once it was refused. */
        onSettled: (Boolean) -> Unit = {},
        block: suspend () -> PlannerOutcome<*>
    ) {
        if (!content.value.available) {
            content.value = content.value.copy(message = PlannerCopy.NO_BACKEND)
            onSettled(false)
            return
        }
        content.value = content.value.copy(sync = SyncState.Saving)
        viewModelScope.launch {
            when (val outcome = block()) {
                is PlannerOutcome.Ok -> {
                    // A success also clears the last failure's message: it is no longer what is true.
                    content.value = content.value.copy(sync = SyncState.Saved, message = null)
                    onSettled(true)
                    refresh()
                }
                is PlannerOutcome.Err -> {
                    // A change that could not leave the device is *kept*, not merely labelled: it
                    // goes in the encrypted queue and is replayed when the phone is back. Anything
                    // the server actually refused has failed, and queuing it would only mean
                    // replaying that refusal later instead of saying so now.
                    val waiting = outcome.error == PlannerError.NoNetwork && queued != null
                    if (waiting) outbox.enqueue(queued!!)
                    content.value = content.value.copy(
                        sync = if (waiting) SyncState.WaitingToSync else SyncState.Failed,
                        pending = outbox.pending().size,
                        // "Saved on your phone" only where it is: a change that is not kept says so.
                        message = if (outcome.error == PlannerError.NoNetwork && !waiting) PlannerCopy.OFFLINE_NOT_SAVED else wording(outcome.error)
                    )
                    onSettled(waiting)
                }
            }
        }
    }

    /**
     * Replays everything the phone kept while it was out of signal, oldest first.
     *
     * Safe because every queued operation carries the id the device generated for it and every
     * server write keyed on one is idempotent: a replayed create returns the existing object and
     * a replayed completion is the same completion. An entry that the server *refuses* is dropped
     * rather than retried forever — a refusal will not become an acceptance, and a queue that
     * cannot drain is a queue that never stops complaining.
     */
    private suspend fun drain() {
        if (!content.value.available) return
        val waiting = outbox.pending()
        if (waiting.isEmpty()) return
        content.value = content.value.copy(sync = SyncState.Saving, pending = waiting.size)
        var refused = false
        for (operation in waiting) {
            val outcome = replay(operation)
            when {
                outcome is PlannerOutcome.Ok -> outbox.remove(operation.key)
                outcome is PlannerOutcome.Err && outcome.error == PlannerError.NoNetwork -> {
                    // Still offline: stop, keep the rest, and say so rather than burning the queue.
                    content.value = content.value.copy(sync = SyncState.WaitingToSync, pending = outbox.pending().size)
                    return
                }
                // Refused for good, or the service answered with a fault. A fault is not a refusal: keep it.
                outcome is PlannerOutcome.Err && outcome.error == PlannerError.Unavailable -> {
                    content.value = content.value.copy(sync = SyncState.WaitingToSync, pending = outbox.pending().size)
                    return
                }
                else -> { outbox.remove(operation.key); refused = true }
            }
        }
        // Dropped silently until 2026-11-24: the person had been told it would sync.
        content.value = content.value.copy(
            sync = if (refused) SyncState.Failed else SyncState.Saved, pending = outbox.pending().size,
            message = if (refused) PlannerCopy.REFUSED_LATER else content.value.message
        )
    }

    private suspend fun replay(operation: PendingOperation): PlannerOutcome<*> = when (operation) {
        is PendingOperation.Respond -> gateway.respond(operation.gatheringId, operation.answer, operation.shareArrival)
        is PendingOperation.CreateTask -> gateway.createTask(operation.circleId, operation.task)
        is PendingOperation.SetTaskCompleted -> gateway.setTaskCompleted(operation.taskId, operation.completed)
        is PendingOperation.AddShoppingItem -> gateway.addShoppingItem(operation.listId, operation.item)
        is PendingOperation.SetItemCompleted -> gateway.setItemCompleted(operation.itemId, operation.completed)
        is PendingOperation.RemoveShoppingItem -> gateway.removeShoppingItem(operation.itemId)
        is PendingOperation.PostAnnouncement -> gateway.postAnnouncement(operation.circleId, operation.announcement)
    }

    private fun <T> PlannerOutcome<T>.valueOr(fallback: T): T = when (this) {
        is PlannerOutcome.Ok -> value
        is PlannerOutcome.Err -> fallback
    }

    private fun readWording(error: PlannerError): UiText = if (error == PlannerError.NoNetwork) PlannerCopy.OFFLINE_READING else wording(error)

    private fun wording(error: PlannerError): UiText = when (error) {
        PlannerError.NoNetwork -> PlannerCopy.OFFLINE
        PlannerError.NotAuthorized -> PlannerCopy.NOT_ALLOWED
        PlannerError.NotFound -> PlannerCopy.GONE
        PlannerError.Conflict -> PlannerCopy.CONFLICT
        PlannerError.Rejected -> PlannerCopy.REJECTED
        PlannerError.Unavailable -> PlannerCopy.UNAVAILABLE
    }

    private companion object {
        const val DAY_SECONDS = 24L * 60 * 60
    }
}
