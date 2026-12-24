package xyz.tcheeric.cashu.mint.rest.service;

import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import lombok.Value;
import xyz.tcheeric.cashu.common.HashToCurveSecret;
import xyz.tcheeric.cashu.common.Mint;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateRequest;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateResponse;
import xyz.tcheeric.cashu.mint.proto.nut.NUT07;
import xyz.tcheeric.cashu.mint.proto.service.MintLoadService;
import xyz.tcheeric.cashu.mint.proto.service.MintProtocolService;
import xyz.tcheeric.cashu.mint.proto.service.MintVaultService;
import xyz.tcheeric.cashu.mint.proto.service.ProofVaultService;
import xyz.tcheeric.cashu.mint.proto.service.impl.DefaultMintVaultService;
import xyz.tcheeric.cashu.mint.proto.service.impl.DefaultProofVaultService;
import xyz.tcheeric.cashu.mint.proto.service.impl.MintProtocolServiceFactory;
import xyz.tcheeric.cashu.mint.proto.service.impl.RequestScopedProofLookupCache;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Merges NUT-07 proof states across every mint this deployment serves.
 *
 * <p>The merge is keyed on the <em>requested</em> {@code Ys} rather than on what the mints
 * happened to know, because NUT-07 requires one state per requested {@code Y}, in request
 * order. A shorter or reordered response cannot be lined up with the request, so a wallet
 * silently misreads which proof is spent.
 *
 * <p>Archived mints are consulted unconditionally: reporting a spent proof as unspent is the
 * dangerous direction of this error, and a proof spent at an archived mint is invisible to the
 * active ones.
 *
 * @see <a href="https://github.com/cashubtc/nuts/blob/main/07.md">NUT-07</a>
 */
@Slf4j
public class CrossMintCheckStateMerger {

    /**
     * Queries one mint for the state of the requested {@code Ys}. Named so the merge can be
     * tested without a vault behind {@link NUT07}.
     *
     * <p>The vault service is a parameter rather than something the query captures, because the
     * merge hands every mint the same request-scoped lookup cache. See {@link #merge}.
     */
    @FunctionalInterface
    interface MintCheckStateQuery {

        PostCheckStateResponse checkState(UUID mintId,
                                          PostCheckStateRequest request,
                                          ProofVaultService proofVaultService) throws CashuErrorException;
    }

    private final MintLoadService mintLoadService;

    private final MintCheckStateQuery mintCheckStateQuery;

    private final ProofVaultService proofVaultService;

    public CrossMintCheckStateMerger(@NonNull MintLoadService mintLoadService) {
        this(mintLoadService, new DefaultProofVaultService());
    }

    public CrossMintCheckStateMerger(@NonNull MintLoadService mintLoadService,
                                     @NonNull ProofVaultService proofVaultService) {
        this(mintLoadService, proofVaultService, CrossMintCheckStateMerger::checkStateAtMint);
    }

    CrossMintCheckStateMerger(@NonNull MintLoadService mintLoadService,
                              @NonNull MintCheckStateQuery mintCheckStateQuery) {
        this(mintLoadService, new DefaultProofVaultService(), mintCheckStateQuery);
    }

    CrossMintCheckStateMerger(@NonNull MintLoadService mintLoadService,
                              @NonNull ProofVaultService proofVaultService,
                              @NonNull MintCheckStateQuery mintCheckStateQuery) {
        this.mintLoadService = mintLoadService;
        this.proofVaultService = proofVaultService;
        this.mintCheckStateQuery = mintCheckStateQuery;
    }

    /**
     * Runs one mint's NUT-07 check against the supplied vault service, so the caller decides what
     * the task reads through. The remaining collaborators are the process-wide ones {@link NUT07}'s
     * own convenience overload would have created.
     */
    private static PostCheckStateResponse checkStateAtMint(UUID mintId,
                                                          PostCheckStateRequest request,
                                                          ProofVaultService proofVaultService)
            throws CashuErrorException {
        MintProtocolService mintProtocolService = MintProtocolServiceFactory.getInstance();
        MintVaultService mintVaultService = new DefaultMintVaultService();
        return NUT07.checkState(mintId, request, mintProtocolService, proofVaultService, mintVaultService);
    }

    /**
     * Checks every requested {@code Y} against all mints.
     *
     * <p><b>This method is the cache scope boundary.</b> The lookup cache is created here and
     * referenced only by this stack frame, so it dies when the merge returns, which is once per
     * {@code /v1/checkstate} request. That matters because a proof moves
     * {@code UNSPENT -> PENDING -> SPENT}: a cache that survived into the next request could report
     * a spent proof as spendable, so the fix for redundant reads must not become a double-spend
     * window. Within one merge the reuse is sound, because the vault lookup is keyed on the curve
     * point alone with no mint identifier, so the mints below are asking one question repeatedly
     * and receiving one answer. Measured on staging: 20 distinct proofs cost 120 vault GETs over 20
     * distinct keys, 6.0 per {@code Y}; this collapses that to 20.
     *
     * @param request the requested {@code Ys}
     * @return one state per requested {@code Y}, in request order
     * @throws CashuErrorException if a mint fails to answer
     */
    public PostCheckStateResponse merge(@NonNull PostCheckStateRequest request) throws CashuErrorException {
        ProofVaultService lookupCache = new RequestScopedProofLookupCache(proofVaultService);
        Map<String, ProofState> statesByY = new HashMap<>();
        for (Mint mint : allMints()) {
            mergeMintStates(statesByY, mint, request, lookupCache);
        }
        PostCheckStateResponse response = respondInRequestOrder(request, statesByY);
        logOutcome(response);
        return response;
    }

    /**
     * The one INFO line per checkstate call (#612): how many Ys and how many in each state, with
     * the request correlation id also carried by the NUT-09 restore line. No Y appears in it.
     */
    static String summarize(PostCheckStateResponse response, String cid) {
        int ys = 0;
        int unspent = 0;
        int pending = 0;
        int spent = 0;
        if (response.getStates() != null) {
            for (PostCheckStateResponse.ResponseState state : response.getStates()) {
                ys++;
                if (NUT07.SPENT.equals(state.getState())) {
                    spent++;
                } else if (NUT07.PENDING.equals(state.getState())) {
                    pending++;
                } else {
                    unspent++;
                }
            }
        }
        return "NUT-07 checkstate completed: ys=" + ys + " UNSPENT=" + unspent + " PENDING=" + pending
                + " SPENT=" + spent + " cid=" + cid;
    }

    /** Logs {@link #summarize}; per-Y detail is DEBUG only and carries an 8-character prefix, never a full Y. */
    private static void logOutcome(PostCheckStateResponse response) {
        String cid = xyz.tcheeric.cashu.mint.proto.util.RequestCorrelation.current();
        log.info("{}", summarize(response, cid));
        if (log.isDebugEnabled() && response.getStates() != null) {
            for (PostCheckStateResponse.ResponseState state : response.getStates()) {
                log.debug("NUT-07 checkstate cid={} y={}.. state={}", cid,
                        yPrefix(state.getHashToCurveSecret()), state.getState());
            }
        }
    }

    static String yPrefix(Object y) {
        String s = String.valueOf(y);
        return s.substring(0, Math.min(8, s.length()));
    }

    /**
     * The mints to ask, each one once.
     *
     * <p>Both generations are loaded because a proof can belong to a retired keyset and must still
     * report its state (NUT-07 says nothing about the keyset being current). But
     * {@code DBMintVault.load(boolean)} ignores its {@code archived} argument and answers every mint
     * either way, so the two calls return the same mints and the naive union asked each one twice.
     * That doubled the {@code CheckStateTask} count on every request.
     *
     * <p>De-duplicating by id rather than by object is deliberate: the two loads populate the same
     * mint with <em>different</em> keysets, so the instances are not equal and neither is a superset
     * of the other. This is safe only because {@link #mergeMintStates} uses nothing but
     * {@code mint.getId()}: the keysets a mint carries here are never read. A future caller that
     * needs the keysets must not reuse this list.
     *
     * <p>Fixing the vault to honour {@code archived} would not remove the need for this. Staging has
     * three archived keysets hanging off non-archived mints, so filtering mints by their own flag
     * makes archived keysets unreachable and breaks NUT-02 redemption. See cashu-vault#145.
     */
    private List<Mint> allMints() throws CashuErrorException {
        Map<String, Mint> mintsById = new LinkedHashMap<>();
        putAll(mintsById, mintLoadService.load(false));
        putAll(mintsById, mintLoadService.load(true));
        return List.copyOf(mintsById.values());
    }

    private static void putAll(Map<String, Mint> target, List<Mint> loaded) {
        if (loaded == null) {
            return;
        }
        for (Mint mint : loaded) {
            if (mint != null && mint.getId() != null) {
                target.putIfAbsent(mint.getId(), mint);
            }
        }
    }

    private void mergeMintStates(Map<String, ProofState> statesByY,
                                 Mint mint,
                                 PostCheckStateRequest request,
                                 ProofVaultService lookupCache) throws CashuErrorException {
        PostCheckStateResponse response =
                mintCheckStateQuery.checkState(UUID.fromString(mint.getId()), request, lookupCache);
        if (response == null || response.getStates() == null) {
            return;
        }
        for (PostCheckStateResponse.ResponseState state : response.getStates()) {
            if (state.getHashToCurveSecret() == null || state.getState() == null) {
                continue;
            }
            String key = state.getHashToCurveSecret().toString();
            ProofState candidate = new ProofState(state.getState(), state.getWitness());
            statesByY.merge(key, candidate, ProofState::mostAuthoritative);
        }
    }

    private static PostCheckStateResponse respondInRequestOrder(PostCheckStateRequest request,
                                                                Map<String, ProofState> statesByY) {
        PostCheckStateResponse response = new PostCheckStateResponse();
        for (HashToCurveSecret requested : request.getHashToCurveSecrets()) {
            ProofState found = statesByY.getOrDefault(requested.toString(), ProofState.unspent());
            PostCheckStateResponse.ResponseState responseState = new PostCheckStateResponse.ResponseState();
            responseState.setHashToCurveSecret(requested);
            responseState.setState(found.getState());
            responseState.setWitness(found.getWitness());
            response.addResponseState(responseState);
        }
        return response;
    }

    /**
     * A proof state as one mint reported it, with the NUT-10 witness that spent it.
     */
    @Value
    static class ProofState {

        String state;

        String witness;

        static ProofState unspent() {
            return new ProofState(NUT07.UNSPENT, null);
        }

        /**
         * Picks the state a wallet must act on: {@code SPENT} beats {@code PENDING} beats
         * {@code UNSPENT}. A witness is carried forward when the winner does not have one,
         * since only the mint that recorded the spend knows it.
         */
        ProofState mostAuthoritative(ProofState other) {
            ProofState winner = rank(other.state) > rank(state) ? other : this;
            String witness = winner.witness != null ? winner.witness
                    : (winner == this ? other.witness : this.witness);
            return new ProofState(winner.state, witness);
        }

        private static int rank(String state) {
            if (NUT07.SPENT.equals(state)) {
                return 2;
            }
            if (NUT07.PENDING.equals(state)) {
                return 1;
            }
            if (NUT07.UNSPENT.equals(state)) {
                return 0;
            }
            // #556: an unknown state must not silently rank as either answer.
            throw new IllegalStateException("Unknown NUT-07 state: " + state);
        }
    }
}
