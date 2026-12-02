package xyz.tcheeric.cashu.mint.rest.controller.admin;

import java.util.Map;
import java.util.regex.Pattern;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherRecordLookup;

/**
 * {@code GET /admin/reconciliation/vouchers/by-voucher/{voucherId}}: everything the mint knows about one
 * voucher (imani-support-agent ADR 0021). Read-only, for ADMIN and the reconciliation reader of ADR 0018,
 * which {@code SecurityConfig} already confines to GET under {@code /admin/reconciliation/**}.
 */
@Slf4j
@RestController
@ConditionalOnProperty(prefix = "cashu.mint.jpa", name = "enabled", havingValue = "true")
@RequestMapping("/admin/reconciliation/vouchers/by-voucher")
@RequiredArgsConstructor
public class VoucherRecordController {

    /** 1 to 64 printable ASCII characters, no space or control character. */
    private static final Pattern VOUCHER_ID = Pattern.compile("[\\x21-\\x7E]{1,64}");

    /** How much of an id that found nothing, or was refused, may reach the log. */
    static final int LOGGED_PREFIX = 12;

    private final VoucherRecordLookup lookup;

    @GetMapping("/{voucherId}")
    public ResponseEntity<?> byVoucher(@PathVariable("voucherId") String voucherId) {
        if (!isWellFormed(voucherId)) {
            log.info("voucher_record_bad_id prefix={}", loggable(voucherId));
            return ResponseEntity.badRequest().body(Map.of("error", "bad_voucher_id"));
        }
        return lookup.find(voucherId)
                .<ResponseEntity<?>>map(found -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(found))
                .orElseGet(() -> notFound(voucherId));
    }

    private static ResponseEntity<?> notFound(String voucherId) {
        log.info("voucher_record_not_found prefix={}", loggable(voucherId));
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "not_found"));
    }

    static boolean isWellFormed(String voucherId) {
        return voucherId != null && VOUCHER_ID.matcher(voucherId).matches();
    }

    /** The first {@value #LOGGED_PREFIX} characters, anything unprintable replaced so the log line cannot be forged. */
    static String loggable(String voucherId) {
        if (voucherId == null) {
            return "";
        }
        String prefix = voucherId.substring(0, Math.min(LOGGED_PREFIX, voucherId.length()));
        return prefix.replaceAll("[^\\x21-\\x7E]", "?");
    }
}
