package xyz.tcheeric.cashu.mint.proto.tasks;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import xyz.tcheeric.cashu.common.HashToCurveSecret;
import xyz.tcheeric.cashu.common.Mint;
import xyz.tcheeric.cashu.common.nut00.CashuErrorCode;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.common.util.SecretUtil;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateRequest;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateResponse;
import xyz.tcheeric.cashu.mint.proto.crypto.StorageKey;
import xyz.tcheeric.cashu.mint.proto.nut.NUT07;
import xyz.tcheeric.cashu.mint.proto.service.MintProtocolService;
import xyz.tcheeric.cashu.mint.proto.service.MintVaultService;
import xyz.tcheeric.cashu.mint.proto.service.ProofVaultService;
import xyz.tcheeric.cashu.vault.db.model.MintEntity;
import xyz.tcheeric.cashu.vault.db.model.ProofEntity;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #606: checkstate cost one sequential vault lookup per Y, each a sequential scan of
 * {@code t_proof} (about 28ms per Y on staging, 3.2s for 100 Ys). The mint-scoped bulk lookup
 * answers every Y in one indexed query, so a mint's whole request is one vault call.
 */
class CheckStateTaskReadsTheVaultOncePerMintTest {

    private static final UUID MINT_ID = UUID.fromString("1f240ace-0e4e-42dd-bdcb-9ad4ce8eaeae");

    private static final int YS = 100;

    @Test
    @DisplayName("100 Ys cost one bulk vault call and no per-Y lookups")
    void oneHundredYsCostOneBulkVaultCall() throws CashuErrorException {
        List<String> ys = ys(YS);
        ProofVaultService vault = vaultRecording(List.of());

        checkState(vault, ys).execute();

        verify(vault, times(1)).recordedProofs(eq(MINT_ID), anyCollection());
        verify(vault, never()).retrieveProof(any(StorageKey.class));
    }

    @Test
    @DisplayName("states and witnesses are per Y and in request order, as before")
    void statesAndWitnessesArePerYInRequestOrder() throws CashuErrorException {
        List<String> ys = ys(4);
        ProofVaultService vault = vaultRecording(List.of(
                row(ys.get(0), ProofEntity.STATE_SPENT, "{\"signatures\":[\"aa\"]}"),
                row(ys.get(1), ProofEntity.STATE_PENDING, "{\"signatures\":[\"bb\"]}"),
                row(ys.get(3), ProofEntity.STATE_UNSPENT, null)));

        PostCheckStateResponse response = checkState(vault, ys).execute();

        assertThat(response.getStates())
                .extracting(state -> state.getHashToCurveSecret().toString())
                .containsExactlyElementsOf(ys);
        assertThat(response.getStates())
                .extracting(PostCheckStateResponse.ResponseState::getState)
                .containsExactly(NUT07.SPENT, NUT07.PENDING, NUT07.UNSPENT, NUT07.UNSPENT);
        assertThat(response.getStates().get(0).getWitness()).isNotNull();
        assertThat(response.getStates().get(1).getWitness()).isNotNull();
        assertThat(response.getStates().get(2).getWitness()).isNull();
        assertThat(response.getStates().get(3).getWitness()).isNull();
    }

    @Test
    @DisplayName("a failed bulk lookup fails the request, it never reads as UNSPENT")
    void aFailedBulkLookupFailsTheRequest() throws CashuErrorException {
        ProofVaultService vault = Mockito.mock(ProofVaultService.class);
        when(vault.recordedProofs(any(UUID.class), anyCollection()))
                .thenThrow(new CashuErrorException(CashuErrorCode.internal_error, "vault unavailable"));
        when(vault.retrieveProof(any(StorageKey.class))).thenReturn(null);

        assertThatThrownBy(() -> checkState(vault, ys(3)).execute()).isInstanceOf(CashuErrorException.class);
    }

    private static ProofVaultService vaultRecording(List<ProofEntity> rows) throws CashuErrorException {
        ProofVaultService vault = Mockito.mock(ProofVaultService.class);
        when(vault.recordedProofs(eq(MINT_ID), anyCollection())).thenAnswer(call -> {
            Collection<StorageKey> asked = call.getArgument(1);
            return rows.stream().filter(r -> asked.contains(StorageKey.of(r.getSecret()))).toList();
        });
        // The per-Y path, for the red run: answer the same rows so only the call count differs.
        when(vault.retrieveProof(any(StorageKey.class))).thenAnswer(call -> {
            StorageKey key = call.getArgument(0);
            return rows.stream().filter(r -> key.equals(StorageKey.of(r.getSecret()))).findFirst().orElse(null);
        });
        return vault;
    }

    private static ProofEntity row(String y, String state, String witness) {
        ProofEntity proof = new ProofEntity();
        proof.setSecret(y);
        proof.setState(state);
        proof.setWitness(witness);
        return proof;
    }

    private static List<String> ys(int count) {
        List<String> ys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ys.add(SecretUtil.toYFromString(String.format("%064x", i + 1)));
        }
        return ys;
    }

    private static CheckStateTask checkState(ProofVaultService vault, List<String> ys) {
        MintProtocolService protocol = Mockito.mock(MintProtocolService.class);
        when(protocol.toMintEntity(any(Mint.class))).thenReturn(Mockito.mock(MintEntity.class));
        return new CheckStateTask(MINT_ID,
                new PostCheckStateRequest(ys.stream().map(HashToCurveSecret::fromString).toList()),
                protocol, vault, Mockito.mock(MintVaultService.class));
    }
}
