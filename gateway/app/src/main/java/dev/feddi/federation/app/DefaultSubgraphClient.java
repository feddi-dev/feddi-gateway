package dev.feddi.federation.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.feddi.federation.engine.IntrospectionFields;
import dev.feddi.federation.engine.executor.JsonTreeReader;
import dev.feddi.federation.engine.executor.OperationTexts;
import dev.feddi.federation.engine.executor.RawString;
import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.FeddiGatewaySettings;
import dev.feddi.federation.extension.SubgraphClient;
import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphRequest.Kind;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphRequestHeaderCustomizer;
import dev.feddi.federation.extension.SubgraphResponse;
import graphql.Directives;
import graphql.ExecutionResult;
import graphql.ExecutionResultImpl;
import graphql.language.OperationDefinition;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.ssl.SslContext;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.internal.ThreadExecutorMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.support.Netty4HeadersAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SynchronousSink;
import reactor.netty.ByteBufFlux;
import reactor.netty.http.HttpResources;
import reactor.netty.http.client.HttpClient;
import reactor.netty.transport.AddressUtils;
import reactor.util.context.Context;

import java.io.IOException;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Default SubgraphClient implementation: GraphQL over HTTP with Reactor Netty or direct HTTP/1.1, request bodies
 * written as JSON bytes and responses read from bytes.
 * Forwards Authorization, User-Agent and the W3C Trace Context headers from the gateway request context, then
 * gives an optional {@link SubgraphRequestHeaderCustomizer} bean a chance to add or
 * override headers.
 */
public class DefaultSubgraphClient implements SubgraphClient {

    private static final Logger log = LoggerFactory.getLogger(DefaultSubgraphClient.class);

    private static final String JSON_TYPE = "application/json";
    private static final String BATCH_ACCEPT = "application/jsonl, application/json";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] EMPTY = new byte[0];
    private static final String PROBE_VARIABLE = "probe";
    private static final String TRACEPARENT = "traceparent";
    private static final String TRACESTATE = "tracestate";
    /**
     * Caches the subscriber context at the end of a subgraph call. Reactor Netty reads the context several times per
     * request, and each read walks up the whole chain of the gateway's operators otherwise.
     */
    private static final Function<Context, Context> CACHE_CONTEXT = context -> context;

    private final DirectSubgraphTransport.@Nullable Settings direct;
    private final Map<EventLoop, DirectSubgraphTransport> transports = new ConcurrentHashMap<>();
    private @Nullable EventLoop fallbackLoop;
    private boolean closed;
    private final String authority;
    private final HttpClient httpClient;
    /** Clients with a connection pool of their own per event loop, or null to use {@link #httpClient} everywhere. */
    private final @Nullable Function<EventExecutor, HttpClient> loopClients;
    /** The clients of {@link #loopClients}, configured for this subgraph, by event loop. */
    private final Map<EventExecutor, HttpClient> configuredLoopClients = new ConcurrentHashMap<>();
    private final SocketAddress address;
    private final boolean secure;
    private final @Nullable SslContext sslContext;
    /** The path (and query) of the subgraph URL; the client is configured with its scheme, host and port. */
    private final String path;
    private final URI uri;
    private final @Nullable Exchange exchange;
    private final String subgraphName;
    private final @Nullable SubgraphRequestHeaderCustomizer headerCustomizer;
    /** The largest response body read, in bytes. */
    private final long maxResponseBytes;

    public DefaultSubgraphClient(HttpClient httpClient, String url, String subgraphName,
                                  @Nullable SubgraphRequestHeaderCustomizer headerCustomizer) {
        this(httpClient, url, subgraphName, headerCustomizer, FeddiGatewaySettings.DEFAULT_MAX_RESPONSE_BYTES);
    }

    /**
     * @param maxResponseBytes the largest response body read, in bytes: a larger response fails the call
     */
    public DefaultSubgraphClient(HttpClient httpClient, String url, String subgraphName,
                                  @Nullable SubgraphRequestHeaderCustomizer headerCustomizer, long maxResponseBytes) {
        this(httpClient, url, subgraphName, headerCustomizer, maxResponseBytes, null);
    }

    /**
     * @param maxResponseBytes the largest response body read, in bytes: a larger response fails the call
     * @param sslContext the TLS context for an https URL (e.g. from an SSL bundle), or null for the JDK's defaults
     */
    public DefaultSubgraphClient(HttpClient httpClient, String url, String subgraphName,
                                  @Nullable SubgraphRequestHeaderCustomizer headerCustomizer, long maxResponseBytes,
                                  @Nullable SslContext sslContext) {
        this(httpClient, null, url, subgraphName, headerCustomizer, maxResponseBytes, sslContext);
    }

    /**
     * @param httpClient the client for calls made off an event loop
     * @param loopClients a client per event loop, each with a connection pool of its own, for calls made on an event
     *                    loop: a subgraph's response is then read on the loop of the request that called it (a
     *                    shared pool hands out connections of any loop, and the loops that own most of them do most
     *                    of the work); null to use {@code httpClient} everywhere
     * @param maxResponseBytes the largest response body read, in bytes: a larger response fails the call
     * @param sslContext the TLS context for an https URL (e.g. from an SSL bundle), or null for the JDK's defaults
     */
    public DefaultSubgraphClient(HttpClient httpClient, @Nullable Function<EventExecutor, HttpClient> loopClients,
                                  String url, String subgraphName,
                                  @Nullable SubgraphRequestHeaderCustomizer headerCustomizer, long maxResponseBytes,
                                  @Nullable SslContext sslContext) {
        this(httpClient, loopClients, url, subgraphName, headerCustomizer, maxResponseBytes, sslContext, null, List.of());
    }

    DefaultSubgraphClient(HttpClient httpClient, @Nullable Function<EventExecutor, HttpClient> loopClients,
                          String url, String subgraphName, @Nullable SubgraphRequestHeaderCustomizer headerCustomizer,
                          long maxResponseBytes, @Nullable SslContext sslContext,
                          DirectSubgraphTransport.@Nullable Settings direct, List<SubgraphExchangeFilter> filters) {
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be positive: " + maxResponseBytes);
        }
        this.maxResponseBytes = maxResponseBytes;
        // Configured once: with an absolute URL, Reactor Netty parses it with a regular expression on every request
        this.exchange = filters.isEmpty() ? null : compile(filters);
        this.uri = URI.create(url);
        if (uri.getHost() == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
            throw new IllegalArgumentException("Subgraph " + subgraphName + " has no valid http(s) URL: " + url);
        }
        boolean secure = "https".equals(uri.getScheme());
        String host = uri.getHost().startsWith("[") ? uri.getHost().substring(1, uri.getHost().length() - 1)
            : uri.getHost();
        // The address is created once: configured with host() and port(), Reactor Netty creates it (and tries to parse
        // the host as an IP address) on every request. Unresolved for a host name, as then: resolved per connection.
        this.address = AddressUtils.createUnresolved(host, uri.getPort() >= 0 ? uri.getPort() : secure ? 443 : 80);
        if (sslContext != null && !secure) {
            throw new IllegalArgumentException("Subgraph " + subgraphName + " has TLS settings (sslBundle) but no https URL: "
                + url);
        }
        this.authority = uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
        this.direct = direct;
        this.secure = secure;
        this.sslContext = sslContext;
        this.httpClient = configure(httpClient);
        this.loopClients = loopClients;
        String rawPath = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        this.path = uri.getRawQuery() == null ? rawPath : rawPath + "?" + uri.getRawQuery();
        this.subgraphName = subgraphName;
        this.headerCustomizer = headerCustomizer;
    }

    /** A client configured with this subgraph's address and TLS settings. */
    private HttpClient configure(HttpClient client) {
        SocketAddress address = this.address;
        HttpClient configured = client.remoteAddress(() -> address);
        if (exchange != null) {
            configured = configured.disableRetry(true);
        }
        SslContext sslContext = this.sslContext;
        return !secure ? configured
            : sslContext == null ? configured.secure() : configured.secure(spec -> spec.sslContext(sslContext));
    }

    /** The client for a call from the current thread: its event loop's, if it has one. */
    private HttpClient client() {
        Function<EventExecutor, HttpClient> loopClients = this.loopClients;
        EventExecutor loop = loopClients == null ? null : ThreadExecutorMap.currentExecutor();
        if (loop == null) {
            return httpClient;
        }
        HttpClient client = configuredLoopClients.get(loop);
        return client != null ? client
            : configuredLoopClients.computeIfAbsent(loop, l -> configure(loopClients.apply(l)));
    }

    private <T> Mono<T> post(byte[] body, Kind kind, FeddiGatewayRequestContext context,
                             BiConsumer<SubgraphResponse, SynchronousSink<T>> handler) {
        if (exchange == null) {
            return send(body, kind, context, null, handler);
        }
        return Mono.defer(() -> {
            var headers = new DefaultHttpHeaders();
            applyHeaders(headers, kind, context, null);
            var request = new SubgraphRequest(subgraphName, uri, kind, context,
                new FilterHeaders(headers), body);
            return exchange.send(request, body)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Subgraph filter returned no response")))
                .handle((response, sink) -> {
                    if (response.body().length > maxResponseBytes) {
                        sink.error(tooLarge());
                    } else {
                        handler.accept(response, sink);
                    }
                });
        });
    }

    @FunctionalInterface
    private interface Exchange {
        Mono<SubgraphResponse> send(SubgraphRequest request, byte[] body);
    }

    /** Build the ordered chain once per client. Only the replay guard belongs to an individual call. */
    private Exchange compile(List<SubgraphExchangeFilter> filters) {
        Exchange stage = (request, body) -> send(body, request.kind(), request.context(), request.headers(),
            (response, sink) -> sink.next(response));
        for (var filter : filters.reversed()) {
            Exchange downstream = stage;
            stage = (request, body) -> {
                var used = new AtomicBoolean();
                return filter.filter(request, next -> Mono.defer(() -> {
                    if (!used.compareAndSet(false, true)) {
                        return Mono.error(new IllegalStateException("Subgraph filter chain already used"));
                    }
                    // Header-only filters keep the original bytes private to the transport.
                    if (next == request) {
                        return downstream.send(request, body);
                    }
                    if (!uri.equals(next.uri()) || !subgraphName.equals(next.subgraphName())
                        || request.kind() != next.kind() || request.context() != next.context()) {
                        return Mono.error(new IllegalArgumentException("Only request headers and body may change"));
                    }
                    return downstream.send(next, next.body());
                }));
            };
        }
        return stage;
    }

    /** Keep the native view so direct calls can transfer multi-value headers without grouping them by name. */
    private static final class FilterHeaders extends HttpHeaders {
        private final DefaultHttpHeaders source;

        FilterHeaders(DefaultHttpHeaders source) {
            super(new Netty4HeadersAdapter(source));
            this.source = source;
        }
    }

    static HttpHeaders responseHeaders(io.netty.handler.codec.http.HttpHeaders headers) {
        return new HttpHeaders(new Netty4HeadersAdapter(headers));
    }

    private <T> Mono<T> send(byte[] body, Kind kind, FeddiGatewayRequestContext context,
                             @Nullable HttpHeaders prepared, BiConsumer<SubgraphResponse, SynchronousSink<T>> handler) {
        if (direct != null) {
            return Mono.defer(() -> {
                EventLoop loop = ThreadExecutorMap.currentExecutor() instanceof EventLoop current
                    ? current : fallbackLoop();
                var transport = transports.get(loop);
                if (transport == null) {
                    transport = openPool(loop);
                }
                return transport.post(body, headers -> applyHeaders(headers, kind, context, prepared)).handle(handler);
            });
        }
        return client().post()
            .uri(path)
            .send((request, out) -> {
                applyHeaders(request.requestHeaders(), kind, context, prepared);
                return out.send(Mono.just(Unpooled.wrappedBuffer(body)));
            })
            .response((response, content) -> {
                // A declared length is checked up front (Netty reads no more than it); a body without one is
                // counted while it arrives
                long declared = response.responseHeaders().getInt(HttpHeaderNames.CONTENT_LENGTH, -1);
                if (declared > maxResponseBytes) {
                    return Mono.error(tooLarge());
                }
                ByteBufFlux received = declared >= 0 ? content : ByteBufFlux.fromInbound(limited(content));
                int status = response.status().code();
                HttpHeaders headers = prepared == null ? HttpHeaders.EMPTY
                    : responseHeaders(response.responseHeaders().copy());
                return received.aggregate().asByteArray()
                    .defaultIfEmpty(EMPTY)
                    .<T>handle((bytes, sink) -> handler.accept(new SubgraphResponse(status, headers, bytes), sink));
            })
            .single();
    }

    @Nullable DirectTransportMetrics directMetrics() {
        return direct == null ? null : direct.metrics();
    }

    /** Off-loop callers share one pool, so a scheduler switch cannot multiply the connection ceiling. */
    private synchronized EventLoop fallbackLoop() {
        if (fallbackLoop == null) {
            fallbackLoop = HttpResources.get().onClient(true).next();
        }
        return fallbackLoop;
    }

    private synchronized DirectSubgraphTransport openPool(EventLoop loop) {
        if (closed) {
            throw new IllegalStateException("Subgraph pools closed");
        }
        return transports.computeIfAbsent(loop, key ->
            new DirectSubgraphTransport(key, address, authority, path, direct, (int) maxResponseBytes, subgraphName,
                exchange != null));
    }

    synchronized void closePools() {
        closed = true;
        transports.values().forEach(DirectSubgraphTransport::close);
        transports.clear();
    }

    /** A body that fails once more than {@link #maxResponseBytes} have arrived. */
    private Flux<ByteBuf> limited(ByteBufFlux content) {
        long[] received = {0};
        return content.handle((buffer, sink) -> {
            received[0] += buffer.readableBytes();
            if (received[0] > maxResponseBytes) {
                sink.error(tooLarge());
            } else {
                sink.next(buffer);
            }
        });
    }

    private SubgraphResponseTooLargeException tooLarge() {
        return new SubgraphResponseTooLargeException(subgraphName, maxResponseBytes);
    }

    /** A subgraph response larger than the configured {@code maxResponseBytes}. */
    static final class SubgraphResponseTooLargeException extends RuntimeException {
        SubgraphResponseTooLargeException(String subgraph, long maxResponseBytes) {
            super("Subgraph " + subgraph + " returned more than " + size(maxResponseBytes)
                + " (maxResponseBytes)");
        }

        private static String size(long bytes) {
            long mib = 1024 * 1024;
            return bytes % mib == 0 ? bytes / mib + " MB" : bytes + " bytes";
        }
    }

    @Override
    public Mono<ExecutionResult> execute(OperationDefinition operation, Map<String, Object> variables, FeddiGatewayRequestContext context) {
        if (log.isDebugEnabled()) {
            log.debug("[{}] Executing subgraph query: {}", subgraphName, OperationTexts.pretty(operation));
            if (variables != null && !variables.isEmpty()) {
                log.debug("[{}] Query variables: {}", subgraphName, variables);
            }
        }

        byte[] body = OperationTexts.requestBody(operation, variables != null ? variables : Map.of());
        return this.<ExecutionResult>post(body, Kind.SINGLE, context,
            (response, sink) -> readResult(operation, response, sink))
            .doOnError(e -> log.error("[{}] Subgraph call exception: {}", subgraphName, e.getMessage(), e))
            .contextWrite(CACHE_CONTEXT);
    }

    /** Reads a subgraph's response to a request: its result, or an error for a failed request. */
    private void readResult(OperationDefinition operation, SubgraphResponse response,
                            SynchronousSink<ExecutionResult> sink) {
        if (response.body().length == 0) {
            if (response.ok()) {
                sink.next(emptyResult());
                return;
            }
            log.error("[{}] Subgraph call failed with empty body: {}", subgraphName, response.status());
            sink.error(new RuntimeException("Subgraph call failed: " + response.status()));
            return;
        }
        Map<String, Object> body;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> object = JsonTreeReader.read(response.body(), operation) instanceof Map<?, ?> map
                ? (Map<String, Object>) map : null;
            body = object;
        } catch (IOException e) {
            if (response.ok()) {
                sink.error(new RuntimeException(
                    "Subgraph " + subgraphName + " returned invalid JSON: " + e.getMessage(), e));
                return;
            }
            log.error("[{}] Subgraph call failed: {}", subgraphName, response.status());
            sink.error(new RuntimeException("Subgraph call failed: " + response.status()));
            return;
        }
        if (body == null) {
            sink.error(new RuntimeException(
                "Subgraph " + subgraphName + " returned no JSON object: " + response.status()));
            return;
        }
        if (!response.ok()) {
            log.warn("[{}] Subgraph returned HTTP error: {}", subgraphName, response.status());
            log.warn("[{}] Error response body: {}", subgraphName, body);
            String errorMsg = extractErrorMessage(body);
            log.error("[{}] Subgraph call failed: {}", subgraphName, errorMsg);
            sink.error(new RuntimeException("Subgraph call failed: " + errorMsg));
            return;
        }
        logErrors(body);
        sink.next(buildExecutionResult(body));
    }

    private void logErrors(Map<String, Object> body) {
        if (body.get("errors") instanceof List<?> errors && !errors.isEmpty()) {
            log.info("[{}] Subgraph returned {} GraphQL error(s)", subgraphName, errors.size());
            for (Object error : errors) {
                log.info("[{}] Subgraph error: {}", subgraphName,
                    error instanceof Map<?, ?> map ? map.get("message") : error);
            }
        } else {
            log.debug("[{}] Subgraph call successful", subgraphName);
        }
    }

    /**
     * Variable batching: sends one request whose {@code variables} is an array and expects one
     * result per variable set, either as JSON lines with a {@code variableIndex} (HotChocolate,
     * application/jsonl) or as a JSON array in order.
     */
    @Override
    public Mono<List<ExecutionResult>> executeBatch(OperationDefinition operation,
                                                    List<Map<String, Object>> variableSets,
                                                    FeddiGatewayRequestContext context) {
        if (log.isDebugEnabled()) {
            log.debug("[{}] Executing variable batch of {}: {}", subgraphName, variableSets.size(),
                OperationTexts.pretty(operation));
        }

        return post(OperationTexts.requestBody(operation, variableSets), Kind.VARIABLE_BATCH, context,
            (SubgraphResponse response, SynchronousSink<List<ExecutionResult>> sink) -> {
                if (!response.ok()) {
                    log.warn("[{}] Variable batch returned HTTP {}: {}", subgraphName, response.status(),
                        new String(response.body(), StandardCharsets.UTF_8));
                    sink.error(new RuntimeException("Subgraph variable batch failed: " + response.status()));
                    return;
                }
                try {
                    sink.next(parseBatchResponse(response.body(), variableSets.size(), operation).stream()
                        .map(this::buildExecutionResult)
                        .toList());
                } catch (IllegalArgumentException e) {
                    sink.error(new RuntimeException(
                        "Subgraph " + subgraphName + " returned an invalid variable batch response: " + e.getMessage(), e));
                }
            })
            .doOnError(e -> log.error("[{}] Variable batch exception: {}", subgraphName, e.getMessage(), e))
            .contextWrite(CACHE_CONTEXT);
    }

    /**
     * Checks whether the subgraph supports variable batching by sending a minimal batch of two.
     * The probe declares and uses a variable, like the lookups it stands for: a server may answer
     * an operation without variables once, whatever the variables array (HotChocolate 16.6 does).
     *
     * <p>Answers that say nothing about batching are inconclusive: authentication failures (the
     * probe carries no client's {@code Authorization}), rate limiting, timeouts and server errors.
     *
     * @return true if supported, false if the subgraph rejected the batch or did not answer with
     *         two batch results; an error if the result is inconclusive or the subgraph could not be
     *         reached
     */
    Mono<Boolean> supportsVariableBatching() {
        Map<String, Object> requestBody = Map.of(
            "query", "query ($" + PROBE_VARIABLE + ": Boolean!) { " + IntrospectionFields.TYPENAME
                + " @" + Directives.IncludeDirective.getName() + "(if: $" + PROBE_VARIABLE + ") }",
            "variables", List.of(Map.of(PROBE_VARIABLE, true), Map.of(PROBE_VARIABLE, true)));
        byte[] body;
        try {
            body = JSON.writeValueAsBytes(requestBody);
        } catch (JsonProcessingException e) {
            return Mono.error(e);
        }
        // Not a client request: only the customizer's headers (e.g. internal auth) apply.
        return post(body, Kind.PROBE, FeddiGatewayRequestContext.empty(),
            (SubgraphResponse response, SynchronousSink<Boolean> sink) -> {
                int status = response.status();
                if (isInconclusiveProbeStatus(status)) {
                    sink.error(new IllegalStateException("probe returned HTTP " + status));
                } else if (!response.ok()) {
                    sink.next(false);
                } else {
                    boolean supported;
                    try {
                        supported = parseBatchResponse(response.body(), 2).stream().allMatch(r -> r.get("data") != null);
                    } catch (IllegalArgumentException e) {
                        supported = false;
                    }
                    sink.next(supported);
                }
            });
    }

    private static boolean isInconclusiveProbeStatus(int status) {
        return status == 401 || status == 403 || status == 408 || status == 429 || status >= 500;
    }

    /**
     * Forwards Authorization, User-Agent and the W3C Trace Context headers (traceparent, tracestate) from the
     * gateway request, then lets the optional
     * {@link SubgraphRequestHeaderCustomizer} add or override headers.
     */
    private void applyHeaders(io.netty.handler.codec.http.HttpHeaders headers, Kind kind,
                              FeddiGatewayRequestContext context, @Nullable HttpHeaders prepared) {
        if (direct != null && prepared instanceof FilterHeaders filtered) {
            // Direct starts with Host and User-Agent and restores Host and framing after this callback.
            if (filtered.source.contains(HttpHeaderNames.USER_AGENT)) {
                headers.remove(HttpHeaderNames.USER_AGENT);
            }
            headers.add(filtered.source);
            headers.remove(HttpHeaderNames.CONNECTION);
            headers.remove(HttpHeaderNames.TE);
            headers.remove("keep-alive");
            headers.remove("proxy-connection");
            return;
        }
        if (prepared != null) {
            for (var entry : prepared.headerSet()) {
                String name = entry.getKey();
                switch (name.toLowerCase(java.util.Locale.ROOT)) {
                    case "host", "content-length", "transfer-encoding", "connection", "upgrade", "expect",
                         "trailer", "te", "keep-alive", "proxy-connection" -> { }
                    default -> headers.set(name, entry.getValue());
                }
            }
            return;
        }
        headers.set(HttpHeaderNames.CONTENT_TYPE, JSON_TYPE)
            .set(HttpHeaderNames.ACCEPT, kind != Kind.SINGLE ? BATCH_ACCEPT : JSON_TYPE);
        context.requestHeader("authorization").ifPresent(v -> headers.set(HttpHeaderNames.AUTHORIZATION, v));
        context.requestHeader("user-agent").ifPresent(v -> headers.set(HttpHeaderNames.USER_AGENT, v));
        // W3C Trace Context: the subgraphs' spans join the client's trace
        context.requestHeader(TRACEPARENT).ifPresent(v -> headers.set(TRACEPARENT, v));
        context.requestHeader(TRACESTATE).ifPresent(v -> headers.set(TRACESTATE, v));
        if (headerCustomizer != null) {
            headerCustomizer.customize(new HttpHeaders(new Netty4HeadersAdapter(headers)), subgraphName, context);
        }
    }

    /**
     * Parses a variable batch response into one response map per variable set, in order.
     *
     * @throws IllegalArgumentException if the body is not a valid batch response of the expected size
     */
    static List<Map<String, Object>> parseBatchResponse(String body, int expected) {
        return parseBatchResponse(body.getBytes(StandardCharsets.UTF_8), expected);
    }

    /**
     * Parses a variable batch response: a JSON array in order, or JSON lines with a
     * {@code variableIndex}. JSON lines are read as a sequence of root-level values straight
     * from the bytes; whitespace (any line ending) separates them.
     *
     * @throws IllegalArgumentException if the body is not a valid batch response of the expected size
     */
    static List<Map<String, Object>> parseBatchResponse(byte[] body, int expected) {
        return parseBatchResponse(body, expected, null);
    }

    private static List<Map<String, Object>> parseBatchResponse(byte[] body, int expected,
                                                                @Nullable OperationDefinition operation) {
        List<Map<String, Object>> responses = new ArrayList<>(expected);
        try {
            if (startsWithArray(body)) {
                if (!(JsonTreeReader.read(body, operation) instanceof List<?> array)) {
                    throw new IllegalArgumentException("not a JSON array");
                }
                for (Object item : array) {
                    responses.add(asObject(item));
                }
            } else {
                @SuppressWarnings("unchecked")
                Map<String, Object>[] ordered = new Map[expected];
                for (Object line : JsonTreeReader.readSequence(body, operation)) {
                    Map<String, Object> response = asObject(line);
                    Object index = response.get("variableIndex");
                    if (!(index instanceof Number number) || number.intValue() < 0 || number.intValue() >= expected) {
                        throw new IllegalArgumentException("missing or invalid variableIndex: " + index);
                    }
                    ordered[number.intValue()] = response;
                }
                for (Map<String, Object> response : ordered) {
                    if (response == null) {
                        throw new IllegalArgumentException("missing results");
                    }
                    responses.add(response);
                }
            }
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("not JSON: " + e.getOriginalMessage(), e);
        } catch (IOException e) {
            throw new IllegalArgumentException("not JSON: " + e.getMessage(), e);
        }
        if (responses.size() != expected) {
            throw new IllegalArgumentException("expected " + expected + " results, got " + responses.size());
        }
        return responses;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("not a JSON object: " + value);
        }
        return (Map<String, Object>) map;
    }

    private static boolean startsWithArray(byte[] body) {
        for (byte b : body) {
            if (!Character.isWhitespace(b)) {
                return b == '[';
            }
        }
        return false;
    }

    private ExecutionResult buildExecutionResult(Map<?, ?> response) {
        Object data = response.get("data");
        Object errors = response.get("errors");

        ExecutionResultImpl.Builder builder = ExecutionResultImpl.newExecutionResult();

        if (data != null) {
            builder.data(data);
        }

        if (errors instanceof List) {
            // Errors are compared and logged as strings
            for (Object error : (List<?>) RawString.decodeAll(errors)) {
                builder.addError(subgraphError(error));
            }
        }

        return builder.build();
    }

    /**
     * A subgraph's error as a GraphQL error. An entry that is no error (not an object with a message string) is
     * reported as an invalid error of the subgraph, with its path if it has a valid one.
     */
    @SuppressWarnings("unchecked")
    private SubgraphError subgraphError(Object error) {
        Map<?, ?> map = error instanceof Map<?, ?> m ? m : Map.of();
        List<Object> path = map.get("path") instanceof List<?> list ? (List<Object>) list : null;
        if (!(map.get("message") instanceof String message)) {
            return new SubgraphError("Subgraph " + subgraphName + " returned an invalid error: "
                + JSON.valueToTree(error), path, null);
        }
        Map<String, Object> extensions = map.get("extensions") instanceof Map<?, ?> ext ? (Map<String, Object>) ext : null;
        return new SubgraphError(message, path, extensions);
    }

    private String extractErrorMessage(Map<?, ?> body) {
        Object errors = body.get("errors");
        if (errors instanceof List<?> errorList && !errorList.isEmpty()) {
            Object firstError = errorList.get(0);
            if (firstError instanceof Map<?, ?> errorMap) {
                Object message = errorMap.get("message");
                if (message != null) {
                    return message.toString();
                }
            }
        }
        return "Unknown error";
    }

    private ExecutionResult emptyResult() {
        return ExecutionResultImpl.newExecutionResult()
            .data(Map.of())
            .build();
    }

    private record SubgraphError(
        String message,
        List<Object> path,
        Map<String, Object> extensions
    ) implements graphql.GraphQLError {
        @Override
        public String getMessage() {
            return message;
        }

        @Override
        public List<graphql.language.SourceLocation> getLocations() {
            return null;
        }

        @Override
        public graphql.ErrorClassification getErrorType() {
            return graphql.ErrorType.DataFetchingException;
        }

        @Override
        public List<Object> getPath() {
            return path;
        }

        @Override
        public Map<String, Object> getExtensions() {
            return extensions;
        }
    }
}
