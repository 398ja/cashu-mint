package xyz.tcheeric.cashu.mint.jpa.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherRecordLookup;

/**
 * Everything the mint knows about one voucher (imani-support-agent ADR 0021), in one REPEATABLE READ,
 * read-only transaction so every part describes the same moment.
 *
 * <p>The id is matched on {@code voucher_quote.voucher_id} first. Only when nothing binds it there is it
 * tried as a {@code quote_id}, and then only on a quote without a voucher id: quotes created before
 * V20261119_002 were keyed by their quote id. A quote id that happens to equal another voucher's id
 * therefore never answers for that voucher.
 *
 * <p>A UUID is matched in lower case: {@code VoucherMintQuoteTask} stores {@code voucher_quote.voucher_id}
 * lower-cased, so the unique index serves it. The redemption ledger ({@code VoucherRedemptionLedgerAdapter},
 * fed by {@code VoucherRedemptionCap.claim} with {@code VoucherTerms.voucherId()}) keys rows by the id in
 * the signed voucher secret as written, unnormalised, so a UUID is matched there with
 * {@code lower(voucher_id) = ?}, served by the expression indexes of V20261201_001. Any spelling finds rows
 * stored in any case. Any other id is matched exactly.
 *
 * <p>The ledger is written for any voucher a trusted signer issued, whether or not the mint ever held a
 * quote for it (a stall-issued voucher, for one). When no quote matches but the ledger knows the id, the
 * answer is the redemption and claims alone, {@code matched_on = "redemption"}.
 *
 * <p>Every column is selected by name. The token, outputs, signatures, customer id, request hash and
 * idempotency key are never read.
 */
@Component
@ConditionalOnProperty(prefix = "cashu.mint.jpa", name = "enabled", havingValue = "true")
public class VoucherRecordReader implements VoucherRecordLookup {

    static final int TIMEOUT_SECONDS = 10;

    private static final Pattern UUID_SHAPE =
            Pattern.compile("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}");

    private static final String QUOTE_COLUMNS = """
            SELECT q.quote_id, q.voucher_type, q.unit, q.face_value, q.charged_amount, q.fee,
                   q.lifecycle_state, q.created_at, q.updated_at, q.funding_id
              FROM voucher_quote q
            """;

    private static final String BY_VOUCHER_ID = QUOTE_COLUMNS + " WHERE q.voucher_id = ?";
    private static final String BY_LEGACY_QUOTE_ID = QUOTE_COLUMNS + " WHERE q.quote_id = ? AND q.voucher_id IS NULL";

    private static final String FUNDING = """
            SELECT f.funding_id, f.amount, f.unit, f.created_at,
                   COALESCE(c.provider, f.funding_source) AS provider,
                   COALESCE(c.provider_event_id, d.merchant_debit_id, o.iou_id) AS payment_reference
              FROM voucher_funding f
              LEFT JOIN customer_payment_funding c ON c.funding_id = f.funding_id
              LEFT JOIN merchant_debit_funding d ON d.funding_id = f.funding_id
              LEFT JOIN merchant_iou_funding o ON o.funding_id = f.funding_id
             WHERE f.funding_id = ?
            """;

    private static final String ISSUANCE = "SELECT i.issued_at FROM voucher_issuance i WHERE i.voucher_quote_id = ?";

    private static final String REDEMPTION_COLUMNS =
            "SELECT r.cap_sats, r.redeemed_sats, r.overspent, r.updated_at FROM voucher_redemption r WHERE ";
    private static final String REDEMPTION_ORDER = " ORDER BY r.updated_at DESC LIMIT 1";
    static final String REDEMPTION_EXACT = REDEMPTION_COLUMNS + "r.voucher_id = ?" + REDEMPTION_ORDER;
    static final String REDEMPTION_ANY_CASE = REDEMPTION_COLUMNS + "lower(r.voucher_id) = ?" + REDEMPTION_ORDER;

    private static final String CLAIMS_COLUMNS =
            "SELECT c.sats, c.state, c.created_at, c.updated_at FROM voucher_redemption_claim c WHERE ";
    private static final String CLAIMS_ORDER = " ORDER BY c.created_at, c.request_fingerprint";
    static final String CLAIMS_EXACT = CLAIMS_COLUMNS + "c.voucher_id = ?" + CLAIMS_ORDER;
    static final String CLAIMS_ANY_CASE = CLAIMS_COLUMNS + "lower(c.voucher_id) = ?" + CLAIMS_ORDER;

    private static final String WRITE_OFFS = """
            SELECT w.action, w.actor, w.reason, w.at FROM voucher_quote_write_off w WHERE w.quote_id = ? ORDER BY w.id
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Autowired
    public VoucherRecordReader(@Qualifier("mintJpaDataSource") DataSource dataSource) {
        this(new JdbcTemplate(dataSource), new DataSourceTransactionManager(dataSource), Clock.systemUTC());
    }

    VoucherRecordReader(JdbcTemplate jdbc, PlatformTransactionManager txm, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.tx = new TransactionTemplate(txm);
        this.tx.setReadOnly(true);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.tx.setTimeout(TIMEOUT_SECONDS);
    }

    /** The transaction every lookup runs in; exposed so tests can assert its settings. */
    TransactionDefinition transactionDefinition() {
        return tx;
    }

    @Override
    public Optional<VoucherRecord> find(String voucherId) {
        return tx.execute(status -> findIn(voucherId));
    }

    private Optional<VoucherRecord> findIn(String requestedId) {
        String voucherId = canonical(requestedId);
        Optional<MatchedQuote> matched = firstQuote(BY_VOUCHER_ID, voucherId, MatchedOn.VOUCHER_ID)
                .or(() -> firstQuote(BY_LEGACY_QUOTE_ID, voucherId, MatchedOn.QUOTE_ID));
        if (matched.isPresent()) {
            return matched.map(m -> withQuote(voucherId, m));
        }
        return ledgerOnly(voucherId);
    }

    /** A UUID in lower case, as the mint stores it on the quote; any other id exactly as given. */
    static String canonical(String voucherId) {
        return isUuid(voucherId) ? voucherId.toLowerCase(Locale.ROOT) : voucherId;
    }

    private static boolean isUuid(String voucherId) {
        return UUID_SHAPE.matcher(voucherId).matches();
    }

    private VoucherRecord withQuote(String voucherId, MatchedQuote m) {
        String quoteId = m.quote().quoteId();
        Funding funding = m.fundingId() == null ? null
                : first(jdbc.query(FUNDING, VoucherRecordReader::funding, m.fundingId()));
        Issuance issuance = first(jdbc.query(ISSUANCE,
                (rs, i) -> new Issuance(voucherId, instant(rs, "issued_at")), quoteId));
        List<WriteOffEntry> writeOffs = jdbc.query(WRITE_OFFS, (rs, i) -> new WriteOffEntry(rs.getString("action"),
                rs.getString("actor"), rs.getString("reason"), instant(rs, "at")), quoteId);
        return new VoucherRecord(voucherId, m.matchedOn(), clock.instant(), m.quote(), funding, issuance,
                redemption(voucherId), claims(voucherId), writeOffs);
    }

    /** A voucher signed outside the mint's quote flow, known only to the redemption ledger. */
    private Optional<VoucherRecord> ledgerOnly(String voucherId) {
        Redemption redemption = redemption(voucherId);
        List<Claim> claims = claims(voucherId);
        if (redemption == null && claims.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new VoucherRecord(voucherId, MatchedOn.REDEMPTION, clock.instant(), null, null, null,
                redemption, claims, List.of()));
    }

    private Redemption redemption(String voucherId) {
        String sql = isUuid(voucherId) ? REDEMPTION_ANY_CASE : REDEMPTION_EXACT;
        return first(jdbc.query(sql, VoucherRecordReader::redemption, voucherId));
    }

    private List<Claim> claims(String voucherId) {
        String sql = isUuid(voucherId) ? CLAIMS_ANY_CASE : CLAIMS_EXACT;
        return jdbc.query(sql, (rs, i) -> new Claim(rs.getLong("sats"), rs.getString("state"),
                instant(rs, "created_at"), instant(rs, "updated_at")), voucherId);
    }

    private record MatchedQuote(Quote quote, String fundingId, MatchedOn matchedOn) {
    }

    private Optional<MatchedQuote> firstQuote(String sql, String id, MatchedOn matchedOn) {
        RowMapper<MatchedQuote> mapper = (rs, i) -> new MatchedQuote(quote(rs), rs.getString("funding_id"), matchedOn);
        return Optional.ofNullable(first(jdbc.query(sql, mapper, id)));
    }

    private static Quote quote(ResultSet rs) throws SQLException {
        return new Quote(rs.getString("quote_id"), rs.getString("voucher_type"), rs.getString("unit"),
                rs.getLong("face_value"), rs.getLong("charged_amount"), rs.getLong("fee"), rs.getString("lifecycle_state"),
                instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private static Funding funding(ResultSet rs, int row) throws SQLException {
        return new Funding(rs.getString("funding_id"), rs.getString("provider"), rs.getString("payment_reference"),
                rs.getLong("amount"), rs.getString("unit"), instant(rs, "created_at"));
    }

    private static Redemption redemption(ResultSet rs, int row) throws SQLException {
        long cap = rs.getLong("cap_sats");
        Long capSats = rs.wasNull() ? null : cap;
        return new Redemption(capSats, rs.getLong("redeemed_sats"), rs.getBoolean("overspent"), instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private static <T> T first(List<T> rows) {
        return rows.isEmpty() ? null : rows.get(0);
    }
}
