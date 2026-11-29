package com.cirava.app.core.navigation

/**
 * Route identifiers. Three graphs: what a person sees before they know what Cirava is,
 * what they see when they are not signed in, and the app itself.
 *
 * Graph routes and screen routes are distinct so a graph can grow screens without its
 * entry point changing.
 */
object CiravaDestinations {

    object Onboarding {
        const val GRAPH = "onboarding"
        const val INTRO = "onboarding/intro"
    }

    object Auth {
        const val GRAPH = "auth"
        const val ENTRY = "auth/entry"
    }

    object Main {
        const val GRAPH = "main"
        const val CIRCLES = "main/circles"
        const val CREATE_CIRCLE = "main/circles/new"
        /** The join screen; the link itself travels through `PendingJoinStore`, never a route argument. */
        const val JOIN_CIRCLE = "main/circles/join"
        const val SESSION = "main/session"
        const val LOCATION = "main/location"
        /** One person: their position, actions and Route here (2026-11-28). */
        const val PERSON_ARG = "accountId"
        const val PERSON = "main/person/{$PERSON_ARG}"
        fun person(accountId: String): String = "main/person/" + java.net.URLEncoder.encode(accountId, "UTF-8")
        /** The guided sharing set-up (2026-11-28); the circle is optional: absent shows every circle. */
        const val SHARE_SETUP_CIRCLE_ARG = "circle"
        const val SHARE_SETUP = "main/share?$SHARE_SETUP_CIRCLE_ARG={$SHARE_SETUP_CIRCLE_ARG}"
        fun shareSetup(circleId: String? = null): String = if (circleId == null) "main/share" else "main/share?$SHARE_SETUP_CIRCLE_ARG=$circleId"
        const val MAP = "main/map"
        const val NOTIFICATIONS = "main/notifications"

        /** Where a tapped notification lands when its subject is no longer available to this person. */
        const val UNAVAILABLE = "main/unavailable"
        const val PLACES = "main/places"
        const val PLACE_SEARCH = "main/places/search"

        /** Turn-by-turn guidance for the trip in progress (docs/adr/0043). */
        const val NAVIGATION = "main/navigation"

        /** The family planner (docs/adr/0044). Today is its front door; the calendar is the month. */
        const val PLANNER = "main/planner"
        const val PLANNER_CALENDAR = "main/planner/calendar"
        const val PLANNER_TASKS = "main/planner/tasks"
        const val PLANNER_SHOPPING = "main/planner/shopping"
        const val PLANNER_BIRTHDAYS = "main/planner/birthdays"
        const val PLANNER_ANNOUNCEMENTS = "main/planner/announcements"
        const val GATHERING_ID_ARG = "gatheringId"
        const val GATHERING_NEW = "main/planner/gatherings/new"
        const val GATHERING_VENUE = "main/planner/gatherings/new/venue"
        const val GATHERING = "main/planner/gatherings/{$GATHERING_ID_ARG}"
        fun gathering(id: String) = "main/planner/gatherings/$id"

        const val SAFETY = "main/safety"
        const val SAFETY_NEW = "main/safety/new"
        const val SAFETY_SETTINGS = "main/safety/settings"
        const val EMERGENCY_CONTACTS = "main/safety/contacts"
        const val ALERT_ID_ARG = "alertId"
        const val SAFETY_ALERT = "main/safety/alerts/{$ALERT_ID_ARG}"

        fun safetyAlert(alertId: String): String = "main/safety/alerts/$alertId"

        const val DRIVING = "main/driving"
        const val DRIVING_SETTINGS = "main/driving/settings"

        // Automation (docs/adr/0046). A control centre, so it has a list, a builder and a history —
        // and the history is a route of its own because "what did this rule do" is a question people
        // ask about one rule, not about all of them.
        const val AUTOMATIONS = "main/automations"
        const val AUTOMATION_NEW = "main/automations/new"
        const val AUTOMATION_ID_ARG = "automationId"
        const val AUTOMATION_HISTORY = "main/automations/{$AUTOMATION_ID_ARG}/history"

        fun automationHistory(automationId: String): String = "main/automations/${encode(automationId)}/history"

        const val CONVERSATIONS = "main/conversations"
        const val CONVERSATION_NEW = "main/conversations/new"
        const val MESSAGING_SETTINGS = "main/conversations/settings"
        const val CONVERSATION_ID_ARG = "conversationId"
        const val CONVERSATION_DETAIL = "main/conversations/{$CONVERSATION_ID_ARG}"
        const val CONVERSATION_SETTINGS = "main/conversations/{$CONVERSATION_ID_ARG}/settings"
        fun conversation(conversationId: String): String = "main/conversations/${encode(conversationId)}"
        fun conversationSettings(conversationId: String): String = "main/conversations/${encode(conversationId)}/settings"

        /** Identifiers are opaque; whatever a backend issues must survive a route. */
        private fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

        const val PLACE_ID_ARG = "placeId"
        const val LAT_ARG = "lat"
        const val LNG_ARG = "lng"
        const val PLACE_DETAIL = "main/places/{$PLACE_ID_ARG}"
        const val PLACE_NEW = "main/places/new/{$LAT_ARG}/{$LNG_ARG}"

        fun placeDetail(placeId: String): String = "main/places/$placeId"

        /** Coordinates travel as plain decimal strings; the receiving screen re-validates them. */
        fun placeNew(latitude: Double, longitude: Double): String = "main/places/new/$latitude/$longitude"

        const val CIRCLE_ID_ARG = "circleId"
        const val CIRCLE_DETAIL = "main/circles/{$CIRCLE_ID_ARG}"
        const val CIRCLE_INVITE = "main/circles/{$CIRCLE_ID_ARG}/invite"

        fun circleDetail(circleId: String): String = "main/circles/$circleId"
        fun circleInvite(circleId: String): String = "main/circles/$circleId/invite"

        /** The assistant, about one circle (docs/adr/0049). */
        const val CIRCLE_ASSISTANT = "main/circles/{$CIRCLE_ID_ARG}/assistant"
        fun circleAssistant(circleId: String): String = "main/circles/$circleId/assistant"

        /** The one call this phone can be in (docs/adr/0050): placing, ringing, in progress, or just ended. */
        const val CALL = "main/call"

        /** Privacy & data (docs/adr/0051). */
        const val PRIVACY = "main/account/privacy"

        /** Terms of use (2026-11-29): read, accept, or see what was accepted. */
        const val TERMS = "main/account/terms"

        /** People this person blocked (2026-11-29). */
        const val BLOCKED = "main/you/blocked"

        /** The "You" hub: everything about this person, as one settings list. */
        const val YOU = "main/you"

        /** Membership (Phase 23). Never in front of anything safety-related. */
        const val MEMBERSHIP = "main/you/membership"
    }
}
