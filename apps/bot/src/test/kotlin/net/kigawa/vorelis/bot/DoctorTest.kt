package net.kigawa.vorelis.bot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

class DoctorTest {
    private fun fake(name: String, result: () -> CheckResult) = object : Check {
        override val name = name
        override fun run() = result()
    }

    private fun run(checks: List<Check>, secrets: List<String> = emptyList()): Pair<Int, String> {
        val buffer = ByteArrayOutputStream()
        val code = PrintStream(buffer, true).use { Doctor(checks, it, secrets).run() }
        return code to buffer.toString()
    }

    @Test
    fun `all OK exits 0 and prints the summary`() {
        val (code, out) = run(listOf(fake("a") { CheckResult.ok("fine") }, fake("b") { CheckResult.skip("n/a") }))
        assertEquals(0, code)
        assertTrue(out.contains("[OK] a - fine"))
        assertTrue(out.contains("OK 1 / WARN 0 / FAIL 0 / SKIP 1"))
    }

    @Test
    fun `WARN alone still exits 0`() {
        val (code, out) = run(listOf(fake("a") { CheckResult.warn("hmm") }))
        assertEquals(0, code)
        assertTrue(out.contains("OK 0 / WARN 1 / FAIL 0"))
    }

    @Test
    fun `a FAIL exits 1 and later checks still run, including after an exception`() {
        val ran = mutableListOf<String>()
        val (code, out) = run(
            listOf(
                fake("a") { ran += "a"; CheckResult.fail("bad") },
                fake("b") { ran += "b"; error("boom") },
                fake("c") { ran += "c"; CheckResult.ok() },
            ),
        )
        assertEquals(1, code)
        assertEquals(listOf("a", "b", "c"), ran)
        assertTrue(out.contains("[FAIL] b - IllegalStateException: boom"))
        assertTrue(out.contains("OK 1 / WARN 0 / FAIL 2"))
    }

    @Test
    fun `secrets and URL credentials never reach the output`() {
        val token = "tok-ABCDEF123456"
        val password = "pw-SECRET-987654"
        val (_, out) = run(
            listOf(
                fake("a") { CheckResult.fail("connect failed for $token") },
                fake("b") { throw IllegalStateException("jdbc:mariadb://user:$password@db:3306/x") },
            ),
            secrets = listOf(token, password),
        )
        assertFalse(out.contains(token))
        assertFalse(out.contains(password))
        assertFalse(out.contains("user:"))
    }

    @Test
    fun `spool check writes a real file and removes it`(@TempDir dir: Path) {
        val root = dir.resolve("spool")
        val result = DoctorChecks.spoolRoundTrip(root)
        assertEquals(CheckStatus.OK, result.status)
        assertTrue(Files.isDirectory(root))
        Files.list(root).use { assertEquals(0, it.count()) }
    }

    @Test
    fun `spool check fails when the directory cannot be created`(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("file"), "x")
        val (code, out) = run(DoctorChecks.standard(mapOf("VORELIS_SPOOL_DIR" to file.resolve("sub").toString())).filter { it.name == "spool-directory" })
        assertEquals(1, code)
        assertTrue(out.contains("[FAIL] spool-directory"))
    }

    @Test
    fun `standard checks continue after config failure and skip optional ones, without leaking the token`() {
        val token = "tok-ABCDEF123456"
        val env = mapOf("VORELIS_TOKEN" to token, "VORELIS_DB_PASSWORD" to "pw-SECRET-987654")
        val (code, out) = run(DoctorChecks.standard(env), DoctorChecks.secretsOf(env))
        assertEquals(1, code)
        assertTrue(out.contains("[FAIL] config"))
        assertTrue(out.contains("[FAIL] database-migrations"))
        assertTrue(out.contains("[SKIP] s3-bucket"))
        assertTrue(out.contains("[SKIP] discord-token"))
        assertTrue(out.contains("spool-directory"))
        assertFalse(out.contains(token))
        assertFalse(out.contains("pw-SECRET-987654"))
    }

    @Test
    fun `discord check only calls the probe when enabled and maps statuses`() {
        var calls = 0
        fun discord(env: Map<String, String>, status: Int): Pair<Int, String> =
            run(DoctorChecks.standard(env) { calls++; status }.filter { it.name == "discord-token" })

        assertTrue(discord(mapOf("VORELIS_TOKEN" to "t-12345"), 200).second.contains("[SKIP]"))
        assertEquals(0, calls)
        val enabled = mapOf("VORELIS_TOKEN" to "t-12345", "VORELIS_CHECK_DISCORD" to "1")
        assertTrue(discord(enabled, 200).second.contains("[OK]"))
        assertEquals(1, discord(enabled, 401).first)
        assertTrue(discord(enabled, 503).second.contains("[WARN]"))
        assertEquals(3, calls)
    }
}
