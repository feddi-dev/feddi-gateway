package dev.feddi.federation.app;

import dev.feddi.federation.engine.executor.RawString;
import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphRequest.Kind;
import dev.feddi.federation.extension.SubgraphResponse;
import dev.feddi.federation.extension.SubgraphSettings;
import graphql.ExecutionResult;
import graphql.language.OperationDefinition;
import graphql.parser.Parser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ParameterizedClass
@ValueSource(strings = {"direct", "reactor"})
class SubgraphExchangeFilterTest {
    private static final OperationDefinition QUERY = Parser.parse("{ hello }")
        .getDefinitionsOfType(OperationDefinition.class).getFirst();
    private static final String RESULT = "{\"data\":{\"hello\":\"world\"}}";
    private final List<io.netty.handler.codec.http.HttpHeaders> wireHeaders = new CopyOnWriteArrayList<>();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private DisposableServer server;
    private DefaultSubgraphClient client;

    @Parameter
    String transport;

    @BeforeEach
    void start() {
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
            request.receive().aggregate().asString().flatMap(body -> {
                var headers = request.requestHeaders();
                wireHeaders.add(headers.copy());
                calls.add(headers.get("host") + " " + headers.get("authorization") + " " + body);
                return response.status(503).addHeader("X-Test", "one").addHeader("X-Test", "two")
                    .sendString(Mono.just(RESULT)).then();
            })).bindNow();
    }

    @AfterEach
    void stop() {
        if (client != null) {
            client.closePools();
        }
        server.disposeNow();
        registry.close();
    }

    private DefaultSubgraphClient create(int limit, SubgraphExchangeFilter filter) {
        var factory = new DefaultSubgraphClientFactory((headers, name, context) ->
            headers.setBearerAuth("customized"), null, registry, List.of(filter));
        client = (DefaultSubgraphClient) factory.create("products", new SubgraphSettings(Map.of(
            "url", "http://127.0.0.1:" + server.port() + "/graphql", "transport", transport,
            "maxResponseBytes", limit)));
        return client;
    }

    private Mono<ExecutionResult> execute(SubgraphExchangeFilter filter) {
        return create(1024, filter).execute(QUERY, Map.of(), FeddiGatewayRequestContext.empty());
    }

    @Test
    void asyncFilterSeesCustomizedHeadersAndNonSuccessResponsePerSubscription() {
        var result = execute((request, chain) -> Mono.deferContextual(context -> {
            assertThat(request.kind()).isEqualTo(Kind.SINGLE);
            assertThat(request.subgraphName()).isEqualTo("products");
            assertThat(request.uri().getPort()).isEqualTo(server.port());
            assertThat(request.headers().getFirst("authorization")).isEqualTo("Bearer customized");
            assertThat(request.toString()).doesNotContain("customized", "hello");
            assertThat(new String(request.body(), UTF_8)).contains("hello");
            request.body()[0] = 0;
            assertThat(request.body()[0]).isEqualTo((byte) '{');
            request.headers().remove("authorization");
            request.headers().set("Host", "other.example");
            request.headers().setContentLength(1);
            String body = context.get("replacement");
            return chain.exchange(request.withBody(body.getBytes(UTF_8))).publishOn(Schedulers.parallel())
                .map(response -> {
                    assertThat(response.status()).isEqualTo(503);
                    assertThat(response.ok()).isFalse();
                    assertThat(response.headers().get("x-test")).containsExactly("one", "two");
                    assertThat(response.toString()).doesNotContain("world", "one");
                    return new SubgraphResponse(200, response.headers(), response.body());
                });
        }));
        for (String value : List.of("first", "second")) {
            var response = result.contextWrite(ctx -> ctx.put("replacement", value)).block();
            assertThat(RawString.decodeAll(response.getData())).isEqualTo(Map.of("hello", "world"));
        }
        String prefix = "127.0.0.1:" + server.port() + " null ";
        assertThat(calls).containsExactly(prefix + "first", prefix + "second");
    }

    @Test
    void headerOnlyForwardingKeepsPayloadPrivateAndHeadersUsableAfterRelease() {
        var received = new CopyOnWriteArrayList<HttpHeaders>();
        var result = execute((request, chain) -> {
            request.body()[0] = 0;
            return chain.exchange(request).map(response -> {
                received.add(response.headers());
                return new SubgraphResponse(200, response.headers(), response.body());
            });
        });
        result.block();
        result.block();
        assertThat(calls).hasSize(2).allSatisfy(body -> assertThat(body).contains("customized {"));
        received.getFirst().remove("X-Test");
        assertThat(received.getLast().get("X-Test")).containsExactly("one", "two");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void originalAndReplacementHeadersKeepApplicationValuesAndRejectFraming(boolean replace) {
        var result = execute((r, chain) -> {
            var request = replace
                ? new SubgraphRequest(r.subgraphName(), r.uri(), r.kind(), r.context(), new HttpHeaders(), r.body())
                : r;
            var headers = request.headers();
            headers.set("User-Agent", "gateway-test");
            headers.add("X-Multi", "first");
            headers.add("X-Multi", "second");
            headers.set("Host", "other.example");
            headers.set("Connection", "close");
            headers.set("TE", "trailers");
            headers.set("Upgrade", "websocket");
            headers.set("Transfer-Encoding", "chunked");
            headers.set("Keep-Alive", "timeout=1");
            headers.set("Proxy-Connection", "close");
            return chain.exchange(request).map(response -> new SubgraphResponse(200, response.headers(), response.body()));
        });
        result.block();
        var headers = wireHeaders.getFirst();
        assertThat(headers.getAll("User-Agent")).containsExactly("gateway-test");
        assertThat(headers.getAll("X-Multi")).containsExactly("first", "second");
        assertThat(headers.getAll("Host")).containsExactly("127.0.0.1:" + server.port());
        assertThat(headers.get("Connection")).isNotEqualTo("close");
        assertThat(headers.names()).noneMatch(name -> List.of("te", "upgrade", "transfer-encoding", "keep-alive",
            "proxy-connection").contains(name.toLowerCase(java.util.Locale.ROOT)));
    }

    @Test
    void rejectsReplayOnResubscription() {
        var result = execute((request, chain) -> {
            var exchange = chain.exchange(request);
            return exchange.then(exchange);
        });
        assertThatThrownBy(result::block).hasMessageContaining("already used");
        assertThat(calls).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"uri", "name", "kind", "context"})
    void rejectsMetadataChanges(String field) {
        var result = execute((r, chain) -> chain.exchange(new SubgraphRequest(
            field.equals("name") ? "other" : r.subgraphName(),
            field.equals("uri") ? URI.create("http://other.example") : r.uri(),
            field.equals("kind") ? Kind.PROBE : r.kind(),
            field.equals("context") ? FeddiGatewayRequestContext.empty() : r.context(), r.headers(), r.body())));
        assertThatThrownBy(result::block).hasMessageContaining("Only request headers");
        assertThat(calls).isEmpty();
    }

    @Test
    void emptyFilterFailsClosed() {
        assertThatThrownBy(() -> execute((r, chain) -> Mono.empty()).block()).hasMessageContaining("no response");
        assertThat(calls).isEmpty();
    }

    @Test
    void synchronousFailureIsReactive() {
        var result = execute((r, chain) -> { throw new IllegalArgumentException("denied"); });
        assertThatThrownBy(result::block).hasMessage("denied");
        assertThat(calls).isEmpty();
    }

    @Test
    void cancellationStopsAsyncWorkBeforeSending() {
        var cancelled = new AtomicBoolean();
        var result = execute((request, chain) -> Mono.never().doOnCancel(() -> cancelled.set(true))
            .then(chain.exchange(request)));
        result.subscribe().dispose();
        assertThat(cancelled).isTrue();
        assertThat(calls).isEmpty();
    }

    @Test
    void syntheticResponseIsLimited() {
        var result = execute((r, chain) -> Mono.just(new SubgraphResponse(200, HttpHeaders.EMPTY, new byte[1025])));
        assertThatThrownBy(result::block).isInstanceOf(DefaultSubgraphClient.SubgraphResponseTooLargeException.class);
        assertThat(calls).isEmpty();
    }

    @Test
    void limitsWireResponseBeforeFiltering() {
        var seen = new AtomicBoolean();
        var result = create(5, (r, chain) -> chain.exchange(r).doOnNext(response -> seen.set(true)))
            .execute(QUERY, Map.of(), FeddiGatewayRequestContext.empty());
        assertThatThrownBy(result::block).isInstanceOf(DefaultSubgraphClient.SubgraphResponseTooLargeException.class);
        assertThat(seen).isFalse();
        assertThat(calls).hasSize(1);
    }

    @Test
    void canShortCircuitBatchesAndProbesBeforeDecoding() {
        var kinds = new CopyOnWriteArrayList<Kind>();
        var subgraph = create(1024, (r, chain) -> {
            kinds.add(r.kind());
            var body = ("[" + RESULT + "," + RESULT + "]").getBytes(UTF_8);
            return Mono.just(new SubgraphResponse(200, HttpHeaders.EMPTY, body));
        });
        assertThat(subgraph.supportsVariableBatching().block()).isTrue();
        assertThat(subgraph.executeBatch(QUERY, List.of(Map.of(), Map.of()), FeddiGatewayRequestContext.empty())
            .block()).hasSize(2);
        assertThat(kinds).containsExactly(Kind.PROBE, Kind.VARIABLE_BATCH);
        assertThat(calls).isEmpty();
    }
}
