package xyz.tcheeric.cashu.mint.rest.spec004;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import javax.sql.DataSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;
import xyz.tcheeric.cashu.mint.jpa.entity.VoucherQuoteEntity;
import xyz.tcheeric.cashu.mint.proto.domain.VoucherLifecycleState;
import xyz.tcheeric.cashu.mint.rest.CashuMintRestApplication;
import xyz.tcheeric.cashu.mint.rest.spec003.support.AbstractVoucherDurableIT;
import xyz.tcheeric.cashu.mint.rest.spec003.support.VoucherTestSupport;

/**
 * imani-support-agent ADR 0021, ticket 66: GET /admin/reconciliation/vouchers/by-voucher/{voucherId}.
 * Each case seeds ids of its own, as the database is shared with other ITs.
 */
@SpringBootTest(classes = CashuMintRestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class VoucherRecordIT extends AbstractVoucherDurableIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PATH = "/admin/reconciliation/vouchers/by-voucher/";
    private static final String READER = "reconciliation-it";
    private static final String READER_PW = "it-recon-password";

    @Value("${local.server.port}")
    int port;

    JdbcTemplate jdbc;

    @Autowired
    void dataSource(@Qualifier("mintJpaDataSource") DataSource ds) {
        this.jdbc = new JdbcTemplate(ds);
    }

    private final RestTemplate rest = new RestTemplate();

    /** An ISSUED, customer-paid quote bound to {@code voucherId} (or unbound when null), with identity and secrets set. */
    private String issuedQuote(String voucherId, String eventId) {
        String fid = VoucherTestSupport.newFundingId();
        voucherFundingJpaRepository.saveAndFlush(VoucherTestSupport.customerPaymentFunding(fid, 100, "phoenixd-it", eventId));
        String qid = VoucherTestSupport.newQuoteId("rec66");
        VoucherQuoteEntity q = VoucherTestSupport.fundedQuote(qid, 1000, fid);
        q.setChargedAmount(100);
        q.setCustomerId("npub1record-pii-" + UUID.randomUUID());
        q.setLifecycleState(VoucherLifecycleState.ISSUED);
        voucherQuoteJpaRepository.saveAndFlush(q);
        jdbc.update("UPDATE voucher_quote SET voucher_id = ?, idempotency_key = ? WHERE quote_id = ?",
                voucherId, "idem-secret-" + UUID.randomUUID(), qid);
        jdbc.update("INSERT INTO voucher_issuance (voucher_quote_id, funding_id, outputs_hash) VALUES (?, ?, ?)",
                qid, fid, "outputs-hash-secret");
        return qid;
    }

    private void redeemed(String voucherId) {
        jdbc.update("INSERT INTO voucher_redemption (voucher_id, cap_sats, redeemed_sats, overspent) VALUES (?, 100, 40, false)",
                voucherId);
        jdbc.update("INSERT INTO voucher_redemption_claim (request_fingerprint, voucher_id, sats, redeemer_digest, state) "
                + "VALUES (?, ?, 40, 'digest-secret', 'CLAIMED')", UUID.randomUUID().toString(), voucherId);
    }

    private static Set<String> keys(JsonNode node) {
        Set<String> keys = new TreeSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    // A bound voucher answers its quote, funding, issuance, redemption, claims and write-offs.
    @Test
    void aVoucherAnswersEverythingTheMintKnows() throws Exception {
        String vid = UUID.randomUUID().toString();
        String event = "evt-" + UUID.randomUUID();
        String qid = issuedQuote(vid, event);
        redeemed(vid);
        jdbc.update("INSERT INTO voucher_quote_write_off (quote_id, action, actor, reason, unit, charged_amount) "
                + "VALUES (?, 'WRITE_OFF', 'npub1op', 'checked with the merchant twice', 'sat', 100)", qid);

        ResponseEntity<String> r = get(PATH + vid, READER, READER_PW);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getHeaders().getCacheControl()).contains("no-store");
        JsonNode b = MAPPER.readTree(r.getBody());
        assertThat(b.get("voucher_id").asText()).isEqualTo(vid);
        assertThat(b.get("matched_on").asText()).isEqualTo("voucher_id");
        assertThat(Instant.parse(b.get("read_at").asText())).isBeforeOrEqualTo(Instant.now());
        assertThat(b.get("quote").get("quote_id").asText()).isEqualTo(qid);
        assertThat(b.get("quote").get("face_value").asLong()).isEqualTo(1000);
        assertThat(b.get("quote").get("charged_amount").asLong()).isEqualTo(100);
        assertThat(b.get("quote").get("lifecycle_state").asText()).isEqualTo("ISSUED");
        assertThat(b.get("funding").get("provider").asText()).isEqualTo("phoenixd-it");
        assertThat(b.get("funding").get("payment_reference").asText()).isEqualTo(event);
        assertThat(b.get("funding").get("amount").asLong()).isEqualTo(100);
        assertThat(b.get("issuance").get("issuance_id").asText()).isEqualTo(vid);
        assertThat(Instant.parse(b.get("issuance").get("issued_at").asText())).isBeforeOrEqualTo(Instant.now());
        assertThat(b.get("redemption").get("cap_sats").asLong()).isEqualTo(100);
        assertThat(b.get("redemption").get("redeemed_sats").asLong()).isEqualTo(40);
        assertThat(b.get("redemption").get("overspent").asBoolean()).isFalse();
        assertThat(b.get("claims")).hasSize(1);
        assertThat(b.get("claims").get(0).get("state").asText()).isEqualTo("CLAIMED");
        assertThat(b.get("write_offs")).hasSize(1);
        assertThat(b.get("write_offs").get(0).get("actor").asText()).isEqualTo("npub1op");
    }

    // The JSON keys are exactly the documented set, and no secret or identity column leaks.
    @Test
    void theAnswerHasExactlyTheDocumentedKeysAndNoSecrets() throws Exception {
        String vid = UUID.randomUUID().toString();
        String qid = issuedQuote(vid, "evt-" + UUID.randomUUID());
        redeemed(vid);
        jdbc.update("INSERT INTO voucher_quote_write_off (quote_id, action, actor, reason, unit, charged_amount) "
                + "VALUES (?, 'WRITE_OFF', 'npub1op', 'checked with the merchant twice', 'sat', 100)", qid);
        String raw = get(PATH + vid, "admin-it", "it-admin-password").getBody();
        JsonNode b = MAPPER.readTree(raw);
        assertThat(keys(b)).containsExactlyInAnyOrder("voucher_id", "matched_on", "read_at", "quote", "funding",
                "issuance", "redemption", "claims", "write_offs");
        assertThat(keys(b.get("quote"))).containsExactlyInAnyOrder("quote_id", "voucher_type", "unit", "face_value",
                "charged_amount", "fee", "lifecycle_state", "created_at", "updated_at");
        assertThat(keys(b.get("funding"))).containsExactlyInAnyOrder("funding_id", "provider", "payment_reference",
                "amount", "unit", "created_at");
        assertThat(keys(b.get("issuance"))).containsExactlyInAnyOrder("issuance_id", "issued_at");
        assertThat(keys(b.get("redemption"))).containsExactlyInAnyOrder("cap_sats", "redeemed_sats", "overspent", "updated_at");
        assertThat(keys(b.get("claims").get(0))).containsExactlyInAnyOrder("sats", "state", "created_at", "updated_at");
        assertThat(keys(b.get("write_offs").get(0))).containsExactlyInAnyOrder("action", "actor", "reason", "at");
        String customer = jdbc.queryForObject("SELECT customer_id FROM voucher_quote WHERE quote_id = ?", String.class, qid);
        String hash = jdbc.queryForObject("SELECT request_hash FROM voucher_quote WHERE quote_id = ?", String.class, qid);
        assertThat(raw).doesNotContain(customer).doesNotContain(hash).doesNotContain("idem-secret")
                .doesNotContain("outputs-hash-secret").doesNotContain("digest-secret").doesNotContain("npub1record-pii")
                .doesNotContain("token").doesNotContain("outputs").doesNotContain("customer_id").doesNotContain("request_hash");
    }

    // A quote created before V20261119_002 has no voucher id and is found by its quote id, with nulls for the missing parts.
    @Test
    void aLegacyQuoteIsFoundByItsQuoteId() throws Exception {
        String qid = VoucherTestSupport.newQuoteId("leg66");
        voucherQuoteJpaRepository.saveAndFlush(VoucherTestSupport.unfundedQuote(qid, 10));
        JsonNode b = MAPPER.readTree(get(PATH + qid, READER, READER_PW).getBody());
        assertThat(b.get("matched_on").asText()).isEqualTo("quote_id");
        assertThat(b.get("quote").get("quote_id").asText()).isEqualTo(qid);
        assertThat(b.get("funding").isNull()).isTrue();
        assertThat(b.get("issuance").isNull()).isTrue();
        assertThat(b.get("redemption").isNull()).isTrue();
        assertThat(b.get("claims")).isEmpty();
        assertThat(b.get("write_offs")).isEmpty();
    }

    // A quote id equal to someone else's voucher id answers that voucher, never the quote with that id.
    @Test
    void aQuoteIdThatIsSomeoneElsesVoucherIdAnswersTheVoucher() throws Exception {
        String shared = "shared-" + UUID.randomUUID().toString().substring(0, 18);
        String owner = issuedQuote(shared, "evt-" + UUID.randomUUID());
        VoucherQuoteEntity other = VoucherTestSupport.unfundedQuote(shared, 10);
        voucherQuoteJpaRepository.saveAndFlush(other);
        JsonNode b = MAPPER.readTree(get(PATH + shared, READER, READER_PW).getBody());
        assertThat(b.get("matched_on").asText()).isEqualTo("voucher_id");
        assertThat(b.get("quote").get("quote_id").asText()).isEqualTo(owner);

        // And a bound quote is not reachable by its own quote id, only by its voucher id.
        String vid = UUID.randomUUID().toString();
        String bound = issuedQuote(vid, "evt-" + UUID.randomUUID());
        assertThat(get(PATH + bound, READER, READER_PW).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // A voucher signed outside the quote flow, known only to the redemption ledger, still answers its cap and claims.
    @Test
    void aVoucherKnownOnlyToTheLedgerAnswersItsRedemption() throws Exception {
        String vid = UUID.randomUUID().toString();
        redeemed(vid);
        ResponseEntity<String> r = get(PATH + vid, READER, READER_PW);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode b = MAPPER.readTree(r.getBody());
        assertThat(b.get("matched_on").asText()).isEqualTo("redemption");
        assertThat(b.get("quote").isNull()).isTrue();
        assertThat(b.get("funding").isNull()).isTrue();
        assertThat(b.get("issuance").isNull()).isTrue();
        assertThat(b.get("redemption").get("redeemed_sats").asLong()).isEqualTo(40);
        assertThat(b.get("claims")).hasSize(1);
        assertThat(b.get("write_offs")).isEmpty();
    }

    // An upper-case UUID finds the lower-case quote, and a ledger row stored upper-case is found too.
    @Test
    void anUpperCaseUuidResolves() throws Exception {
        String vid = UUID.randomUUID().toString();
        String qid = issuedQuote(vid, "evt-" + UUID.randomUUID());
        redeemed(vid.toUpperCase(java.util.Locale.ROOT));
        JsonNode b = MAPPER.readTree(get(PATH + vid.toUpperCase(java.util.Locale.ROOT), READER, READER_PW).getBody());
        assertThat(b.get("matched_on").asText()).isEqualTo("voucher_id");
        assertThat(b.get("voucher_id").asText()).isEqualTo(vid);
        assertThat(b.get("quote").get("quote_id").asText()).isEqualTo(qid);
        assertThat(b.get("redemption").get("cap_sats").asLong()).isEqualTo(100);
        assertThat(b.get("claims")).hasSize(1);
    }

    // A ledger row stored in mixed case is found by the lower, upper and a different mixed spelling.
    @Test
    void aMixedCaseLedgerRowIsFoundByAnySpelling() throws Exception {
        String vid = UUID.randomUUID().toString();
        redeemed(alternatingCase(vid, 0));
        for (String spelling : List.of(vid, vid.toUpperCase(Locale.ROOT), alternatingCase(vid, 1))) {
            ResponseEntity<String> r = get(PATH + spelling, READER, READER_PW);
            assertThat(r.getStatusCode()).as(spelling).isEqualTo(HttpStatus.OK);
            JsonNode b = MAPPER.readTree(r.getBody());
            assertThat(b.get("matched_on").asText()).isEqualTo("redemption");
            assertThat(b.get("redemption").get("redeemed_sats").asLong()).isEqualTo(40);
            assertThat(b.get("claims")).hasSize(1);
        }
    }

    // The ledger read is served by lower(voucher_id) expression indexes, and the planner uses them.
    @Test
    void theLedgerHasLowerVoucherIdIndexesAndTheReadUsesThem() {
        for (String index : List.of("ix_voucher_redemption_lower_voucher", "ix_voucher_redemption_claim_lower_voucher")) {
            String def = jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = ?", String.class, index);
            assertThat(def).contains("lower((voucher_id)::text)");
        }
        String plan = jdbc.execute((java.sql.Connection c) -> {
            try (var st = c.createStatement()) {
                st.execute("SET enable_seqscan = off");
                StringBuilder out = new StringBuilder();
                try (var rs = st.executeQuery("EXPLAIN SELECT 1 FROM voucher_redemption_claim WHERE lower(voucher_id) = 'x'")) {
                    while (rs.next()) {
                        out.append(rs.getString(1)).append('\n');
                    }
                }
                st.execute("RESET enable_seqscan");
                return out.toString();
            }
        });
        assertThat(plan).contains("ix_voucher_redemption_claim_lower_voucher");
    }

    /** {@code id} with letters alternately upper and lower case, starting upper at {@code phase} 0. */
    private static String alternatingCase(String id, int phase) {
        StringBuilder out = new StringBuilder();
        int letter = phase;
        for (char ch : id.toCharArray()) {
            out.append(Character.isLetter(ch) && letter++ % 2 == 0 ? Character.toUpperCase(ch) : ch);
        }
        return out.toString();
    }

    // Unknown, malformed and hostile ids: 404, 400, never a 500 or a match.
    @Test
    void adversarialIdsAreRefusedOrNotFound() {
        ResponseEntity<String> unknown = get(PATH + UUID.randomUUID(), READER, READER_PW);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(unknown.getBody()).contains("\"error\":\"not_found\"");

        ResponseEntity<String> tooLong = get(PATH + "a".repeat(65), READER, READER_PW);
        assertThat(tooLong.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(tooLong.getBody()).contains("\"error\":\"bad_voucher_id\"");
        assertThat(get(PATH + "a".repeat(64), READER, READER_PW).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(getRaw(PATH + "x'%20OR%20'1'='1", READER, READER_PW).getStatusCode())
                .as("a space is not printable here").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(getRaw(PATH + "x'OR'1'='1--", READER, READER_PW).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(getRaw(PATH + "a_b*", READER, READER_PW).getStatusCode()).as("wildcards are literal")
                .isEqualTo(HttpStatus.NOT_FOUND);
        // The servlet firewall refuses an encoded semicolon or percent before the controller is reached.
        assertThat(getRaw(PATH + "x'OR'1'='1;--", READER, READER_PW).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(getRaw(PATH + "%25", READER, READER_PW).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(getRaw(PATH + "a%2Fb", READER, READER_PW).getStatusCode()).as("encoded slash")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM voucher_quote", Long.class)).isNotNull();
    }

    // Reader and ADMIN may read; anonymous is 401; the writer identity and non-GET methods are 403.
    @Test
    void onlyTheReaderAndAdminMayReadAndOnlyByGet() {
        String vid = UUID.randomUUID().toString();
        issuedQuote(vid, "evt-" + UUID.randomUUID());
        assertThat(get(PATH + vid, READER, READER_PW).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(PATH + vid, "admin-it", "it-admin-password").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(PATH + vid, null, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get(PATH + vid, "reconciliation-writer-it", "it-writer-password").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(URI.create(base() + PATH + vid), HttpMethod.POST, READER, READER_PW).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(URI.create(base() + PATH + vid), HttpMethod.DELETE, READER, READER_PW).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    private String base() {
        return "http://localhost:" + port;
    }

    private ResponseEntity<String> get(String path, String user, String pass) {
        return exchange(URI.create(base() + path), HttpMethod.GET, user, pass);
    }

    /** Sends {@code path} exactly as written, with no further encoding. */
    private ResponseEntity<String> getRaw(String path, String user, String pass) {
        return exchange(URI.create(base() + path.replace("'", "%27").replace(";", "%3B")), HttpMethod.GET, user, pass);
    }

    private ResponseEntity<String> exchange(URI uri, HttpMethod method, String user, String pass) {
        HttpHeaders headers = new HttpHeaders();
        if (user != null) {
            headers.setBasicAuth(user, pass, StandardCharsets.UTF_8);
        }
        try {
            return rest.exchange(uri, method, new HttpEntity<>(headers), String.class);
        } catch (HttpStatusCodeException e) {
            return ResponseEntity.status(e.getStatusCode()).body(e.getResponseBodyAsString());
        }
    }
}
