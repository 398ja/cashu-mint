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
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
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

    /**
     * Every ISSUED quote once, with its funding when that funding is in the quote's unit, and whether
     * that funding row also backs another ISSUED quote. A funding row is COUNTED once only, against the
     * lowest quote id that names it, so two vouchers riding on one payment show as a shortfall rather
     * than as twice the money. {@code share_count} is over ISSUED quotes only.
     */
    private static final String ISSUED = """
            WITH issued AS (
                SELECT q.quote_id, q.unit, q.face_value, q.charged_amount, q.updated_at, q.funding_id,
                       f.funding_id AS f_id, f.unit AS f_unit, f.amount AS f_amount,
                       COUNT(*) OVER (PARTITION BY q.funding_id) AS share_count,
                       ROW_NUMBER() OVER (PARTITION BY q.funding_id ORDER BY q.quote_id) AS share_rank
                  FROM voucher_quote q
                  LEFT JOIN voucher_funding f ON f.funding_id = q.funding_id
                 WHERE q.lifecycle_state = 'ISSUED'
            ), judged AS (
                SELECT i.*,
                       CASE WHEN i.f_id IS NULL THEN 'no_funding'
                            WHEN i.f_unit <> i.unit THEN 'unit_mismatch'
                            WHEN i.f_amount <> i.charged_amount THEN 'amount_mismatch'
                            WHEN i.share_count > 1 THEN 'shared_funding'
                       END AS problem,
                       CASE WHEN i.f_id IS NOT NULL AND i.f_unit = i.unit AND i.share_rank = 1 THEN i.f_amount ELSE 0 END AS counted
                  FROM issued i
            )
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Autowired
    public VoucherReconciliationReader(@Qualifier("mintJpaDataSource") DataSource dataSource) {
        this(new JdbcTemplate(dataSource), new DataSourceTransactionManager(dataSource), Clock.systemUTC());
    }

    VoucherReconciliationReader(JdbcTemplate jdbc, PlatformTransactionManager txm, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
        // One snapshot for every query, so the counts, the rows and the totals describe the same moment.
        // Without it a voucher issued between two queries could be in the totals and not the findings.
        this.tx = new TransactionTemplate(txm);
        this.tx.setReadOnly(true);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.tx.setTimeout(10);
    }

    @Override
    public Answer read(Duration stuckAfter, int limit) {
        int cap = Math.max(1, Math.min(limit, 1000));
        Instant now = clock.instant();
        Timestamp before = Timestamp.from(now.minus(stuckAfter));
        return tx.execute(status -> readIn(now, before, stuckAfter, cap));
    }

    private Answer readIn(Instant now, Timestamp before, Duration stuckAfter, int cap) {
        List<UnitTotals> totals = jdbc.query(ISSUED + """
                SELECT unit, COUNT(*) AS issued_count, COALESCE(SUM(face_value), 0) AS face,
                       COALESCE(SUM(charged_amount), 0) AS charged, COALESCE(SUM(counted), 0) AS funded,
                       COUNT(problem) AS mismatched
                  FROM judged GROUP BY unit ORDER BY unit
                """, (rs, i) -> {
            long charged = rs.getLong("charged");
            long funded = rs.getLong("funded");
            return new UnitTotals(rs.getString("unit"), rs.getLong("issued_count"), rs.getLong("face"), charged, funded,
                    charged - funded, rs.getLong("mismatched"));
        });

        long[] counts = jdbc.queryForObject(ISSUED + """
                SELECT COUNT(*) FILTER (WHERE problem = 'no_funding') AS orphans, COUNT(problem) AS total FROM judged
                """, (rs, i) -> new long[] {rs.getLong("orphans"), rs.getLong("total")});
        List<Finding> findings = jdbc.query(ISSUED + """
                SELECT quote_id, unit, face_value, charged_amount, f_amount, f_unit, problem, updated_at
                  FROM judged WHERE problem IS NOT NULL ORDER BY updated_at DESC, quote_id LIMIT ?
                """, (rs, i) -> {
            String problem = rs.getString("problem");
            boolean orphan = "no_funding".equals(problem);
            return new Finding(rs.getString("quote_id"), rs.getString("unit"), rs.getLong("face_value"),
                    rs.getLong("charged_amount"), orphan ? null : rs.getLong("f_amount"), rs.getString("f_unit"), problem,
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

        long oc = counts[0];
        long ft = counts[1];
        long st = stuckTotal == null ? 0 : stuckTotal;
        return new Answer(now, stuckAfter.toSeconds(), totals, oc, ft - oc, findings, ft > findings.size(),
                st, stuck, st > stuck.size(), purges);
    }
}
