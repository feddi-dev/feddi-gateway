package dev.feddi.federation.app;

import jakarta.annotation.PreDestroy;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Publishes complete gateways and keeps their owned pools alive across all steps of a request. */
@Component
public class FeddiGatewayHolder {
    private volatile @Nullable Generation current;
    private boolean stopped;

    public @Nullable FeddiFederationGateway get() {
        var generation = current;
        return generation == null ? null : generation.gateway();
    }

    public void set(FeddiFederationGateway gateway) {
        var pools = new Pools();
        try {
            publish(gateway, pools);
        } finally {
            pools.release();
        }
    }

    synchronized void publish(FeddiFederationGateway gateway, Pools pools) {
        if (stopped || !pools.retain()) {
            throw new IllegalStateException("Gateway stopped or reload cancelled");
        }
        var previous = current;
        current = new Generation(gateway, pools);
        if (previous != null) {
            previous.pools().release();
        }
    }

    public boolean isInitialized() {
        return current != null;
    }

    <T> Mono<T> withGateway(Function<@Nullable FeddiFederationGateway, Mono<T>> action) {
        return Mono.using(this::acquire, generation -> action.apply(generation.gateway()),
            generation -> generation.pools().release());
    }

    private Generation acquire() {
        for (;;) {
            var generation = current;
            if (generation == null) {
                return new Generation(null, new Pools());
            }
            if (generation.pools().retain()) {
                if (generation == current) {
                    return generation;
                }
                generation.pools().release();
            }
        }
    }

    @PreDestroy
    synchronized void shutdown() {
        stopped = true;
        var previous = current;
        current = null;
        if (previous != null) {
            var pools = previous.pools();
            pools.release();
            if (pools.references.get() > 0) {
                Schedulers.parallel().schedule(pools::close, 30, TimeUnit.SECONDS);
            }
        }
    }

    private record Generation(@Nullable FeddiFederationGateway gateway, Pools pools) {
    }

    /** One reference for the build, one while published, and one per subscribed operation. */
    static final class Pools {
        private final AtomicInteger references = new AtomicInteger(1);
        private final List<Runnable> cleanup = new ArrayList<>();
        private boolean closed;

        synchronized void register(Runnable release) {
            if (closed) {
                release.run();
            } else {
                cleanup.add(release);
            }
        }

        boolean retain() {
            int count;
            do {
                count = references.get();
                if (count == 0) {
                    return false;
                }
            } while (!references.compareAndSet(count, count + 1));
            return true;
        }

        void release() {
            if (references.decrementAndGet() == 0) {
                close();
            }
        }

        private synchronized void close() {
            closed = true;
            cleanup.forEach(Runnable::run);
            cleanup.clear();
        }
    }
}
