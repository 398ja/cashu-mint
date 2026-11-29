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
                .doesNotContain(stored).doesNotContain(merchant).doesNotContain("customer").doesNotContain("merchantId");
        JsonNode body = MAPPER.readTree(r.getBody());
        assertThat(body.get("findings")).hasSize(1);
        assertThat(body.get("findingsTruncated").asBoolean()).isTrue();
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
    }

    private JsonNode read(String user, String pass) throws Exception {
        ResponseEntity<String> r = get(PATH, user, pass);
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
