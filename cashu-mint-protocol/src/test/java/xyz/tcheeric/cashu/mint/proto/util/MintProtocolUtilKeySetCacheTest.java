package xyz.tcheeric.cashu.mint.proto.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import xyz.tcheeric.cashu.common.Mint;
import xyz.tcheeric.cashu.common.util.CashuErrorException;
import xyz.tcheeric.cashu.vault.api.KeyVault;
import xyz.tcheeric.cashu.vault.api.VaultClientFactory;
import xyz.tcheeric.cashu.vault.db.client.KeySetVaultClient;
import xyz.tcheeric.cashu.vault.db.model.KeyEntity;
import xyz.tcheeric.cashu.vault.db.model.KeySetEntity;

/**
 * The keyset lookup is cached; the private key is not.
 *
 * <p>Market day 2026-11-30: each signed output paid its own vault GET for the same keyset, about
 * 15 vault calls per coupon, and the mint saturated near 8 mints/s at the ramp.
 */
class MintProtocolUtilKeySetCacheTest {

  private static final String PRIVATE_KEY_HEX =
      "0000000000000000000000000000000000000000000000000000000000000001";

  @Test
  void fiveOutputsOfOneCouponCostOneKeysetLookup() throws CashuErrorException {
    String keySetId = uniqueKeySetId();
    KeySetEntity keySet = keySet(false);
    KeySetVaultClient client = Mockito.mock(KeySetVaultClient.class);
    Mockito.when(client.getByKeySetId(keySetId)).thenReturn(keySet);
    KeyVault keyVault = keyVaultFor(keySet);

    try (MockedStatic<VaultClientFactory> factory = Mockito.mockStatic(VaultClientFactory.class)) {
      factory.when(VaultClientFactory::keySetClient).thenReturn(client);
      factory.when(VaultClientFactory::keyVault).thenReturn(keyVault);
      for (int amount : new int[] {1, 32, 256, 1024, 8192}) {
        assertNotNull(MintProtocolUtil.getPrivateKeyForSigning(keySetId, amount, new Mint()));
      }
    }

    Mockito.verify(client, Mockito.times(1)).getByKeySetId(keySetId);
    // Keys are still fetched per signature: the cache holds no secret.
    Mockito.verify(keyVault, Mockito.times(5)).retrieveByAmount(Mockito.any(), Mockito.anyString());
  }

  @Test
  void redemptionAndSigningShareTheCachedLookup() throws CashuErrorException {
    String keySetId = uniqueKeySetId();
    KeySetEntity keySet = keySet(false);
    KeySetVaultClient client = Mockito.mock(KeySetVaultClient.class);
    Mockito.when(client.getByKeySetId(keySetId)).thenReturn(keySet);
    KeyVault keyVault = keyVaultFor(keySet);

    try (MockedStatic<VaultClientFactory> factory = Mockito.mockStatic(VaultClientFactory.class)) {
      factory.when(VaultClientFactory::keySetClient).thenReturn(client);
      factory.when(VaultClientFactory::keyVault).thenReturn(keyVault);
      MintProtocolUtil.getPrivateKey(keySetId, 1, new Mint());
      MintProtocolUtil.getPrivateKeyForSigning(keySetId, 2, new Mint());
    }

    Mockito.verify(client, Mockito.times(1)).getByKeySetId(keySetId);
  }

  @Test
  void anUnknownKeysetIsNotCached() throws CashuErrorException {
    String keySetId = uniqueKeySetId();
    KeySetVaultClient client = Mockito.mock(KeySetVaultClient.class);
    Mockito.when(client.getByKeySetId(keySetId)).thenReturn(null);

    try (MockedStatic<VaultClientFactory> factory = Mockito.mockStatic(VaultClientFactory.class)) {
      factory.when(VaultClientFactory::keySetClient).thenReturn(client);
      for (int i = 0; i < 2; i++) {
        CashuErrorException thrown =
            assertThrows(
                CashuErrorException.class,
                () -> MintProtocolUtil.getPrivateKeyForSigning(keySetId, 1, new Mint()));
        assertEquals("keyset_not_found", thrown.getErrorCode().name());
      }
    }

    Mockito.verify(client, Mockito.times(2)).getByKeySetId(keySetId);
  }

  @Test
  void aCachedArchivedKeysetIsStillRefusedForSigning() {
    String keySetId = uniqueKeySetId();
    KeySetVaultClient client = Mockito.mock(KeySetVaultClient.class);
    Mockito.when(client.getByKeySetId(keySetId)).thenReturn(keySet(true));

    try (MockedStatic<VaultClientFactory> factory = Mockito.mockStatic(VaultClientFactory.class)) {
      factory.when(VaultClientFactory::keySetClient).thenReturn(client);
      for (int i = 0; i < 2; i++) {
        CashuErrorException thrown =
            assertThrows(
                CashuErrorException.class,
                () -> MintProtocolUtil.getPrivateKeyForSigning(keySetId, 1, new Mint()));
        assertEquals("keyset_inactive", thrown.getErrorCode().name());
      }
    }
  }

  @Test
  void anotherVaultClientDoesNotShareAnswers() throws CashuErrorException {
    String keySetId = uniqueKeySetId();
    KeySetEntity keySet = keySet(false);
    KeySetVaultClient first = Mockito.mock(KeySetVaultClient.class);
    KeySetVaultClient second = Mockito.mock(KeySetVaultClient.class);
    Mockito.when(first.getByKeySetId(keySetId)).thenReturn(keySet);
    Mockito.when(second.getByKeySetId(keySetId)).thenReturn(keySet);
    KeyVault keyVault = keyVaultFor(keySet);

    try (MockedStatic<VaultClientFactory> factory = Mockito.mockStatic(VaultClientFactory.class)) {
      factory.when(VaultClientFactory::keyVault).thenReturn(keyVault);
      factory.when(VaultClientFactory::keySetClient).thenReturn(first);
      MintProtocolUtil.getPrivateKeyForSigning(keySetId, 1, new Mint());
      factory.when(VaultClientFactory::keySetClient).thenReturn(second);
      MintProtocolUtil.getPrivateKeyForSigning(keySetId, 1, new Mint());
    }

    Mockito.verify(second, Mockito.times(1)).getByKeySetId(keySetId);
  }

  /**
   * The accepted cost of the cache, pinned: archiving a keyset stops new signing once the TTL
   * has passed, without a restart. A regression that cached forever (or keyed so the entry
   * never expires) would let a retired keyset keep issuing.
   */
  @Test
  void archivalTakesEffectOnceTheTtlPasses() throws CashuErrorException {
    String keySetId = uniqueKeySetId();
    KeySetEntity active = keySet(false);
    KeySetEntity archived = new KeySetEntity();
    archived.setId(active.getId());
    archived.setArchived(true);
    KeySetVaultClient client = Mockito.mock(KeySetVaultClient.class);
    Mockito.when(client.getByKeySetId(keySetId)).thenReturn(active, archived);
    KeyVault keyVault = keyVaultFor(active);

    try (MockedStatic<VaultClientFactory> factory = Mockito.mockStatic(VaultClientFactory.class)) {
      factory.when(VaultClientFactory::keySetClient).thenReturn(client);
      factory.when(VaultClientFactory::keyVault).thenReturn(keyVault);

      assertNotNull(MintProtocolUtil.getPrivateKeyForSigning(keySetId, 1, new Mint()));
      // Archived in the vault meanwhile; within the TTL the cached answer still signs.
      assertNotNull(MintProtocolUtil.getPrivateKeyForSigning(keySetId, 1, new Mint()));

      MintProtocolUtil.KEYSET_CACHE_CLOCK_SKEW_NANOS.addAndGet(
          MintProtocolUtil.KEYSET_CACHE_TTL.plusSeconds(1).toNanos());
      CashuErrorException thrown =
          assertThrows(
              CashuErrorException.class,
              () -> MintProtocolUtil.getPrivateKeyForSigning(keySetId, 1, new Mint()));
      assertEquals("keyset_inactive", thrown.getErrorCode().name());
    } finally {
      MintProtocolUtil.KEYSET_CACHE_CLOCK_SKEW_NANOS.set(0);
    }
  }

  @Test
  void theTtlIsBoundedForArchival() {
    assertEquals(30, MintProtocolUtil.KEYSET_CACHE_TTL.toSeconds(),
        "archiving waits at most this long to stop signing; widen only deliberately");
  }

  private static String uniqueKeySetId() {
    return "00" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
  }

  private static KeySetEntity keySet(boolean archived) {
    KeySetEntity entity = new KeySetEntity();
    entity.setId(UUID.randomUUID());
    entity.setArchived(archived);
    return entity;
  }

  private static KeyVault keyVaultFor(KeySetEntity keySet) throws CashuErrorException {
    KeyEntity key = new KeyEntity();
    key.setPrivateKey(PRIVATE_KEY_HEX);
    KeyVault keyVault = Mockito.mock(KeyVault.class);
    Mockito.when(keyVault.retrieveByAmount(Mockito.any(BigInteger.class), Mockito.eq(keySet.getId().toString())))
        .thenReturn(key);
    return keyVault;
  }
}
