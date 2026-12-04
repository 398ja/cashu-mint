package xyz.tcheeric.cashu.mint.rest.controller.admin;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherReconciliation;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherWriteOff;

/**
 * {@code GET /admin/reconciliation/vouchers}: do the voucher numbers add up (imani-support-agent ADR 0018).
 * {@code POST /admin/reconciliation/vouchers/{id}/write-off} and {@code .../reinstate}: end or restore the
 * obligation to issue a voucher that was paid for and never claimed (ADR 0019).
 *
 * <p>The read is for ADMIN and the {@code reconciliation} identity; the two writes for ADMIN and the
 * {@code reconciliation-writer} identity. Each identity reaches its own paths and nothing else under
 * {@code /admin/**} (see {@code SecurityConfig}).
 */
@Slf4j
@RestController
@ConditionalOnProperty(prefix = "cashu.mint.jpa", name = "enabled", havingValue = "true")
@RequestMapping("/admin/reconciliation")
@RequiredArgsConstructor
public class ReconciliationController {

    static final int REASON_MIN = 20;
    static final int REASON_MAX = 500;

    private final VoucherReconciliation reader;
    private final VoucherWriteOff writer;

    @GetMapping("/vouchers")
    public ResponseEntity<?> vouchers(@RequestParam(name = "stuckAfterSeconds", defaultValue = "3600") long stuckAfterSeconds,
                                      @RequestParam(name = "limit", defaultValue = "200") int limit) {
        if (stuckAfterSeconds < 60 || stuckAfterSeconds > 30L * 86_400 || limit < 1 || limit > 1000) {
            return ResponseEntity.badRequest().body(Map.of("error", "out_of_range"));
        }
        VoucherReconciliation.Answer answer = reader.read(Duration.ofSeconds(stuckAfterSeconds), limit);
        log.info("voucher_reconciliation_read units={} orphans={} mismatches={} stuck={} written_off={}",
                answer.totals().size(), answer.orphanCount(), answer.mismatchCount(), answer.stuckCount(), answer.writtenOffCount());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(answer);
    }

    /** What the operator sends: who they are, why, and the charge they read on the record. */
    public record Change(String actor, String reason, Long expectedCharged) {
    }

    @PostMapping("/vouchers/{quoteId}/write-off")
    public ResponseEntity<?> writeOff(@PathVariable("quoteId") String quoteId, @RequestBody(required = false) Change body) {
        String bad = invalid(quoteId, body);
        if (bad != null) {
            return ResponseEntity.badRequest().body(Map.of("error", "bad_request", "message", bad));
        }
        return answer(writer.writeOff(quoteId, body.actor().strip(), body.reason().strip(), body.expectedCharged()));
    }

    @PostMapping("/vouchers/{quoteId}/reinstate")
    public ResponseEntity<?> reinstate(@PathVariable("quoteId") String quoteId, @RequestBody(required = false) Change body) {
        String bad = invalid(quoteId, body);
        if (bad != null) {
            return ResponseEntity.badRequest().body(Map.of("error", "bad_request", "message", bad));
        }
        return answer(writer.reinstate(quoteId, body.actor().strip(), body.reason().strip(), body.expectedCharged()));
    }

    static String invalid(String quoteId, Change body) {
        if (quoteId == null || !quoteId.matches("[A-Za-z0-9_-]{1,64}")) {
            return "quote id is 1 to 64 letters, digits, '-' or '_'";
        }
        if (body == null) {
            return "a JSON body with actor, reason and expectedCharged is required";
        }
        if (body.actor() == null || body.actor().isBlank() || body.actor().strip().length() > 128) {
            return "actor is required, at most 128 characters";
        }
        String reason = body.reason() == null ? "" : body.reason().strip();
        if (reason.length() < REASON_MIN || reason.length() > REASON_MAX) {
            return "reason is " + REASON_MIN + " to " + REASON_MAX + " characters";
        }
        if (body.expectedCharged() == null || body.expectedCharged() < 0) {
            return "expectedCharged is the quote's charged amount";
        }
        return null;
    }

    private static ResponseEntity<?> answer(VoucherWriteOff.Outcome outcome) {
        return switch (outcome) {
            case VoucherWriteOff.Done d -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(Map.of("quoteId", d.quoteId(), "state", d.state(), "at", d.at().toString()));
            case VoucherWriteOff.NotFound n -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "not_found"));
            case VoucherWriteOff.Refused r -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("error", r.reason());
                m.put("state", r.state());
                if (r.eligibleAt() != null) {
                    m.put("eligibleAt", r.eligibleAt().toString());
                }
                yield ResponseEntity.status(HttpStatus.CONFLICT).body(m);
            }
            case VoucherWriteOff.AmountMismatch a -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "amount_mismatch", "charged", a.charged()));
        };
    }
}
