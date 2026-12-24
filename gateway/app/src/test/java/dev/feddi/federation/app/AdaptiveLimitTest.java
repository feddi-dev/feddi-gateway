package dev.feddi.federation.app;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AdaptiveLimitTest {
    private long now;

    private void window(AdaptiveLimit limit, boolean inflated, boolean queued, boolean overloaded) {
        for (int i = 0; i < 100; i++) {
            now += 5_000_000;
            limit.record(now, inflated && i > 0 ? 12_000_000 : 1_000_000, queued, overloaded && i == 0);
        }
    }

    @Test
    void cutsOnInflationAndRecoversOnlyWhenHealthyAndThereIsDemand() {
        var limit = new AdaptiveLimit(5, now);
        window(limit, true, false, false);
        assertThat(limit.limit()).isEqualTo(4);
        window(limit, false, false, false);
        assertThat(limit.limit()).isEqualTo(4);
        window(limit, false, true, false);
        window(limit, false, true, false);
        assertThat(limit.limit()).isEqualTo(5);
    }

    @Test
    void respondsToOverloadAndHonorsConfiguredMaximum() {
        var limit = new AdaptiveLimit(4, now);
        window(limit, false, true, true);
        assertThat(limit.limit()).isEqualTo(2);
        window(limit, false, true, true);
        window(limit, false, true, true);
        assertThat(limit.limit()).isEqualTo(1);
        for (int i = 0; i < 4; i++) {
            window(limit, false, true, false);
        }
        assertThat(limit.limit()).isEqualTo(2);
        var single = new AdaptiveLimit(1, now);
        window(single, false, true, false);
        assertThat(single.limit()).isOne();
    }

    @Test
    void restoresLimitWhenTheProbeDoesNotIncreaseThroughput() {
        var limit = new AdaptiveLimit(12, now);
        window(limit, false, true, false);
        window(limit, false, true, false);
        assertThat(limit.limit()).isEqualTo(9);
        window(limit, false, true, false);
        assertThat(limit.limit()).isEqualTo(8);
        window(limit, false, true, false);
        assertThat(limit.limit()).isEqualTo(8);
    }

    @Test
    void keepsSuccessfulProbeAndStopsOnOverload() {
        var limit = new AdaptiveLimit(12, now);
        window(limit, false, true, false);
        window(limit, false, true, false);
        for (int i = 0; i < 125; i++) {
            now += 4_000_000;
            limit.record(now, 1_000_000, true, false);
        }
        assertThat(limit.limit()).isEqualTo(9);
        window(limit, false, true, true);
        assertThat(limit.limit()).isEqualTo(4);
    }

    @Test
    void probesWhenOnlySomeRequestsWaitForAConsistentlySlowService() {
        var limit = new AdaptiveLimit(12, now);
        for (int i = 0; i < 200; i++) {
            now += 5_000_000;
            limit.record(now, i % 100 == 0 ? 12_000_000 : 22_000_000, i % 10 == 0, false);
        }
        assertThat(limit.limit()).isEqualTo(9);
    }
}
