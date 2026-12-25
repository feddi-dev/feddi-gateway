package dev.feddi.federation.app;

import dev.feddi.federation.engine.executor.SubgraphTimeoutException;
import dev.feddi.federation.extension.SubgraphResponse;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.pool.AbstractChannelPoolHandler;
import io.netty.channel.pool.SimpleChannelPool;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;
import reactor.netty.http.HttpResources;

import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** HTTP/1.1 with one outstanding POST per channel. All pool and call transitions run on the owning loop. */
final class DirectSubgraphTransport {
    private static final String USER_AGENT = "ReactorNetty/" + HttpResources.class.getPackage().getImplementationVersion();

    record Settings(int connections, long idleMillis, int connectMillis, int maxPending, int pendingMillis,
                    DirectTransportMetrics metrics) {
    }

    private final SimpleChannelPool pool;
    private final Settings settings;
    private final DirectTransportMetrics metrics;
    private final ArrayDeque<Call> pending = new ArrayDeque<>();
    private final Set<Call> active = new HashSet<>();
    private boolean draining;
    private boolean closed;
    private final EventLoop loop;
    private final String subgraph;
    private final int limit;
    private final boolean captureHeaders;
    private final String authority;
    private final String path;

    DirectSubgraphTransport(EventLoop loop, SocketAddress address, String authority, String path,
                             Settings settings, int limit, String subgraph, boolean captureHeaders) {
        this.captureHeaders = captureHeaders;
        this.subgraph = subgraph;
        this.limit = limit;
        this.settings = settings;
        this.metrics = settings.metrics();
        this.loop = loop;
        this.authority = authority;
        this.path = path;
        var resources = HttpResources.get();
        var bootstrap = new Bootstrap().group(loop)
            .channel(resources.onChannelClass(SocketChannel.class, loop.parent()))
            .resolver(resources.getOrCreateDefaultResolver())
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, settings.connectMillis())
            .remoteAddress(address);
        pool = new SimpleChannelPool(bootstrap, new AbstractChannelPoolHandler() {
            @Override
            public void channelCreated(Channel channel) {
                metrics.connections.increment();
                channel.closeFuture().addListener(ignored -> metrics.connections.decrement());
                channel.pipeline().addLast(
                    new IdleStateHandler(0, 0, settings.idleMillis(), TimeUnit.MILLISECONDS),
                    new HttpClientCodec(), new HttpObjectAggregator(limit), new Receiver());
            }
        });
    }

    Mono<SubgraphResponse> post(byte[] body, Consumer<HttpHeaders> headers) {
        return Mono.create(sink -> {
            var call = new Call(sink, body, headers);
            sink.onCancel(() -> {
                call.cancelled = true;
                onLoop(call::cancel);
            });
            if (loop.inEventLoop()) {
                enqueue(call);
            } else {
                loop.execute(() -> enqueue(call));
            }
        });
    }

    private void onLoop(Runnable task) {
        if (loop.inEventLoop()) {
            task.run();
        } else {
            try {
                loop.execute(task);
            } catch (RejectedExecutionException failure) {
                if (!loop.isShuttingDown()) {
                    throw failure;
                }
            }
        }
    }

    void close() {
        onLoop(() -> {
            if (closed) {
                return;
            }
            closed = true;
            while (!pending.isEmpty()) {
                pending.getFirst().abort(new ClosedChannelException());
            }
            for (Call call : List.copyOf(active)) {
                call.abort(new ClosedChannelException());
            }
            pool.closeAsync();
        });
    }

    private void enqueue(Call call) {
        if (call.cancelled) {
            call.cancel();
            return;
        }
        if (closed || pending.size() >= settings.maxPending()) {
            metrics.rejected.increment();
            call.done = true;
            call.sink.error(new RejectedExecutionException(closed ? "Subgraph pool closed"
                : "Subgraph pending request limit exceeded"));
            return;
        }
        if (active.size() >= settings.connections() || !pending.isEmpty()) {
            long remaining = TimeUnit.MILLISECONDS.toNanos(settings.pendingMillis()) - (System.nanoTime() - call.submitted);
            call.expiry = loop.schedule(call::expire, Math.max(remaining, 0), TimeUnit.NANOSECONDS);
            metrics.pending.increment();
        }
        pending.addLast(call);
        drain();
    }

    private void drain() {
        if (draining || closed) {
            return;
        }
        draining = true;
        try {
            while (active.size() < settings.connections() && !pending.isEmpty()) {
                Call call = pending.getFirst();
                // The loop may be processing I/O before running its scheduled timers.
                if (call.expiry != null && call.expiry.getDelay(TimeUnit.NANOSECONDS) <= 0) {
                    call.expire();
                    continue;
                }
                pending.removeFirst();
                call.stopWaiting();
                active.add(call);
                metrics.admitted.increment();
                metrics.active.increment();
                call.start = System.nanoTime();
                try {
                    acquire(call);
                } catch (RuntimeException failure) {
                    call.fail(failure);
                }
            }
        } finally {
            draining = false;
        }
    }

    private void acquire(Call call) {
        pool.acquire().addListener(acquired -> {
            if (call.cancelled) {
                call.cancel();
            }
            if (call.done) {
                // A cancelled connect still occupies capacity until it resolves.
                if (acquired.isSuccess()) {
                    ((Channel) acquired.getNow()).close();
                }
                call.finish();
                return;
            }
            if (!acquired.isSuccess()) {
                call.fail(acquired.cause());
                return;
            }
            Channel channel = (Channel) acquired.getNow();
            call.channel = channel;
            var receiver = channel.pipeline().get(Receiver.class);
            if (receiver == null || !channel.isActive()) {
                call.fail(new ClosedChannelException());
                return;
            }
            receiver.current = call;
            var request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, path,
                Unpooled.wrappedBuffer(call.body));
            try {
                request.headers().set(HttpHeaderNames.HOST, authority)
                    .set(HttpHeaderNames.USER_AGENT, USER_AGENT);
                call.headers.accept(request.headers());
                request.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
                request.headers().remove(HttpHeaderNames.UPGRADE);
                request.headers().remove(HttpHeaderNames.EXPECT);
                HttpUtil.setContentLength(request, call.body.length);
                call.keepAlive = HttpUtil.isKeepAlive(request);
                request.headers().set(HttpHeaderNames.HOST, authority);
                request.headers().remove(HttpHeaderNames.TRAILER);
                request.headers().remove(HttpHeaderNames.CONNECTION);
                HttpUtil.setKeepAlive(request, call.keepAlive);
            } catch (RuntimeException failure) {
                request.release();
                call.fail(failure);
                return;
            }
            if (call.cancelled || call.done) {
                request.release();
                call.cancel();
                return;
            }
            channel.writeAndFlush(request).addListener(write -> {
                if (write.isSuccess()) {
                    call.written = true;
                } else {
                    call.fail(write.cause());
                }
            });
        });
    }

    private final class Call {
        private final MonoSink<SubgraphResponse> sink;
        private final byte[] body;
        private final Consumer<HttpHeaders> headers;
        private @Nullable Channel channel;
        private volatile boolean cancelled;
        private boolean done;
        private boolean keepAlive;
        private boolean written;
        private @Nullable ScheduledFuture<?> expiry;
        private final long submitted = System.nanoTime();
        private long start;

        Call(MonoSink<SubgraphResponse> sink, byte[] body, Consumer<HttpHeaders> headers) {
            this.sink = sink;
            this.body = body;
            this.headers = headers;
        }

        void stopWaiting() {
            if (expiry != null) {
                expiry.cancel(false);
                expiry = null;
                metrics.pending.decrement();
                metrics.wait.record(System.nanoTime() - submitted, TimeUnit.NANOSECONDS);
            }
        }

        void expire() {
            if (expiry != null) {
                metrics.expired.increment();
                metrics.timeouts.increment();
                abort(new SubgraphTimeoutException(subgraph, Duration.ofMillis(settings.pendingMillis()),
                    new TimeoutException("Subgraph pending request timed out")));
            }
        }

        void cancel() {
            if (!done) {
                metrics.cancelled.increment();
                abort(null);
            }
        }

        void abort(@Nullable Throwable cause) {
            if (done) {
                return;
            }
            done = true;
            if (channel != null) {
                release(false);
            } else if (pending.remove(this)) {
                stopWaiting();
            }
            // An outstanding acquire releases its own slot, even after cancellation.
            if (cause != null) {
                sink.error(cause);
            }
        }

        void fail(Throwable cause) {
            if (!done) {
                metrics.failures.increment();
                release(false);
                sink.error(cause);
            }
        }

        void release(boolean reusable) {
            done = true;
            if (channel != null) {
                var receiver = channel.pipeline().get(Receiver.class);
                if (receiver != null) {
                    receiver.current = null;
                }
                if (reusable && !closed && channel.isActive()) {
                    pool.release(channel);
                } else {
                    channel.close();
                }
            }
            finish();
        }

        void finish() {
            active.remove(this);
            metrics.active.decrement();
            metrics.service.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            drain();
        }
    }

    private final class Receiver extends SimpleChannelInboundHandler<FullHttpResponse> {
        private @Nullable Call current;

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpResponse response) {
            Call call = current;
            if (call == null) {
                ctx.close();
            } else if (!response.decoderResult().isSuccess()) {
                call.fail(response.decoderResult().cause());
            } else if (response.status().code() == 101) {
                call.fail(new IllegalStateException("Unexpected HTTP upgrade"));
            } else if (response.status().code() >= 200) {
                // Parsed strings may outlive the channel and its inbound buffers.
                byte[] bytes = ByteBufUtil.getBytes(response.content());
                if (response.status().code() == 429) {
                    metrics.rateLimited.increment();
                } else if (response.status().code() == 503) {
                    metrics.unavailable.increment();
                }
                call.release(call.written && call.keepAlive && HttpUtil.isKeepAlive(response));
                // Only the content is reference counted. The aggregate's headers belong to this response.
                var headers = captureHeaders ? DefaultSubgraphClient.responseHeaders(response.headers())
                    : org.springframework.http.HttpHeaders.EMPTY;
                call.sink.success(new SubgraphResponse(response.status().code(), headers, bytes));
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (current == null) {
                ctx.close();
            } else {
                current.fail(cause instanceof TooLongFrameException
                    ? new DefaultSubgraphClient.SubgraphResponseTooLargeException(subgraph, limit) : cause);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (current != null) {
                current.fail(new ClosedChannelException());
            }
            ctx.fireChannelInactive();
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
            if (event instanceof IdleStateEvent && current == null) {
                ctx.close();
            } else {
                ctx.fireUserEventTriggered(event);
            }
        }
    }
}
