package xyz.tcheeric.cashu.mint.jpa;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import xyz.tcheeric.cashu.mint.proto.metrics.GrowthMetricsRecorder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** imani-deploy#684: poller behaviour that needs no database. The SQL itself is GrowthMetricsPollerIT. */
class GrowthMetricsPollerTest {

    private static final Instant NOW = Instant.parse("2026-12-14T12:00:00Z");

    @Test
    void bindsEveryFixedSeriesEagerlyWithClosedLabelsOnly() {
        Recorder recorder = new Recorder();
        new GrowthMetricsPoller(new JdbcTemplate(), recorder, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(recorder.names).contains("imani_growth_shops", "imani_growth_shops_stalled",
                "imani_growth_cohort_retention", "imani_growth_redemption_top5_share", "imani_growth_redeemers");
        assertThat(recorder.tags).allSatisfy(tags -> assertThat(tags)
                .matches("(|((step|reason|quantile|window|age|milestone|measure|redemptions),[a-z0-9._+\\-]+,?)+)"));
    }

    @Test
    void aFailingQueryKeepsTheLastValuesAndCountsAFailure() {
        Recorder recorder = new Recorder();
        JdbcTemplate failing = new JdbcTemplate() {
            @Override
            public void query(String sql, org.springframework.jdbc.core.RowCallbackHandler rch, Object... args) {
                throw new DataAccessResourceFailureException("down");
            }

            @Override
            public void query(String sql, org.springframework.jdbc.core.RowCallbackHandler rch) {
                throw new DataAccessResourceFailureException("down");
            }
        };
        GrowthMetricsPoller poller = new GrowthMetricsPoller(failing, recorder, Clock.fixed(NOW, ZoneOffset.UTC));

        poller.poll();

        assertThat(recorder.failures).isEqualTo(1);
        assertThat(recorder.polled).isZero();
        assertThat(poller.value("imani_growth_shops", "step", "issued")).isZero();
    }

    @Test
    void ratiosOverFewerThanFiveShopsAreSuppressed() {
        assertThat(GrowthMetricsPoller.suppressed(4, 0.5)).isNaN();
        assertThat(GrowthMetricsPoller.suppressed(5, 0.5)).isEqualTo(0.5);
    }

    static final class Recorder implements GrowthMetricsRecorder {
        final List<String> names = new ArrayList<>();
        final List<String> tags = new ArrayList<>();
        int failures;
        double polled;

        @Override
        public void bind(String name, String description, Supplier<Number> value, String... tagPairs) {
            names.add(name);
            tags.add(String.join(",", tagPairs));
        }

        @Override
        public void polled(double epochSeconds) {
            polled = epochSeconds;
        }

        @Override
        public void pollFailed() {
            failures++;
        }
    }
}
