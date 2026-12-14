package xyz.tcheeric.cashu.mint.observability.metrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** imani-deploy#684: the growth recorder exposes gauges plus the shared freshness series. */
class MicrometerGrowthMetricsRecorderTest {

    @Test
    void bindsGaugesAndStampsFreshnessUnderTheMintSource() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerGrowthMetricsRecorder recorder = new MicrometerGrowthMetricsRecorder(registry);

        recorder.bind("imani_growth_shops", "Shops", () -> 3, "step", "issued");
        recorder.polled(1234.0);
        recorder.pollFailed();

        assertThat(registry.get("imani_growth_shops").tag("step", "issued").gauge().value()).isEqualTo(3.0);
        assertThat(registry.get("imani_business_metrics_last_poll_seconds").tag("source", "cashu-mint").gauge().value())
                .isEqualTo(1234.0);
        assertThat(registry.get("imani_business_metrics_poll_failures_total").tag("source", "cashu-mint")
                .counter().count()).isEqualTo(1.0);
    }
}
