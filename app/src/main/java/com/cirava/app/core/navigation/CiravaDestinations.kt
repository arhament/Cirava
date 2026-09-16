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
        const val SESSION = "main/session"
        const val LOCATION = "main/location"

        const val CIRCLE_ID_ARG = "circleId"
        const val CIRCLE_DETAIL = "main/circles/{$CIRCLE_ID_ARG}"
        const val CIRCLE_INVITE = "main/circles/{$CIRCLE_ID_ARG}/invite"

        fun circleDetail(circleId: String): String = "main/circles/$circleId"
        fun circleInvite(circleId: String): String = "main/circles/$circleId/invite"
    }
}
