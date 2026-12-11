package xyz.tcheeric.cashu.mint.proto.util;

import org.junit.jupiter.api.Test;
import xyz.tcheeric.cashu.common.nut00.CashuErrorCode;
import xyz.tcheeric.cashu.common.util.CashuErrorException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The key vault refuses a keyset with no key for an amount with a bare message. The mint gives
 * that refusal an error code so it is classifiable downstream.
 */
class MintProtocolUtilUncodedVaultRefusalTest {

    private static final String VAULT_MESSAGE = "Key not found for amount: 8192 and keySetId: b325990f";

    /** An uncoded vault refusal becomes sign_private_key_not_found, keeping its message and cause. */
    @Test
    void anUncodedVaultRefusalIsCodedAsPrivateKeyNotFound() {
        CashuErrorException vaultRefusal = new CashuErrorException(VAULT_MESSAGE);

        CashuErrorException coded = MintProtocolUtil.withErrorCode(vaultRefusal);

        assertThat(coded.getErrorCode()).isEqualTo(CashuErrorCode.sign_private_key_not_found);
        assertThat(coded.getMessage()).contains(VAULT_MESSAGE);
        assertThat(coded.getCause()).isSameAs(vaultRefusal);
    }

    /** A vault refusal that already carries a code is passed through untouched. */
    @Test
    void aCodedVaultRefusalIsPassedThrough() {
        CashuErrorException vaultRefusal = new CashuErrorException(CashuErrorCode.keyset_not_found);

        assertThat(MintProtocolUtil.withErrorCode(vaultRefusal)).isSameAs(vaultRefusal);
    }
}
