package dev.feddi.federation.app;

import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.internal.ThreadExecutorMap;

import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

final class WaitTrace {
    static final boolean REACTOR = Boolean.getBoolean("feddi.trace.reactor");
    private static final ConcurrentHashMap<FeddiGatewayRequestContext, WaitTrace> traces = new ConcurrentHashMap<>();
    final long start = now();
    final ArrayList<Hop> hops = new ArrayList<>();
    long ready;

    static long now() {
        var instant = Instant.now();
        return instant.getEpochSecond() * 1000000 + instant.getNano() / 1000;
    }

    static WaitTrace sample(FeddiGatewayRequestContext context) {
        if (ThreadLocalRandom.current().nextInt(128) != 0) {
            return null;
        }
        var trace = new WaitTrace();
        traces.put(context, trace);
        return trace;
    }

    static Hop hop(FeddiGatewayRequestContext context, String name) {
        var trace = traces.get(context);
        if (trace == null) {
            return null;
        }
        var hop = new Hop(name);
        synchronized (trace) {
            trace.hops.add(hop);
        }
        return hop;
    }

    synchronized void finish(FeddiGatewayRequestContext context) {
        traces.remove(context);
        long end = now();
        var line = new StringBuilder("WAITUS ").append(start).append(' ').append(ready - start)
            .append(' ').append(end - start);
        for (var h : hops) {
            line.append(' ').append(h.name).append(',').append(h.begin - start).append(',').append(h.send - start)
                .append(',').append(h.arrive - start).append(',').append(h.leave - start).append(',')
                .append(h.headers - start).append(',').append(h.body - start).append(',').append(h.delay);
        }
        System.out.println(line);
    }

    static final class Hop {
        final long begin = now();
        final String name;
        long send;
        long arrive;
        long leave;
        long headers;
        long body;
        long delay;

        Hop(String name) {
            this.name = name;
        }

        void send(HttpHeaders fields) {
            fields.set("x-wait-sample", "1");
            send = now();
            var loop = ThreadExecutorMap.currentExecutor();
            if (loop != null) {
                loop.execute(() -> delay = now() - send);
            }
        }

        void headers(HttpHeaders fields) {
            headers = now();
            arrive = Long.parseLong(fields.get("x-wait-arrive", "0"));
            leave = Long.parseLong(fields.get("x-wait-leave", "0"));
        }
    }
}
