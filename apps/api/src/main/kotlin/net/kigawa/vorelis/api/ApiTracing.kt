package net.kigawa.vorelis.api

import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.request.httpMethod
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.util.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.ktor.server.application.ApplicationCall

private val spanKey = AttributeKey<Span>("vorelis.span")
private val excludedPaths = setOf("/healthz", "/metrics")

internal class TracingPluginConfig {
    var tracer: Tracer? = null
}

/**
 * One server span per request, named "HTTP <method> <route template>". Only the route template is recorded
 * (never the raw path or query) so span names and attributes stay low-cardinality and free of IDs.
 */
internal val ApiTracing = createApplicationPlugin("ApiTracing", ::TracingPluginConfig) {
    val tracer = pluginConfig.tracer ?: return@createApplicationPlugin
    onCall { call ->
        if (call.request.local.uri.substringBefore('?') in excludedPaths) return@onCall
        val method = call.request.httpMethod.value
        // The route is only known after routing; the span is renamed when the response is sent.
        val span = tracer.spanBuilder("HTTP $method").setSpanKind(SpanKind.SERVER)
            .setAttribute("http.method", method).startSpan()
        call.attributes.put(spanKey, span)
    }
    on(ResponseSent) { call ->
        val span = call.attributes.getOrNull(spanKey) ?: return@on
        val method = call.request.httpMethod.value
        val status = call.response.status()?.value
        val route = routeTemplate(call)
        if (route != null) {
            span.updateName("HTTP $method $route")
            span.setAttribute("http.route", route)
        }
        if (status != null) {
            span.setAttribute("http.status_code", status.toLong())
            if (status >= 500) span.setStatus(StatusCode.ERROR)
        }
        span.end()
    }
}

/** Trace id of the request, for correlating log lines; null when tracing is off or the request is excluded. */
internal fun ApplicationCall.traceId(): String? =
    attributes.getOrNull(spanKey)?.spanContext?.takeIf { it.isValid }?.traceId

private fun routeTemplate(call: ApplicationCall): String? {
    val node: RoutingNode = (call as? RoutingPipelineCall)?.route ?: return null
    // Selectors that carry only the HTTP method are not part of the path.
    return node.toString().replace(Regex("/\\(method:[A-Z]+\\)"), "").ifEmpty { "/" }
}
