package xyz.tcheeric.cashu.mint.rest.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.servlet.HandlerMapping;
import xyz.tcheeric.cashu.common.ActiveKeySet;
import xyz.tcheeric.cashu.common.BlindedMessage;
import xyz.tcheeric.cashu.common.KeySet;
import xyz.tcheeric.cashu.common.nut00.CashuErrorCode;
import xyz.tcheeric.cashu.common.nut02.UnknownKeySetException;
import xyz.tcheeric.cashu.common.nut11.MalformedP2PKSecretException;
import xyz.tcheeric.cashu.common.nut18.PaymentMethod;
import xyz.tcheeric.cashu.common.Proof;
import xyz.tcheeric.cashu.common.Secret;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.common.util.SecretUtil;
import xyz.tcheeric.cashu.entities.rest.ActiveKeySetResponse;
import xyz.tcheeric.cashu.mint.proto.error.ErrorResponse;
import xyz.tcheeric.cashu.entities.rest.KeySetResponse;
import xyz.tcheeric.cashu.entities.rest.nut03.PostSwapRequest;
import xyz.tcheeric.cashu.entities.rest.nut03.PostSwapResponse;
import xyz.tcheeric.cashu.entities.rest.nut04.PostMintQuoteRequest;
import xyz.tcheeric.cashu.entities.rest.nut04.PostMintQuoteResponse;
import xyz.tcheeric.cashu.mint.proto.util.VoucherQuoteBinding;
import xyz.tcheeric.cashu.entities.rest.nut04.PostMintRequest;
import xyz.tcheeric.cashu.entities.rest.nut04.PostMintResponse;
import xyz.tcheeric.cashu.entities.rest.nut05.PostMeltQuoteRequest;
import xyz.tcheeric.cashu.entities.rest.nut05.PostMeltQuoteResponse;
import xyz.tcheeric.cashu.entities.rest.nut05.PostMeltRequest;
import xyz.tcheeric.cashu.entities.rest.nut05.PostMeltResponse;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateRequest;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateResponse;
import xyz.tcheeric.cashu.entities.rest.nut09.PostRestoreRequest;
import xyz.tcheeric.cashu.entities.rest.nut09.PostRestoreResponse;
import xyz.tcheeric.cashu.common.nut17.QuoteStatePayload;
import xyz.tcheeric.cashu.mint.proto.nut.NUT02;
import xyz.tcheeric.cashu.mint.proto.nut.NUT03;
import xyz.tcheeric.cashu.mint.proto.voucher.VoucherRedemptionDeclaration;
import xyz.tcheeric.cashu.mint.proto.nut.NUT04;
import xyz.tcheeric.cashu.mint.proto.nut.NUT05;
import xyz.tcheeric.cashu.mint.proto.nut.NUT06;
import xyz.tcheeric.cashu.mint.proto.nut.NUT09;
import xyz.tcheeric.cashu.mint.proto.ports.MintIntegrityContext;
import xyz.tcheeric.cashu.mint.proto.ports.VoucherQuoteRepository;
import xyz.tcheeric.cashu.mint.proto.service.MintLoadService;
import xyz.tcheeric.cashu.mint.proto.service.SignatureVaultService;
import xyz.tcheeric.cashu.mint.proto.service.impl.MintProtocolServiceFactory;
import xyz.tcheeric.cashu.mint.proto.util.MintInfo;
import xyz.tcheeric.cashu.mint.proto.util.VoucherQuoteRegistry;
import xyz.tcheeric.cashu.mint.rest.service.CrossMintCheckStateMerger;
import xyz.tcheeric.cashu.mint.rest.service.Nut17EventPublisher;
import xyz.tcheeric.payment.adapter.core.common.InvoiceNotPaidException;
import xyz.tcheeric.cashu.mint.proto.util.QuoteRef;

import org.springframework.lang.Nullable;
import org.springframework.validation.FieldError;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/v1")
public class CashuController<T extends Secret> implements org.springframework.context.ApplicationEventPublisherAware {

    // Request ID header for tracing (matches gateway's AbstractRequestBase)
    public static final String REQUEST_ID_HEADER = "X-Request-ID";

    /** The Bean Validation constraint a list over its declared maximum violates. */
    private static final String SIZE_CONSTRAINT = "Size";
    /** The proof list of a swap or melt body ({@code PostInputRequest.inputs}). */
    private static final String INPUTS_FIELD = "inputs";
    /** The blinded-message lists of the NUT bodies: swap and mint, restore, and melt change. */
    private static final Set<String> OUTPUT_FIELDS = Set.of("blindedMessages", "outputs");

    // Spec 036 — trace producer seam. Spring injects this via the aware callback
    // (no constructor change). Trace application events are published here at
    // post-success seams; the @Async TraceMintProducer turns them into signed
    // kind-9079 events. When tracing is disabled there is no listener, so these
    // publishes are no-ops and mint behaviour is unchanged.
    private org.springframework.context.ApplicationEventPublisher applicationEventPublisher;

    @Override
    public void setApplicationEventPublisher(org.springframework.context.ApplicationEventPublisher publisher) {
        this.applicationEventPublisher = publisher;
    }

    private final CrossMintCheckStateMerger checkStateMerger;
    private final NUT06 nut06;
    private final MintLoadService mintLoadService;
    private final SignatureVaultService signatureVaultService;
    @Nullable
    private final Nut17EventPublisher eventPublisher;
    // Spec 002: vault services are injected as Spring beans so ITs can
    // @MockBean them. Previously the melt path instantiated DefaultXxx
    // directly, which forced ITs to spin up a real cashu-vault.
    private final xyz.tcheeric.cashu.mint.proto.service.MintVaultService mintVaultService;
    private final xyz.tcheeric.cashu.mint.proto.service.ProofVaultService proofVaultService;

    public CashuController(NUT06 nut06,
                           MintLoadService mintLoadService,
                           SignatureVaultService signatureVaultService,
                           @Nullable Nut17EventPublisher eventPublisher,
                           xyz.tcheeric.cashu.mint.proto.service.MintVaultService mintVaultService,
                           xyz.tcheeric.cashu.mint.proto.service.ProofVaultService proofVaultService) {
        this.nut06 = nut06;
        this.mintLoadService = mintLoadService;
        this.checkStateMerger = checkStateMergerOver(mintLoadService, proofVaultService);
        this.signatureVaultService = signatureVaultService;
        this.eventPublisher = eventPublisher;
        this.mintVaultService = mintVaultService;
        this.proofVaultService = proofVaultService;
    }

    /**
     * Builds the NUT-07 merger, falling back to the merger's own vault service when no bean was
     * supplied. Tests that exercise unrelated endpoints construct this controller with a null vault,
     * so the checkstate collaborator must not be what makes them fail.
     */
    private static CrossMintCheckStateMerger checkStateMergerOver(
            MintLoadService mintLoadService,
            @Nullable xyz.tcheeric.cashu.mint.proto.service.ProofVaultService proofVaultService) {
        return proofVaultService == null
                ? new CrossMintCheckStateMerger(mintLoadService)
                : new CrossMintCheckStateMerger(mintLoadService, proofVaultService);
    }

    // Keyset generation is an administrative operation and not part of the public spec.

    @GetMapping({"/keys/keyset/{keyset_id}", "/keys/{keyset_id}"})
    public ResponseEntity<KeySetResponse> keyset(@PathVariable("keyset_id") String keysetId) throws CashuErrorException {
        log.debug("keys({})", keysetId);
        KeySet keySet = NUT02.keys(keysetId, mintLoadService);
        KeySetResponse response = new KeySetResponse(List.of(keySet));
        return ResponseEntity.ok(response);
    }

    /**
     * Spec 041 Phase 1 — NUT-01 bare keys listing.
     *
     * <p>Returns one {@link KeySet} per currently-active keyset. Required by
     * {@code @cashu/cashu-ts} ({@code Wallet.loadMint()} calls
     * {@code GET /v1/keys} as the bootstrap step). Prior to this, the mint
     * exposed only the NUT-02 two-step pattern
     * ({@code /v1/keysets} + {@code /v1/keys/{id}}), which cashu-ts
     * 4.x clients cannot consume.
     *
     * <p><b>One load per generation, filtered — not a load per keyset.</b> This
     * previously called {@code NUT02.keys(id)} for each keyset, and each of
     * those runs {@code LoadKeySetTask}, which calls {@code keySets()} — itself
     * {@code keySets(false) + keySets(true)}, i.e. two <em>full</em> loads of
     * every mint, every keyset and every key. With K keysets that is 2K full
     * loads to answer one request, on a path where a single load is already
     * O(keys) HTTP calls to the vault.
     *
     * <p>The javadoc that stood here defended the old shape as keeping "blast
     * radius minimal" by reusing the proven per-keyset path. That reasoning did
     * not survive contact with the vault: it took the mint down (#467).
     *
     * <p><b>Both generations are indexed, and that is not an optimisation.</b>
     * {@code activeKeySets()} returns archived keysets alongside active ones —
     * it merges {@code keySets(true)} and {@code keySets(false)}, flagging the
     * archived ones {@code active=false} rather than dropping them. Indexing
     * only the active generation would therefore miss every archived keyset and
     * send each one down the per-keyset fallback, which is the original
     * fan-out: 2 further full loads per archived keyset. A mint that has
     * rotated its keys even a few times would be back where it started.
     *
     * <p>Whether {@code /v1/keys} <em>should</em> carry archived keysets is a
     * separate question this change does not answer. It is the behaviour that
     * shipped, wallets redeem against retired keysets by design (NUT-02), and
     * changing the response shape belongs in its own change rather than
     * smuggled into a performance fix.
     *
     * <p>Ordering is preserved against {@code activeKeySets()} so a client
     * comparing {@code /v1/keysets} with {@code /v1/keys} sees the same
     * sequence.
     */
    @GetMapping("/keys")
    public ResponseEntity<KeySetResponse> allActiveKeys() throws CashuErrorException {
        List<ActiveKeySet> advertised = NUT02.activeKeySets(mintLoadService);

        // Both generations, one load each. These are the same two calls
        // `activeKeySets()` just made, so behind the load cache they are free;
        // without it they are still 2 loads rather than 2 per keyset.
        Map<String, KeySet> loadedById = new LinkedHashMap<>();
        for (KeySet keySet : mintLoadService.keySets(false)) {
            if (keySet.getId() != null) {
                loadedById.put(keySet.getId(), keySet);
            }
        }
        for (KeySet keySet : mintLoadService.keySets(true)) {
            // putIfAbsent: a keyset present in both generations is active, and
            // the active load is the one whose state the mint signs with.
            if (keySet.getId() != null) {
                loadedById.putIfAbsent(keySet.getId(), keySet);
            }
        }

        List<KeySet> keysets = new java.util.ArrayList<>(advertised.size());
        for (ActiveKeySet aks : advertised) {
            KeySet loaded = loadedById.get(aks.getId());
            if (loaded != null) {
                keysets.add(loaded);
                continue;
            }
            // Advertised by activeKeySets() but in neither generation. Both come
            // from the same loads, so this should be unreachable; it is a real
            // anomaly rather than the routine archived case, which is why it
            // warns. Falling back rather than dropping it: a wallet that cannot
            // see a keyset cannot spend against it.
            log.warn("keys() keyset {} was advertised but is in neither generation;"
                    + " falling back to a direct load", aks.getId());
            keysets.add(NUT02.keys(aks.getId(), mintLoadService));
        }

        log.debug("keys() returned {} keysets", keysets.size());
        return ResponseEntity.ok(new KeySetResponse(keysets));
    }

    @GetMapping("/keysets")
    public ResponseEntity<ActiveKeySetResponse> keysets() throws CashuErrorException {
        List<ActiveKeySet> activeKeySets = NUT02.activeKeySets(mintLoadService);
        ActiveKeySetResponse response = new ActiveKeySetResponse(activeKeySets);
        return ResponseEntity.ok(response);
    }

    // Note: No /keys/active route – not part of NUT-02. Use /keysets.

    // Spec-compliant: infer mint from inputs' keyset id
    @PostMapping("/swap")
    public ResponseEntity<PostSwapResponse> swap(@Valid @RequestBody PostSwapRequest<T> request,
                                                 HttpServletRequest httpRequest) throws CashuErrorException {
        // Extract request ID for tracing duplicate requests
        String requestId = httpRequest.getHeader(REQUEST_ID_HEADER);
        long startTime = System.currentTimeMillis();

        if (request.getInputs() == null || request.getInputs().isEmpty()) {
            log.warn("swap_controller bad_request request_id={} reason=empty_inputs", requestId);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }

        log.info("swap_controller request_received request_id={} input_count={} output_count={}",
                requestId, request.getInputs().size(),
                request.getBlindedMessages() != null ? request.getBlindedMessages().size() : 0);

        UUID mintId = inferMintIdFromSwapInputs(request);
        if (mintId == null) {
            log.warn("swap_controller bad_request request_id={} reason=mint_not_found", requestId);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }

        log.debug("swap_controller mint_resolved request_id={} mint_id={}", requestId, mintId);

        try {
            // cashu-mint#540: a redeemer crediting a voucher says so in headers; the body stays NUT-03.
            // Passed raw: the cap's mode decides whether they are read at all (not in off) and what
            // a malformed or untrusted one does (only enforce refuses). The redeemer token is never
            // logged here or downstream.
            String[] receipt = new String[1];
            PostSwapResponse response = NUT03.swap(mintId, request, mintLoadService, signatureVaultService,
                    mintVaultService, proofVaultService,
                    httpRequest.getHeader(VoucherRedemptionDeclaration.HEADER),
                    httpRequest.getHeader(VoucherRedemptionDeclaration.REDEEMER_HEADER),
                    httpRequest.getHeader(VoucherRedemptionDeclaration.DECLARANT_HEADER),
                    httpRequest.getHeader(VoucherRedemptionDeclaration.DECLARATION_SIG_HEADER),
                    r -> receipt[0] = r);
            long duration = System.currentTimeMillis() - startTime;

            if (response == null) {
                log.warn("swap_controller swap_returned_null request_id={} duration_ms={}", requestId, duration);
                return ResponseEntity.notFound().build();
            }

            log.info("swap_controller swap_completed request_id={} duration_ms={} signature_count={}",
                    requestId, duration, response.getBlindSignatures() != null ? response.getBlindSignatures().size() : 0);

            // Publish proof spent events for NUT-17 WebSocket subscribers
            if (eventPublisher != null) {
                eventPublisher.publishProofsSpent(request.getInputs());
            }

            if (receipt[0] != null) {
                return ResponseEntity.ok().header(VoucherRedemptionDeclaration.RECEIPT_HEADER, receipt[0]).body(response);
            }
            return ResponseEntity.ok(response);
        } catch (CashuErrorException e) {
            long duration = System.currentTimeMillis() - startTime;
            log.error("swap_controller swap_failed request_id={} duration_ms={} error={}",
                    requestId, duration, e.getMessage());
            throw e;
        }
    }

    @PostMapping("/mint/quote/{method}")
    public ResponseEntity<PostMintQuoteResponse> quoteMint(@RequestBody PostMintQuoteRequest request,
                                                           @PathVariable("method") String method) throws CashuErrorException {
        var response = NUT04.quote(request.getAmount(), PaymentMethod.valueOf(method.toUpperCase()),
                request.getUnit(), request.getPubkey());
        publishTraceMintQuoteRequested(response);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/mint/quote/{method}/{quote_id}")
    public ResponseEntity<PostMintQuoteResponse> quoteMint(@PathVariable("method") String method,
                                                           @PathVariable("quote_id") String quoteId) throws CashuErrorException {
        PostMintQuoteResponse response = NUT04.quotePaymentStatus(quoteId, PaymentMethod.valueOf(method.toUpperCase()));
        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }

    /**
     * Create a voucher mint quote with percentage-based fee.
     *
     * <p>Unlike regular mint quotes that charge the full face value, voucher quotes
     * charge only a percentage (configured via voucher.quote.fee-percent, default 10%).
     *
     * <p>Example: With 10% fee, a 1000 sat voucher creates a 100 sat invoice.
     * After payment, the user can mint 1000 sat worth of tokens.
     *
     * <p>An optional NUT-20 {@code pubkey} locks the quote, so only a mint request signed by the
     * matching private key can mint it once it is funded (cashu-mint#529).
     *
     * @param request the mint quote request with voucher face value and optional {@code pubkey}
     * @param method  the payment method (e.g., "bolt11")
     * @return the mint quote response with fee-based invoice
     */
    @PostMapping("/mint/quote/voucher/{method}")
    public ResponseEntity<PostMintQuoteResponse> quoteVoucherMint(@RequestBody PostMintQuoteRequest request,
                                                                  @PathVariable("method") String method,
                                                                  @org.springframework.web.bind.annotation.RequestHeader(
                                                                          value = VoucherQuoteBinding.HEADER,
                                                                          required = false) String voucherId)
            throws CashuErrorException {
        var response = NUT04.quoteVoucher(request.getAmount(), PaymentMethod.valueOf(method.toUpperCase()),
                request.getUnit(), request.getPubkey(), voucherId);
        // Echoed only when the mint recorded it, so a caller can tell this mint from one that
        // predates the binding and silently ignored the header.
        if (voucherId == null || voucherId.isBlank()) {
            return ResponseEntity.ok(response);
        }
        return ResponseEntity.ok().header(VoucherQuoteBinding.HEADER, voucherId).body(response);
    }

    /**
     * Check payment status for a voucher mint quote.
     *
     * @param method  the payment method (e.g., "bolt11")
     * @param quoteId the quote identifier
     * @return the quote status response
     */
    @GetMapping("/mint/quote/voucher/{method}/{quote_id}")
    public ResponseEntity<PostMintQuoteResponse> quoteVoucherMint(@PathVariable("method") String method,
                                                                  @PathVariable("quote_id") String quoteId) throws CashuErrorException {
        PostMintQuoteResponse response = NUT04.voucherQuotePaymentStatus(quoteId, PaymentMethod.valueOf(method.toUpperCase()));
        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }

    /**
     * Compatibility helper for unit tests in admin project that directly call controller.mint(...).
     * Not exposed as a REST endpoint.
     */
    @Deprecated
    public ResponseEntity<PostMintResponse> mint(PostMintRequest<T> request,
                                                 String method,
                                                 String mintId) throws CashuErrorException {
        PostMintResponse response = NUT04.mint(UUID.fromString(mintId), request, PaymentMethod.valueOf(method.toUpperCase()), signatureVaultService);
        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }

    // NUT-04: POST /mint/{method} with quote and outputs in body
    @PostMapping("/mint/{method}")
    public ResponseEntity<PostMintResponse> mint(@Valid @RequestBody PostMintRequest<T> request,
                                                         @PathVariable("method") String method) throws CashuErrorException {
        long receivedNanos = System.nanoTime();
        if (request.getQuoteId() == null || request.getQuoteId().isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        if (request.getBlindedMessages() == null || request.getBlindedMessages().isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        UUID mintId = inferMintIdFromMintOutputs(request);
        if (mintId == null) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        PaymentMethod paymentMethod = PaymentMethod.valueOf(method.toUpperCase());
        log.info("mint_controller mint_received quote_ref={} outputs={} resolve_mint_ms={}",
                QuoteRef.of(request.getQuoteId()), request.getBlindedMessages().size(),
                (System.nanoTime() - receivedNanos) / 1_000_000);
        if (log.isDebugEnabled()) {
            log.debug("Delegating mint: mintId={} method={} quote_ref={}", mintId, paymentMethod, QuoteRef.of(request.getQuoteId()));
        }
        PostMintResponse response;
        try {
            response = NUT04.mint(
                    mintId,
                    request,
                    paymentMethod,
                    null, // unit resolved by service
                    mintLoadService, // use injected loader (preload in dev)
                    MintProtocolServiceFactory.getInstance(),
                    signatureVaultService
            );
        } catch (CashuErrorException e) {
            // Spec 036 — emit MINT_FAILED for the unpaid/invalid-invoice rejection,
            // then rethrow unchanged so the existing @ExceptionHandler produces the
            // same HTTP response (FR-014). Other reject codes are not traced here.
            if (hasCode(e, CashuErrorCode.mint_invoice_not_paid_error)) {
                publishTraceMintFailed(request, "mint_invoice_not_paid_error", e.getMessage());
            }
            throw e;
        } catch (InvoiceNotPaidException e) {
            publishTraceMintFailed(request, "mint_invoice_not_paid_error", e.getMessage());
            throw e;
        } catch (HttpClientErrorException.NotFound e) {
            publishTraceMintFailed(request, "mint_invoice_not_paid_error", e.getMessage());
            throw e;
        }

        // Publish mint quote state change for NUT-17 WebSocket subscribers
        long signedNanos = System.nanoTime();
        if (response != null && eventPublisher != null) {
            publishMintQuoteStateAfterMint(request.getQuoteId(), paymentMethod);
        }
        long doneNanos = System.nanoTime();
        log.info("mint_controller mint_completed quote_ref={} duration_ms={} task_ms={} publish_ms={}",
                QuoteRef.of(request.getQuoteId()), (doneNanos - receivedNanos) / 1_000_000,
                (signedNanos - receivedNanos) / 1_000_000, (doneNanos - signedNanos) / 1_000_000);

        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }

    @PostMapping("/melt/quote/{method}")
    public ResponseEntity<PostMeltQuoteResponse> quoteMelt(@RequestBody PostMeltQuoteRequest request,
                                                           @PathVariable("method") String method) {
        PostMeltQuoteResponse response = NUT05.quote(request, PaymentMethod.valueOf(method.toUpperCase()));
        publishTraceMeltQuoteRequested(request, response);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/melt/quote/{method}/{quote_id}")
    public ResponseEntity<PostMeltQuoteResponse> quoteMelt(@PathVariable("method") String method,
                                                           @PathVariable("quote_id") String quoteId) {
        PostMeltQuoteResponse response = NUT05.quotePaymentStatus(quoteId, PaymentMethod.valueOf(method.toUpperCase()));
        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }

    // Removed non-compliant by-mint variant; use /melt/{method}

    // NUT-05: POST /melt/{method} with quote and inputs in body
    @PostMapping("/melt/{method}")
    public ResponseEntity<PostMeltResponse> melt(@Valid @RequestBody PostMeltRequest<T> request,
                                                         @PathVariable("method") String method) throws CashuErrorException {
        if (request.getQuoteId() == null || request.getQuoteId().isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        if (request.getInputs() == null || request.getInputs().isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        UUID mintId = inferMintIdFromProofs(request.getInputs());
        if (mintId == null) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        PaymentMethod paymentMethod = PaymentMethod.valueOf(method.toUpperCase());
        PostMeltResponse response;
        try {
            response = NUT05.melt(
                    mintId,
                    request,
                    paymentMethod,
                    null,
                    MintProtocolServiceFactory.getInstance(),
                    mintLoadService,
                    mintVaultService,
                    proofVaultService,
                    signatureVaultService
            );
        } catch (CashuErrorException e) {
            // Spec 036 — emit MELT_FAILED only for the CONFIRMED payment-failure/refund
            // path: MeltTask.refundAfterFailure throws melt_invoice_not_paid_error only
            // after the proof refund is confirmed. The unconfirmed-refund variant throws
            // melt_proof_refund_failed (proofs may still be PENDING) and is deliberately
            // NOT traced as released. Carries the released inputs the controller already
            // holds, then rethrows unchanged (FR-014). Validation rejects and the
            // parked-unknown path (payment_unknown) are not traced here either.
            if (hasCode(e, CashuErrorCode.melt_invoice_not_paid_error)) {
                publishTraceMeltFailed(request, "melt_invoice_not_paid_error", e.getMessage());
            }
            throw e;
        }

        // Publish events for NUT-17 WebSocket subscribers
        if (response != null && eventPublisher != null) {
            // Publish proof spent events for input proofs
            eventPublisher.publishProofsSpent(request.getInputs());

            // Publish melt quote state change with enriched payload
            QuoteStatePayload payload = new QuoteStatePayload();
            payload.setQuoteId(request.getQuoteId());
            payload.setState(response.isPaid() ? "PAID" : "PENDING");
            payload.setPaid(response.isPaid());

            // Calculate total input amount from proofs
            long totalInputAmount = request.getInputs().stream()
                    .mapToLong(Proof::getAmount)
                    .sum();
            payload.setAmount(totalInputAmount);

            // Enrich with expiry from quote lookup
            try {
                PostMeltQuoteResponse quoteStatus = NUT05.quotePaymentStatus(
                        request.getQuoteId(), paymentMethod);
                if (quoteStatus != null) {
                    payload.setExpiry((long) quoteStatus.getExpiry());
                }
            } catch (Exception e) {
                log.debug("melt_quote_enrichment_skipped quote_ref={} reason={}",
                        QuoteRef.of(request.getQuoteId()), QuoteRef.redact(e.getMessage(), request.getQuoteId()));
            }

            eventPublisher.publishMeltQuoteState(request.getQuoteId(), payload);
        }

        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }

    /**
     * Compatibility helper for unit tests in admin project that directly call controller.melt(...).
     * Not exposed as a REST endpoint.
     */
    @Deprecated
    public ResponseEntity<PostMeltResponse> melt(PostMeltRequest<T> request,
                                                 String method,
                                                 String mintId) throws CashuErrorException {
        PaymentMethod paymentMethod = PaymentMethod.valueOf(method.toUpperCase());
        PostMeltResponse response = NUT05.melt(
                UUID.fromString(mintId),
                request,
                paymentMethod,
                null,
                MintProtocolServiceFactory.getInstance(),
                mintLoadService,
                mintVaultService,
                proofVaultService
        );
        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }

    @GetMapping("/info")
    public ResponseEntity<ObjectNode> info() throws CashuErrorException {
        MintInfo info = nut06.mintInfo();
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode node = mapper.valueToTree(info);
        addLegacyInfoFields(node, info);
        return ResponseEntity.ok(node);
    }

    // Spec-compliant: /v1/checkstate without mint id; infer or merge across mints
    @PostMapping("/checkstate")
    public ResponseEntity<PostCheckStateResponse> checkstate(@Valid @RequestBody PostCheckStateRequest request) throws CashuErrorException {
        xyz.tcheeric.cashu.mint.proto.util.RequestCorrelation.begin();
        try {
            return ResponseEntity.ok(checkStateMerger.merge(request));
        } finally {
            xyz.tcheeric.cashu.mint.proto.util.RequestCorrelation.end();
        }
    }

    @PostMapping("/restore")
    public ResponseEntity<PostRestoreResponse> restore(@Valid @RequestBody PostRestoreRequest request) throws CashuErrorException {
        xyz.tcheeric.cashu.mint.proto.util.RequestCorrelation.begin();
        try {
            PostRestoreResponse response = NUT09.restore(request, signatureVaultService);
            return ResponseEntity.ok(response);
        } finally {
            xyz.tcheeric.cashu.mint.proto.util.RequestCorrelation.end();
        }
    }

    // ---- Spec 036 trace producer seams ----

    /**
     * Publish a MINT_QUOTE_REQUESTED trace application event after a mint quote
     * is created. No-op when no publisher/listener is wired (tracing disabled).
     * The response already reflects the durably-created quote, so this fires
     * only for committed quotes (FR-006).
     */
    private void publishTraceMintQuoteRequested(PostMintQuoteResponse response) {
        if (applicationEventPublisher == null || response == null) {
            return;
        }
        applicationEventPublisher.publishEvent(new xyz.tcheeric.cashu.mint.rest.event.TraceMintQuoteRequestedEvent(
                this,
                response.getQuoteId(),
                response.getRequest(),
                null,
                response.getAmount(),
                response.getUnit(),
                response.getExpiry(),
                java.time.Instant.now()));
    }

    /**
     * Publish a MELT_QUOTE_REQUESTED trace application event after a melt quote
     * is created. The melt response carries amount/feeReserve/expiry; the bolt11
     * request comes from the request body.
     */
    private void publishTraceMeltQuoteRequested(PostMeltQuoteRequest request, PostMeltQuoteResponse response) {
        if (applicationEventPublisher == null || response == null) {
            return;
        }
        String bolt11 = request == null ? null : request.getRequest();
        applicationEventPublisher.publishEvent(new xyz.tcheeric.cashu.mint.rest.event.TraceMeltQuoteRequestedEvent(
                this,
                response.getQuoteId(),
                bolt11,
                response.getAmount(),
                response.getFeeReserve(),
                null,
                response.getExpiry(),
                java.time.Instant.now()));
    }

    /**
     * Publish a MINT_FAILED trace event after an unpaid/invalid issuance attempt
     * is rejected. No inputs/outputs; the amount is the sum of the requested
     * blinded-message amounts (what the wallet attempted to mint).
     */
    private void publishTraceMintFailed(PostMintRequest<T> request, String errorCode, String errorMessage) {
        if (applicationEventPublisher == null || request == null) {
            return;
        }
        long amount = 0L;
        if (request.getBlindedMessages() != null) {
            amount = request.getBlindedMessages().stream()
                    .mapToLong(BlindedMessage::getAmount)
                    .sum();
        }
        applicationEventPublisher.publishEvent(new xyz.tcheeric.cashu.mint.rest.event.TraceMintFailedEvent(
                this,
                request.getQuoteId(),
                amount,
                null,
                errorCode,
                // The message is the gateway's text ("Payment record not found for quote <id>", or a
                // lookup URL). The ledger keeps the id in its own quoteId field by design; the free
                // text must not carry a second, unlabelled copy (cashu-mint#531).
                QuoteRef.redact(errorMessage, request.getQuoteId()),
                java.time.Instant.now()));
    }

    /**
     * Publish a MELT_FAILED trace event after a melt payment fails and the input
     * proofs are released. The released inputs are the request's input proofs;
     * each is carried by its public Y only (never the plaintext secret).
     */
    private void publishTraceMeltFailed(PostMeltRequest<T> request, String errorCode, String errorMessage) {
        if (applicationEventPublisher == null || request == null || request.getInputs() == null) {
            return;
        }
        java.util.List<xyz.tcheeric.cashu.mint.rest.event.TraceProofInput> inputs = new java.util.ArrayList<>();
        long amount = 0L;
        for (Proof<T> proof : request.getInputs()) {
            if (proof == null) {
                continue;
            }
            amount += proof.getAmount();
            inputs.add(new xyz.tcheeric.cashu.mint.rest.event.TraceProofInput(
                    proof.getAmount(),
                    proof.getKeySetId(),
                    proof.getSecret() != null ? SecretUtil.toY(proof.getSecret()) : null));
        }
        applicationEventPublisher.publishEvent(new xyz.tcheeric.cashu.mint.rest.event.TraceMeltFailedEvent(
                this,
                request.getQuoteId(),
                amount,
                null,
                inputs,
                errorCode,
                QuoteRef.redact(errorMessage, request.getQuoteId()),
                java.time.Instant.now()));
    }

    /**
     * True when the failure carries the given code.
     *
     * <p>This used to search the message text for the code's name, which matched any error whose
     * detail happened to mention it. The code is a field now, so the question is answered exactly.
     */
    static boolean hasCode(CashuErrorException ex, CashuErrorCode code) {
        return ex != null && ex.getErrorCode() == code;
    }

    // ---- Helpers ----

    /**
     * Tells {@code bolt11_mint_quote} subscribers that a quote was minted, with the quote exactly
     * as {@code GET /v1/mint/quote/bolt11/{id}} now reports it (cashu-mint#500).
     *
     * <p>NUT-17 carries the NUT-04 response itself, so the notification is the status route's own
     * response: lifecycle state, {@code amount_paid}, {@code amount_issued} and
     * {@code updated_at} included, rather than a payload assembled here. A voucher quote is not
     * published at all: the bolt11 route refuses voucher ids (#494), and announcing one over
     * WebSocket would let a subscriber read a voucher's face value as a full payment.
     */
    private void publishMintQuoteStateAfterMint(String quoteId, PaymentMethod paymentMethod) {
        if (isVoucherQuote(quoteId)) {
            return;
        }
        try {
            eventPublisher.publishMintQuoteState(NUT04.quotePaymentStatus(quoteId, paymentMethod));
        } catch (Exception e) {
            log.debug("mint_quote_state_publish_skipped quote_ref={} reason={}", QuoteRef.of(quoteId), QuoteRef.redact(e.getMessage(), quoteId));
        }
    }

    /**
     * Whether the quote id names a voucher quote, from the durable record when wired and the
     * in-memory registry otherwise. The same classification {@code MintTask} uses.
     */
    private static boolean isVoucherQuote(String quoteId) {
        VoucherQuoteRepository voucherQuotes = MintIntegrityContext.voucherQuoteRepository();
        return (voucherQuotes != null && voucherQuotes.findById(quoteId).isPresent())
                || VoucherQuoteRegistry.isVoucherQuote(quoteId);
    }

    private UUID inferMintIdFromSwapInputs(PostSwapRequest<T> request) throws CashuErrorException {
        if (request.getInputs() == null || request.getInputs().isEmpty()) {
            return null;
        }
        return inferMintIdFromProofs(request.getInputs());
    }

    private UUID inferMintIdFromMintOutputs(PostMintRequest<T> request) throws CashuErrorException {
        for (BlindedMessage output : request.getBlindedMessages()) {
            if (output == null || output.getKeySetId() == null) {
                continue;
            }
            UUID mintId = findMintIdByKeysetId(output.getKeySetId().toString());
            if (mintId != null) {
                return mintId;
            }
        }
        return null;
    }

    private UUID inferMintIdFromProofs(List<Proof<T>> proofs) throws CashuErrorException {
        for (Proof<T> proof : proofs) {
            if (proof == null) {
                continue;
            }
            UUID mintId = findMintIdByKeysetId(proof.getKeySetId());
            if (mintId != null) {
                return mintId;
            }
        }
        return null;
    }

    private UUID findMintIdByKeysetId(String keysetId) throws CashuErrorException {
        if (keysetId == null || keysetId.isBlank()) {
            return null;
        }
        for (boolean archive : new boolean[]{false, true}) {
            log.debug("Searching for mint with keyset id {} in archive {}", keysetId, archive);
            log.debug("mintLoadService: {}", mintLoadService);
            java.util.List<xyz.tcheeric.cashu.common.Mint> mints = mintLoadService.load(archive);
            if (mints == null) {
                continue;
            }
            for (var mint : mints) {
                log.debug("Mint: {} ", mint);
                if (mint.getKeySets() != null && mint.getKeySets().stream().anyMatch(ks -> keysetId.equals(ks.getId()))) {
                    return UUID.fromString(mint.getId());
                }
            }
        }
        return null;
    }

    private void addLegacyInfoFields(ObjectNode node, MintInfo info) {
        java.util.LinkedHashSet<String> units = new java.util.LinkedHashSet<>();
        java.util.LinkedHashSet<String> mintMethods = new java.util.LinkedHashSet<>();
        java.util.LinkedHashSet<String> meltMethods = new java.util.LinkedHashSet<>();
        try {
            if (info.getNuts() != null) {
                var nut4 = info.getNuts().get("4");
                if (nut4 != null && nut4.getMethods() != null) {
                    for (var m : nut4.getMethods()) {
                        if (m.getUnit() != null && !m.getUnit().isBlank()) units.add(m.getUnit());
                        if (m.getMethod() != null && !m.getMethod().isBlank()) mintMethods.add(m.getMethod());
                    }
                }
                var nut5 = info.getNuts().get("5");
                if (nut5 != null && nut5.getMethods() != null) {
                    for (var m : nut5.getMethods()) {
                        if (m.getUnit() != null && !m.getUnit().isBlank()) units.add(m.getUnit());
                        if (m.getMethod() != null && !m.getMethod().isBlank()) meltMethods.add(m.getMethod());
                    }
                }
            }
        } catch (Exception ignore) { }
        var unitsArr = node.putArray("units");
        for (String u : units) unitsArr.add(u);
        var mintArr = node.putArray("mint_methods");
        for (String m : mintMethods) mintArr.add(m);
        var meltArr = node.putArray("melt_methods");
        for (String m : meltMethods) meltArr.add(m);
    }

    /**
     * NUT-02 {@code 12001 Keyset is not known}.
     *
     * <p>A dedicated handler only because the exception type is its own; the status and numeric
     * code come from {@link CashuErrorCode} exactly as they do for every other failure. The
     * ordering hazard this handler used to carry — it had to precede the generic one, whose code
     * came from parsing the message as JSON — is gone with the parsing.
     */
    @ExceptionHandler(UnknownKeySetException.class)
    public ResponseEntity<ErrorResponse> handleUnknownKeySet(UnknownKeySetException ex) {
        log.warn("keyset_not_known keyset_id={}", ex.getKeySetId());
        return respond(CashuErrorCode.keyset_not_known, ex.getMessage());
    }

    /**
     * Every Cashu protocol failure, reported as the NUT-00 error body.
     *
     * <p>NUT-00 &sect; 0.2 says a mint answers a protocol error with {@code 400}. The status is an
     * attribute of {@link CashuErrorCode}, so the handler reads it off the code rather than
     * remembering a mapping: the deliberate exceptions ({@code mint_suspended} to 503,
     * {@code quote_not_found} to 404) live with the code that earns them. A failure carrying no
     * code is a fault of ours, not a verdict on the request, and is reported as {@code 500}.
     */
    @ExceptionHandler(CashuErrorException.class)
    public ResponseEntity<ErrorResponse> handleCashuError(CashuErrorException ex) {
        CashuErrorCode code = ex.hasErrorCode() ? ex.getErrorCode() : CashuErrorCode.internal_error;
        if (code.getHttpStatus() >= 500) {
            log.error("cashu_error code={} detail={}", code.getCode(), ex.getMessage(), ex);
        } else {
            log.warn("cashu_error code={} detail={}", code.getCode(), ex.getMessage());
        }
        return new ResponseEntity<>(ErrorResponse.from(ex), HttpStatus.valueOf(code.getHttpStatus()));
    }

    /**
     * NUT-11 frames a malformed P2PK secret as a Proof that MUST be rejected as unspendable — a
     * client error, not a server fault. cashu-lib validates at parse time from 0.21.0 on, so without
     * this the rejection would surface as an unhandled exception and a 500.
     *
     * <p>The message carries only the failing position and reason (never key material), so it is
     * safe to return.
     */
    @ExceptionHandler(MalformedP2PKSecretException.class)
    public ResponseEntity<ErrorResponse> handleMalformedP2PKSecret(MalformedP2PKSecretException ex) {
        log.warn("verify_proof_failed_error malformed_p2pk_secret: {}", ex.getMessage());
        return respond(CashuErrorCode.verify_proof_failed_error, ex.getMessage());
    }

    /**
     * A request body that violates its declared Bean Validation constraints, in the protocol's
     * own error shape.
     *
     * <p>Without this, Spring answers with its default body, which is not an {@link ErrorResponse}
     * and carries no NUT error code, so a wallet cannot tell an over-sized request from any other
     * 400. The constraint messages name the violated limit and nothing about the request's
     * contents, so they are safe to return.
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleInvalidRequestBody(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.warn("invalid request body: {}", detail);
        return tooManyCode(ex)
                .map(code -> respond(code, detail))
                .orElseGet(() -> new ResponseEntity<>(
                        ErrorResponse.of(CashuErrorCode.internal_error,
                                detail.isEmpty() ? "Request body failed validation" : detail),
                        HttpStatus.BAD_REQUEST));
    }

    /**
     * The NUT-00 code for a list over its size limit (cashu-mint#521): {@code too_many_inputs}
     * (11014) for proofs, {@code too_many_outputs} (11015) for blinded messages, or empty when the
     * violation is something else.
     *
     * <p>The in-task checks in {@code SwapTask} already answer with these codes, but {@code @Valid}
     * refuses an over-sized body first, so without this a wallet saw {@code internal_error} for the
     * one limit it can act on: splitting the request.
     */
    private static Optional<CashuErrorCode> tooManyCode(MethodArgumentNotValidException ex) {
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            if (!SIZE_CONSTRAINT.equals(error.getCode())) {
                continue;
            }
            if (INPUTS_FIELD.equals(error.getField())) {
                return Optional.of(CashuErrorCode.too_many_inputs);
            }
            if (OUTPUT_FIELDS.contains(error.getField())) {
                return Optional.of(CashuErrorCode.too_many_outputs);
            }
        }
        return Optional.empty();
    }

    /**
     * A malformed P2PK lock in the request body is rejected inside Jackson, so it reaches us wrapped
     * in {@link HttpMessageNotReadableException} rather than as itself. Unwrap it to the same
     * unspendable-proof error; anything else is a body the mint cannot parse. The NUT-00 registry
     * has no code for an unparseable request, so the payload keeps {@code internal_error} as it
     * always has, but the status stays 400: the mint is intact, the request was not.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadableBody(HttpMessageNotReadableException ex) {
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof MalformedP2PKSecretException malformed) {
                return handleMalformedP2PKSecret(malformed);
            }
        }
        log.warn("unreadable request body: {}", ex.getMessage());
        return new ResponseEntity<>(
                ErrorResponse.of(CashuErrorCode.internal_error, "Request body could not be parsed"),
                HttpStatus.BAD_REQUEST);
    }

    /** A gateway 404 on payment lookup means the invoice is not paid, per NUT-04. */
    @ExceptionHandler(HttpClientErrorException.NotFound.class)
    public ResponseEntity<ErrorResponse> handleGatewayNotFound(HttpClientErrorException.NotFound ex) {
        return respond(CashuErrorCode.mint_invoice_not_paid_error);
    }

    @ExceptionHandler(InvoiceNotPaidException.class)
    public ResponseEntity<ErrorResponse> handleInvoiceNotPaid(InvoiceNotPaidException ex) {
        return respond(CashuErrorCode.mint_invoice_not_paid_error);
    }

    /**
     * A payment backend the mint could not reach or that answered with an unhandled error, for
     * example a gateway timeout on the quote status poll ({@code GET /v1/mint/quote/{method}/{id}})
     * or on {@code POST /v1/mint}.
     *
     * <p>Without this the exception reached Tomcat, which logged it at ERROR with Spring's message
     * "I/O error on GET request for .../findByQuoteId?quoteId=&lt;id&gt;": the raw quote id, a bearer
     * claim on a paid unlocked quote (cashu-mint#531). It is logged here instead, with the route
     * pattern rather than the raw path, and with every quote id in the cause chain replaced by its
     * ref. The status stays 500, as before: the fault is ours, not the request's.
     * {@link HttpClientErrorException.NotFound} keeps its own, more specific handler above.
     */
    @ExceptionHandler(RestClientException.class)
    public ResponseEntity<ErrorResponse> handlePaymentBackendFailure(RestClientException ex,
                                                                     jakarta.servlet.http.HttpServletRequest request) {
        String quoteId = quoteIdOf(request);
        Object route = request == null ? null : request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        log.error("payment_backend_error route={} quote_ref={} error={}",
                route == null ? "unmatched" : route, QuoteRef.of(quoteId),
                QuoteRef.redact(ex.getMessage(), quoteId), QuoteRef.redact(ex, quoteId));
        return respond(CashuErrorCode.internal_error, "Payment backend unavailable");
    }

    /** The {@code quote_id} path variable of the matched route, or null when it has none. */
    private static String quoteIdOf(jakarta.servlet.http.HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (variables instanceof java.util.Map<?, ?> map && map.get("quote_id") instanceof String id) {
            return id;
        }
        return null;
    }

    private static ResponseEntity<ErrorResponse> respond(CashuErrorCode code) {
        return new ResponseEntity<>(ErrorResponse.of(code), HttpStatus.valueOf(code.getHttpStatus()));
    }

    private static ResponseEntity<ErrorResponse> respond(CashuErrorCode code, String detail) {
        return detail == null || detail.isBlank()
                ? respond(code)
                : new ResponseEntity<>(ErrorResponse.of(code, detail), HttpStatus.valueOf(code.getHttpStatus()));
    }
}
