package com.cirava.backend.authorization

import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationGolden
import com.cirava.app.domain.permission.PermissionEvaluator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The backend decides with the same evaluator and the same golden table as the app
 * (docs/adr/0031): here on the server's JVM and classpath, so a divergence between the
 * two builds — a different shared version, a shadowed class — fails this build. 11d adds
 * the second half: contexts built from database rows must decide identically.
 */
class AuthorizationParityTest {

    @Test
    fun `every golden case decides on the server as recorded`() {
        val failures = AuthorizationGolden.cases.mapNotNull { c ->
            val actual = PermissionEvaluator.evaluate(c.subject, c.action, c.resource, c.context)
            if (actual != c.expected) "${c.name}: expected ${c.expected}, got $actual" else null
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `the server's fingerprint is the app's fingerprint`() {
        // The recorded expectations are the contract; the evaluator's answers must reproduce them exactly.
        val recorded = AuthorizationGolden.fingerprint { it.expected }
        val evaluated = AuthorizationGolden.fingerprint()
        assertEquals(recorded, evaluated)
        assertEquals(Action.entries.toSet(), AuthorizationGolden.cases.map { it.action }.toSet(), "every action has a server-side golden case")
    }
}
