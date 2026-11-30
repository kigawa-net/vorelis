package net.kigawa.vorelis.observability

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import io.opentelemetry.sdk.trace.samplers.Sampler
import java.util.concurrent.TimeUnit

/** Settings read from VORELIS_OTEL_ENDPOINT / VORELIS_OTEL_SAMPLE_RATIO / VORELIS_ENV. */
class TracingConfig(val endpoint: String?, val sampleRatio: Double, val environment: String?) {
    init {
        require(sampleRatio in 0.0..1.0) { "Invalid VORELIS_OTEL_SAMPLE_RATIO" }
    }

    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): TracingConfig {
            val ratio = env["VORELIS_OTEL_SAMPLE_RATIO"]?.takeIf { it.isNotBlank() }?.let {
                requireNotNull(it.toDoubleOrNull()?.takeIf { v -> v in 0.0..1.0 }) { "Invalid VORELIS_OTEL_SAMPLE_RATIO" }
            } ?: 1.0
            return TracingConfig(
                env["VORELIS_OTEL_ENDPOINT"]?.takeIf { it.isNotBlank() },
                ratio,
                env["VORELIS_ENV"]?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/**
 * Owns the OpenTelemetry instance of one process. Tracing is off (a no-op) unless an endpoint is configured.
 * Not registered globally: callers pass [tracer] explicitly.
 */
class Tracing private constructor(
    private val sdk: OpenTelemetrySdk?,
    val openTelemetry: OpenTelemetry,
    serviceName: String,
) : AutoCloseable {
    val enabled: Boolean get() = sdk != null
    val tracer: Tracer = openTelemetry.getTracer(serviceName)

    /** Flushes pending spans and stops exporting. */
    override fun close() {
        sdk?.sdkTracerProvider?.shutdown()?.join(5, TimeUnit.SECONDS)
    }

    companion object {
        private fun resource(serviceName: String, serviceVersion: String, environment: String?): Resource {
            val builder = Attributes.builder()
                .put("service.name", serviceName)
                .put("service.version", serviceVersion)
            environment?.let { builder.put("deployment.environment", it) }
            return Resource.getDefault().merge(Resource.create(builder.build()))
        }

        private fun build(
            serviceName: String,
            serviceVersion: String,
            config: TracingConfig,
            processor: (SdkTracerProviderBuilder) -> SdkTracerProviderBuilder,
        ): Tracing {
            val provider = processor(
                SdkTracerProvider.builder()
                    .setResource(resource(serviceName, serviceVersion, config.environment))
                    .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(config.sampleRatio))),
            ).build()
            val sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build()
            return Tracing(sdk, sdk, serviceName)
        }

        fun noop(serviceName: String = "vorelis"): Tracing = Tracing(null, OpenTelemetry.noop(), serviceName)

        /** OTLP http/protobuf when an endpoint is set (e.g. http://collector:4318), otherwise no-op. */
        fun create(serviceName: String, serviceVersion: String, config: TracingConfig): Tracing {
            val endpoint = config.endpoint ?: return noop(serviceName)
            val exporter = OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint.trimEnd('/') + "/v1/traces")
                .setTimeout(10, TimeUnit.SECONDS)
                .build()
            return build(serviceName, serviceVersion, config) { it.addSpanProcessor(BatchSpanProcessor.builder(exporter).build()) }
        }

        /** Apps without a packaged version file report VORELIS_VERSION, or "dev". */
        fun fromEnvironment(serviceName: String): Tracing =
            fromEnvironment(serviceName, System.getenv("VORELIS_VERSION")?.takeIf { it.isNotBlank() } ?: "dev")

        fun fromEnvironment(serviceName: String, serviceVersion: String, env: Map<String, String> = System.getenv()): Tracing =
            create(serviceName, serviceVersion, TracingConfig.fromEnvironment(env))

        /** Exports synchronously to [exporter]; for tests. */
        fun forExporter(
            exporter: SpanExporter,
            serviceName: String = "test",
            serviceVersion: String = "0",
            config: TracingConfig = TracingConfig(null, 1.0, null),
        ): Tracing = build(serviceName, serviceVersion, config) { it.addSpanProcessor(SimpleSpanProcessor.create(exporter)) }
    }
}
