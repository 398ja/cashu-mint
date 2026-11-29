package xyz.tcheeric.cashu.mint.rest.controller.admin;

import java.time.Duration;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherReconciliation;

/**
 * {@code GET /admin/reconciliation/vouchers}: do the voucher numbers add up (imani-support-agent ADR 0018).
 *
 * <p>Readable by ADMIN and by the {@code reconciliation} identity, which can read this path and
 * nothing else under {@code /admin/**} (see {@code SecurityConfig}). Read-only.
 */
@Slf4j
@RestController
@ConditionalOnProperty(prefix = "cashu.mint.jpa", name = "enabled", havingValue = "true")
@RequestMapping("/admin/reconciliation")
@RequiredArgsConstructor
public class ReconciliationController {

    private final VoucherReconciliation reader;

    @GetMapping("/vouchers")
    public ResponseEntity<?> vouchers(@RequestParam(name = "stuckAfterSeconds", defaultValue = "3600") long stuckAfterSeconds,
                                      @RequestParam(name = "limit", defaultValue = "200") int limit) {
        if (stuckAfterSeconds < 60 || stuckAfterSeconds > 30L * 86_400 || limit < 1 || limit > 1000) {
            return ResponseEntity.badRequest().body(java.util.Map.of("error", "out_of_range"));
        }
        VoucherReconciliation.Answer answer = reader.read(Duration.ofSeconds(stuckAfterSeconds), limit);
        log.info("voucher_reconciliation_read units={} orphans={} mismatches={} stuck={}",
                answer.totals().size(), answer.orphanCount(), answer.mismatchCount(), answer.stuckCount());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(answer);
    }
}
