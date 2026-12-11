package xyz.tcheeric.cashu.mint.proto.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.tcheeric.cashu.common.KeySet;
import xyz.tcheeric.cashu.common.Keys;
import xyz.tcheeric.cashu.common.Mint;
import xyz.tcheeric.cashu.common.nut18.PaymentMethod;
import xyz.tcheeric.cashu.common.PrivateKey;
import xyz.tcheeric.cashu.common.Proof;
import xyz.tcheeric.cashu.common.Secret;
import xyz.tcheeric.cashu.common.nut00.CashuErrorCode;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.common.util.SecretUtil;
import xyz.tcheeric.cashu.vault.db.model.KeyEntity;
import xyz.tcheeric.cashu.vault.db.model.KeySetEntity;
import xyz.tcheeric.cashu.vault.api.VaultClientFactory;
import xyz.tcheeric.cashu.vault.db.client.KeySetVaultClient;
import xyz.tcheeric.cashu.vault.db.model.MintEntity;
import xyz.tcheeric.cashu.vault.db.model.ProofEntity;
import xyz.tcheeric.payment.adapter.core.common.Gateway;

import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/**
 * Protocol utilities for the Cashu mint.
 *
 * <p><b>Security:</b> This class handles gateway instantiation and key lookups.
 * Private keys are retrieved only from authenticated vault services.
 */
public final class MintProtocolUtil {

    private static final Logger log = LoggerFactory.getLogger(MintProtocolUtil.class);

    /**
     * Keyset lookups, by vault client and external keyset id, for {@link #KEYSET_CACHE_TTL}.
     *
     * <p>Every signed output resolved its keyset with an HTTP GET to the vault before fetching
     * its key, so a coupon of five denominations paid five identical lookups. On staging
     * (market day 2026-11-30, 200 customers) the mint saturated at about 8 mints/s at the ramp
     * and finalisation waits reached 9.5 s, with ~15 vault calls per mint.
     *
     * <p>A keyset entity holds no secret: its id, unit and the archived flag. Private keys are
     * NOT cached here and are still fetched per signature. The cost is that archiving a keyset
     * takes up to the TTL to stop new signing with it (accepted 2026-11-30). Misses are not
     * cached, so a keyset created after a lookup failed is found on the next call. Keyed on
     * the client instance as well as the id, so a different vault client never shares answers.
     */
    static final java.time.Duration KEYSET_CACHE_TTL = java.time.Duration.ofSeconds(30);

    /** Test-only clock offset, so expiry can be exercised without sleeping 30 s. Always 0 in production. */
    static final java.util.concurrent.atomic.AtomicLong KEYSET_CACHE_CLOCK_SKEW_NANOS =
            new java.util.concurrent.atomic.AtomicLong();

    private record KeySetCacheKey(Object client, String keySetId) {}

    private static final com.github.benmanes.caffeine.cache.Cache<KeySetCacheKey, KeySetEntity> KEYSET_CACHE =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .maximumSize(1_024)
                    .expireAfterWrite(KEYSET_CACHE_TTL)
                    .ticker(() -> System.nanoTime() + KEYSET_CACHE_CLOCK_SKEW_NANOS.get())
                    .build();

    /** Resolve a keyset through the cache. Null when the vault does not know it. */
    private static KeySetEntity cachedKeySet(KeySetVaultClient client, String keySetId) {
        KeySetCacheKey key = new KeySetCacheKey(client, keySetId);
        KeySetEntity cached = KEYSET_CACHE.getIfPresent(key);
        if (cached != null) {
            return cached;
        }
        KeySetEntity loaded = client.getByKeySetId(keySetId);
        if (loaded != null && loaded.getId() != null) {
            KEYSET_CACHE.put(key, loaded);
        }
        return loaded;
    }

    private MintProtocolUtil() {
        // Utility class - prevent instantiation
    }

    public static Gateway createGateway(@NonNull PaymentMethod method) {
        return createGateway(method, null);
    }

    public static Gateway createGateway(@NonNull PaymentMethod method, String unit) {
        try {
            Gateway gateway = GatewayLoader.loadGateway(method, unit);
            if (!gateway.supports(method)) {
                log.error("Gateway does not support payment method: {}", method);
                throw new IllegalArgumentException("Gateway configuration error");
            }
            return gateway;
        } catch (Exception e) {
            throw new RuntimeException("Failed to create gateway instance", e);
        }
    }

    /**
     * Resolve the signing key for a new output, refusing an archived keyset.
     *
     * <p>Shares the one keyset lookup {@link #getPrivateKey} already performs
     * rather than adding a second: a separate check would make issuance depend on
     * two independent vault calls succeeding, and turn any hiccup on the second
     * into a failed mint.
     *
     * <p>Archived means retired for issuance only. Proofs the keyset already
     * signed must still verify, swap and melt indefinitely, which is why
     * {@link #getPrivateKey} — used by the redemption paths — carries no such
     * check. See ADR-0004.
     *
     * @param keySetId external Cashu keyset id the client asked to be signed against
     * @param amount denomination to sign
     * @param mint the mint
     * @return the signing key
     * @throws CashuErrorException {@code keyset_inactive} when the keyset is archived
     */
    public static PrivateKey getPrivateKeyForSigning(@NonNull String keySetId, @NonNull Integer amount,
                                                     @NonNull Mint mint) throws CashuErrorException {
        KeySetEntity keySet = requireKeySet(keySetId);
        if (keySet.isArchived()) {
            log.warn("Refusing to sign with archived keyset: keySetId={}", keySetId);
            throw new CashuErrorException(CashuErrorCode.keyset_inactive,
                    "Keyset " + keySetId + " is archived and no longer signs. "
                            + "Re-read /v1/keys and retry against an active keyset.");
        }
        return retrieveKey(keySet, amount);
    }

    private static KeySetEntity requireKeySet(@NonNull String keySetId) throws CashuErrorException {
        KeySetVaultClient keySetClient = VaultClientFactory.keySetClient();
        KeySetEntity keySet = cachedKeySet(keySetClient, keySetId);
        if (keySet == null || keySet.getId() == null) {
            throw new CashuErrorException(CashuErrorCode.keyset_not_found,
                    "Keyset " + keySetId + " is not known to this mint.");
        }
        return keySet;
    }

    private static PrivateKey retrieveKey(@NonNull KeySetEntity keySet, @NonNull Integer amount)
            throws CashuErrorException {
        // Signing keys never change for a keyset (rotation makes a new keyset), so a resolved key is
        // kept in memory. Caffeine's get() loads each (keyset, amount) once even when a burst of
        // requests misses together. Archival is still checked per request through the keyset lookup.
        try {
            return PRIVATE_KEY_CACHE.get(new PrivateKeyCacheKey(keySet.getId().toString(), amount), k -> {
                try {
                    KeyEntity keyEntity = VaultClientFactory.keyVault().retrieveByAmount(
                            java.math.BigInteger.valueOf(amount), k.keySetUuid());
                    return PrivateKey.fromString(keyEntity.getPrivateKey());
                } catch (CashuErrorException e) {
                    throw new KeyLoadException(withErrorCode(e));
                }
            });
        } catch (KeyLoadException e) {
            throw e.cause;
        }
    }

    /**
     * The key vault reports a keyset with no key for the requested amount as a bare message with
     * no error code. Give it {@code sign_private_key_not_found} so callers and wallets receive a
     * coded Cashu error rather than an exception nothing can classify.
     */
    static CashuErrorException withErrorCode(@NonNull CashuErrorException vaultRefusal) {
        if (vaultRefusal.getErrorCode() != null) {
            return vaultRefusal;
        }
        CashuErrorException coded = new CashuErrorException(CashuErrorCode.sign_private_key_not_found,
                vaultRefusal.getMessage());
        coded.initCause(vaultRefusal);
        return coded;
    }

    private record PrivateKeyCacheKey(String keySetUuid, int amount) {}

    private static final class KeyLoadException extends RuntimeException {
        final CashuErrorException cause;

        KeyLoadException(CashuErrorException cause) {
            super(cause);
            this.cause = cause;
        }
    }

    private static final com.github.benmanes.caffeine.cache.Cache<PrivateKeyCacheKey, PrivateKey> PRIVATE_KEY_CACHE =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(4_096).build();

    public static PrivateKey getPrivateKey(@NonNull String keySetId, @NonNull Integer amount, @NonNull Mint mint) throws CashuErrorException {
        // keySetId here is the external Cashu keyset id (16-char hex), not the DB UUID.
        // Resolve the internal KeySet UUID first, then fetch keys by that internal id.
        if (log.isDebugEnabled()) {
            log.debug("Resolve private key: externalKeySetId={} amount={}", keySetId, amount);
        }
        xyz.tcheeric.cashu.vault.db.client.KeySetVaultClient ksc = xyz.tcheeric.cashu.vault.api.VaultClientFactory.keySetClient();
        xyz.tcheeric.cashu.vault.db.model.KeySetEntity kse = cachedKeySet(ksc, keySetId);
        if (kse == null || kse.getId() == null) {
            throw new CashuErrorException(CashuErrorCode.keyset_not_found);
        }
        // Same in-memory key as signing (retrieveKey routes through the active backend, HASHICORP
        // on staging/prod), so verification of an input no longer costs a vault round trip.
        PrivateKey pk = retrieveKey(kse, amount);
        if (log.isDebugEnabled()) {
            log.debug("Resolved private key for amount={} internalKeySetUUID={}", amount, kse.getId());
        }
        return pk;
    }

    public static String getCurrencyCode(@NonNull PaymentMethod paymentMethod) {
        return switch (paymentMethod) {
            case BOLT11, BOLT12, ON_CHAIN -> "BTC";
            default -> "USD";
        };
    }

    public static String createLightningAddressRequest(@NonNull String lnAddress, @NonNull Integer amount, String description) {
        try {
            Map<String, Object> requestMap = new HashMap<>(3);  // 3 known entries
            requestMap.put("lnAddress", lnAddress);
            requestMap.put("amount", amount);
            requestMap.put("description", description);

            ObjectMapper objectMapper = new ObjectMapper();
            String jsonString = objectMapper.writeValueAsString(requestMap);

            return Base64.getEncoder().encodeToString(jsonString.getBytes());
        } catch (Exception e) {
            throw new RuntimeException("Failed to create Lightning address request", e);
        }
    }

    public static MintEntity toMintEntity(@NonNull Mint mint) {
        MintEntity mintEntity = new MintEntity();
        mintEntity.setId(UUID.fromString(mint.getId()));
        mint.getKeySets().forEach(keySet -> {
            KeySetEntity keySetEntity = toKeySetEntity(keySet);
            keySetEntity.setMint(mintEntity);
            mintEntity.getKeySets().add(keySetEntity);
        });
        return mintEntity;
    }

    public static KeySetEntity toKeySetEntity(@NonNull KeySet keySet) {
        KeySetEntity keySetEntity = new KeySetEntity();
        // External key set id is stored in dedicated field; DB primary key remains a UUID generated by JPA base class
        keySetEntity.setKeySetId(keySet.getId());
        keySetEntity.setUnit(keySet.getUnit());
        return keySetEntity;
    }

    public static Keys toKeys(@NonNull Set<KeyEntity> keys) {
        Keys result = new Keys();
        for (KeyEntity keyEntity : keys) {
            result.put(keyEntity.getAmount(), PrivateKey.derivePublicKey(PrivateKey.fromString(keyEntity.getPrivateKey())));
        }
        return result;
    }

    public static <T extends Secret> ProofEntity toProofEntity(@NonNull Proof<T> proof, @NonNull MintEntity mintEntity) {
        ProofEntity proofEntity = new ProofEntity();
        proofEntity.setAmount(proof.getAmount());
        // Store Y coordinate (hash_to_curve result) not raw secret string
        // This ensures consistent length (66 hex chars) regardless of secret type (RSS, P2PK, VOUCHER, etc.)
        proofEntity.setSecret(proof.getSecret() != null ? SecretUtil.toY(proof.getSecret()) : null);
        // Witness is optional for RSS proofs; persist only when present, as the NUT-07 wire JSON
        // (never toString(), which no wallet can parse).
        proofEntity.setWitness(WitnessJson.toJson(proof.getWitness()));
        // Unblinded signature should be present for spent proofs, but be defensive
        proofEntity.setUnblindedSignature(proof.getUnblindedSignature() != null
                ? proof.getUnblindedSignature().toString()
                : null);
        proofEntity.setMint(mintEntity);
        // The keyset that signed the proof (NUT-00 "id"). The vault books spent value per keyset,
        // so a forged keyset cannot hide inside a mint-wide total (cashu-vault#156, #515).
        proofEntity.setKeysetId(proof.getKeySetId());
        proofEntity.setState(ProofEntity.STATE_SPENT);
        return proofEntity;
    }

    public static String createRandomBytes(int length) {
        byte[] randomBytes = new byte[length];
        SecureRandom secureRandom = new SecureRandom();
        secureRandom.nextBytes(randomBytes);

        return java.util.HexFormat.of().formatHex(randomBytes);
    }


    static class GatewayLoader {
        public static Gateway loadGateway(@NonNull PaymentMethod method, String unit) throws Exception {
            Properties properties = new Properties();
            try (InputStream input = GatewayLoader.class.getClassLoader().getResourceAsStream("proto.properties")) {
                if (input == null) {
                    throw new RuntimeException("Failed to load properties file");
                }
                properties.load(input);
            } catch (IOException e) {
                throw new RuntimeException("Failed to load properties file", e);
            }

            String methodKey = method.name().toLowerCase();

            // 1) Environment override has highest precedence
            String gatewayClassName = null;
            if (unit != null && !unit.isBlank()) {
                String envWithUnit = ("GATEWAY_" + methodKey + "_" + unit).toUpperCase();
                gatewayClassName = System.getenv(envWithUnit);
            }
            if (gatewayClassName == null || gatewayClassName.isBlank()) {
                String envGeneric = ("GATEWAY_" + methodKey).toUpperCase();
                gatewayClassName = System.getenv(envGeneric);
            }
            // 2) Fall back to properties
            if (gatewayClassName == null || gatewayClassName.isBlank()) {
                if (unit != null && !unit.isBlank()) {
                    String keyWithUnit = "gateway." + methodKey + "." + unit.toLowerCase();
                    gatewayClassName = properties.getProperty(keyWithUnit);
                }
            }
            if (gatewayClassName == null || gatewayClassName.isBlank()) {
                String key = "gateway." + methodKey;
                gatewayClassName = properties.getProperty(key);
            }
            if (gatewayClassName == null || gatewayClassName.isBlank()) {
                log.error("Gateway class not specified for method {} and unit {}", method, unit);
                throw new IllegalArgumentException("Gateway not configured");
            }

            Class<?> gatewayClass = Class.forName(gatewayClassName);
            if (!Gateway.class.isAssignableFrom(gatewayClass)) {
                log.error("Configured gateway does not implement Gateway interface: {}", gatewayClassName);
                throw new IllegalArgumentException("Invalid gateway configuration");
            }
            return (Gateway) gatewayClass.getDeclaredConstructor().newInstance();
        }
    }

}
