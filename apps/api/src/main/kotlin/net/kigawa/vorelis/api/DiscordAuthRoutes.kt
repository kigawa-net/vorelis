package net.kigawa.vorelis.api

import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.DiscordOAuthClient
import net.kigawa.vorelis.auth.SessionTokens
import java.net.URI

internal class WebConfig(val origin: String, val secureCookies: Boolean) {
    val callbackUri = "$origin/api/v1/auth/discord/callback"
}

internal fun Route.discordAuthRoutes(
    web: WebConfig,
    authorization: DiscordAuthorization,
    tokens: SessionTokens,
    oauth: DiscordOAuthClient,
    reads: RecordingReads,
    cookies: AuthCookies,
    audit: SafeAuditSink,
) {
    get("/auth/discord/login") {
        val redirect = safeRedirect(call.request.queryParameters["redirect"] ?: "/")
        val request = authorization.start(redirect)
        cookies.writeVerifier(call, request.verifier, authorization.lifetime.seconds.toInt())
        call.respondRedirect(request.url)
    }
    get("/auth/discord/callback") {
        val verifier = cookies.readVerifier(call) ?: throw badRequest()
        val state = call.request.queryParameters["state"] ?: throw badRequest()
        val redirect = authorization.verify(state, verifier) ?: throw badRequest()
        cookies.writeVerifier(call, "", 0)
        val code = call.request.queryParameters["code"]?.takeIf(String::isNotBlank) ?: throw badRequest()
        val (userId, discordGuilds) = try {
            val accessToken = oauth.exchange(code, web.callbackUri, verifier).accessToken
            val user = oauth.currentUser(accessToken)
            val guilds = oauth.userGuilds(accessToken)
            check(user.id.toULongOrNull() != null)
            user.id to guilds.associate { it.id.toULong() to it.canManage }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // 例外の種類とメッセージだけを残す（トークン・コードは含まれない）。
            call.application.environment.log.warn(
                "Discord authorization failed ({}): {}", failure.javaClass.simpleName, failure.message,
            )
            throw ApiFailure(HttpStatusCode.BadGateway, "discord_oauth_failed", "Discord authorization failed")
        }
        val discordIds = discordGuilds.keys.filter { it != 0uL }.mapTo(mutableSetOf()) { it.toString() }
        val manageDiscordIds = discordGuilds.filterValues { it }.keys.filter { it != 0uL }.mapTo(mutableSetOf()) { it.toString() }
        // Log the count of guilds already known to the bot; membership is resolved per request instead of
        // being frozen here, so guilds joined later still appear without a new login.
        val known = withContext(Dispatchers.IO) { reads.guildsByDiscordIds(discordGuilds.keys).size }
        audit.record(null, userId.toULongOrNull(), AuditActions.LOGIN, buildJsonObject { put("guildCount", known) })
        cookies.writeSession(
            call,
            tokens.issue(userId, discordGuildIds = discordIds, manageDiscordGuildIds = manageDiscordIds),
            tokens.lifetime.seconds.toInt(),
        )
        call.respondRedirect(web.origin + redirect)
    }
    post("/auth/logout") {
        requireSameOrigin(call, web)
        cookies.writeSession(call, "", 0)
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun safeRedirect(value: String): String {
    if (value.length > 1024 || value.any { it == '\\' || it.isISOControl() }) throw badRequest()
    val uri = try {
        URI(value)
    } catch (_: IllegalArgumentException) {
        throw badRequest()
    } catch (_: java.net.URISyntaxException) {
        throw badRequest()
    }
    val path = uri.path ?: throw badRequest()
    if (uri.isAbsolute || uri.rawAuthority != null || !path.startsWith('/') || path.startsWith("//") ||
        path.any { it == '\\' || it.isISOControl() }) throw badRequest()
    return uri.toASCIIString()
}

internal class AuthCookies(private val secure: Boolean) {
    private val prefix = if (secure) "__Host-" else ""
    private val sessionNames = List(4) { index -> prefix + if (index == 0) "vorelis_session" else "vorelis_session_$index" }
    private val verifierName = prefix + "vorelis_oauth_verifier"

    fun readVerifier(call: ApplicationCall): String? = call.request.cookies[verifierName, CookieEncoding.RAW]

    fun writeVerifier(call: ApplicationCall, verifier: String, maxAge: Int) {
        write(call, verifierName, verifier, maxAge)
    }

    fun readSession(call: ApplicationCall): String? {
        if (call.request.cookies[sessionNames.first(), CookieEncoding.RAW].isNullOrEmpty()) return null
        return sessionNames.joinToString("") { call.request.cookies[it, CookieEncoding.RAW].orEmpty() }
    }

    fun writeSession(call: ApplicationCall, token: String, maxAge: Int) {
        val chunks = token.chunked(3_800)
        check(chunks.size <= sessionNames.size) { "Session exceeds cookie capacity" }
        sessionNames.forEachIndexed { index, name ->
            val chunk = chunks.getOrNull(index)
            if (chunk != null) {
                write(call, name, chunk, maxAge)
            } else if (index == 0 || call.request.cookies[name, CookieEncoding.RAW] != null) {
                write(call, name, "", 0)
            }
        }
    }

    private fun write(call: ApplicationCall, name: String, value: String, maxAge: Int) {
        call.response.cookies.append(
            Cookie(
                name, value, encoding = CookieEncoding.RAW, maxAge = maxAge, path = "/",
                secure = secure, httpOnly = true, extensions = mapOf("SameSite" to "Lax"),
            ),
        )
    }
}
