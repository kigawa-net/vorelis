package net.kigawa.vorelis.persistence

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RecordingPolicySettingsTest {
    private fun roles(vararg values: String) = buildJsonObject { put("allowedRoleIds", JsonArray(values.map { JsonPrimitive(it) })) }

    @Test
    fun `a stored object without the key reads as no role restriction`() {
        val s = RecordingPolicySettings.fromJson(buildJsonObject { put("enabled", true) })
        assertEquals(emptySet<ULong>(), s.allowedRoleIds)
        assertEquals(emptySet<ULong>(), RecordingPolicySettings.fromJson(JsonObject(emptyMap())).allowedRoleIds)
    }

    @Test
    fun `multiple roles are read and sanitized into sorted strings`() {
        val s = RecordingPolicySettings.fromJson(roles("300", "100", "100"))
        assertEquals(setOf(100uL, 300uL), s.allowedRoleIds)
        val sanitized = RecordingPolicySettings.sanitize(roles("300", "100"))
        assertEquals(JsonArray(listOf(JsonPrimitive("100"), JsonPrimitive("300"))), sanitized["allowedRoleIds"])
    }

    @Test
    fun `invalid role values are rejected`() {
        for (bad in listOf(roles("abc"), roles("0"), roles("-1"), roles(""), buildJsonObject { put("allowedRoleIds", "1") })) {
            assertThrows(IllegalArgumentException::class.java) { RecordingPolicySettings.sanitize(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            RecordingPolicySettings.sanitize(roles(*Array(RecordingPolicySettings.MAX_IDS + 1) { (it + 1).toString() }))
        }
    }

    @Test
    fun `allowedRoleIds is a known key`() {
        assertEquals(true, "allowedRoleIds" in RecordingPolicySettings.KEYS)
    }
}
