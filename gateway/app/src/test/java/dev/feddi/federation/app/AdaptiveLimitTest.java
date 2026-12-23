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
        window(limit, false, true, false);
        assertThat(limit.limit()).isEqualTo(2);
        var single = new AdaptiveLimit(1, now);
        window(single, false, true, false);
        assertThat(single.limit()).isOne();
    }
}
