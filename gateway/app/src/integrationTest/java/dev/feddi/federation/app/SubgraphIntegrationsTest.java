package dev.feddi.federation.app;

import dev.feddi.federation.extension.SubgraphExchangeFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.awaitility.Awaitility.await;

class SubgraphIntegrationsTest extends HeaderForwardingIntegrationTest {
    static final GenericContainer<?> COLLECTOR = new GenericContainer<>(
        "otel/opentelemetry-collector:0.128.0@sha256:580cc87f5ea6c9e3969c37f3c5394b7a8385abb8189df0ddc63b9575a00f52fc")
        .withExposedPorts(4318)
        .withCopyToContainer(Transferable.of("""
            receivers:
              otlp:
                protocols:
                  http:
                    endpoint: 0.0.0.0:4318
            exporters:
              debug:
                verbosity: detailed
            service:
              pipelines:
                traces:
                  receivers: [otlp]
                  exporters: [debug]
            """), "/collector.yaml")
        .withCommand("--config=/collector.yaml");

    @AfterAll
    void stopCollector() {
        COLLECTOR.stop();
    }

    @DynamicPropertySource
    static void integrations(DynamicPropertyRegistry registry) {
        COLLECTOR.start();
        registry.add("management.opentelemetry.tracing.export.otlp.endpoint",
            () -> "http://" + COLLECTOR.getHost() + ":" + COLLECTOR.getMappedPort(4318) + "/v1/traces");
        registry.add("management.opentelemetry.tracing.export.schedule-delay", () -> "100ms");
        registry.add("management.tracing.sampling.probability", () -> "1.0");
        registry.add("feddi.gateway.subgraph.observation.enabled", () -> "true");
        registry.add("feddi.gateway.subgraph.circuit-breaker.enabled", () -> "true");
        registry.add("feddi.gateway.subgraph.oauth2.enabled", () -> "true");
        String client = "feddi.gateway.subgraph.oauth2.clients.unmapped.";
        registry.add(client + "endpoint", () -> "https://unused.test/graphql");
        registry.add(client + "token-uri", () -> "https://unused.test/token");
        registry.add(client + "client-id", () -> "unused");
        registry.add(client + "client-secret", () -> "unused");
    }

    @Override
    String transport() {
        return "direct";
    }

    @Test
    void exportsThePropagatedClientSpan(@Autowired Map<String, SubgraphExchangeFilter> filters) {
        assertThat(filters).containsKeys("subgraphObservationFilter", "subgraphOAuth2", "subgraphCircuitBreaker");
        String traceId = UUID.randomUUID().toString().replace("-", "");
        subgraphServer.resetStubs();
        subgraphServer.stubFor("{ hello }", Map.of(), Map.of("data", Map.of("hello", "world")), null, null);
        var response = gatewayClient.post().uri("/graphql").contentType(MediaType.APPLICATION_JSON)
            .header("traceparent", "00-" + traceId + "-1111111111111111-01")
            .bodyValue(Map.of("query", "{ hello }")).retrieve().bodyToMono(Map.class).block(Duration.ofSeconds(15));
        assertEquals(Map.of("data", Map.of("hello", "world")), response);
        var propagated = subgraphServer.getRecordedRequests().getFirst().headers().get("traceparent");
        assertThat(propagated).matches("00-" + traceId + "-[0-9a-f]{16}-01");
        String spanId = propagated.split("-")[2];
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
            assertThat(COLLECTOR.getLogs()).containsPattern(
                "Trace ID +: " + traceId + "\\s+Parent ID +: [0-9a-f]{16}\\s+ID +: " + spanId
                    + "\\s+Name +: POST test\\s+Kind +: Client"));
    }
}
