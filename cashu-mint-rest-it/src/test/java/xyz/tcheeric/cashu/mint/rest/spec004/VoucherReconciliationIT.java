package xyz.tcheeric.cashu.mint.rest.spec004;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import xyz.tcheeric.cashu.mint.rest.spec003.support.AbstractVoucherDurableIT;
import xyz.tcheeric.cashu.mint.rest.spec003.support.VoucherTestSupport;

/**
 * imani-support-agent ADR 0018: GET /admin/reconciliation/vouchers. The database is shared with other
 * ITs, so each case uses a unit of its own and asserts on that unit's totals and its own quote ids.
 */
@SpringBootTest(classes = xyz.tcheeric.cashu.mint.rest.CashuMintRestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class VoucherReconciliationIT extends AbstractVoucherDurableIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PATH = "/admin/reconciliation/vouchers";

    @Value("${local.server.port}")
    int port;

    JdbcTemplate jdbc;

    @Autowired
    void dataSource(@org.springframework.beans.factory.annotation.Qualifier("mintJpaDataSource") javax.sql.DataSource ds) {
        this.jdbc = new JdbcTemplate(ds);
    }

    private final RestTemplate rest = new RestTemplate();

    /** An ISSUED quote: face 10x the charge, as on staging, funded with {@code funded} in {@code fundingUnit}. */
    private String issued(String unit, long charged, Long funded, String fundingUnit) {
        String qid = VoucherTestSupport.newQuoteId("rec");
        String fid = null;
        if (funded != null) {
            fid = VoucherTestSupport.newFundingId();
            var f = VoucherTestSupport.customerPaymentFunding(fid, funded, "rec-it", "evt-" + UUID.randomUUID());
            f.setUnit(fundingUnit);
            voucherFundingJpaRepository.saveAndFlush(f);
        }
        VoucherQuoteEntity q = VoucherTestSupport.unfundedQuote(qid, charged * 10);
        q.setChargedAmount(charged);
        q.setUnit(unit);
        q.setFundingId(fid);
        q.setLifecycleState(VoucherLifecycleState.ISSUED);
        voucherQuoteJpaRepository.saveAndFlush(q);
        return qid;
    }

    private static String unit() {
        return "u" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static JsonNode totalsFor(JsonNode body, String unit) {
        for (JsonNode t : body.get("totals")) {
            if (t.get("unit").asText().equals(unit)) {
                return t;
            }
        }
        throw new AssertionError("no totals for " + unit);
    }

    private static JsonNode finding(JsonNode body, String quoteId) {
        for (JsonNode f : body.get("findings")) {
            if (f.get("quoteId").asText().equals(quoteId)) {
                return f;
            }
        }
        return null;
    }

    @Test
    void balancedUnitComparesFundingWithTheChargeNotTheFace() throws Exception {
        String u = unit();
        String a = issued(u, 100, 100L, u);
        String b = issued(u, 250, 250L, u);
        JsonNode body = read("reconciliation-it", "it-recon-password");
        JsonNode t = totalsFor(body, u);
        assertThat(t.get("issuedCount").asLong()).isEqualTo(2);
        assertThat(t.get("faceValue").asLong()).isEqualTo(3500);
        assertThat(t.get("charged").asLong()).isEqualTo(350);
        assertThat(t.get("funded").asLong()).isEqualTo(350);
        assertThat(t.get("difference").asLong()).isZero();
        assertThat(t.get("mismatched").asLong()).isZero();
        assertThat(finding(body, a)).isNull();
        assertThat(finding(body, b)).isNull();
    }

    @Test
    void orphansAndMismatchesAreListedAndUnitsAreNeverSummed() throws Exception {
        String u = unit();
        String other = unit();
        String orphan = issued(u, 100, null, null);
        String short_ = issued(u, 100, 90L, u);
        String wrongUnit = issued(u, 100, 100L, other);
        issued(other, 40, 40L, other);
        JsonNode body = read("admin-it", "it-admin-password");

        JsonNode t = totalsFor(body, u);
        assertThat(t.get("charged").asLong()).isEqualTo(300);
        assertThat(t.get("funded").asLong()).as("only same-unit funding counts").isEqualTo(90);
        assertThat(t.get("difference").asLong()).isEqualTo(210);
        assertThat(t.get("mismatched").asLong()).isEqualTo(3);
        JsonNode o = totalsFor(body, other);
        assertThat(o.get("charged").asLong()).isEqualTo(40);
        assertThat(o.get("difference").asLong()).isZero();

        assertThat(finding(body, orphan).get("problem").asText()).isEqualTo("no_funding");
        assertThat(finding(body, orphan).get("funded").isNull()).isTrue();
        assertThat(finding(body, short_).get("problem").asText()).isEqualTo("amount_mismatch");
        assertThat(finding(body, short_).get("funded").asLong()).isEqualTo(90);
        assertThat(finding(body, wrongUnit).get("problem").asText()).isEqualTo("unit_mismatch");
        assertThat(body.get("orphanCount").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(body.get("mismatchCount").asLong()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void stuckQuotesAreThoseOlderThanTheThresholdInANonTerminalState() throws Exception {
        String u = unit();
        String old = VoucherTestSupport.newQuoteId("stk");
        String fresh = VoucherTestSupport.newQuoteId("stk");
        voucherQuoteJpaRepository.saveAndFlush(unitQuote(old, u));
        voucherQuoteJpaRepository.saveAndFlush(unitQuote(fresh, u));
        jdbc.update("UPDATE voucher_quote SET updated_at = ? WHERE quote_id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(7200)), old);

        JsonNode body = read("reconciliation-it", "it-recon-password");
        assertThat(body.get("stuckAfterSeconds").asLong()).isEqualTo(3600);
        boolean sawOld = false;
        for (JsonNode s : body.get("stuck")) {
            assertThat(s.get("quoteId").asText()).isNotEqualTo(fresh);
            if (s.get("quoteId").asText().equals(old)) {
                sawOld = true;
                assertThat(s.get("state").asText()).isEqualTo("UNFUNDED");
            }
        }
        assertThat(sawOld).isTrue();
    }

    private static VoucherQuoteEntity unitQuote(String id, String unit) {
        VoucherQuoteEntity q = VoucherTestSupport.unfundedQuote(id, 10);
        q.setUnit(unit);
        return q;
    }

    @Test
    void theAnswerCarriesNoIdentityAndListsAreCapped() throws Exception {
        String u = unit();
        String qid = VoucherTestSupport.newQuoteId("pii");
        VoucherQuoteEntity q = VoucherTestSupport.unfundedQuote(qid, 10);
        q.setUnit(u);
        q.setCustomerId("npub1reconciliation-pii-" + UUID.randomUUID());
        q.setMerchantId("merchant-pii-" + UUID.randomUUID());
        q.setLifecycleState(VoucherLifecycleState.ISSUED);
        voucherQuoteJpaRepository.saveAndFlush(q);
        issued(u, 5, null, null);

        ResponseEntity<String> r = get(PATH + "?limit=1", "reconciliation-it", "it-recon-password");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getHeaders().getCacheControl()).contains("no-store");
        String stored = jdbc.queryForObject("SELECT customer_id FROM voucher_quote WHERE quote_id = ?", String.class, qid);
        String merchant = jdbc.queryForObject("SELECT merchant_id FROM voucher_quote WHERE quote_id = ?", String.class, qid);
        assertThat(r.getBody()).doesNotContain("npub1reconciliation-pii").doesNotContain("merchant-pii")
                .doesNotContain(stored).doesNotContain(merchant).doesNotContain("customerId").doesNotContain("merchantId");
        JsonNode body = MAPPER.readTree(r.getBody());
        assertThat(body.get("findings")).hasSize(1);
        assertThat(body.get("findingsTruncated").asBoolean()).isTrue();
    }

    @Test
    void twoVouchersOnOnePaymentAreFlaggedAndTheMoneyIsCountedOnce() throws Exception {
        // Regression: a funding row was summed once per quote, so two vouchers riding on one payment
        // looked fully funded, each matching its own charge, and the totals showed twice the money.
        String u = unit();
        String fid = VoucherTestSupport.newFundingId();
        var f = VoucherTestSupport.customerPaymentFunding(fid, 100, "rec-it", "evt-" + UUID.randomUUID());
        f.setUnit(u);
        voucherFundingJpaRepository.saveAndFlush(f);
        String a = sharing(u, fid);
        String b = sharing(u, fid);
        JsonNode body = read("reconciliation-it", "it-recon-password");
        JsonNode t = totalsFor(body, u);
        assertThat(t.get("charged").asLong()).isEqualTo(200);
        assertThat(t.get("funded").asLong()).as("one payment counted once").isEqualTo(100);
        assertThat(t.get("difference").asLong()).isEqualTo(100);
        assertThat(t.get("mismatched").asLong()).isEqualTo(2);
        assertThat(finding(body, a).get("problem").asText()).isEqualTo("shared_funding");
        assertThat(finding(body, b).get("problem").asText()).isEqualTo("shared_funding");
    }

    @Test
    void aFundingRowAlsoNamedByAnUnfinishedQuoteIsNotShared() throws Exception {
        // Sharing is counted among ISSUED quotes only: a FUNDED quote that has not been issued yet
        // has taken nothing out, so it must not turn a correct voucher into a finding.
        String u = unit();
        String issued = issued(u, 100, 100L, u);
        String fid = jdbc.queryForObject("SELECT funding_id FROM voucher_quote WHERE quote_id = ?", String.class, issued);
        VoucherQuoteEntity pending = VoucherTestSupport.fundedQuote(VoucherTestSupport.newQuoteId("rec"), 1000, fid);
        pending.setChargedAmount(100);
        pending.setUnit(u);
        voucherQuoteJpaRepository.saveAndFlush(pending);
        JsonNode body = read("reconciliation-it", "it-recon-password");
        assertThat(totalsFor(body, u).get("difference").asLong()).isZero();
        assertThat(finding(body, issued)).isNull();
    }

    @Test
    void anIssuedVoucherIsNeverStuckHoweverOld() throws Exception {
        String u = unit();
        String old = issued(u, 10, 10L, u);
        jdbc.update("UPDATE voucher_quote SET updated_at = ? WHERE quote_id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(30 * 86_400)), old);
        JsonNode body = read("reconciliation-it", "it-recon-password");
        for (JsonNode s : body.get("stuck")) {
            assertThat(s.get("quoteId").asText()).isNotEqualTo(old);
        }
    }

    private String sharing(String unit, String fundingId) {
        String qid = VoucherTestSupport.newQuoteId("shr");
        VoucherQuoteEntity q = VoucherTestSupport.fundedQuote(qid, 1000, fundingId);
        q.setChargedAmount(100);
        q.setUnit(unit);
        q.setLifecycleState(VoucherLifecycleState.ISSUED);
        voucherQuoteJpaRepository.saveAndFlush(q);
        return qid;
    }

    @Test
    void theReconciliationIdentityReadsThisAndNothingElse() {
        assertThat(get(PATH, null, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get(PATH, "reconciliation-it", "wrong").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/admin/melt-sagas", "reconciliation-it", "it-recon-password").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("/v1/vouchers/quotes/x", "reconciliation-it", "it-recon-password").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get(PATH + "?limit=0", "admin-it", "it-admin-password").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get(PATH + "?stuckAfterSeconds=1", "admin-it", "it-admin-password").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        // GET only: the same path written to by this identity falls to the ADMIN rule.
        assertThat(send(HttpMethod.POST, PATH, "reconciliation-it", "it-recon-password").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    private ResponseEntity<String> send(HttpMethod method, String path, String user, String pass) {
        return send(method, path, user, pass, "{}");
    }

    private ResponseEntity<String> send(HttpMethod method, String path, String user, String pass, String json) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(user, pass, StandardCharsets.UTF_8);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        try {
            return rest.exchange("http://localhost:" + port + path, method, new HttpEntity<>(json, headers), String.class);
        } catch (HttpStatusCodeException e) {
            return ResponseEntity.status(e.getStatusCode()).body(e.getResponseBodyAsString());
        }
    }

    // ---------------------------------------------------------------
    // ADR 0019: stuck detail, write-off and reinstate
    // ---------------------------------------------------------------

    private static final String WRITER = "reconciliation-writer-it";
    private static final String WRITER_PW = "it-writer-password";
    private static final String REASON = "Customer never claimed; checked with the merchant.";

    /** A FUNDED quote paid by a customer payment, last touched {@code daysAgo} days ago. */
    private String funded(String unit, long charged, int daysAgo, String eventId) {
        String fid = VoucherTestSupport.newFundingId();
        var f = VoucherTestSupport.customerPaymentFunding(fid, charged, "phoenixd-it", eventId);
        f.setUnit(unit);
        voucherFundingJpaRepository.saveAndFlush(f);
        String qid = VoucherTestSupport.newQuoteId("wo");
        VoucherQuoteEntity q = VoucherTestSupport.fundedQuote(qid, charged * 10, fid);
        q.setChargedAmount(charged);
        q.setUnit(unit);
        voucherQuoteJpaRepository.saveAndFlush(q);
        age(qid, daysAgo);
        return qid;
    }

    private void age(String qid, int daysAgo) {
        jdbc.update("UPDATE voucher_quote SET updated_at = ? WHERE quote_id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(daysAgo * 86_400L)), qid);
    }

    private String state(String qid) {
        return jdbc.queryForObject("SELECT lifecycle_state FROM voucher_quote WHERE quote_id = ?", String.class, qid);
    }

    private java.sql.Timestamp updatedAt(String qid) {
        return jdbc.queryForObject("SELECT updated_at FROM voucher_quote WHERE quote_id = ?", java.sql.Timestamp.class, qid);
    }

    private static String body(String reason, long expected) throws Exception {
        return MAPPER.writeValueAsString(java.util.Map.of("actor", "npub1operatorit", "reason", reason, "expectedCharged", expected));
    }

    private ResponseEntity<String> writeOff(String qid, String reason, long expected) throws Exception {
        return send(HttpMethod.POST, PATH + "/" + qid + "/write-off", WRITER, WRITER_PW, body(reason, expected));
    }

    private ResponseEntity<String> reinstate(String qid, String reason, long expected) throws Exception {
        return send(HttpMethod.POST, PATH + "/" + qid + "/reinstate", WRITER, WRITER_PW, body(reason, expected));
    }

    private static JsonNode row(JsonNode list, String qid) {
        for (JsonNode s : list) {
            if (s.get("quoteId").asText().equals(qid)) {
                return s;
            }
        }
        return null;
    }

    @Test
    void aStuckQuoteCarriesItsPaymentDetailAndEveryStuckQuoteIsGrouped() throws Exception {
        String u = unit();
        String event = "evt-" + UUID.randomUUID();
        String a = funded(u, 30, 40, event);
        funded(u, 20, 40, "evt-" + UUID.randomUUID());
        // The list is cut at the limit; the groups never are.
        JsonNode body = read("reconciliation-it", "it-recon-password");
        JsonNode s = row(body.get("stuck"), a);
        assertThat(s).isNotNull();
        assertThat(s.get("provider").asText()).isEqualTo("phoenixd-it");
        assertThat(s.get("paymentRef").asText()).isEqualTo(event);
        assertThat(s.get("voucherType").asText()).isNotBlank();
        assertThat(s.has("fee")).isTrue();
        assertThat(Instant.parse(s.get("createdAt").asText())).isBefore(Instant.now());
        assertThat(body.get("writeOffMinAgeSeconds").asLong()).isEqualTo(30L * 86_400);

        JsonNode cut = MAPPER.readTree(get(PATH + "?limit=1", "reconciliation-it", "it-recon-password").getBody());
        long n = 0;
        long charged = 0;
        for (JsonNode g : cut.get("stuckGroups")) {
            if (g.get("unit").asText().equals(u)) {
                assertThat(g.get("state").asText()).isEqualTo("FUNDED");
                n += g.get("count").asLong();
                charged += g.get("charged").asLong();
            }
        }
        assertThat(n).isEqualTo(2);
        assertThat(charged).isEqualTo(50);
    }

    @Test
    void aLongStuckQuoteIsWrittenOffAndReinstatedWithItsAgeKept() throws Exception {
        String u = unit();
        String q = funded(u, 30, 40, "evt-" + UUID.randomUUID());
        java.sql.Timestamp before = updatedAt(q);

        ResponseEntity<String> off = writeOff(q, REASON, 30);
        assertThat(off.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(MAPPER.readTree(off.getBody()).get("state").asText()).isEqualTo("FAILED");
        assertThat(state(q)).isEqualTo("FAILED");
        assertThat(updatedAt(q)).as("triage does not reset the age").isEqualTo(before);

        JsonNode read = read("reconciliation-it", "it-recon-password");
        assertThat(row(read.get("stuck"), q)).as("no longer stuck").isNull();
        JsonNode w = row(read.get("writtenOff"), q);
        assertThat(w).isNotNull();
        assertThat(w.get("actor").asText()).isEqualTo("npub1operatorit");
        assertThat(w.get("reason").asText()).isEqualTo(REASON);
        assertThat(w.get("charged").asLong()).isEqualTo(30);

        assertThat(writeOff(q, REASON, 30).getStatusCode()).as("twice is refused").isEqualTo(HttpStatus.CONFLICT);

        ResponseEntity<String> back = reinstate(q, "Customer came back to the shop with the receipt.", 30);
        assertThat(back.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(state(q)).isEqualTo("FUNDED");
        assertThat(updatedAt(q)).isEqualTo(before);
        JsonNode again = read("reconciliation-it", "it-recon-password");
        assertThat(row(again.get("writtenOff"), q)).isNull();
        assertThat(row(again.get("stuck"), q)).as("stuck again, with its true age").isNotNull();
        assertThat(reinstate(q, REASON, 30).getStatusCode()).as("reinstate twice is refused").isEqualTo(HttpStatus.CONFLICT);

        assertThat(jdbc.queryForList("SELECT action FROM voucher_quote_write_off WHERE quote_id = ? ORDER BY id", String.class, q))
                .containsExactly("WRITE_OFF", "REINSTATE");
    }

    @Test
    void onlyALongStuckFundedQuoteForTheConfirmedAmountCanBeWrittenOff() throws Exception {
        String u = unit();
        String recent = funded(u, 30, 2, "evt-" + UUID.randomUUID());
        ResponseEntity<String> tooRecent = writeOff(recent, REASON, 30);
        assertThat(tooRecent.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode tr = MAPPER.readTree(tooRecent.getBody());
        assertThat(tr.get("error").asText()).isEqualTo("too_recent");
        assertThat(Instant.parse(tr.get("eligibleAt").asText())).isAfter(Instant.now().plusSeconds(27L * 86_400));

        String old = funded(u, 30, 40, "evt-" + UUID.randomUUID());
        ResponseEntity<String> wrong = writeOff(old, REASON, 31);
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(MAPPER.readTree(wrong.getBody()).get("error").asText()).isEqualTo("amount_mismatch");
        assertThat(state(old)).isEqualTo("FUNDED");

        String unfunded = VoucherTestSupport.newQuoteId("wo");
        voucherQuoteJpaRepository.saveAndFlush(unitQuote(unfunded, u));
        age(unfunded, 40);
        ResponseEntity<String> nothingPaid = writeOff(unfunded, REASON, 0);
        assertThat(nothingPaid.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(MAPPER.readTree(nothingPaid.getBody()).get("error").asText()).isEqualTo("not_eligible");
        assertThat(MAPPER.readTree(nothingPaid.getBody()).get("state").asText()).isEqualTo("UNFUNDED");

        String issued = issued(u, 10, 10L, u);
        age(issued, 40);
        assertThat(writeOff(issued, REASON, 10).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(state(issued)).isEqualTo("ISSUED");

        assertThat(writeOff("no-such-quote-" + UUID.randomUUID().toString().substring(0, 8), REASON, 1).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(writeOff(old, "too short", 30).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(send(HttpMethod.POST, PATH + "/" + old + "/write-off", WRITER, WRITER_PW,
                "{\"reason\":\"" + REASON + "\",\"expectedCharged\":30}").getStatusCode())
                .as("no actor").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(state(old)).isEqualTo("FUNDED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM voucher_quote_write_off WHERE quote_id IN (?, ?, ?, ?)",
                Long.class, recent, old, unfunded, issued)).as("no refused attempt is logged as a change").isZero();
    }

    @Test
    void aQuoteFailedByAnythingElseIsNeverReinstated() throws Exception {
        String u = unit();
        String q = funded(u, 30, 40, "evt-" + UUID.randomUUID());
        jdbc.update("UPDATE voucher_quote SET lifecycle_state = 'FAILED' WHERE quote_id = ?", q);
        ResponseEntity<String> r = reinstate(q, REASON, 30);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(MAPPER.readTree(r.getBody()).get("error").asText()).isEqualTo("not_eligible");
        assertThat(state(q)).isEqualTo("FAILED");
        assertThat(row(read("reconciliation-it", "it-recon-password").get("writtenOff"), q)).isNull();
    }

    @Test
    void eachIdentityReachesItsOwnPathsOnly() throws Exception {
        String u = unit();
        String q = funded(u, 30, 40, "evt-" + UUID.randomUUID());
        String path = PATH + "/" + q + "/write-off";
        String json = body(REASON, 30);
        assertThat(send(HttpMethod.POST, path, "reconciliation-it", "it-recon-password", json).getStatusCode())
                .as("the reader cannot write").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get(PATH, WRITER, WRITER_PW).getStatusCode()).as("the writer cannot read").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("/admin/melt-sagas", WRITER, WRITER_PW).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(send(HttpMethod.POST, "/admin/melt-sagas", WRITER, WRITER_PW, json).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(send(HttpMethod.PUT, path, WRITER, WRITER_PW, json).getStatusCode()).as("POST only").isEqualTo(HttpStatus.FORBIDDEN);
        HttpHeaders anon = new HttpHeaders();
        anon.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        try {
            rest.exchange("http://localhost:" + port + path, HttpMethod.POST, new HttpEntity<>(json, anon), String.class);
            throw new AssertionError("anonymous write was accepted");
        } catch (HttpStatusCodeException e) {
            assertThat(e.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        assertThat(state(q)).isEqualTo("FUNDED");
        assertThat(send(HttpMethod.POST, path, "admin-it", "it-admin-password", json).getStatusCode())
                .as("an operator may").isEqualTo(HttpStatus.OK);
        assertThat(state(q)).isEqualTo("FAILED");
    }

    /** At the largest limit, so rows seeded by other ITs in the shared database cannot push ours off the list. */
    private JsonNode read(String user, String pass) throws Exception {
        ResponseEntity<String> r = get(PATH + "?limit=1000", user, pass);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return MAPPER.readTree(r.getBody());
    }

    private ResponseEntity<String> get(String path, String user, String pass) {
        HttpHeaders headers = new HttpHeaders();
        if (user != null) {
            headers.setBasicAuth(user, pass, StandardCharsets.UTF_8);
        }
        try {
            return rest.exchange("http://localhost:" + port + path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        } catch (HttpStatusCodeException e) {
            return ResponseEntity.status(e.getStatusCode()).headers(e.getResponseHeaders()).body(e.getResponseBodyAsString());
        }
    }
}
