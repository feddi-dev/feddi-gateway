package dev.feddi.federation.app;

import dev.feddi.federation.engine.executor.SubgraphTimeoutException;
import dev.feddi.federation.extension.SubgraphResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.HttpHeaderNames;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.HttpResources;
import reactor.netty.http.server.HttpServer;
import reactor.netty.tcp.TcpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DirectSubgraphTransportTest {
    private final EventLoop loop = HttpResources.get().onServer(true).next();
    private DisposableServer server;
    private DirectSubgraphTransport transport;
    private final DirectTransportMetrics metrics = new DirectTransportMetrics(
        new SimpleMeterRegistry(), "test");

    @AfterEach
    void stop() {
        transport.close();
        server.disposeNow();
    }

    private DirectSubgraphTransport client(int limit) {
        transport = new DirectSubgraphTransport(loop, new InetSocketAddress("127.0.0.1", server.port()),
            "127.0.0.1:" + server.port(), "/graphql?arg=a%20b",
            new DirectSubgraphTransport.Settings(1, 1000, 3000, 1, 1000, metrics), limit, "test", false);
        return transport;
    }

    private Mono<SubgraphResponse> call(DirectSubgraphTransport client) {
        return client.post(new byte[] {'{', '}'}, headers -> headers.set("X-Client", "test"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsOversizedResponsesAndReleasesTheConnectionSlot(boolean chunked) {
        var count = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
            request.receive().then(response.sendString(count.incrementAndGet() == 1
                ? chunked ? Flux.just("abc", "def") : Mono.just("abcdef")
                : Mono.just("done")).then())).bindNow();
        var client = client(4);
        assertThatThrownBy(() -> call(client).block(Duration.ofSeconds(5)))
            .isInstanceOf(DefaultSubgraphClient.SubgraphResponseTooLargeException.class);
        assertThat(call(client).block(Duration.ofSeconds(5)).body()).hasSize(4);
    }

    @Test
    void cancellationRemovesQueuedWorkBeforeItCanReachTheServer() {
        var arrived = Sinks.<Void>empty();
        var release = Sinks.<Void>empty();
        var count = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            if (count.incrementAndGet() == 1) {
                arrived.tryEmitEmpty();
                return request.receive().then(release.asMono()).then(response.sendString(Mono.just("one")).then());
            }
            return request.receive().then(response.sendString(Mono.just("next")).then());
        }).bindNow();
        var client = client(100);
        var first = call(client).toFuture();
        arrived.asMono().block(Duration.ofSeconds(5));
        for (int i = 0; i < 100; i++) {
            var queued = call(client).toFuture();
            queued.cancel(false);
        }
        var next = call(client).toFuture();
        release.tryEmitEmpty();
        assertThat(first).succeedsWithin(Duration.ofSeconds(5));
        assertThat(next).succeedsWithin(Duration.ofSeconds(5));
        assertThat(count).hasValue(2);
    }

    @Test
    void cancellationDiscardsAnInFlightConnectionAndTheNextCallSucceeds() {
        var arrived = Sinks.empty();
        var count = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            if (count.incrementAndGet() == 1) {
                arrived.tryEmitEmpty();
                return request.receive().then(Mono.never());
            }
            return request.receive().then(response.sendString(Mono.just(
                request.uri() + ":" + request.requestHeaders().get("X-Client"))).then());
        }).bindNow();
        var client = client(100);
        var subscription = call(client).subscribe();
        arrived.asMono().block(Duration.ofSeconds(5));
        subscription.dispose();
        var response = call(client).block(Duration.ofSeconds(5));
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("/graphql?arg=a%20b:test");
    }

    @Test
    void rejectsOverflowExpiresWaitersAndReleasesCapacity() {
        var arrived = Sinks.empty();
        var count = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            if (count.incrementAndGet() == 1) {
                arrived.tryEmitEmpty();
                return request.receive().then(Mono.never());
            }
            return request.receive().then(response.sendString(Mono.just("ok")).then());
        }).bindNow();
        var client = client(100);
        var first = call(client).toFuture();
        arrived.asMono().block(Duration.ofSeconds(5));
        var waiting = call(client).toFuture();
        assertThatThrownBy(() -> call(client).block(Duration.ofSeconds(5)))
            .isInstanceOf(RejectedExecutionException.class);
        assertThat(waiting).failsWithin(Duration.ofSeconds(5)).withThrowableOfType(ExecutionException.class)
            .withCauseInstanceOf(SubgraphTimeoutException.class).withMessageContaining("1000ms");
        assertThat(metrics.pending.sum()).isZero();
        assertThat(metrics.rejected.count()).isEqualTo(1);
        assertThat(metrics.expired.count()).isEqualTo(1);
        assertThat(metrics.timeouts.count()).isEqualTo(1);
        first.cancel(false);
        assertThat(call(client).block(Duration.ofSeconds(5)).status()).isEqualTo(200);
        assertThat(count).hasValue(2);
        assertThat(metrics.active.sum()).isZero();
    }

    @Test
    void closeFailsWaitingAndActiveCalls() {
        var arrived = Sinks.empty();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            arrived.tryEmitEmpty();
            return request.receive().then(Mono.never());
        }).bindNow();
        var client = client(100);
        var active = call(client).toFuture();
        arrived.asMono().block(Duration.ofSeconds(5));
        var pending = call(client).toFuture();
        client.close();
        assertThat(active).failsWithin(Duration.ofSeconds(5));
        assertThat(pending).failsWithin(Duration.ofSeconds(5));
        assertThat(metrics.pending.sum()).isZero();
        assertThat(metrics.active.sum()).isZero();
        assertThatThrownBy(() -> call(client).block(Duration.ofSeconds(5))).hasMessageContaining("closed");
    }

    @Test
    void aThrowingCustomizerDoesNotLeakTheSlotOrSendAnything() {
        var count = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            count.incrementAndGet();
            return request.receive().then(response.sendString(Mono.just("ok")).then());
        }).bindNow();
        var client = client(100);
        assertThatThrownBy(() -> client.post(new byte[0], headers -> {
            throw new IllegalArgumentException("customizer");
        }).block(Duration.ofSeconds(5))).hasMessage("customizer");
        assertThat(call(client).block(Duration.ofSeconds(5)).status()).isEqualTo(200);
        assertThat(count).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void recordsOverloadWithoutRetryingThePost(int status) {
        var count = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            count.incrementAndGet();
            return request.receive().then(response.status(status).sendString(Mono.just("busy")).then());
        }).bindNow();
        var result = call(client(100)).block(Duration.ofSeconds(5));
        assertThat(result.status()).isEqualTo(status);
        assertThat(result.body()).asString(StandardCharsets.UTF_8).isEqualTo("busy");
        assertThat(count).hasValue(1);
        assertThat((status == 429 ? metrics.rateLimited : metrics.unavailable).count()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n{}", "invalid\r\n\r\n",
        "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n"})
    void neverReplaysAPostAfterABrokenResponse(String wire) {
        var count = new AtomicInteger();
        server = TcpServer.create().host("127.0.0.1").port(0)
            .handle((in, out) -> in.receive().next().flatMap(ignored -> {
                count.incrementAndGet();
                return out.sendString(Mono.just(wire)).then();
            })).bindNow();
        var client = client(100);
        assertThatThrownBy(() -> client.post("mutation { save }".getBytes(StandardCharsets.UTF_8),
            headers -> { }).block(Duration.ofSeconds(5))).hasMessageNotContaining("Timeout on blocking read");
        assertThat(count).hasValue(1);
        assertThat(metrics.active.sum()).isZero();
    }

    @Test
    void ignoresInformationalResponsesAndDecodesChunkedTrailers() {
        String wire = "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n"
            + "Connection: close\r\n\r\n2\r\nok\r\n0\r\nX-End: yes\r\n\r\n";
        server = TcpServer.create().host("127.0.0.1").port(0)
            .handle((in, out) -> in.receive().next().then(out.sendString(Mono.just(wire)).then())).bindNow();
        var result = call(client(100)).block(Duration.ofSeconds(5));
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.body()).asString(StandardCharsets.UTF_8).isEqualTo("ok");
    }

    @Test
    void customizerCannotOverrideWireFramingAndPooledResponsesKeepTheirOwnBytes() {
        var connections = ConcurrentHashMap.<String>newKeySet();
        server = HttpServer.create().host("127.0.0.1").port(0)
            .doOnConnection(connection -> connections.add(connection.channel().id().asLongText()))
            .handle((request, response) -> {
                var headers = request.requestHeaders();
                String prefix = headers.get(HttpHeaderNames.CONTENT_LENGTH) + "/"
                    + headers.contains(HttpHeaderNames.TRANSFER_ENCODING) + "/"
                    + headers.get(HttpHeaderNames.AUTHORIZATION) + "/";
                return response.sendString(request.receive().aggregate().asString().map(body -> prefix + body));
            }).bindNow();
        var client = client(100);
        var first = client.post("first".getBytes(StandardCharsets.UTF_8), headers -> {
            headers.set(HttpHeaderNames.CONTENT_LENGTH, 1);
            headers.set(HttpHeaderNames.TRANSFER_ENCODING, "chunked");
            headers.set(HttpHeaderNames.AUTHORIZATION, "Bearer first");
        }).block(Duration.ofSeconds(5));
        var second = call(client).block(Duration.ofSeconds(5));
        assertThat(connections).hasSize(1);
        assertThat(first.body()).asString(StandardCharsets.UTF_8).isEqualTo("5/false/Bearer first/first");
        assertThat(second.body()).asString(StandardCharsets.UTF_8).isEqualTo("2/false/null/{}");
    }

    @Test
    void idleChannelIsEvictedAndTheNextRequestOpensAFreshConnection() {
        var disconnected = Sinks.empty();
        var connections = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0)
            .doOnConnection(connection -> {
                connections.incrementAndGet();
                connection.onDispose(() -> disconnected.tryEmitEmpty());
            })
            .handle((request, response) -> request.receive().then(response.sendString(Mono.just("ok")).then()))
            .bindNow();
        var client = client(100);
        assertThat(call(client).block(Duration.ofSeconds(5)).status()).isEqualTo(200);
        disconnected.asMono().block(Duration.ofSeconds(5));
        assertThat(call(client).block(Duration.ofSeconds(5)).status()).isEqualTo(200);
        assertThat(connections).hasValue(2);
    }
}
