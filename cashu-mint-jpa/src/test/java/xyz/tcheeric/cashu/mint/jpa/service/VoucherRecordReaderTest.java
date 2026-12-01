package xyz.tcheeric.cashu.mint.jpa.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.Clock;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;

class VoucherRecordReaderTest {

    // Every lookup runs in one read-only REPEATABLE READ transaction with a 10 second timeout.
    @Test
    void readsInOneReadOnlyRepeatableReadTransactionWithATenSecondTimeout() {
        VoucherRecordReader reader = new VoucherRecordReader(mock(JdbcTemplate.class),
                mock(PlatformTransactionManager.class), Clock.systemUTC());
        TransactionDefinition tx = reader.transactionDefinition();
        assertThat(tx.isReadOnly()).isTrue();
        assertThat(tx.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThat(tx.getTimeout()).isEqualTo(10);
    }

    // A UUID-shaped id is lower-cased, as the quote stores it; any other id is kept exactly.
    @Test
    void canonicalLowerCasesUuidsOnly() {
        assertThat(VoucherRecordReader.canonical("3F0C1A2B-0000-4000-8000-ABCDEFABCDEF"))
                .isEqualTo("3f0c1a2b-0000-4000-8000-abcdefabcdef");
        assertThat(VoucherRecordReader.canonical("Quote_ABC")).isEqualTo("Quote_ABC");
    }

    // A UUID is looked up in the ledger by lower(voucher_id), lower-cased, so any stored case is found.
    @Test
    void aUuidIsMatchedInTheLedgerInAnyCase() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        new VoucherRecordReader(jdbc, mock(PlatformTransactionManager.class), Clock.systemUTC())
                .find("3F0C1A2B-0000-4000-8000-ABCDEFABCDEF");
        String lower = "3f0c1a2b-0000-4000-8000-abcdefabcdef";
        verify(jdbc).query(eq(VoucherRecordReader.REDEMPTION_ANY_CASE), any(RowMapper.class), eq(lower));
        verify(jdbc).query(eq(VoucherRecordReader.CLAIMS_ANY_CASE), any(RowMapper.class), eq(lower));
        assertThat(VoucherRecordReader.REDEMPTION_ANY_CASE).contains("lower(r.voucher_id) = ?");
        assertThat(VoucherRecordReader.CLAIMS_ANY_CASE).contains("lower(c.voucher_id) = ?");
    }

    // Any other id is matched in the ledger exactly as given.
    @Test
    void aNonUuidIsMatchedInTheLedgerExactly() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        new VoucherRecordReader(jdbc, mock(PlatformTransactionManager.class), Clock.systemUTC()).find("Quote_ABC");
        verify(jdbc).query(eq(VoucherRecordReader.REDEMPTION_EXACT), any(RowMapper.class), eq("Quote_ABC"));
        verify(jdbc).query(eq(VoucherRecordReader.CLAIMS_EXACT), any(RowMapper.class), eq("Quote_ABC"));
    }
}
