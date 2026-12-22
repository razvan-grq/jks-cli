package io.jnkscli.core.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SafetyPolicyTest {
    @Test
    fun `tightenedWith monotonically unions branches and intersects safe parameter values`() {
        val global =
            SafetyPolicy(
                protectedBranches = setOf("main", "release/*"),
                protectedParams = mapOf("ENV" to setOf("dev", "staging")),
            )
        val profile =
            SafetyPolicy(
                protectedBranches = setOf("prod"),
                protectedParams = mapOf("ENV" to setOf("staging", "prod"), "DEPLOY" to setOf("false")),
            )

        val combined = global tightenedWith profile
        assertEquals(setOf("main", "release/*", "prod"), combined.protectedBranches)
        assertEquals(setOf("staging"), combined.protectedParams["ENV"])
        assertEquals(setOf("false"), combined.protectedParams["DEPLOY"])

        assertTrue(combined protectsBranch "MAIN")
        assertTrue(combined protectsBranch "release/2.0")
        assertTrue(combined protectsBranch "prod")
        assertFalse(combined protectsBranch "feature/x")
    }
}
