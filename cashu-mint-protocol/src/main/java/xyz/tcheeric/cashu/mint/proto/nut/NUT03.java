package xyz.tcheeric.cashu.mint.proto.nut;

import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import xyz.tcheeric.cashu.common.Secret;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.entities.annotation.Nut;
import xyz.tcheeric.cashu.entities.rest.nut03.PostSwapRequest;
import xyz.tcheeric.cashu.entities.rest.nut03.PostSwapResponse;
import xyz.tcheeric.cashu.mint.proto.tasks.SwapTask;
import xyz.tcheeric.cashu.mint.proto.service.impl.DefaultMintLoadService;
import xyz.tcheeric.cashu.mint.proto.service.MintLoadService;
import xyz.tcheeric.cashu.mint.proto.service.MintVaultService;
import xyz.tcheeric.cashu.mint.proto.service.ProofVaultService;
import xyz.tcheeric.cashu.mint.proto.service.SignatureVaultService;

import java.util.UUID;

/**
 * NUT-03: Swap tokens.
 *
 * <p>This class provides static methods for swapping existing proofs for new
 * blinded signatures. Swaps atomically invalidate input proofs and issue new outputs.
 *
 * <p><b>Security:</b> Input proofs are verified cryptographically before invalidation.
 * Per-proof locking prevents double-spend attacks during concurrent swap operations.
 * The total input amount must equal the total output amount (minus fees if applicable).
 *
 * @see <a href="https://github.com/cashubtc/nuts/blob/main/03.md">NUT-03 Specification</a>
 */
@Slf4j
@Nut(3)
public final class NUT03 {

    private NUT03() {
        // Utility class - prevent instantiation
    }

    public static <T extends Secret> PostSwapResponse swap(@NonNull UUID mintId,
                                                           @NonNull PostSwapRequest<T> postSwapRequest,
                                                           @NonNull SignatureVaultService signatureVaultService) throws CashuErrorException {
        return swap(mintId, postSwapRequest, new DefaultMintLoadService(), signatureVaultService);
    }

    public static <T extends Secret> PostSwapResponse swap(@NonNull UUID mintId,
                                                           @NonNull PostSwapRequest<T> postSwapRequest,
                                                           @NonNull MintLoadService mintLoadService,
                                                           @NonNull SignatureVaultService signatureVaultService) throws CashuErrorException {
        return new SwapTask<>(mintId, postSwapRequest, mintLoadService, signatureVaultService).execute();
    }

    /**
     * Swaps using caller-supplied vault services.
     *
     * <p>The swap invalidates its input proofs against the same vault the rest of the request
     * used. Letting the task reach for its own vault client would bind the spend to a different
     * vault than the one wired into the running mint.
     */
    public static <T extends Secret> PostSwapResponse swap(@NonNull UUID mintId,
                                                           @NonNull PostSwapRequest<T> postSwapRequest,
                                                           @NonNull MintLoadService mintLoadService,
                                                           @NonNull SignatureVaultService signatureVaultService,
                                                           @NonNull MintVaultService mintVaultService,
                                                           @NonNull ProofVaultService proofVaultService) throws CashuErrorException {
        return swap(mintId, postSwapRequest, mintLoadService, signatureVaultService, mintVaultService,
                proofVaultService, null, null, null);
    }

    /**
     * Swaps, carrying a redeemer's declaration that the swap credits a voucher (cashu-mint#540).
     *
     * @param rawRedemption the raw {@code X-Cashu-Voucher-Redemption} header, or null
     * @param redeemerToken the raw {@code X-Cashu-Voucher-Redeemer} header, or null
     * @param receipt       receives the declared swap's receipt (its NUT-19 request fingerprint)
     *                      when the swap holds a standing claim; may be null
     */
    public static <T extends Secret> PostSwapResponse swap(@NonNull UUID mintId,
                                                           @NonNull PostSwapRequest<T> postSwapRequest,
                                                           @NonNull MintLoadService mintLoadService,
                                                           @NonNull SignatureVaultService signatureVaultService,
                                                           @NonNull MintVaultService mintVaultService,
                                                           @NonNull ProofVaultService proofVaultService,
                                                           String rawRedemption,
                                                           String redeemerToken,
                                                           java.util.function.Consumer<String> receipt)
            throws CashuErrorException {
        return swap(mintId, postSwapRequest, mintLoadService, signatureVaultService, mintVaultService,
                proofVaultService, rawRedemption, redeemerToken, null, null, receipt);
    }

    /**
     * As above, also carrying an issuer-signed declaration (cashu-mint#610) in place of a token.
     *
     * @param declarant      the raw {@code X-Cashu-Voucher-Declarant} header, or null
     * @param declarationSig the raw {@code X-Cashu-Voucher-Declaration-Sig} header, or null
     */
    public static <T extends Secret> PostSwapResponse swap(@NonNull UUID mintId,
                                                           @NonNull PostSwapRequest<T> postSwapRequest,
                                                           @NonNull MintLoadService mintLoadService,
                                                           @NonNull SignatureVaultService signatureVaultService,
                                                           @NonNull MintVaultService mintVaultService,
                                                           @NonNull ProofVaultService proofVaultService,
                                                           String rawRedemption,
                                                           String redeemerToken,
                                                           String declarant,
                                                           String declarationSig,
                                                           java.util.function.Consumer<String> receipt)
            throws CashuErrorException {
        SwapTask<T> task = new SwapTask<>(mintId, postSwapRequest, mintLoadService, signatureVaultService,
                mintVaultService, proofVaultService)
                .declaringRedemption(rawRedemption, redeemerToken, declarant, declarationSig);
        PostSwapResponse response = task.execute();
        if (receipt != null) {
            task.redemptionReceipt().ifPresent(receipt);
        }
        return response;
    }

}
