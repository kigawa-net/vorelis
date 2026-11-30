package net.kigawa.vorelis.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PolicyAllowedRolesTest {
    @Test
    fun `the policy update accepts allowedRoleIds and canonicalizes it`() {
        val update = parsePolicyUpdate("""{"settings":{"allowedRoleIds":["30","10"]}}""")
        assertEquals("""{"allowedRoleIds":["10","30"]}""", update.settings.toString())
    }

    @Test
    fun `the policy update rejects a bad allowedRoleIds value`() {
        val failure = assertThrows(ApiFailure::class.java) { parsePolicyUpdate("""{"settings":{"allowedRoleIds":["x"]}}""") }
        assertEquals(setOf("settings.allowedRoleIds"), failure.fields?.keys)
    }
}
