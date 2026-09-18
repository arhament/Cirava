package com.cirava.app.domain.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The golden table (docs/adr/0031) against the evaluator. Every case is one rule the
 * product depends on; the backend runs the same table against contexts built from its
 * database, so a difference on either side fails a build, never a user.
 */
class AuthorizationGoldenTest {

    @Test
    fun `every golden case decides as recorded`() {
        val failures = AuthorizationGolden.cases.mapNotNull { c ->
            val actual = PermissionEvaluator.evaluate(c.subject, c.action, c.resource, c.context)
            if (actual != c.expected) "${c.name}: expected ${c.expected}, got $actual" else null
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun `the table names every action at least once and every case name is unique`() {
        val covered = AuthorizationGolden.cases.map { it.action }.toSet()
        val missing = Action.entries.filterNot { it in covered }
        assertEquals("actions without a golden case: $missing", emptyList<Action>(), missing)
        assertEquals(AuthorizationGolden.cases.size, AuthorizationGolden.cases.map { it.name }.toSet().size)
    }

    @Test
    fun `the evaluator is a pure function of its inputs`() {
        // Same inputs, same answer, however many times and in whatever order.
        val once = AuthorizationGolden.fingerprint()
        val again = AuthorizationGolden.cases.reversed().joinToString("\n") { c ->
            "${c.name} => ${PermissionEvaluator.evaluate(c.subject, c.action, c.resource, c.context)}"
        }.lines().reversed().joinToString("\n")
        assertEquals(once, again)
    }
}
