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
import io.netty.channel.pool.FixedChannelPool;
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
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Experimental HTTP/1.1 transport. One outstanding request per pooled channel, confined to the caller's loop. */
final class DirectSubgraphTransport {
    record Settings(int connections, long idleMillis, int connectMillis) {
    }

    private final FixedChannelPool pool;
    private final EventLoop loop;
    private final String authority;
    private final String path;

    DirectSubgraphTransport(EventLoop loop, SocketAddress address, String authority, String path,
                             Settings settings, int limit, String subgraph) {
        this.loop = loop;
        this.authority = authority;
        this.path = path;
        var resources = HttpResources.get();
        var bootstrap = new Bootstrap().group(loop)
            .channel(resources.onChannelClass(SocketChannel.class, loop.parent()))
            .resolver(resources.getOrCreateDefaultResolver())
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, settings.connectMillis())
            .remoteAddress(address);
        pool = new FixedChannelPool(bootstrap, new AbstractChannelPoolHandler() {
            @Override
            public void channelCreated(Channel channel) {
                channel.pipeline().addLast(
                    new IdleStateHandler(0, 0, settings.idleMillis(), TimeUnit.MILLISECONDS),
                    new HttpClientCodec(), new HttpObjectAggregator(limit) {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                            if (msg instanceof io.netty.handler.codec.http.HttpResponse response) {
                                var call = ctx.pipeline().get(Receiver.class).current;
                                if (call != null && call.hop != null) {
                                    call.hop.headers(response.headers());
                                }
                            }
                            super.channelRead(ctx, msg);
                        }
                    }, new Receiver(subgraph, limit));
            }
        }, settings.connections(), Integer.MAX_VALUE);
    }

    Mono<DefaultSubgraphClient.HttpResponse> post(byte[] body, Consumer<HttpHeaders> headers) {
        return post(body, headers, null);
    }

    Mono<DefaultSubgraphClient.HttpResponse> post(byte[] body, Consumer<HttpHeaders> headers, WaitTrace.Hop hop) {
        return Mono.create(sink -> {
            var call = new Call(sink);
            call.hop = hop;
            sink.onCancel(() -> {
                if (loop.inEventLoop()) {
                    call.cancel();
                } else {
                    loop.execute(call::cancel);
                }
            });
            pool.acquire().addListener(acquired -> {
                if (!acquired.isSuccess()) {
                    sink.error(acquired.cause());
                    return;
                }
                Channel channel = (Channel) acquired.getNow();
                if (call.done) {
                    pool.release(channel);
                    return;
                }
                call.channel = channel;
                var receiver = channel.pipeline().get(Receiver.class);
                receiver.current = call;
                var request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, path,
                    Unpooled.wrappedBuffer(body));
                try {
                    request.headers().set(HttpHeaderNames.HOST, authority);
                    headers.accept(request.headers());
                    request.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
                    HttpUtil.setContentLength(request, body.length);
                    if (hop != null) {
                        hop.send(request.headers());
                    }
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
        });
    }

    private final class Call {
        private final MonoSink<DefaultSubgraphClient.HttpResponse> sink;
        private @Nullable Channel channel;
        private WaitTrace.Hop hop;
        private boolean done;
        private boolean keepAlive;

        Call(MonoSink<DefaultSubgraphClient.HttpResponse> sink) {
            this.sink = sink;
        }

        void cancel() {
            if (!done) {
                release(false);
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
                if (call.hop != null) {
                    call.hop.body = WaitTrace.now();
                }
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
