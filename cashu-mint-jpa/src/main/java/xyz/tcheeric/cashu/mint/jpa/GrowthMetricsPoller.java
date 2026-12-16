package xyz.tcheeric.cashu.mint.jpa;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import xyz.tcheeric.cashu.mint.proto.metrics.GrowthMetricsRecorder;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Growth and activation gauges for the Grafana "Growth &amp; activation" dashboard (imani-deploy#684),
 * re-derived every poll from voucher data the mint already holds: {@code voucher_quote},
 * {@code voucher_issuance}, {@code voucher_redemption} and {@code voucher_redemption_claim}.
 *
 * <h2>Privacy</h2>
 * Aggregates only. {@code merchant_id} and {@code redeemer_digest} are grouped on inside the
 * database and never leave it: no label carries an identifier, only closed sets and the voucher
 * {@code unit}. Ratios computed over fewer than {@link #MIN_GROUP} shops read NaN (small-number
 * suppression, the dashboard is screen-shared). No new data is collected.
 *
 * <h2>Definitions</h2>
 * <ul>
 *   <li>An <b>issued</b> voucher is a quote in {@code ISSUED} or {@code EXPIRED} with a merchant, issued
 *       at {@code voucher_issuance.issued_at} (else the quote's {@code created_at}).</li>
 *   <li>A <b>redemption</b> is a {@code voucher_redemption_claim} still {@code CLAIMED}: given-back and
 *       released claims were undone and do not count. It belongs to the issuing shop.</li>
 *   <li>A shop is <b>active</b> in a window when it issued or was redeemed against in it.</li>
 *   <li>A <b>cohort</b> is the shops whose first activity fell in one week; age 4w is the week
 *       that began 5 weeks ago, and retention is the share of it active in the last 7 days.</li>
 * </ul>
 * Lifetime totals are gauges, so "per week" on the dashboard is {@code delta(...[1w])}.
 *
 * <p>Failure keeps the last values and counts {@code imani_business_metrics_poll_failures_total},
 * so the existing {@code BusinessMetricsStale} alert covers this poller too. Single instance, as
 * {@link InvariantGaugePoller}.
 *
 * <p>{@code voucher_quote.voucher_id} is stored lower-cased, the redemption ledger keeps the id as
 * written in the signed secret, so every ledger-side join lower-cases it. Ledger rows with no quote
 * (stall-issued vouchers) are excluded by the inner join. "Fully redeemed at" is
 * {@code voucher_redemption.updated_at}, which moves if the row is touched later.
 *
 * <p>Every statement has a {@link #QUERY_TIMEOUT_SECONDS} timeout: the poller runs on the shared
 * scheduler thread with the saga and funding reconcilers, and must not hold it on a slow scan.
 * Gauges read NaN until the first successful poll, so a restart shows no value rather than a
 * fake zero that {@code delta()} panels would read as a step.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "cashu.mint.jpa", name = "enabled", havingValue = "true")
public class GrowthMetricsPoller {

    /** Below this many shops a ratio would describe individual shops, so it reads NaN. */
    static final int MIN_GROUP = 5;
    static final Duration STALL_AFTER_ISSUE = Duration.ofDays(30);
    static final Duration WEEK = Duration.ofDays(7);
    /** As {@code VoucherRecordReader.TIMEOUT_SECONDS}. */
    static final int QUERY_TIMEOUT_SECONDS = 10;

    private static final String ISSUED = """
            SELECT vq.merchant_id AS m, vq.voucher_id, vq.unit, vq.face_value, vq.lifecycle_state,
                   COALESCE(vi.issued_at, vq.created_at) AS at
              FROM voucher_quote vq
              LEFT JOIN voucher_issuance vi ON vi.voucher_quote_id = vq.quote_id
             WHERE vq.lifecycle_state IN ('ISSUED', 'EXPIRED') AND vq.merchant_id IS NOT NULL""";

    private static final String CLAIMS = """
            SELECT vq.merchant_id AS m, lower(c.voucher_id) AS voucher_id, c.sats, c.redeemer_digest, c.created_at AS at
              FROM voucher_redemption_claim c
              JOIN voucher_quote vq ON vq.voucher_id = lower(c.voucher_id)
             WHERE c.state = 'CLAIMED' AND vq.merchant_id IS NOT NULL""";

    /** Funnel steps, stalled shops and first issue to first redemption, per shop. */
    static final String SHOPS_SQL = "WITH iss AS (SELECT m, MIN(at) AS first_issue FROM (" + ISSUED + ") i GROUP BY m),"
            + " red AS (SELECT m, MIN(at) AS first_red FROM (" + CLAIMS + ") c GROUP BY m)"
            + " SELECT COUNT(*), COUNT(red.m), COUNT(*) FILTER (WHERE red.m IS NULL AND iss.first_issue < ?),"
            + " percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM red.first_red - iss.first_issue))"
            + "   FILTER (WHERE red.m IS NOT NULL),"
            + " percentile_cont(0.9) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM red.first_red - iss.first_issue))"
            + "   FILTER (WHERE red.m IS NOT NULL)"
            + " FROM iss LEFT JOIN red ON red.m = iss.m";

    /** Active shops (7d, 28d) and the 4w and 8w cohorts with how many of each are active now. */
    static final String ACTIVITY_SQL = "WITH act AS (SELECT m, at FROM (" + ISSUED + ") i UNION ALL SELECT m, at FROM ("
            + CLAIMS + ") c), per AS (SELECT m, MIN(at) AS f, MAX(at) AS l FROM act GROUP BY m)"
            + " SELECT COUNT(*) FILTER (WHERE l >= ?), COUNT(*) FILTER (WHERE l >= ?),"
            + " COUNT(*) FILTER (WHERE f >= ? AND f < ?), COUNT(*) FILTER (WHERE f >= ? AND f < ? AND l >= ?),"
            + " COUNT(*) FILTER (WHERE f >= ? AND f < ?), COUNT(*) FILTER (WHERE f >= ? AND f < ? AND l >= ?)"
            + " FROM per";

    /** Voucher lifecycle per unit: issued, expired unspent (breakage), redeemed, fully and in parts. */
    static final String VOUCHERS_SQL = "WITH cc AS (SELECT voucher_id, COUNT(*) AS n, MIN(at) AS first_at FROM ("
            + CLAIMS + ") c GROUP BY voucher_id)"
            + " SELECT i.unit, COUNT(*), COALESCE(SUM(i.face_value), 0),"
            + " COUNT(*) FILTER (WHERE i.lifecycle_state = 'EXPIRED' AND cc.n IS NULL),"
            + " COALESCE(SUM(i.face_value) FILTER (WHERE i.lifecycle_state = 'EXPIRED' AND cc.n IS NULL), 0),"
            + " COUNT(cc.n), COUNT(*) FILTER (WHERE vr.cap_sats IS NOT NULL AND vr.redeemed_sats >= vr.cap_sats),"
            + " COUNT(*) FILTER (WHERE cc.n > 1)"
            + " FROM (" + ISSUED + ") i LEFT JOIN cc ON cc.voucher_id = i.voucher_id"
            + " LEFT JOIN voucher_redemption vr ON lower(vr.voucher_id) = i.voucher_id GROUP BY i.unit";

    /** Median time from issue to first redemption and to full redemption, per voucher. */
    static final String TIMING_SQL = "WITH cc AS (SELECT voucher_id, MIN(at) AS first_at FROM (" + CLAIMS
            + ") c GROUP BY voucher_id)"
            + " SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM cc.first_at - i.at))"
            + "   FILTER (WHERE cc.first_at IS NOT NULL),"
            + " percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM vr.updated_at - i.at))"
            + "   FILTER (WHERE vr.cap_sats IS NOT NULL AND vr.redeemed_sats >= vr.cap_sats)"
            + " FROM (" + ISSUED + ") i LEFT JOIN cc ON cc.voucher_id = i.voucher_id"
            + " LEFT JOIN voucher_redemption vr ON lower(vr.voucher_id) = i.voucher_id";

    /** Share of redemptions, by count and by value, at the five busiest shops, and how many shops there are. */
    static final String CONCENTRATION_SQL = "WITH per AS (SELECT m, COUNT(*) AS n, SUM(sats) AS v FROM (" + CLAIMS
            + ") c GROUP BY m), r AS (SELECT n, v, ROW_NUMBER() OVER (ORDER BY n DESC) AS rn,"
            + " ROW_NUMBER() OVER (ORDER BY v DESC) AS rv FROM per)"
            + " SELECT COUNT(*), SUM(n) FILTER (WHERE rn <= 5)::float8 / NULLIF(SUM(n), 0),"
            + " SUM(v) FILTER (WHERE rv <= 5)::float8 / NULLIF(SUM(v), 0) FROM r";

    /** Wallets bucketed by how many redemptions they made. The digest is grouped on, never returned. */
    static final String REDEEMERS_SQL = "SELECT CASE WHEN n = 1 THEN '1' WHEN n <= 3 THEN '2-3' ELSE '4+' END, COUNT(*)"
            + " FROM (SELECT redeemer_digest, COUNT(*) AS n FROM (" + CLAIMS + ") c GROUP BY redeemer_digest) w"
            + " GROUP BY 1";

    static final String[] REDEEMER_BUCKETS = {"1", "2-3", "4+"};
    static final String[] VOUCHER_STATES = {"issued", "expired_unspent", "redeemed", "redeemed_fully", "redeemed_in_parts"};

    private final JdbcTemplate jdbc;
    private final GrowthMetricsRecorder recorder;
    private final Clock clock;
    private final Map<String, AtomicReference<Double>> gauges = new ConcurrentHashMap<>();

    @Autowired
    public GrowthMetricsPoller(@Qualifier("mintJpaDataSource") DataSource dataSource,
                               ObjectProvider<GrowthMetricsRecorder> recorder) {
        this(new JdbcTemplate(dataSource), recorder.getIfAvailable(() -> GrowthMetricsRecorder.NO_OP), Clock.systemUTC());
    }

    GrowthMetricsPoller(JdbcTemplate jdbc, GrowthMetricsRecorder recorder, Clock clock) {
        this.jdbc = jdbc;
        this.jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.recorder = recorder;
        this.clock = clock;
        bindFixedGauges();
    }

    /**
     * Bound eagerly so the series exist from startup, but at NaN until the first successful poll:
     * a zero on the dashboard is then always a real zero, never a placeholder.
     */
    private void bindFixedGauges() {
        for (String step : new String[] {"issued", "redeemed"}) {
            gauge("imani_growth_shops", "Shops that reached this activation step", "step", step);
        }
        gauge("imani_growth_shops_stalled", "Shops that issued over 30 days ago and were never redeemed against",
                "reason", "issued_no_redemption_30d");
        for (String q : new String[] {"0.5", "0.9"}) {
            gauge("imani_growth_first_redemption_seconds", "Per shop, first issue to first redemption", "quantile", q);
        }
        for (String w : new String[] {"7d", "28d"}) {
            gauge("imani_growth_shops_active", "Shops that issued or were redeemed against in the window", "window", w);
        }
        for (String age : new String[] {"4w", "8w"}) {
            gauge("imani_growth_cohort_shops", "Shops whose first activity was in the week this many weeks ago", "age", age);
            gauge("imani_growth_cohort_retention", "Share of that cohort active in the last 7 days (NaN under 5 shops)",
                    "age", age);
        }
        for (String milestone : new String[] {"first", "full"}) {
            gauge("imani_growth_voucher_redemption_seconds", "Per voucher, median time from issue to this redemption milestone",
                    "milestone", milestone, "quantile", "0.5");
        }
        gauge("imani_growth_redeeming_shops", "Shops with at least one redemption (concentration base)");
        for (String measure : new String[] {"count", "value"}) {
            gauge("imani_growth_redemption_top5_share", "Share of redemptions at the five busiest shops (NaN under 5 shops)",
                    "measure", measure);
        }
        for (String bucket : REDEEMER_BUCKETS) {
            gauge("imani_growth_redeemers", "Wallets by number of redemptions made", "redemptions", bucket);
        }
    }

    /** Re-derive every gauge. Never throws: a failure keeps the last values and is counted. */
    @Scheduled(fixedDelayString = "${cashu.mint.growth-metrics.poll-interval:PT5M}",
            initialDelayString = "${cashu.mint.growth-metrics.initial-delay:PT30S}")
    public void poll() {
        Instant now = clock.instant();
        try {
            pollShops(now);
            pollActivity(now);
            pollVouchers();
            pollTiming();
            pollConcentration();
            pollRedeemers();
        } catch (RuntimeException e) {
            recorder.pollFailed();
            log.warn("growth_metrics_poll_failed cause={}", e.getClass().getSimpleName());
            return;
        }
        recorder.polled(now.toEpochMilli() / 1000.0);
    }

    private void pollShops(Instant now) {
        jdbc.query(SHOPS_SQL, rs -> {
            set("imani_growth_shops", rs.getLong(1), "step", "issued");
            set("imani_growth_shops", rs.getLong(2), "step", "redeemed");
            set("imani_growth_shops_stalled", rs.getLong(3), "reason", "issued_no_redemption_30d");
            set("imani_growth_first_redemption_seconds", nullable(rs, 4), "quantile", "0.5");
            set("imani_growth_first_redemption_seconds", nullable(rs, 5), "quantile", "0.9");
        }, ts(now.minus(STALL_AFTER_ISSUE)));
    }

    private void pollActivity(Instant now) {
        Object[] args = {ts(now.minus(WEEK)), ts(now.minus(WEEK.multipliedBy(4))),
                ts(now.minus(WEEK.multipliedBy(5))), ts(now.minus(WEEK.multipliedBy(4))),
                ts(now.minus(WEEK.multipliedBy(5))), ts(now.minus(WEEK.multipliedBy(4))), ts(now.minus(WEEK)),
                ts(now.minus(WEEK.multipliedBy(9))), ts(now.minus(WEEK.multipliedBy(8))),
                ts(now.minus(WEEK.multipliedBy(9))), ts(now.minus(WEEK.multipliedBy(8))), ts(now.minus(WEEK))};
        jdbc.query(ACTIVITY_SQL, rs -> {
            set("imani_growth_shops_active", rs.getLong(1), "window", "7d");
            set("imani_growth_shops_active", rs.getLong(2), "window", "28d");
            cohort("4w", rs.getLong(3), rs.getLong(4));
            cohort("8w", rs.getLong(5), rs.getLong(6));
        }, args);
    }

    private void cohort(String age, long size, long active) {
        set("imani_growth_cohort_shops", size, "age", age);
        set("imani_growth_cohort_retention", suppressed(size, (double) active / size), "age", age);
    }

    private void pollVouchers() {
        jdbc.query(VOUCHERS_SQL, rs -> {
            String unit = rs.getString(1);
            set("imani_growth_voucher_face_value", rs.getLong(3), "unit", unit, "state", "issued");
            set("imani_growth_voucher_face_value", rs.getLong(5), "unit", unit, "state", "expired_unspent");
            long[] counts = {rs.getLong(2), rs.getLong(4), rs.getLong(6), rs.getLong(7), rs.getLong(8)};
            for (int i = 0; i < VOUCHER_STATES.length; i++) {
                set("imani_growth_vouchers", counts[i], "unit", unit, "state", VOUCHER_STATES[i]);
            }
        });
    }

    private void pollTiming() {
        jdbc.query(TIMING_SQL, rs -> {
            set("imani_growth_voucher_redemption_seconds", nullable(rs, 1), "milestone", "first", "quantile", "0.5");
            set("imani_growth_voucher_redemption_seconds", nullable(rs, 2), "milestone", "full", "quantile", "0.5");
        });
    }

    private void pollConcentration() {
        jdbc.query(CONCENTRATION_SQL, rs -> {
            long shops = rs.getLong(1);
            set("imani_growth_redeeming_shops", shops);
            set("imani_growth_redemption_top5_share", suppressed(shops, nullable(rs, 2)), "measure", "count");
            set("imani_growth_redemption_top5_share", suppressed(shops, nullable(rs, 3)), "measure", "value");
        });
    }

    private void pollRedeemers() {
        Map<String, Long> seen = new HashMap<>();
        jdbc.query(REDEEMERS_SQL, rs -> {
            seen.put(rs.getString(1), rs.getLong(2));
        });
        for (String bucket : REDEEMER_BUCKETS) {
            set("imani_growth_redeemers", seen.getOrDefault(bucket, 0L), "redemptions", bucket);
        }
    }

    static double suppressed(long base, double ratio) {
        return base < MIN_GROUP ? Double.NaN : ratio;
    }

    private static double nullable(ResultSet rs, int column) throws SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? Double.NaN : value;
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void set(String name, double value, String... tags) {
        gauge(name, null, tags).set(value);
    }

    /** Binds on first sight, so per-unit series appear when a unit first issues. */
    private AtomicReference<Double> gauge(String name, String description, String... tags) {
        return gauges.computeIfAbsent(name + Arrays.toString(tags), key -> {
            AtomicReference<Double> ref = new AtomicReference<>(Double.NaN);
            recorder.bind(name, description != null ? description : name, ref::get, tags);
            return ref;
        });
    }

    /** For tests: the current value of one series, or null if it was never bound. */
    Double value(String name, String... tags) {
        AtomicReference<Double> ref = gauges.get(name + Arrays.toString(tags));
        return ref == null ? null : ref.get();
    }
}
