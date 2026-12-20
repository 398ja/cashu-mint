package xyz.tcheeric.cashu.mint.rest.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import xyz.tcheeric.cashu.common.HashToCurveSecret;
import xyz.tcheeric.cashu.common.Mint;
import xyz.tcheeric.cashu.common.nut00.CashuErrorCode;
import xyz.tcheeric.cashu.common.nut17.SubscriptionKind;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateRequest;
import xyz.tcheeric.cashu.mint.proto.service.MintLoadService;
import xyz.tcheeric.cashu.mint.proto.service.MintProtocolService;
import xyz.tcheeric.cashu.mint.proto.service.MintVaultService;
import xyz.tcheeric.cashu.mint.proto.service.impl.DefaultProofVaultService;
import xyz.tcheeric.cashu.mint.proto.tasks.CheckStateTask;
import xyz.tcheeric.cashu.vault.db.model.MintEntity;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * The till path (#607 acceptance): a till is admitted while its terminal credential reads UNSPENT
 * at {@code /v1/checkstate} (gateway-customer {@code TerminalCredentialVerifier}, wallet
 * {@code credentialState}). Revoking the till spends that credential. If the vault read fails and
 * the mint answers UNSPENT anyway, a revoked till is let back in. So a mint or vault error must
 * reach the caller as an error, through the same chain production uses: the merger, the real
 * {@link CheckStateTask} and the real {@link DefaultProofVaultService}, with only the vault read
 * replaced. NUT-17 {@code proof_state} must likewise send no state rather than UNSPENT.
 */
class VaultErrorNeverReadsAsUnspentTest {

    /** The Y of a revoked till's terminal credential: spent at the vault, which is now failing. */
    private static final String REVOKED_TILL_CREDENTIAL_Y =
            "02599b9ea0a1ad4143706c2a5a4a568ce442dd4313e1cf1f7f0b58a317c1a355ee";

    private static final DefaultProofVaultService FAILING_VAULT = new DefaultProofVaultService(y -> {
        throw new CashuErrorException(CashuErrorCode.internal_error, "vault unavailable");
    }, (mintId, ys) -> {
        throw new CashuErrorException(CashuErrorCode.internal_error, "vault unavailable");
    });

    @Test
    @DisplayName("till path: checkstate for a revoked till credential errors when the vault fails")
    void checkStateForATillCredentialErrorsWhenTheVaultFails() {
        CrossMintCheckStateMerger merger = new CrossMintCheckStateMerger(oneMint(), FAILING_VAULT,
                (mintId, request, lookupCache) -> new CheckStateTask(
                        mintId, request, mintProtocolService(), lookupCache,
                        Mockito.mock(MintVaultService.class)).execute());
        PostCheckStateRequest request = new PostCheckStateRequest(
                List.of(HashToCurveSecret.fromString(REVOKED_TILL_CREDENTIAL_Y)));

        assertThatThrownBy(() -> merger.merge(request))
                .as("an UNSPENT answer here admits a revoked till")
                .isInstanceOf(CashuErrorException.class);
    }

    @Test
    @DisplayName("NUT-17: a failed vault read sends no proof_state, never UNSPENT")
    void aFailedVaultReadSendsNoProofState() throws Exception {
        WebSocketSession session = Mockito.mock(WebSocketSession.class);
        when(session.getId()).thenReturn("session-1");
        when(session.isOpen()).thenReturn(true);
        SubscriptionManager manager = new SubscriptionManager(
                new ObjectMapper(), FAILING_VAULT, Mockito.mock(MintProtocolService.class), "sat");

        String subId = manager.subscribe(session, SubscriptionKind.proof_state, List.of(REVOKED_TILL_CREDENTIAL_Y));
        manager.sendCurrentState(session, subId, SubscriptionKind.proof_state);

        ArgumentCaptor<TextMessage> sent = ArgumentCaptor.forClass(TextMessage.class);
        Mockito.verify(session, Mockito.atLeast(0)).sendMessage(sent.capture());
        assertThat(sent.getAllValues())
                .extracting(TextMessage::getPayload)
                .noneMatch(payload -> payload.contains("UNSPENT"));
    }

    private static MintLoadService oneMint() {
        List<Mint> mints = List.of(new Mint(UUID.randomUUID().toString()));
        return new MintLoadService() {
            @Override
            public Mint load(UUID mintId, boolean archive) {
                return new Mint(mintId.toString());
            }

            @Override
            public List<Mint> load(boolean archive) {
                return mints;
            }
        };
    }

    private static MintProtocolService mintProtocolService() {
        MintProtocolService protocol = Mockito.mock(MintProtocolService.class);
        when(protocol.toMintEntity(any(Mint.class))).thenReturn(Mockito.mock(MintEntity.class));
        return protocol;
    }
}
