package ro.saga.transfer.twophase;

import org.junit.jupiter.api.Test;
import ro.saga.transfer.common.Bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransactionIdsTest {

    @Test
    void anyKeyRoundTrips() {
        for (String key : new String[] {"tx-1", "tx 1 / ă'; DROP TABLE account; --", "k.with.dots"}) {
            String gid = TransactionIds.of(key, Bank.BETA);

            assertThat(gid).startsWith(TransactionIds.PREFIX).endsWith(".beta").matches("[A-Za-z0-9._:-]+");
            assertThat(TransactionIds.keyOf(gid)).isEqualTo(key);
        }
    }

    @Test
    void sameKeyHasOneIdPerBank() {
        assertThat(TransactionIds.of("k", Bank.ALPHA)).isNotEqualTo(TransactionIds.of("k", Bank.BETA));
    }

    @Test
    void rejectsKeysTooLongForPostgres() {
        assertThatThrownBy(() -> TransactionIds.of("x".repeat(200), Bank.ALPHA))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsForeignIds() {
        assertThatThrownBy(() -> TransactionIds.keyOf("t-k-1-alpha")).isInstanceOf(IllegalArgumentException.class);
    }
}
