package xyz.tcheeric.cashu.mint.proto.tasks;

import java.util.ArrayList;
import java.util.List;
import lombok.NonNull;
import xyz.tcheeric.cashu.common.BlindSignature;
import xyz.tcheeric.cashu.common.BlindedMessage;
import xyz.tcheeric.cashu.common.Mint;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.mint.proto.domain.SignatureSource;
import xyz.tcheeric.cashu.mint.proto.service.MintProtocolService;
import xyz.tcheeric.cashu.mint.proto.service.SignatureVaultService;

/**
 * Signs the outputs of one issuance request, in request order.
 *
 * <p>One output's failure fails the whole request: the caller gets an exception, never a partial
 * list of signatures.
 */
public final class OutputSigner {

    private OutputSigner() {
    }

    public static List<BlindSignature> signAll(@NonNull Mint mint,
                                               @NonNull List<BlindedMessage> outputs,
                                               @NonNull MintProtocolService mintProtocolService,
                                               @NonNull SignatureVaultService signatureVaultService,
                                               @NonNull SignatureSource source) throws CashuErrorException {
        List<BlindSignature> signatures = new ArrayList<>(outputs.size());
        for (BlindedMessage bm : outputs) {
            signatures.add(new SignBlindedMessageTask(
                    mint, bm, mintProtocolService, signatureVaultService, source).execute());
        }
        return signatures;
    }
}
