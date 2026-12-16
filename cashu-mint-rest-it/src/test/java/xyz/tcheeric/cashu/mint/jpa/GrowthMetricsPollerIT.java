package xyz.tcheeric.cashu.mint.jpa;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import xyz.tcheeric.cashu.mint.proto.metrics.GrowthMetricsRecorder;
import xyz.tcheeric.cashu.mint.rest.spec001.AbstractMintDurableIT;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * imani-deploy#684: the growth gauges against the real schema, on a seeded set of shops,
 * vouchers and redemptions whose expected aggregates are worked out by hand below.
 */
@TestPropertySource(properties = "cashu.mint.growth-metrics.poll-interval=PT1H")
class GrowthMetricsPollerIT extends AbstractMintDurableIT {

    private static final Instant NOW = Instant.parse("2026-12-14T12:00:00Z");

    @Autowired
    @Qualifier("mintJpaDataSource")
    DataSource dataSource;

    JdbcTemplate jdbc;
    CapturingRecorder recorder;
    GrowthMetricsPoller poller;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        clean();
        recorder = new CapturingRecorder();
        poller = new GrowthMetricsPoller(jdbc, recorder, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM voucher_redemption_claim");
        jdbc.update("DELETE FROM voucher_redemption");
        jdbc.update("DELETE FROM voucher_quote_aud");
        jdbc.update("DELETE FROM voucher_quote");
    }

    @Test
    void emptyDatabaseReadsRealZerosAndSuppressedRatios() {
        poller.poll();

        assertThat(poller.value("imani_growth_shops", "step", "issued")).isZero();
        assertThat(poller.value("imani_growth_redeemers", "redemptions", "4+")).isZero();
        assertThat(poller.value("imani_growth_cohort_retention", "age", "4w")).isNaN();
        assertThat(poller.value("imani_growth_redemption_top5_share", "measure", "count")).isNaN();
        assertThat(recorder.polled).isEqualTo(NOW.getEpochSecond());
        assertThat(recorder.failures).isZero();
    }

    @Test
    void aggregatesTheSeededFunnelLifecycleAndActivity() {
        // shop-a: issued 40 days ago, redeemed 2 days later in two parts (fully), active this week.
        voucher("qa1", "va1", "shop-a", "eur", 1000, "ISSUED", days(40));
        claim("ca1", "va1", 300, "wallet-1", days(38));
        claim("ca2", "va1", 700, "wallet-1", days(1));
        redemption("va1", 1000, 1000, days(1));
        // shop-b: issued 35 days ago, never redeemed, expired unspent: stalled and breakage.
        voucher("qb1", "vb1", "shop-b", "eur", 500, "EXPIRED", days(35));
        // shop-c: issued 3 days ago, redeemed once a day later; a given-back claim does not count.
        voucher("qc1", "vc1", "shop-c", "eur", 200, "ISSUED", days(3));
        claim("cc1", "vc1", 50, "wallet-2", days(2));
        claim("cc2", "vc1", 50, "wallet-3", days(2), "GIVEN_BACK");
        redemption("vc1", 200, 50, days(2));
        // An unfunded quote is not an issued voucher.
        voucher("qd1", "vd1", "shop-d", "eur", 900, "UNFUNDED", days(1));

        poller.poll();

        assertThat(poller.value("imani_growth_shops", "step", "issued")).isEqualTo(3.0);
        assertThat(poller.value("imani_growth_shops", "step", "redeemed")).isEqualTo(2.0);
        assertThat(poller.value("imani_growth_shops_stalled", "reason", "issued_no_redemption_30d")).isEqualTo(1.0);
        // First issue to first redemption: shop-a 2 days, shop-c 1 day.
        assertThat(poller.value("imani_growth_first_redemption_seconds", "quantile", "0.5"))
                .isEqualTo((double) Duration.ofHours(36).toSeconds());

        assertThat(poller.value("imani_growth_shops_active", "window", "7d")).isEqualTo(2.0);
        assertThat(poller.value("imani_growth_shops_active", "window", "28d")).isEqualTo(2.0);
        // shop-b first active exactly 35 days ago: the 4w cohort is [35d ago, 28d ago), so it is in it,
        // alone, and its retention is suppressed.
        assertThat(poller.value("imani_growth_cohort_shops", "age", "4w")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_cohort_retention", "age", "4w")).isNaN();
        assertThat(poller.value("imani_growth_cohort_shops", "age", "8w")).isEqualTo(0.0);

        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "issued")).isEqualTo(3.0);
        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "expired_unspent")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "redeemed")).isEqualTo(2.0);
        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "redeemed_fully")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "redeemed_in_parts")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_voucher_face_value", "unit", "eur", "state", "issued")).isEqualTo(1700.0);
        assertThat(poller.value("imani_growth_voucher_face_value", "unit", "eur", "state", "expired_unspent"))
                .isEqualTo(500.0);

        // Fewer than five redeeming shops: concentration is suppressed, the base is shown.
        assertThat(poller.value("imani_growth_redeeming_shops")).isEqualTo(2.0);
        assertThat(poller.value("imani_growth_redemption_top5_share", "measure", "value")).isNaN();

        assertThat(poller.value("imani_growth_redeemers", "redemptions", "1")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_redeemers", "redemptions", "2-3")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_redeemers", "redemptions", "4+")).isEqualTo(0.0);
    }

    @Test
    void aLedgerIdWrittenUpperCaseStillMatchesItsLowerCasedQuote() {
        // voucher_quote keeps the id lower-cased; the ledger keeps it as written in the signed secret.
        voucher("qu1", "0a1b2c3d-eeee-4fff-8aaa-bbbbccccdddd", "shop-u", "eur", 400, "EXPIRED", days(10));
        claim("cu1", "0A1B2C3D-EEEE-4FFF-8AAA-BBBBCCCCDDDD", 150, "wallet-u", days(9));
        claim("cu2", "0A1B2C3D-EEEE-4FFF-8AAA-BBBBCCCCDDDD", 250, "wallet-u", days(8));
        redemption("0A1B2C3D-EEEE-4FFF-8AAA-BBBBCCCCDDDD", 400, 400, days(8));

        poller.poll();

        assertThat(poller.value("imani_growth_shops", "step", "redeemed")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "redeemed")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "redeemed_in_parts")).isEqualTo(1.0);
        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "redeemed_fully")).isEqualTo(1.0);
        // Redeemed, so not breakage even though the quote expired.
        assertThat(poller.value("imani_growth_vouchers", "unit", "eur", "state", "expired_unspent")).isZero();
        assertThat(poller.value("imani_growth_voucher_face_value", "unit", "eur", "state", "expired_unspent")).isZero();
        assertThat(poller.value("imani_growth_voucher_redemption_seconds", "milestone", "full", "quantile", "0.5"))
                .isEqualTo((double) Duration.ofDays(2).toSeconds());
    }

    @Test
    void noLabelEverCarriesAnIdentifier() {
        voucher("qa1", "va1", "shop-secret", "eur", 1000, "ISSUED", days(3));
        claim("ca1", "va1", 300, "wallet-secret", days(1));

        poller.poll();

        assertThat(recorder.tags).allSatisfy(tag ->
                assertThat(tag).doesNotContain("secret").doesNotContain("va1").doesNotContain("qa1"));
    }

    private Instant days(int ago) {
        return NOW.minus(Duration.ofDays(ago));
    }

    private void voucher(String quoteId, String voucherId, String merchant, String unit, long face, String state,
                         Instant at) {
        jdbc.update("INSERT INTO voucher_quote (quote_id, voucher_type, face_value, charged_amount, fee, unit,"
                        + " merchant_id, lifecycle_state, request_hash, created_at, updated_at, voucher_id)"
                        + " VALUES (?, 'GIFT', ?, ?, 0, ?, ?, ?, 'h', ?, ?, ?)",
                quoteId, face, face, unit, merchant, state, Timestamp.from(at), Timestamp.from(at), voucherId);
    }

    private void claim(String fingerprint, String voucherId, long sats, String redeemer, Instant at) {
        claim(fingerprint, voucherId, sats, redeemer, at, "CLAIMED");
    }

    private void claim(String fingerprint, String voucherId, long sats, String redeemer, Instant at, String state) {
        jdbc.update("INSERT INTO voucher_redemption_claim (request_fingerprint, voucher_id, sats, redeemer_digest,"
                        + " state, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                fingerprint, voucherId, sats, redeemer, state, Timestamp.from(at), Timestamp.from(at));
    }

    private void redemption(String voucherId, long cap, long redeemed, Instant updated) {
        jdbc.update("INSERT INTO voucher_redemption (voucher_id, cap_sats, redeemed_sats, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?)", voucherId, cap, redeemed, Timestamp.from(updated), Timestamp.from(updated));
    }

    static final class CapturingRecorder implements GrowthMetricsRecorder {
        final List<String> tags = new ArrayList<>();
        double polled;
        int failures;

        @Override
        public void bind(String name, String description, Supplier<Number> value, String... tagPairs) {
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
