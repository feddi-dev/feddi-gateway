package dev.feddi.federation.app;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;

import java.util.concurrent.atomic.LongAdder;

/** Shared across loops and overlapping definitions for one configured subgraph. */
final class DirectTransportMetrics {
    private static final String PREFIX = "feddi.gateway.subgraph.direct.";
    final LongAdder active = new LongAdder();
    final LongAdder pending = new LongAdder();
    final LongAdder connections = new LongAdder();
    final Counter admitted;
    final Counter rejected;
    final Counter expired;
    final Counter timeouts;
    final Counter cancelled;
    final Counter failures;
    final Counter rateLimited;
    final Counter unavailable;
    final Timer wait;
    final Timer service;

    DirectTransportMetrics(MeterRegistry registry, String name) {
        String[] tags = {"subgraph", name};
        registry.gauge(PREFIX + "active", Tags.of(tags), active);
        registry.gauge(PREFIX + "pending", Tags.of(tags), pending);
        registry.gauge(PREFIX + "connections", Tags.of(tags), connections);
        admitted = registry.counter(PREFIX + "admitted", tags);
        rejected = registry.counter(PREFIX + "rejected", tags);
        expired = registry.counter(PREFIX + "expired", tags);
        timeouts = registry.counter(PREFIX + "timeouts", tags);
        cancelled = registry.counter(PREFIX + "cancelled", tags);
        failures = registry.counter(PREFIX + "failures", tags);
        rateLimited = registry.counter(PREFIX + "responses", "subgraph", name, "status", "429");
        unavailable = registry.counter(PREFIX + "responses", "subgraph", name, "status", "503");
        wait = registry.timer(PREFIX + "wait", tags);
        service = registry.timer(PREFIX + "service", tags);
    }
}
