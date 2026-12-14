package xyz.tcheeric.cashu.mint.observability.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import xyz.tcheeric.cashu.mint.proto.metrics.GrowthMetricsRecorder;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Micrometer side of {@link GrowthMetricsRecorder} (imani-deploy#684). */
public class MicrometerGrowthMetricsRecorder implements GrowthMetricsRecorder {

    private final MeterRegistry registry;
    private final Counter pollFailures;
    private final AtomicReference<Double> lastPoll = new AtomicReference<>(0.0);

    public MicrometerGrowthMetricsRecorder(MeterRegistry registry) {
        this.registry = registry;
        this.pollFailures = Counter.builder("imani_business_metrics_poll_failures_total").tag("source", SOURCE)
                .description("Business-metrics polls that failed; the gauges keep their last values")
                .register(registry);
        Gauge.builder("imani_business_metrics_last_poll_seconds", lastPoll, AtomicReference::get)
                .tag("source", SOURCE)
                .description("Unix time of the last successful business-metrics poll")
                .strongReference(true).register(registry);
    }

    @Override
    public void bind(String name, String description, Supplier<Number> value, String... tags) {
        Gauge.builder(name, value).tags(tags).description(description).strongReference(true).register(registry);
    }

    @Override
    public void polled(double epochSeconds) {
        lastPoll.set(epochSeconds);
    }

    @Override
    public void pollFailed() {
        pollFailures.increment();
    }
}
