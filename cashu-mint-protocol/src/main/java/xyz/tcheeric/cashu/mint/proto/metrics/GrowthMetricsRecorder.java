package xyz.tcheeric.cashu.mint.proto.metrics;

import java.util.function.Supplier;

/**
 * Aggregate growth and activation gauges (imani-deploy#684), re-derived from the mint's own
 * voucher tables by {@code GrowthMetricsPoller}.
 *
 * <p>Every series is an aggregate. Labels are drawn from small closed sets (step, window, age,
 * state, quantile, milestone, bucket, measure) plus the voucher {@code unit}. No merchant, customer,
 * voucher or redeemer identifier is ever a label value.
 */
public interface GrowthMetricsRecorder {

    /** Source label on the shared business-metrics freshness series. */
    String SOURCE = "cashu-mint";

    /**
     * Binds one gauge. Called once per distinct name and tag set.
     *
     * @param name        metric name, one of the {@code imani_growth_*} names
     * @param description help text
     * @param value       what the gauge reads
     * @param tags        alternating label names and values
     */
    void bind(String name, String description, Supplier<Number> value, String... tags);

    /** Stamps {@code imani_business_metrics_last_poll_seconds{source="cashu-mint"}}. */
    void polled(double epochSeconds);

    /** Counts {@code imani_business_metrics_poll_failures_total{source="cashu-mint"}}. */
    void pollFailed();

    /** For contexts without the observability module. */
    GrowthMetricsRecorder NO_OP = new GrowthMetricsRecorder() {
        @Override
        public void bind(String name, String description, Supplier<Number> value, String... tags) {
        }

        @Override
        public void polled(double epochSeconds) {
        }

        @Override
        public void pollFailed() {
        }
    };
}
