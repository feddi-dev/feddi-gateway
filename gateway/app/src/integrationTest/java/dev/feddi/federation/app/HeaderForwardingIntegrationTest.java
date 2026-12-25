package dev.feddi.federation.app;

import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphRequestHeaderCustomizer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.reactivestreams.Publisher;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;

import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration test that verifies HTTP headers (Authorization, User-Agent)
 * are forwarded from the gateway to subgraph servers, and that an optional
 * SubgraphRequestHeaderCustomizer bean can add or override headers.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // See note on YamlIntegrationTest — pin the random port to 127.0.0.1.
    properties = {"server.address=127.0.0.1"}
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(HeaderForwardingIntegrationTest.TestConfig.class)
public class HeaderForwardingIntegrationTest {

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Order(2)
        SubgraphExchangeFilter innerFilter() {
            return rewrite("outer", "inner", "world", "inner");
        }

        @Bean
        @Order(1)
        SubgraphExchangeFilter outerFilter() {
            return rewrite("start", "outer", "inner", "done");
        }

        private SubgraphExchangeFilter rewrite(String expected, String next, String from, String to) {
            return (request, chain) -> {
                if (!expected.equals(request.headers().getFirst("X-Order"))) {
                    return chain.exchange(request);
                }
                request.headers().set("X-Order", next);
                return chain.exchange(request).map(response -> response.withBody(
                    new String(response.body(), StandardCharsets.UTF_8).replace(from, to).getBytes(StandardCharsets.UTF_8)));
            };
        }

        @Bean
        WebFilter responseFilter() {
            return (exchange, chain) -> {
                if (!exchange.getRequest().getHeaders().containsHeader("X-Test-Filter")) {
                    return chain.filter(exchange);
                }
                var request = exchange.getRequest().mutate().header("Authorization", "Bearer filtered").build();
                var response = new ServerHttpResponseDecorator(exchange.getResponse()) {
                    @Override
                    public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
                        return super.writeWith(DataBufferUtils.join(body).map(buffer -> {
                            try {
                                String json = buffer.toString(StandardCharsets.UTF_8);
                                byte[] bytes = json.replace("world", "filtered").getBytes(StandardCharsets.UTF_8);
                                getHeaders().setContentLength(bytes.length);
                                return bufferFactory().wrap(bytes);
                            } finally {
                                DataBufferUtils.release(buffer);
                            }
                        }));
                    }
                };
                response.beforeCommit(() -> {
                    response.setStatusCode(org.springframework.http.HttpStatus.ACCEPTED);
                    response.getHeaders().set("X-Filtered", "yes");
                    return Mono.empty();
                });
                return chain.filter(exchange.mutate().request(request).response(response).build());
            };
        }

        @Bean
        ConfigurableTestHeaderCustomizer testHeaderCustomizer() {
            return new ConfigurableTestHeaderCustomizer();
        }
    }

    static class ConfigurableTestHeaderCustomizer implements SubgraphRequestHeaderCustomizer {
        private volatile BiConsumer<HttpHeaders, FeddiGatewayRequestContext> behavior = (headers, context) -> { };

        void setBehavior(BiConsumer<HttpHeaders, FeddiGatewayRequestContext> behavior) {
            this.behavior = behavior;
        }

        @Override
        public void customize(HttpHeaders headers, String subgraphName, FeddiGatewayRequestContext context) {
            behavior.accept(headers, context);
        }
    }

    @LocalServerPort
    private int gatewayPort;

    @Autowired
    private AdminServer adminServer;

    @Autowired
    private ConfigurableTestHeaderCustomizer headerCustomizer;

    private WebClient gatewayClient;
    private GraphQLSubgraphServer subgraphServer;

    private static final String SUBGRAPH_SDL = """
        type Query {
            hello: String
        }
        """;

    String transport() {
        return "reactor";
    }

    @BeforeAll
    void setup() {
        gatewayClient = WebClient.builder()
            .baseUrl("http://localhost:" + gatewayPort)
            .build();

        // Start a subgraph server
        subgraphServer = new GraphQLSubgraphServer("test", SUBGRAPH_SDL);
        subgraphServer.start();

        // Upload schema to gateway
        Map<String, String> sdls = Map.of("test", SUBGRAPH_SDL);
        Map<String, String> urls = Map.of("test", subgraphServer.getUrl());
        byte[] zip = SchemaZipBuilder.createZip(sdls, urls, null, "transport: " + transport() + "\n");
        uploadSchemaToGateway(zip);
    }

    @AfterAll
    void teardown() {
        if (subgraphServer != null) {
            subgraphServer.stop();
        }
    }

    @BeforeEach
    void resetHeaderCustomizer() {
        // Test execution order isn't guaranteed, so without this a customizer behavior
        // set by one test could still be active when an unrelated test runs next.
        headerCustomizer.setBehavior((headers, context) -> { });
    }

    @Test
    void orderedFiltersWrapTheExchangeAfterHeaderCustomization() {
        headerCustomizer.setBehavior((headers, context) -> headers.set("X-Order", "start"));
        subgraphServer.resetStubs();
        subgraphServer.stubFor("{ hello }", Map.of(), Map.of("data", Map.of("hello", "world")), null, null);
        var response = gatewayClient.post().uri("/graphql").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("query", "{ hello }")).retrieve().bodyToMono(Map.class).block();
        assertEquals("inner", subgraphServer.getRecordedRequests().getFirst().headers().get("x-order"));
        assertEquals(Map.of("data", Map.of("hello", "done")), response);
    }

    @Test
    void webFilterCanChangeRequestHeadersAndRewriteResponseHeadersAndBody() {
        subgraphServer.resetStubs();
        subgraphServer.stubFor("{ hello }", Map.of(), Map.of("data", Map.of("hello", "world")), null, null);
        var response = gatewayClient.post().uri("/graphql").contentType(MediaType.APPLICATION_JSON)
            .header("X-Test-Filter", "yes").bodyValue(Map.of("query", "{ hello }"))
            .retrieve().toEntity(Map.class).block();
        assertNotNull(response);
        assertEquals("Bearer filtered", subgraphServer.getRecordedRequests().getFirst().headers().get("authorization"));
        assertEquals(202, response.getStatusCode().value());
        assertEquals("yes", response.getHeaders().getFirst("X-Filtered"));
        assertEquals(Map.of("data", Map.of("hello", "filtered")), response.getBody());
    }

    @Test
    void authorizationAndUserAgentHeadersAreForwardedToSubgraph() {
        // Configure stub
        subgraphServer.resetStubs();
        subgraphServer.stubFor(
            "{ hello }",
            Map.of(),
            Map.of("data", Map.of("hello", "world")),
            null,
            null
        );

        // Send request with Authorization and User-Agent headers
        @SuppressWarnings("unchecked")
        Map<String, Object> response = gatewayClient.post()
            .uri("/graphql")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Authorization", "Bearer test-token-123")
            .header("User-Agent", "TestClient/1.0")
            .bodyValue(Map.of("query", "{ hello }"))
            .exchangeToMono(r -> r.bodyToMono(Map.class))
            .block();

        // Verify the response
        assertNotNull(response);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.get("data");
        assertNotNull(data);
        assertEquals("world", data.get("hello"));

        // Verify headers were forwarded to the subgraph
        var requests = subgraphServer.getRecordedRequests();
        assertEquals(1, requests.size(), "Expected exactly one request to the subgraph");

        var recordedHeaders = requests.getFirst().headers();
        assertEquals("Bearer test-token-123", recordedHeaders.get("authorization"),
            "Authorization header should be forwarded to subgraph");
        assertEquals("TestClient/1.0", recordedHeaders.get("user-agent"),
            "User-Agent header should be forwarded to subgraph");
    }

    @Test
    void headersAreNotForwardedWhenNotPresent() {
        // Configure stub
        subgraphServer.resetStubs();
        subgraphServer.stubFor(
            "{ hello }",
            Map.of(),
            Map.of("data", Map.of("hello", "world")),
            null,
            null
        );

        // Send request without Authorization or custom User-Agent
        @SuppressWarnings("unchecked")
        Map<String, Object> response = gatewayClient.post()
            .uri("/graphql")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("query", "{ hello }"))
            .exchangeToMono(r -> r.bodyToMono(Map.class))
            .block();

        assertNotNull(response);

        var requests = subgraphServer.getRecordedRequests();
        assertEquals(1, requests.size());

        var recordedHeaders = requests.getFirst().headers();
        // Authorization should not be present since we didn't send it
        assertTrue(recordedHeaders.get("authorization") == null
            || recordedHeaders.get("authorization").isEmpty(),
            "Authorization header should not be present when not sent");
    }

    @Test
    void customizerAddsNewHeader() {
        // Arrange
        headerCustomizer.setBehavior((headers, context) -> headers.set("X-Custom-Header", "injected-by-customizer"));
        subgraphServer.resetStubs();
        subgraphServer.stubFor(
            "{ hello }",
            Map.of(),
            Map.of("data", Map.of("hello", "world")),
            null,
            null
        );

        // Act
        @SuppressWarnings("unchecked")
        Map<String, Object> response = gatewayClient.post()
            .uri("/graphql")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("query", "{ hello }"))
            .exchangeToMono(r -> r.bodyToMono(Map.class))
            .block();

        // Assert
        assertNotNull(response);

        var requests = subgraphServer.getRecordedRequests();
        assertEquals(1, requests.size());

        var recordedHeaders = requests.getFirst().headers();
        assertEquals("injected-by-customizer", recordedHeaders.get("x-custom-header"),
            "SubgraphRequestHeaderCustomizer should be able to add a new header");
    }

    @Test
    void customizerOverridesForwardedHeader() {
        // Arrange
        headerCustomizer.setBehavior((headers, context) -> headers.set("User-Agent", "Customized/2.0"));
        subgraphServer.resetStubs();
        subgraphServer.stubFor(
            "{ hello }",
            Map.of(),
            Map.of("data", Map.of("hello", "world")),
            null,
            null
        );

        // Act — the forwarded User-Agent below is whatever the customizer overrides it to.
        @SuppressWarnings("unchecked")
        Map<String, Object> response = gatewayClient.post()
            .uri("/graphql")
            .contentType(MediaType.APPLICATION_JSON)
            .header("User-Agent", "TestClient/1.0")
            .bodyValue(Map.of("query", "{ hello }"))
            .exchangeToMono(r -> r.bodyToMono(Map.class))
            .block();

        // Assert
        assertNotNull(response);

        var requests = subgraphServer.getRecordedRequests();
        assertEquals(1, requests.size());

        var recordedHeaders = requests.getFirst().headers();
        assertEquals("Customized/2.0", recordedHeaders.get("user-agent"),
            "SubgraphRequestHeaderCustomizer should be able to override an already-forwarded header");
    }

    private void uploadSchemaToGateway(byte[] zipBytes) {
        WebClient adminClient = WebClient.builder()
                .baseUrl("http://127.0.0.1:" + adminServer.getPort())
                .build();

        @SuppressWarnings("unchecked")
        Map<String, Object> uploadResponse = adminClient.post()
            .uri("/admin/upload")
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .bodyValue(zipBytes)
            .exchangeToMono(r -> {
                if (r.statusCode().isError()) {
                    return r.bodyToMono(String.class)
                        .map(body -> {
                            throw new RuntimeException("Upload failed: " + r.statusCode() + ": " + body);
                        });
                }
                return r.bodyToMono(Map.class);
            })
            .block();

        assertNotNull(uploadResponse);
        assertEquals(true, uploadResponse.get("success"), "Schema upload should succeed");
    }
}
