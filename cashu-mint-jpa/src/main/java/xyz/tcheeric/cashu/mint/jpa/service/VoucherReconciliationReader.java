package xyz.tcheeric.cashu.mint.jpa.service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherReconciliation;

/**
 * Do the voucher numbers add up (imani-support-agent ADR 0018).
 *
 * <p><b>What "funded" is compared with.</b> A funding row records what the customer was CHARGED,
 * so the invariant is {@code voucher_funding.amount = voucher_quote.charged_amount}, in the quote's
 * unit. It is NOT the face value: {@code face_value} is the voucher's token amount, which differs
 * from the charge by the issuance ratio. Grafana's "Issued vs funded total" panel compares face with
 * funding and so never agrees on real data (staging, 2026-11-29: 21,530,792 face against 2,152,625
 * funded for 3,929 vouchers, every one of them correctly funded). Face is reported here, but only
 * as information.
 *
 * <p>Per unit, never summed across units. Read-only, and nothing identifying: quote ids, units,
 * amounts, states and times only. Lists are capped and say when they were cut.
 */
@Component
@ConditionalOnProperty(prefix = "cashu.mint.jpa", name = "enabled", havingValue = "true")
public class VoucherReconciliationReader implements VoucherReconciliation {

    static final int DEFAULT_LIMIT = 200;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Autowired
    public VoucherReconciliationReader(@Qualifier("mintJpaDataSource") DataSource dataSource) {
        this(new JdbcTemplate(dataSource), Clock.systemUTC());
    }

    VoucherReconciliationReader(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Override
    public Answer read(Duration stuckAfter, int limit) {
        int cap = Math.max(1, Math.min(limit, 1000));
        Instant now = clock.instant();
        Timestamp before = Timestamp.from(now.minus(stuckAfter));

        // A quote's funding counts only when it is in the quote's unit, so a unit mix-up shows as a
        // difference rather than cancelling out.
        List<UnitTotals> totals = jdbc.query("""
                SELECT q.unit,
                       COUNT(*) AS issued_count,
                       COALESCE(SUM(q.face_value), 0) AS face,
                       COALESCE(SUM(q.charged_amount), 0) AS charged,
                       COALESCE(SUM(CASE WHEN f.unit = q.unit THEN f.amount ELSE 0 END), 0) AS funded,
                       COUNT(*) FILTER (WHERE f.funding_id IS NULL OR f.unit <> q.unit OR f.amount <> q.charged_amount) AS mismatched
                  FROM voucher_quote q
                  LEFT JOIN voucher_funding f ON f.funding_id = q.funding_id
                 WHERE q.lifecycle_state = 'ISSUED'
                 GROUP BY q.unit
                 ORDER BY q.unit
                """, (rs, i) -> {
            long charged = rs.getLong("charged");
            long funded = rs.getLong("funded");
            return new UnitTotals(rs.getString("unit"), rs.getLong("issued_count"), rs.getLong("face"), charged, funded,
                    charged - funded, rs.getLong("mismatched"));
        });

        String findingWhere = """
                  FROM voucher_quote q
                  LEFT JOIN voucher_funding f ON f.funding_id = q.funding_id
                 WHERE q.lifecycle_state = 'ISSUED'
                   AND (f.funding_id IS NULL OR f.unit <> q.unit OR f.amount <> q.charged_amount)
                """;
        Long orphans = jdbc.queryForObject("SELECT COUNT(*) " + findingWhere + " AND f.funding_id IS NULL", Long.class);
        Long findingTotal = jdbc.queryForObject("SELECT COUNT(*) " + findingWhere, Long.class);
        List<Finding> findings = jdbc.query("""
                SELECT q.quote_id, q.unit, q.face_value, q.charged_amount, f.amount, f.unit AS funding_unit,
                       f.funding_id IS NULL AS orphan, q.updated_at
                """ + findingWhere + " ORDER BY q.updated_at DESC, q.quote_id LIMIT ?", (rs, i) -> {
            boolean orphan = rs.getBoolean("orphan");
            String fundingUnit = rs.getString("funding_unit");
            String problem = orphan ? "no_funding"
                    : !rs.getString("unit").equals(fundingUnit) ? "unit_mismatch" : "amount_mismatch";
            return new Finding(rs.getString("quote_id"), rs.getString("unit"), rs.getLong("face_value"),
                    rs.getLong("charged_amount"), orphan ? null : rs.getLong("amount"), fundingUnit, problem,
                    rs.getTimestamp("updated_at").toInstant());
        }, cap);

        String stuckWhere = " FROM voucher_quote WHERE lifecycle_state IN ('UNFUNDED', 'FUNDED', 'ISSUING') AND updated_at < ?";
        Long stuckTotal = jdbc.queryForObject("SELECT COUNT(*)" + stuckWhere, Long.class, before);
        List<Stuck> stuck = jdbc.query("SELECT quote_id, unit, face_value, charged_amount, lifecycle_state, updated_at"
                + stuckWhere + " ORDER BY updated_at, quote_id LIMIT ?", (rs, i) -> new Stuck(rs.getString("quote_id"),
                rs.getString("unit"), rs.getLong("face_value"), rs.getLong("charged_amount"), rs.getString("lifecycle_state"),
                rs.getTimestamp("updated_at").toInstant()), before, cap);

        List<Purge> purges = jdbc.query("SELECT purged_at, rows_purged, aud_rows_purged, duration_ms FROM voucher_quote_purge_log "
                + "ORDER BY purged_at DESC LIMIT 7", (rs, i) -> new Purge(rs.getTimestamp("purged_at").toInstant(),
                rs.getLong("rows_purged"), rs.getLong("aud_rows_purged"), rs.getLong("duration_ms")));

        long ft = findingTotal == null ? 0 : findingTotal;
        long st = stuckTotal == null ? 0 : stuckTotal;
        long oc = orphans == null ? 0 : orphans;
        return new Answer(now, stuckAfter.toSeconds(), totals, oc, ft - oc, findings, ft > findings.size(),
                st, stuck, st > stuck.size(), purges);
    }
}
