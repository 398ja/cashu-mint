package xyz.tcheeric.cashu.mint.jpa.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Clock;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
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
}
