package dev.feddi.federation.app;

import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphResponse;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.handler.PropagatingSenderTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubgraphObservationFilterTest {
    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final SdkTracerProvider provider = SdkTracerProvider.builder()
        .addSpanProcessor(SimpleSpanProcessor.create(spans)).build();
    private final ObservationRegistry registry = ObservationRegistry.create();
    private final SubgraphRequest request = new SubgraphRequest("products", URI.create("https://example.test"),
        SubgraphRequest.Kind.SINGLE, FeddiGatewayRequestContext.empty(), new HttpHeaders(), new byte[0]);
    private final SubgraphObservationFilter filter = new SubgraphObservationFilter(registry);

    SubgraphObservationFilterTest() {
        var sdk = provider.get("test");
        var tracer = new OtelTracer(sdk, new OtelCurrentTraceContext(), event -> { });
        var propagator = new OtelPropagator(ContextPropagators.create(W3CTraceContextPropagator.getInstance()), sdk);
        registry.observationConfig().observationHandler(
            new io.micrometer.observation.ObservationHandler.FirstMatchingCompositeObservationHandler(
                new PropagatingSenderTracingObservationHandler<>(tracer, propagator),
                new DefaultTracingObservationHandler(tracer)));
    }

    @AfterEach
    void close() {
        provider.close();
    }

    @Test
    void optInOnly() {
        var runner = new ApplicationContextRunner().withBean(ObservationRegistry.class, () -> registry)
            .withUserConfiguration(SubgraphObservationFilter.class);
        runner.run(context -> assertThat(context).doesNotHaveBean(SubgraphObservationFilter.class));
        runner.withPropertyValues("feddi.gateway.subgraph.observation.enabled=true")
            .run(context -> assertThat(context).hasSingleBean(SubgraphObservationFilter.class));
    }

    @Test
    void propagatesChildOfReactiveParent() {
        var parent = Observation.start("incoming", registry);
        request.headers().set("traceparent", "previous");
        filter.filter(request, r -> Mono.deferContextual(ctx -> {
            assertThat(ctx.<Observation>get(ObservationThreadLocalAccessor.KEY)).isNotSameAs(parent);
            return Mono.just(new SubgraphResponse(200, HttpHeaders.EMPTY, new byte[0]));
        })).contextWrite(ctx -> ctx.put(ObservationThreadLocalAccessor.KEY, parent)).block();
        parent.stop();
        var finished = spans.getFinishedSpanItems();
        assertThat(finished).hasSize(2);
        var child = finished.getFirst();
        assertThat(child.getKind()).isEqualTo(SpanKind.CLIENT);
        assertThat(child.getParentSpanId()).isEqualTo(finished.getLast().getSpanId());
        assertThat(request.headers().get("traceparent"))
            .containsExactly("00-" + child.getTraceId() + "-" + child.getSpanId() + "-" + child.getSpanContext().getTraceFlags().asHex());
    }

    @Test
    void endsOnFailureAndCancellation() {
        assertThatThrownBy(() -> filter.filter(request, r -> { throw new IllegalStateException("failed"); }).block())
            .hasMessage("failed");
        filter.filter(request, r -> Mono.never()).subscribe().dispose();
        assertThat(spans.getFinishedSpanItems()).hasSize(2);
    }
}
