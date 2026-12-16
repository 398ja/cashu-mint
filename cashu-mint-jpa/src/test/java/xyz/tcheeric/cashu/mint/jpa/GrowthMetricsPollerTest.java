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
    void everyStatementHasAQueryTimeoutAndSeriesReadNaNUntilTheFirstPoll() {
        JdbcTemplate jdbc = new JdbcTemplate();
        GrowthMetricsPoller poller = new GrowthMetricsPoller(jdbc, new Recorder(), Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(jdbc.getQueryTimeout()).isEqualTo(GrowthMetricsPoller.QUERY_TIMEOUT_SECONDS).isEqualTo(10);
        assertThat(poller.value("imani_growth_shops", "step", "issued")).isNaN();
        assertThat(poller.value("imani_growth_redeemers", "redemptions", "1")).isNaN();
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
        // Never polled successfully: still NaN, not a fake zero.
        assertThat(poller.value("imani_growth_shops", "step", "issued")).isNaN();
    }

    @Test
    void ratiosOverFewerThanFiveShopsAreSuppressed() {
        assertThat(GrowthMetricsPoller.suppressed(4, 0.5)).isNaN();
        assertThat(GrowthMetricsPoller.suppressed(5, 0.5)).isEqualTo(0.5);
    }

    @Test
    void mapsEveryQueryRowIntoItsGauges() throws Exception {
        java.sql.ResultSet rs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        org.mockito.Mockito.when(rs.getLong(org.mockito.ArgumentMatchers.anyInt())).thenReturn(6L);
        org.mockito.Mockito.when(rs.getDouble(org.mockito.ArgumentMatchers.anyInt())).thenReturn(0.25);
        org.mockito.Mockito.when(rs.wasNull()).thenReturn(false);
        org.mockito.Mockito.when(rs.getString(1)).thenReturn("eur");
        Recorder recorder = new Recorder();
        GrowthMetricsPoller poller = new GrowthMetricsPoller(oneRow(rs), recorder, Clock.fixed(NOW, ZoneOffset.UTC));

        poller.poll();

        assertThat(recorder.failures).isZero();
        assertThat(recorder.polled).isEqualTo(NOW.getEpochSecond());
        assertThat(poller.value("imani_growth_shops", "step", "issued")).isEqualTo(6.0);
        assertThat(poller.value("imani_growth_cohort_retention", "age", "4w")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_redemption_top5_share", "measure", "count")).isEqualTo(0.25);
        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "issued")).isEqualTo(6.0);
        assertThat(poller.value("imani_growth_voucher_redemption_seconds", "milestone", "full", "quantile", "0.5"))
                .isEqualTo(0.25);
    }

    @Test
    void sqlNullReadsNaN() {
        java.sql.ResultSet rs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        try {
            org.mockito.Mockito.when(rs.wasNull()).thenReturn(true);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        GrowthMetricsPoller poller = new GrowthMetricsPoller(oneRow(rs), new Recorder(), Clock.fixed(NOW, ZoneOffset.UTC));

        poller.poll();

        assertThat(poller.value("imani_growth_first_redemption_seconds", "quantile", "0.5")).isNaN();
    }

    /** A JdbcTemplate that hands every query the same single row. */
    private static JdbcTemplate oneRow(java.sql.ResultSet rs) {
        return new JdbcTemplate() {
            @Override
            public void query(String sql, org.springframework.jdbc.core.RowCallbackHandler rch, Object... args) {
                try {
                    rch.processRow(rs);
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e);
                }
            }

            @Override
            public void query(String sql, org.springframework.jdbc.core.RowCallbackHandler rch) {
                query(sql, rch, new Object[0]);
            }
        };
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
