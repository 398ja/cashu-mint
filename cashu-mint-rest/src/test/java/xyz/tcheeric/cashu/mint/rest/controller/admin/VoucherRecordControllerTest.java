package xyz.tcheeric.cashu.mint.rest.controller.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherRecordLookup;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherRecordLookup.MatchedOn;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherRecordLookup.VoucherRecord;

class VoucherRecordControllerTest {

    private static final String PATH = "/admin/reconciliation/vouchers/by-voucher/";
    private static final Instant T = Instant.parse("2026-12-01T15:00:00Z");

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private VoucherRecordLookup lookup;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        lookup = mock(VoucherRecordLookup.class);
        mvc = MockMvcBuilders.standaloneSetup(new VoucherRecordController(lookup))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    private static VoucherRecord full() {
        return new VoucherRecord("v-1", MatchedOn.VOUCHER_ID, T,
                new VoucherRecordLookup.Quote("q-1", "BEARER", "sat", 1000, 100, 0, "ISSUED", T, T),
                new VoucherRecordLookup.Funding("f-1", "phoenixd", "evt-1", 100, "sat", T),
                new VoucherRecordLookup.Issuance("v-1", T),
                new VoucherRecordLookup.Redemption(100L, 40, false, T),
                List.of(new VoucherRecordLookup.Claim(40, "CLAIMED", T, T)),
                List.of(new VoucherRecordLookup.WriteOffEntry("WRITE_OFF", "npub1x", "a reason", T)));
    }

    private static Set<String> keys(JsonNode node) {
        Set<String> keys = new TreeSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    // The answer carries exactly the documented keys at every level, snake_case, and nothing secret.
    @Test
    void answersExactlyTheDocumentedKeySet() throws Exception {
        when(lookup.find("v-1")).thenReturn(Optional.of(full()));
        String body = mvc.perform(get(PATH + "v-1")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode json = mapper.readTree(body);
        assertThat(keys(json)).containsExactlyInAnyOrder("voucher_id", "matched_on", "read_at", "quote", "funding",
                "issuance", "redemption", "claims", "write_offs");
        assertThat(keys(json.get("quote"))).containsExactlyInAnyOrder("quote_id", "voucher_type", "unit", "face_value",
                "charged_amount", "fee", "lifecycle_state", "created_at", "updated_at");
        assertThat(keys(json.get("funding"))).containsExactlyInAnyOrder("funding_id", "provider", "payment_reference",
                "amount", "unit", "created_at");
        assertThat(keys(json.get("issuance"))).containsExactlyInAnyOrder("issuance_id", "issued_at");
        assertThat(keys(json.get("redemption"))).containsExactlyInAnyOrder("cap_sats", "redeemed_sats", "overspent", "updated_at");
        assertThat(keys(json.get("claims").get(0))).containsExactlyInAnyOrder("sats", "state", "created_at", "updated_at");
        assertThat(keys(json.get("write_offs").get(0))).containsExactlyInAnyOrder("action", "actor", "reason", "at");
        assertThat(json.get("matched_on").asText()).isEqualTo("voucher_id");
        assertThat(json.get("read_at").asText()).isEqualTo("2026-12-01T15:00:00Z");
        assertThat(body).doesNotContain("token").doesNotContain("outputs").doesNotContain("customer_id")
                .doesNotContain("request_hash").doesNotContain("idempotency");
    }

    // Absent parts are present as null or [], never omitted.
    @Test
    void missingPartsAreNullNotOmitted() throws Exception {
        VoucherRecord f = full();
        when(lookup.find("q-1")).thenReturn(Optional.of(new VoucherRecord("q-1", MatchedOn.QUOTE_ID, T, f.quote(),
                null, null, null, List.of(), List.of())));
        JsonNode json = mapper.readTree(mvc.perform(get(PATH + "q-1")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(json.get("matched_on").asText()).isEqualTo("quote_id");
        assertThat(json.get("funding").isNull()).isTrue();
        assertThat(json.get("issuance").isNull()).isTrue();
        assertThat(json.get("redemption").isNull()).isTrue();
        assertThat(json.get("claims")).isEmpty();
        assertThat(json.get("write_offs")).isEmpty();
    }

    // An id no quote knows answers 404 not_found.
    @Test
    void unknownIdIsNotFound() throws Exception {
        when(lookup.find(anyString())).thenReturn(Optional.empty());
        mvc.perform(get(PATH + "nobody")).andExpect(status().isNotFound())
                .andExpect(content().json("{\"error\":\"not_found\"}"));
    }

    // A 65-character id is refused before the database is asked.
    @Test
    void sixtyFiveCharactersIsBadRequest() throws Exception {
        mvc.perform(get(PATH + "a".repeat(65))).andExpect(status().isBadRequest())
                .andExpect(content().json("{\"error\":\"bad_voucher_id\"}"));
        verifyNoInteractions(lookup);
    }

    // SQL metacharacters are just characters: passed as a bind parameter and found nowhere.
    @Test
    void sqlMetacharactersAreLookedUpLiterallyAndNotFound() throws Exception {
        when(lookup.find(anyString())).thenReturn(Optional.empty());
        mvc.perform(get(PATH + "{id}", "x'or'1'='1;--")).andExpect(status().isNotFound());
    }

    // Validation accepts 1 to 64 printable characters and nothing else.
    @Test
    void wellFormedIsOneToSixtyFourPrintableCharacters() {
        assertThat(VoucherRecordController.isWellFormed("a")).isTrue();
        assertThat(VoucherRecordController.isWellFormed("a".repeat(64))).isTrue();
        assertThat(VoucherRecordController.isWellFormed("x'%;--")).isTrue();
        assertThat(VoucherRecordController.isWellFormed("")).isFalse();
        assertThat(VoucherRecordController.isWellFormed(null)).isFalse();
        assertThat(VoucherRecordController.isWellFormed("a".repeat(65))).isFalse();
        assertThat(VoucherRecordController.isWellFormed("a b")).isFalse();
        assertThat(VoucherRecordController.isWellFormed("a\nb")).isFalse();
        assertThat(VoucherRecordController.isWellFormed("caf\u00e9")).isFalse();
    }

    // Only a 12-character prefix reaches the log, with control characters neutralised.
    @Test
    void logsOnlyATwelveCharacterPrefix() {
        assertThat(VoucherRecordController.loggable("0123456789abcdefXYZ")).isEqualTo("0123456789ab");
        assertThat(VoucherRecordController.loggable("ab\ncd")).isEqualTo("ab?cd");
        assertThat(VoucherRecordController.loggable("short")).isEqualTo("short");
        assertThat(VoucherRecordController.loggable(null)).isEmpty();
    }
}
