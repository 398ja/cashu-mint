package xyz.tcheeric.cashu.mint.proto.metrics;

import xyz.tcheeric.cashu.mint.proto.domain.VoucherFundingSource;
import xyz.tcheeric.cashu.mint.proto.domain.VoucherIssuerBindingMode;

/**
 * Typed recorder port for the voucher domain area — see
 * {@code docs/adr/0001-typed-metric-recorders.md}, issue #341.
 *
 * <p>Every metric the voucher area emits is declared here as a method. Domain
 * code never names a metric inline, so the declared set is the emitted set
 * (enforced by the catalogue contract test, issue #347).
 *
 * <p>Vocabulary: {@code voucher} is singular throughout, per the glossary. The
 * plural {@code vouchers_} prefix died with the dead metric classes deleted in
 * issue #339 and must not be reintroduced.
 *
 * <p><strong>Why the rate-limit breach counter carries no {@code principal}
 * label.</strong> It used to. Today's single {@code ADMIN} service account
 * makes that label bounded and identity-free, but the endpoint moves to
 * per-merchant authentication (#338), at which point the label becomes both a
 * cardinality problem (one series per merchant, unbounded, never reclaimed)
 * and a data-minimisation problem: spec 004 went to the trouble of keeping
 * merchant identity out of the read path with column-level {@code GRANT}s, and
 * a Prometheus label would route it straight back out — into a store with no
 * retention purge and no column grants. The breach rate is what pages someone;
 * <em>which</em> principal breached is a question for the logs, which are
 * access-controlled and already carry the principal. Recorded here rather than
 * in an ADR because the constraint belongs with the signature it shapes.
 *
 * <p>Implemented by {@code cashu-mint-observability}; reached through
 * {@link MetricRecorders#voucher()}, which never returns {@code null}.
 */
public interface VoucherMetricsRecorder {

    /**
     * A voucher mint was refused. Emits
     * {@code cashu_mint_voucher_rejected_total{reason=...}}.
     *
     * @param reason why the mint was refused; bounds the label domain
     */
    void rejected(VoucherRejectionReason reason);

    /**
     * A voucher was issued. Emits
     * {@code cashu_mint_voucher_issued_total{funding_source=...}}, the
     * per-funding-source success counter behind SC-006 liability
     * reconciliation (spec 003 FR-014).
     *
     * @param fundingSource funding row backing the issuance
     */
    void issued(VoucherFundingSource fundingSource);

    /**
     * An IOU-funded issuance was attempted, whatever the policy outcome
     * (spec 003 FR-014). Emits {@code cashu_mint_voucher_iou_issued_total}.
     * Denied attempts additionally emit {@link #rejected} with
     * {@link VoucherRejectionReason#IOU_NOT_PERMITTED}.
     */
    void iouIssuanceAttempted();

    /**
     * A funding row was lazily created from an accepted webhook event. Emits
     * {@code cashu_mint_voucher_lazy_funding_total}.
     */
    void lazyFundingCreated();

    /**
     * The reconciler resolved a voucher quote that was paid for but never
     * funded (issue #459). Emits
     * {@code cashu_mint_voucher_funding_reconciled_total{outcome="recovered|failed"}}.
     *
     * <p>This measures the safety net's own health, which is not the same as
     * the system's: a steady {@code recovered} rate means the webhook-side
     * attach is leaking and should be investigated rather than celebrated.
     *
     * @param recovered whether the quote reached {@code FUNDED}
     */
    void fundingReconciled(boolean recovered);

    /**
     * A caller exceeded the per-principal voucher rate limit (spec 003
     * FR-008). Emits {@code cashu_mint_voucher_rate_limit_breach_total} — no
     * principal label; see the class Javadoc.
     */
    void rateLimitBreach();

    /**
     * A voucher's issuer signature verified, but under a key the mint does not trust for the
     * issuer the voucher names (issue #527). Emits
     * {@code cashu_mint_voucher_issuer_untrusted_total{mode="log|enforce"}}.
     *
     * <p>Under {@code log} the voucher was allowed, so this is the rollout signal: it should fall
     * to zero once every legitimate signer is configured, and only then is {@code enforce} safe.
     * Under {@code enforce} the voucher was refused. No issuer or key label: both are unbounded,
     * and the log line carries enough to identify them.
     *
     * @param mode the binding mode in force when the signer was found untrusted
     */
    void issuerUntrusted(VoucherIssuerBindingMode mode);

    /**
     * A voucher-carrying secret arrived with no issuer signature at all (issue #527). Emits
     * {@code cashu_mint_voucher_unsigned_total{mode="log|enforce"}}.
     *
     * <p>Counted separately from {@link #issuerUntrusted}, because the rollout question differs:
     * an untrusted signer means a key still to provision, while an unsigned voucher means a
     * producer that does not sign at all, and {@code enforce} refuses both.
     *
     * @param mode the binding mode in force when the unsigned voucher was seen
     */
    void unsignedVoucher(VoucherIssuerBindingMode mode);

    /**
     * A declared redemption that would credit more of a coupon than was issued for it
     * (cashu-mint#540). Counted in {@code log} as a would-refuse and in {@code enforce} as a
     * refusal: {@code cashu_mint_voucher_overspend_refused_total{mode}}.
     *
     * @param mode the redemption cap mode in force
     */
    default void overspend(xyz.tcheeric.cashu.mint.proto.domain.VoucherRedemptionCapMode mode) {
    }

    /**
     * A declared redemption reached the ledger: {@code cashu_mint_voucher_redemption_declared_total{outcome}}.
     *
     * @param outcome {@code accepted}, {@code refused}, {@code cap_unknown}, {@code reused},
     *                {@code ignored} (log mode only) or {@code released}
     */
    default void redemptionDeclared(String outcome) {
    }

    /**
     * A redemption declaration was authorised: {@code cashu_mint_voucher_declared_total{redeemer}}
     * (cashu-mint#610). {@code gateway} for a trusted redeemer token, {@code wallet} for a verified
     * issuer signature.
     */
    default void voucherDeclared(String redeemer) {
    }

    /**
     * An issuer-signed declaration was malformed, by a key other than the inputs' issuer, or did
     * not verify for its swap: {@code cashu_mint_voucher_declaration_sig_invalid_total}.
     */
    default void declarationSigInvalid() {
    }
}
