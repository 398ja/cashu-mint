package xyz.tcheeric.cashu.mint.jpa.service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherWriteOff;
import xyz.tcheeric.cashu.mint.proto.util.QuoteRef;

/**
 * Writes off a voucher quote the customer paid for and never claimed, or reinstates it
 * (imani-support-agent ADR 0019). {@code FUNDED → FAILED} and back; nothing else moves.
 *
 * <p><b>One transaction, the row locked.</b> The quote is read {@code FOR UPDATE}, checked, changed and
 * logged before the lock is released. A wallet claiming at the same moment either takes the row first
 * ({@code FUNDED → ISSUING} by {@code MintTask}'s CAS, and this answers {@code not_eligible}) or finds it
 * {@code FAILED} and gets {@code quote_expired}.
 *
 * <p><b>{@code updated_at} is left as it was.</b> The age is how long the quote has waited for its
 * wallet, which an operator's triage does not change, so a reinstated quote shows as stuck again with
 * its true age. {@code version} is bumped so an optimistic JPA writer holding a stale copy fails.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "cashu.mint.jpa", name = "enabled", havingValue = "true")
public class VoucherWriteOffService implements VoucherWriteOff {

    static final String WRITE_OFF = "WRITE_OFF";
    static final String REINSTATE = "REINSTATE";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration minAge;

    @Autowired
    public VoucherWriteOffService(@Qualifier("mintJpaDataSource") DataSource dataSource,
                                  @Value("${cashu.mint.reconciliation.write-off-min-age:P30D}") Duration minAge) {
        this(new JdbcTemplate(dataSource), new DataSourceTransactionManager(dataSource), Clock.systemUTC(), minAge);
    }

    VoucherWriteOffService(JdbcTemplate jdbc, PlatformTransactionManager txm, Clock clock, Duration minAge) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.minAge = minAge;
        this.tx = new TransactionTemplate(txm);
        this.tx.setTimeout(10);
    }

    @Override
    public Outcome writeOff(String quoteId, String actor, String reason, long expectedCharged) {
        return tx.execute(s -> change(quoteId, actor, reason, expectedCharged, true));
    }

    @Override
    public Outcome reinstate(String quoteId, String actor, String reason, long expectedCharged) {
        return tx.execute(s -> change(quoteId, actor, reason, expectedCharged, false));
    }

    private Outcome change(String quoteId, String actor, String reason, long expectedCharged, boolean writeOff) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT lifecycle_state, charged_amount, unit, updated_at "
                + "FROM voucher_quote WHERE quote_id = ? FOR UPDATE", quoteId);
        if (rows.isEmpty()) {
            return new NotFound();
        }
        Map<String, Object> q = rows.getFirst();
        String state = (String) q.get("lifecycle_state");
        long charged = ((Number) q.get("charged_amount")).longValue();
        String unit = (String) q.get("unit");
        Instant updatedAt = ((Timestamp) q.get("updated_at")).toInstant();
        Instant now = clock.instant();

        if (writeOff) {
            if (!"FUNDED".equals(state)) {
                return new Refused("not_eligible", state, null);
            }
            Instant eligibleAt = updatedAt.plus(minAge);
            if (now.isBefore(eligibleAt)) {
                return new Refused("too_recent", state, eligibleAt);
            }
        } else {
            String last = jdbc.query("SELECT action FROM voucher_quote_write_off WHERE quote_id = ? ORDER BY id DESC LIMIT 1",
                    rs -> rs.next() ? rs.getString(1) : null, quoteId);
            if (!"FAILED".equals(state) || !WRITE_OFF.equals(last)) {
                return new Refused("not_eligible", state, null);
            }
        }
        if (charged != expectedCharged) {
            return new AmountMismatch(charged);
        }

        String to = writeOff ? "FAILED" : "FUNDED";
        int changed = jdbc.update("UPDATE voucher_quote SET lifecycle_state = ?, version = version + 1 "
                + "WHERE quote_id = ? AND lifecycle_state = ?", to, quoteId, state);
        if (changed != 1) {
            // Not reachable under the row lock; refuse rather than log a change that did not happen.
            return new Refused("not_eligible", state, null);
        }
        jdbc.update("INSERT INTO voucher_quote_write_off (quote_id, action, actor, reason, unit, charged_amount, at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)", quoteId, writeOff ? WRITE_OFF : REINSTATE, actor, reason, unit, charged,
                Timestamp.from(now));
        log.info("voucher_quote_{} quote_ref={} unit={} charged={}", writeOff ? "written_off" : "reinstated",
                QuoteRef.of(quoteId), unit, charged);
        return new Done(quoteId, to, now);
    }
}
