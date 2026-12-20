package xyz.tcheeric.cashu.mint.proto.service.impl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.mint.proto.crypto.ProofSecret;
import xyz.tcheeric.cashu.mint.proto.crypto.SpentProofKey;
import xyz.tcheeric.cashu.mint.proto.crypto.StorageKey;
import xyz.tcheeric.cashu.mint.proto.service.ProofVaultService;
import xyz.tcheeric.cashu.vault.api.db.impl.DBProofVault;
import xyz.tcheeric.cashu.vault.db.model.ProofEntity;

import java.util.UUID;

@Service
@Slf4j
public class DefaultProofVaultService implements ProofVaultService {

    /**
     * The vault read behind {@link #retrieveProof(StorageKey)}: the row recorded under a curve
     * point, or {@code null} when the vault holds none. A failed read throws.
     */
    @FunctionalInterface
    public interface ProofReadByKey {
        ProofEntity read(String yHex) throws CashuErrorException;
    }

    /**
     * The vault read behind {@link #recordedProofs}: this mint's rows under any of the keys. A
     * failed read throws.
     */
    @FunctionalInterface
    public interface BulkProofLookup {
        java.util.List<ProofEntity> lookup(String mintId, java.util.List<String> yHexes) throws CashuErrorException;
    }

    private final ProofReadByKey readByKey;
    private final BulkProofLookup bulkLookup;

    public DefaultProofVaultService() {
        this(DBProofVault::retrieveProof, DBProofVault::lookup);
    }

    /**
     * Reads proofs through {@code readByKey} and {@code bulkLookup} instead of the vault REST
     * client, so a test can make the vault fail on whichever thread the caller runs the lookup.
     */
    public DefaultProofVaultService(ProofReadByKey readByKey, BulkProofLookup bulkLookup) {
        this.readByKey = readByKey;
        this.bulkLookup = bulkLookup;
    }

    @Override
    public ProofEntity retrieveProof(UUID mintId, ProofSecret secret) throws CashuErrorException {
        // A failed read propagates: null means "not recorded", which callers read as UNSPENT (#607).
        return firstStoredUnderAnyKey(mintId, secret);
    }

    /**
     * Looks the proof up under every key it could have been recorded under, within this mint.
     *
     * <p>A proof spent before the NUT-00 secret encoding was corrected is recorded under the
     * legacy curve point. Checking only the spec point would report such a proof unspent and let
     * it be spent a second time, so both points are queried before concluding it is unspent.
     */
    private ProofEntity firstStoredUnderAnyKey(UUID mintId, ProofSecret secret) throws CashuErrorException {
        for (StorageKey key : SpentProofKey.lookupKeys(secret)) {
            ProofEntity stored = DBProofVault.retrieveProof(mintId.toString(), key.hex());
            if (stored != null) {
                return stored;
            }
        }
        return null;
    }

    /**
     * Records a spend under the key an existing record already uses, falling back to the spec key
     * when the proof has never been seen. This keeps one logical proof to one row across the
     * NUT-00 encoding migration.
     */
    @Override
    public StorageKey storageKeyFor(UUID mintId, ProofSecret secret) throws CashuErrorException {
        for (StorageKey key : SpentProofKey.lookupKeys(secret)) {
            if (DBProofVault.retrieveProof(mintId.toString(), key.hex()) != null) {
                return key;
            }
        }
        return SpentProofKey.issuanceKey(secret);
    }

    /** One {@code POST /vault/proof/mint/{mintId}/lookup} for every key. */
    @Override
    public java.util.List<ProofEntity> recordedProofs(UUID mintId, java.util.Collection<StorageKey> keys)
            throws CashuErrorException {
        if (keys.isEmpty()) {
            return java.util.List.of();
        }
        return bulkLookup.lookup(mintId.toString(), keys.stream().map(StorageKey::hex).distinct().toList());
    }

    /**
     * All of a swap's keys in one vault request: every candidate key of every secret is looked up
     * together through {@code POST /vault/proof/mint/{mintId}/lookup}, and each secret takes the
     * first of its candidate keys that is recorded, else its issuance key. Same answer as calling
     * {@link #storageKeyFor} per secret, which took one or two round trips per proof.
     */
    @Override
    public java.util.Map<ProofSecret, StorageKey> storageKeysFor(UUID mintId,
                                                                java.util.Collection<ProofSecret> secrets)
            throws CashuErrorException {
        java.util.Map<ProofSecret, java.util.List<StorageKey>> candidates = new java.util.LinkedHashMap<>();
        java.util.Set<String> wanted = new java.util.LinkedHashSet<>();
        for (ProofSecret secret : secrets) {
            java.util.List<StorageKey> keys = SpentProofKey.lookupKeys(secret);
            candidates.putIfAbsent(secret, keys);
            keys.forEach(key -> wanted.add(key.hex()));
        }
        java.util.Set<String> recorded = new java.util.HashSet<>();
        if (!wanted.isEmpty()) {
            for (ProofEntity row : recordedProofs(mintId, wanted.stream().map(StorageKey::of).toList())) {
                recorded.add(row.getSecret());
            }
        }
        java.util.Map<ProofSecret, StorageKey> chosen = new java.util.LinkedHashMap<>();
        for (var entry : candidates.entrySet()) {
            StorageKey key = entry.getValue().stream()
                    .filter(candidate -> recorded.contains(candidate.hex()))
                    .findFirst()
                    .orElseGet(() -> SpentProofKey.issuanceKey(entry.getKey()));
            chosen.put(entry.getKey(), key);
        }
        return chosen;
    }

    @Override
    public ProofEntity retrieveProof(StorageKey key) throws CashuErrorException {
        // The key is already the stored point, so the vault is queried with it as-is. A failed read
        // propagates rather than returning null: null means UNSPENT to checkstate and NUT-17 (#607).
        return readByKey.read(key.hex());
    }

    // ---------------------------------------------------------------
    // cashu-mint spec 002 T011 — melt-saga binding pass-through
    // ---------------------------------------------------------------

    @Override
    public int insertOrClaimForHold(java.util.List<ProofEntity> proofs,
                                    String holdId,
                                    java.util.UUID mintId) {
        return DBProofVault.insertOrClaimForHold(mintId.toString(), holdId, proofs);
    }

    @Override
    public int markPendingForHold(java.util.Collection<String> proofSecrets,
                                  String holdId,
                                  java.util.UUID mintId) {
        return DBProofVault.markPendingForHold(
                mintId.toString(), holdId, java.util.List.copyOf(proofSecrets));
    }

    @Override
    public int commitSpentForHold(String holdId) {
        return DBProofVault.commitSpentForHold(holdId);
    }

    @Override
    public int refundForHold(String holdId) {
        return DBProofVault.refundForHold(holdId);
    }
}
