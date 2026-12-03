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
 *
 * <p>Every output is signed first, then all signatures are recorded in one
 * {@link SignatureVaultService#storeAll} call. Recording each output in its own transaction made a
 * 15-output voucher mint take a pooled connection 15 times; with about 50 mints arriving in one
 * second on staging, every phase of every mint queued for the pool. A signature is still recorded
 * before any is returned, and a request that fails while signing records nothing.
 */
public final class OutputSigner {

    private OutputSigner() {
    }

    public static List<BlindSignature> signAll(@NonNull Mint mint,
                                               @NonNull List<BlindedMessage> outputs,
                                               @NonNull MintProtocolService mintProtocolService,
                                               @NonNull SignatureVaultService signatureVaultService,
                                               @NonNull SignatureSource source) throws CashuErrorException {
        Collecting collecting = new Collecting(signatureVaultService);
        List<BlindSignature> signatures = new ArrayList<>(outputs.size());
        for (BlindedMessage bm : outputs) {
            signatures.add(new SignBlindedMessageTask(
                    mint, bm, mintProtocolService, collecting, source).execute());
        }
        signatureVaultService.storeAll(collecting.messages, collecting.signatures, source);
        return signatures;
    }

    /** Holds each signature the sign task would store, so the request records them in one write. */
    private static final class Collecting implements SignatureVaultService {
        private final SignatureVaultService delegate;
        private final List<BlindedMessage> messages = new ArrayList<>();
        private final List<BlindSignature> signatures = new ArrayList<>();

        private Collecting(SignatureVaultService delegate) {
            this.delegate = delegate;
        }

        @Override
        public void store(BlindedMessage message, BlindSignature signature, SignatureSource source) {
            messages.add(message);
            signatures.add(signature);
        }

        @Override
        public BlindSignature retrieve(BlindedMessage message) throws CashuErrorException {
            return delegate.retrieve(message);
        }

        @Override
        public boolean isDurable() {
            return delegate.isDurable();
        }
    }
}
