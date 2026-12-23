package dev.feddi.federation.app;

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
import java.util.ArrayDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Experimental HTTP/1.1 transport. One outstanding request per pooled channel, confined to the caller's loop. */
final class DirectSubgraphTransport {
    record Settings(int connections, long idleMillis, int connectMillis) {
    }

    private final SimpleChannelPool pool;
    private final AdaptiveLimit admission;
    private final String destination;
    private final ArrayDeque<Call> pending = new ArrayDeque<>();
    private int active;
    private boolean draining;
    private int windows;
    private int peakPending;
    private int calls;
    private int delayed;
    private final EventLoop loop;
    private final String authority;
    private final String path;

    DirectSubgraphTransport(EventLoop loop, SocketAddress address, String authority, String path,
                             Settings settings, int limit, String subgraph) {
        admission = new AdaptiveLimit(settings.connections(), System.nanoTime());
        destination = subgraph;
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
                channel.pipeline().addLast(
                    new IdleStateHandler(0, 0, settings.idleMillis(), TimeUnit.MILLISECONDS),
                    new HttpClientCodec(), new HttpObjectAggregator(limit), new Receiver(subgraph, limit));
            }
        });
    }

    Mono<DefaultSubgraphClient.HttpResponse> post(byte[] body, Consumer<HttpHeaders> headers) {
        return Mono.create(sink -> {
            var call = new Call(sink, body, headers);
            sink.onCancel(() -> onLoop(call::cancel));
            onLoop(() -> enqueue(call));
        });
    }

    private void onLoop(Runnable task) {
        if (loop.inEventLoop()) {
            task.run();
        } else {
            loop.execute(task);
        }
    }

    private void enqueue(Call call) {
        if (call.done) {
            return;
        }
        if (pending.size() >= 1024) {
            call.done = true;
            call.sink.error(new RejectedExecutionException("Subgraph pending request limit exceeded"));
            return;
        }
        call.waited = active >= admission.limit() || !pending.isEmpty();
        if (call.waited) {
            delayed++;
        }
        calls++;
        pending.addLast(call);
        peakPending = Math.max(peakPending, pending.size());
        drain();
    }

    private void drain() {
        if (draining) {
            return;
        }
        draining = true;
        try {
            while (active < admission.limit() && !pending.isEmpty()) {
                Call call = pending.removeFirst();
                active++;
                call.admitted = true;
                call.start = System.nanoTime();
                acquire(call);
            }
        } finally {
            draining = false;
        }
    }

    private void acquire(Call call) {
        pool.acquire().addListener(acquired -> {
            if (call.done) {
                // Keep the permit until the outstanding connect actually completes.
                if (acquired.isSuccess()) {
                    pool.release((Channel) acquired.getNow());
                }
                active--;
                drain();
                return;
            }
            if (!acquired.isSuccess()) {
                call.fail(acquired.cause());
                return;
            }
            Channel channel = (Channel) acquired.getNow();
            call.channel = channel;
            var receiver = channel.pipeline().get(Receiver.class);
            receiver.current = call;
            var request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, path,
                Unpooled.wrappedBuffer(call.body));
            try {
                request.headers().set(HttpHeaderNames.HOST, authority);
                call.headers.accept(request.headers());
                request.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
                HttpUtil.setContentLength(request, call.body.length);
                call.keepAlive = HttpUtil.isKeepAlive(request);
            } catch (RuntimeException failure) {
                request.release();
                call.fail(failure);
                return;
            }
            channel.writeAndFlush(request).addListener(write -> {
                if (!write.isSuccess()) {
                    call.fail(write.cause());
                }
            });
        });
    }

    private final class Call {
        private final MonoSink<DefaultSubgraphClient.HttpResponse> sink;
        private final byte[] body;
        private final Consumer<HttpHeaders> headers;
        private @Nullable Channel channel;
        private boolean done;
        private boolean keepAlive;
        private boolean waited;
        private boolean admitted;
        private boolean overloaded;
        private long start;

        Call(MonoSink<DefaultSubgraphClient.HttpResponse> sink, byte[] body, Consumer<HttpHeaders> headers) {
            this.sink = sink;
            this.body = body;
            this.headers = headers;
        }

        void cancel() {
            if (!done) {
                if (channel != null) {
                    release(false);
                } else {
                    done = true;
                    if (!admitted) {
                        pending.remove(this);
                    }
                }
            }
        }

        void fail(Throwable cause) {
            if (!done) {
                release(false);
                sink.error(cause);
            }
        }

        void release(boolean reusable) {
            done = true;
            if (channel != null) {
                channel.pipeline().get(Receiver.class).current = null;
                if (!reusable) {
                    channel.close();
                }
                pool.release(channel);
            }
            active--;
            long now = System.nanoTime();
            if (admission.record(now, now - start, waited, overloaded) && ++windows % 10 == 0) {
                System.out.println("ADMIT " + destination + " " + loop.hashCode() + " " + admission.limit()
                    + " " + calls + " " + delayed + " " + peakPending);
                calls = 0;
                delayed = 0;
                peakPending = 0;
            }
            drain();
        }
    }

    private static final class Receiver extends SimpleChannelInboundHandler<FullHttpResponse> {
        private final String subgraph;
        private final int limit;
        private @Nullable Call current;

        Receiver(String subgraph, int limit) {
            this.subgraph = subgraph;
            this.limit = limit;
        }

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
                call.overloaded = response.status().code() == 429 || response.status().code() == 503;
                call.release(call.keepAlive && HttpUtil.isKeepAlive(response));
                call.sink.success(new DefaultSubgraphClient.HttpResponse(response.status().code(), bytes));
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
