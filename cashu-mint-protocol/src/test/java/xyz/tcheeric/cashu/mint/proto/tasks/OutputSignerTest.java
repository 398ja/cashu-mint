package xyz.tcheeric.cashu.mint.proto.tasks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import xyz.tcheeric.cashu.common.BlindSignature;
import xyz.tcheeric.cashu.common.BlindedMessage;
import xyz.tcheeric.cashu.common.KeysetId;
import xyz.tcheeric.cashu.common.Mint;
import xyz.tcheeric.cashu.common.PrivateKey;
import xyz.tcheeric.cashu.common.PublicKey;
import xyz.tcheeric.cashu.common.nut00.CashuErrorCode;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.mint.proto.domain.SignatureSource;
import xyz.tcheeric.cashu.mint.proto.service.MintProtocolService;
import xyz.tcheeric.cashu.mint.proto.service.SignatureVaultService;
import xyz.tcheeric.cashu.mint.proto.service.impl.DefaultSignatureVaultService;

/** AAE aae/dec03 assertions for {@link OutputSigner}: order, exact key, all or nothing. */
class OutputSignerTest {

    private static final String KS = "00aabbccddeeff11";
    private static final int[] AMOUNTS = {1024, 256, 128, 64, 16, 8, 8, 1};

    @Test
    void signsEveryOutputInOrderWithItsOwnKey() throws Exception {
        MintProtocolService service = mock(MintProtocolService.class);
        java.util.Map<Integer, PrivateKey> keys = new java.util.HashMap<>();
        for (int a : AMOUNTS) {
            keys.computeIfAbsent(a, x -> PrivateKey.generateRandom());
        }
        for (var e : keys.entrySet()) {
            when(service.getPrivateKeyForSigning(eq(KS), eq(e.getKey()), any())).thenReturn(e.getValue());
        }
        List<BlindedMessage> outs = outputs();

        List<BlindSignature> sigs = OutputSigner.signAll(new Mint(UUID.randomUUID().toString()), outs, service,
                new DefaultSignatureVaultService(), SignatureSource.MINT);

        assertThat(sigs).hasSize(outs.size());
        for (int i = 0; i < outs.size(); i++) {
            assertThat(sigs.get(i).getAmount()).isEqualTo(outs.get(i).getAmount());
            byte[] expected = xyz.tcheeric.cashu.crypto.BDHKEUtils.signBlindedMessage(
                    outs.get(i).getBlindedMessage().getBytes(), keys.get(outs.get(i).getAmount()).getBytes());
            byte[] exp33 = expected.length == 33 ? expected
                    : xyz.tcheeric.cashu.common.Signature.fromBytes(expected).getCompressedBytes();
            assertThat(sigs.get(i).getBlindedSignature().getCompressedBytes()).isEqualTo(exp33);
        }
    }

    @Test
    void oneFailingOutputFailsTheWholeRequest() throws Exception {
        MintProtocolService service = mock(MintProtocolService.class);
        when(service.getPrivateKeyForSigning(anyString(), any(), any())).thenReturn(PrivateKey.generateRandom());
        when(service.getPrivateKeyForSigning(eq(KS), eq(64), any()))
                .thenThrow(new CashuErrorException(CashuErrorCode.keyset_inactive));

        assertThatThrownBy(() -> OutputSigner.signAll(new Mint(UUID.randomUUID().toString()), outputs(), service,
                new DefaultSignatureVaultService(), SignatureSource.MINT))
                .isInstanceOf(CashuErrorException.class);
    }

    // Under a 300-customer staging burst, about 50 voucher mints landed in one second. Each output
    // was stored in its own transaction, so one 15-output mint took 15 connections from a 10-slot
    // pool in turn, and every phase of every mint queued behind them. One request is now one write.
    @Test
    void allOutputsAreStoredInOneWriteAfterEveryOneIsSigned() throws Exception {
        MintProtocolService service = mock(MintProtocolService.class);
        when(service.getPrivateKeyForSigning(anyString(), any(), any())).thenReturn(PrivateKey.generateRandom());
        SignatureVaultService vault = mock(SignatureVaultService.class);
        List<BlindedMessage> outs = outputs();

        List<BlindSignature> sigs = OutputSigner.signAll(new Mint(UUID.randomUUID().toString()), outs, service,
                vault, SignatureSource.MINT);

        verify(vault, times(1)).storeAll(eq(outs), eq(sigs), eq(SignatureSource.MINT));
        verify(vault, never()).store(any(), any(), any());
    }

    // With the in-memory vault, every signature of the request can be read back afterwards.
    @Test
    void everySignatureIsRecorded() throws Exception {
        MintProtocolService service = mock(MintProtocolService.class);
        when(service.getPrivateKeyForSigning(anyString(), any(), any())).thenReturn(PrivateKey.generateRandom());
        DefaultSignatureVaultService vault = new DefaultSignatureVaultService();
        List<BlindedMessage> outs = outputs();

        OutputSigner.signAll(new Mint(UUID.randomUUID().toString()), outs, service, vault, SignatureSource.MINT);

        for (BlindedMessage out : outs) {
            assertThat(vault.retrieve(out)).isNotNull();
        }
    }

    // A failure while signing stores nothing: the request fails before any signature is recorded.
    @Test
    void aSigningFailureStoresNothing() throws Exception {
        MintProtocolService service = mock(MintProtocolService.class);
        when(service.getPrivateKeyForSigning(anyString(), any(), any())).thenReturn(PrivateKey.generateRandom());
        when(service.getPrivateKeyForSigning(eq(KS), eq(64), any()))
                .thenThrow(new CashuErrorException(CashuErrorCode.keyset_inactive));
        DefaultSignatureVaultService vault = spy(new DefaultSignatureVaultService());

        assertThatThrownBy(() -> OutputSigner.signAll(new Mint(UUID.randomUUID().toString()), outputs(), service,
                vault, SignatureSource.MINT)).isInstanceOf(CashuErrorException.class);

        verify(vault, never()).storeAll(any(), any(), any());
        verify(vault, never()).store(any(), any(), any());
    }

    // A refused write (an output already signed by a racing request) fails the whole request.
    @Test
    void aRefusedWriteFailsTheRequest() throws Exception {
        MintProtocolService service = mock(MintProtocolService.class);
        when(service.getPrivateKeyForSigning(anyString(), any(), any())).thenReturn(PrivateKey.generateRandom());
        DefaultSignatureVaultService vault = spy(new DefaultSignatureVaultService());
        org.mockito.Mockito.doThrow(new CashuErrorException(CashuErrorCode.outputs_already_signed))
                .when(vault).storeAll(any(), any(), any());

        assertThatThrownBy(() -> OutputSigner.signAll(new Mint(UUID.randomUUID().toString()), outputs(), service,
                vault, SignatureSource.MINT))
                .isInstanceOf(CashuErrorException.class)
                .extracting(e -> ((CashuErrorException) e).getErrorCode())
                .isEqualTo(CashuErrorCode.outputs_already_signed);
    }

    private static List<BlindedMessage> outputs() {
        List<BlindedMessage> outs = new ArrayList<>();
        for (int a : AMOUNTS) {
            BlindedMessage bm = new BlindedMessage();
            bm.setAmount(a);
            bm.setKeySetId(KeysetId.fromString(KS));
            bm.setBlindedMessage(PublicKey.fromBytes(PrivateKey.derivePublicKey(PrivateKey.generateRandom()).getBytes()));
            outs.add(bm);
        }
        return outs;
    }
}
