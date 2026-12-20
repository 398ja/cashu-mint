package xyz.tcheeric.cashu.mint.proto.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import xyz.tcheeric.cashu.common.HashToCurveSecret;
import xyz.tcheeric.cashu.common.Mint;
import xyz.tcheeric.cashu.common.nut00.CashuErrorCode;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateRequest;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateResponse;
import xyz.tcheeric.cashu.mint.proto.crypto.ProofSecret;
import xyz.tcheeric.cashu.mint.proto.crypto.StorageKey;
import xyz.tcheeric.cashu.mint.proto.nut.NUT07;
import xyz.tcheeric.cashu.mint.proto.service.impl.DefaultProofVaultService;
import xyz.tcheeric.cashu.mint.proto.tasks.CheckStateTask;
import xyz.tcheeric.cashu.vault.api.db.impl.DBProofVault;
import xyz.tcheeric.cashu.vault.db.model.MintEntity;
import xyz.tcheeric.cashu.vault.db.model.ProofEntity;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * A vault error must never read as "no proof recorded" (#607).
 *
 * <p>{@code null} from a proof lookup means UNSPENT to every caller: NUT-07 checkstate, NUT-17
 * {@code proof_state}, and the default {@code recordedProofs}. Both lookups used to catch
 * {@link CashuErrorException} and return {@code null}, so a failed read answered UNSPENT for a
 * proof that might be spent. Only a genuine empty answer from the vault may mean UNSPENT.
 */
class DefaultProofVaultServiceFailsClosedTest {

    private static final UUID MINT_ID = UUID.fromString("1f240ace-0e4e-42dd-bdcb-9ad4ce8eaeae");

    private static final String Y = "02599b9ea0a1ad4143706c2a5a4a568ce442dd4313e1cf1f7f0b58a317c1a355ee";

    private static CashuErrorException vaultFailure() {
        return new CashuErrorException(CashuErrorCode.internal_error, "vault unavailable");
    }

    @Test
    @DisplayName("a failed lookup by Y throws instead of answering no-proof")
    void aFailedLookupByYThrows() {
        DefaultProofVaultService svc = new DefaultProofVaultService(y -> {
            throw vaultFailure();
        }, (mint, ys) -> {
            throw vaultFailure();
        });

        assertThatThrownBy(() -> svc.retrieveProof(StorageKey.of(Y)))
                .isInstanceOf(CashuErrorException.class);
    }

    @Test
    @DisplayName("a failed lookup by secret throws instead of answering no-proof")
    void aFailedLookupBySecretThrows() {
        try (MockedStatic<DBProofVault> vault = Mockito.mockStatic(DBProofVault.class)) {
            vault.when(() -> DBProofVault.retrieveProof(anyString(), anyString())).thenThrow(vaultFailure());

            DefaultProofVaultService svc = new DefaultProofVaultService();

            assertThatThrownBy(() -> svc.retrieveProof(MINT_ID, new ProofSecret("ab".repeat(32))))
                    .isInstanceOf(CashuErrorException.class);
        }
    }

    @Test
    @DisplayName("the default recordedProofs does not treat a failed lookup as not recorded")
    void theDefaultRecordedProofsPropagatesAFailedLookup() {
        DefaultProofVaultService failing = new DefaultProofVaultService(y -> {
            throw vaultFailure();
        }, (mint, ys) -> {
            throw vaultFailure();
        });
        // Only the default method, so the per-key path rather than the bulk override is exercised.
        ProofVaultService perKey = new ProofVaultService() {
            @Override
            public ProofEntity retrieveProof(UUID mintId, ProofSecret secret) {
                return null;
            }

            @Override
            public ProofEntity retrieveProof(StorageKey key) throws CashuErrorException {
                return failing.retrieveProof(key);
            }
        };

        assertThatThrownBy(() -> perKey.recordedProofs(MINT_ID, List.of(StorageKey.of(Y))))
                .isInstanceOf(CashuErrorException.class);
    }

    @Test
    @DisplayName("checkstate fails when the vault lookup fails, rather than answering UNSPENT")
    void checkStateFailsWhenTheVaultLookupFails() {
        DefaultProofVaultService svc = new DefaultProofVaultService(y -> {
            throw vaultFailure();
        }, (mint, ys) -> {
            throw vaultFailure();
        });

        assertThatThrownBy(() -> checkState(svc).execute()).isInstanceOf(CashuErrorException.class);
    }

    @Test
    @DisplayName("unchanged: a Y the vault does not hold is UNSPENT")
    void aYTheVaultDoesNotHoldIsUnspent() throws CashuErrorException {
        PostCheckStateResponse response = checkState(new DefaultProofVaultService(y -> null, (mint, ys) -> List.of())).execute();

        assertThat(response.getStates().get(0).getState()).isEqualTo(NUT07.UNSPENT);
        assertThat(response.getStates().get(0).getWitness()).isNull();
    }

    @Test
    @DisplayName("unchanged: a spent row is SPENT with its witness")
    void aSpentRowIsSpentWithItsWitness() throws CashuErrorException {
        ProofEntity spent = new ProofEntity();
        spent.setSecret(Y);
        spent.setState(ProofEntity.STATE_SPENT);
        spent.setWitness("{\"signatures\":[\"aa\"]}");

        PostCheckStateResponse response = checkState(new DefaultProofVaultService(y -> spent, (mint, ys) -> List.of(spent))).execute();

        assertThat(response.getStates().get(0).getState()).isEqualTo(NUT07.SPENT);
        assertThat(response.getStates().get(0).getWitness()).isNotNull();
    }

    private static CheckStateTask checkState(ProofVaultService vault) {
        MintProtocolService protocol = Mockito.mock(MintProtocolService.class);
        when(protocol.toMintEntity(any(Mint.class))).thenReturn(Mockito.mock(MintEntity.class));
        return new CheckStateTask(MINT_ID,
                new PostCheckStateRequest(List.of(HashToCurveSecret.fromString(Y))),
                protocol, vault, Mockito.mock(MintVaultService.class));
    }
}
