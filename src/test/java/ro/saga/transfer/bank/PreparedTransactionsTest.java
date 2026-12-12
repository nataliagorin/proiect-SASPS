package ro.saga.transfer.bank;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferStatus;
import ro.saga.transfer.config.AlphaBankDataSourceConfig;

import javax.sql.DataSource;
import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PreparedTransactionsTest extends AbstractBankIntegrationTest {

    private static final BigDecimal FIFTY = new BigDecimal("50.00");

    @Autowired
    private PreparedTransactions prepared;
    @Autowired
    private Banks banks;
    @Autowired
    private LedgerService ledger;
    @Autowired
    @Qualifier(AlphaBankDataSourceConfig.DATA_SOURCE)
    private DataSource alphaDataSource;

    @BeforeEach
    void resetData() {
        ledger.resetData();
    }

    @Test
    void preparedOnBothBanksThenCommittedMovesTheMoney() {
        TransferRequest request = request("k-1", FIFTY);
        prepareBoth(request);

        assertThat(prepared.listPrepared(Bank.ALPHA, "t-k-1")).containsExactly("t-k-1-alpha");
        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("1000.00");

        prepared.commitPrepared(Bank.ALPHA, "t-k-1-alpha");
        prepared.commitPrepared(Bank.BETA, "t-k-1-beta");

        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("950.00");
        assertThat(banks.of(Bank.BETA).balanceOf(2)).isEqualByComparingTo("1050.00");
        assertThat(prepared.listPrepared(Bank.ALPHA, "t-")).isEmpty();
        assertThat(ledger.getTotalMoney()).isEqualByComparingTo(LedgerService.EXPECTED_TOTAL);
    }

    @Test
    void sourceRowIsCompletedAndFinalized() {
        TransferRequest request = request("k-1", FIFTY);
        prepareBoth(request);
        prepared.commitPrepared(Bank.ALPHA, "t-k-1-alpha");
        prepared.commitPrepared(Bank.BETA, "t-k-1-beta");

        TransferRecord source = banks.of(Bank.ALPHA).findTransfer("k-1").orElseThrow();
        assertThat(source.status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(source.finalizedAt()).isNotNull();
        assertThat(banks.of(Bank.BETA).findTransfer("k-1").orElseThrow().finalizedAt()).isNull();
        assertThat(ledger.countPendingTransfers()).isZero();
    }

    @Test
    void rolledBackPreparedTransactionsChangeNothing() {
        prepareBoth(request("k-1", FIFTY));

        prepared.rollbackPrepared(Bank.ALPHA, "t-k-1-alpha");
        prepared.rollbackPrepared(Bank.BETA, "t-k-1-beta");

        assertThat(banks.of(Bank.ALPHA).findTransfer("k-1")).isEmpty();
        assertThat(banks.of(Bank.BETA).findTransfer("k-1")).isEmpty();
        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("1000.00");
    }

    @Test
    void closingBeforePrepareRollsBack() {
        try (PreparedBranch branch = prepared.begin(Bank.ALPHA, "t-k-1-alpha")) {
            branch.debitAndRecord(request("k-1", FIFTY));
        }

        assertThat(banks.of(Bank.ALPHA).findTransfer("k-1")).isEmpty();
        assertThat(banks.of(Bank.ALPHA).balanceOf(1)).isEqualByComparingTo("1000.00");
        assertThat(prepared.listPrepared(Bank.ALPHA, "t-")).isEmpty();
    }

    @Test
    void insufficientFundsAndDuplicatesAreReported() {
        try (PreparedBranch branch = prepared.begin(Bank.ALPHA, "t-k-1-alpha")) {
            assertThatThrownBy(() -> branch.debitAndRecord(request("k-1", new BigDecimal("1000.01"))))
                    .isInstanceOf(InsufficientFundsException.class);
        }
        banks.of(Bank.ALPHA).debitAndRecordPending(request("k-2", FIFTY));
        try (PreparedBranch branch = prepared.begin(Bank.ALPHA, "t-k-2-alpha")) {
            assertThatThrownBy(() -> branch.debitAndRecord(request("k-2", FIFTY)))
                    .isInstanceOf(DuplicateTransferException.class);
        }
        banks.of(Bank.BETA).creditOnce(request("k-3", FIFTY));
        try (PreparedBranch branch = prepared.begin(Bank.BETA, "t-k-3-beta")) {
            assertThat(branch.creditAndRecord(request("k-3", FIFTY))).isFalse();
        }
    }

    @Test
    void preparedBranchCannotBeUsedAgain() {
        try (PreparedBranch branch = prepared.begin(Bank.ALPHA, "t-k-1-alpha")) {
            branch.debitAndRecord(request("k-1", FIFTY));
            branch.prepare();

            assertThat(branch.isPrepared()).isTrue();
            assertThatThrownBy(branch::prepare).isInstanceOf(IllegalStateException.class);
        }
        prepared.rollbackPrepared(Bank.ALPHA, "t-k-1-alpha");
    }

    @Test
    void rejectsUnsafeTransactionIds() {
        assertThatThrownBy(() -> prepared.begin(Bank.ALPHA, "x'; DROP TABLE account; --"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> prepared.commitPrepared(Bank.ALPHA, ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resetDataRollsBackLeftoversAndClearsTheDecisionLog() {
        prepareBoth(request("k-1", FIFTY));
        JdbcClient.create(alphaDataSource)
                .sql("INSERT INTO twophase_decision (idempotency_key) VALUES ('k-1')")
                .update();

        ledger.resetData();

        assertThat(prepared.listPrepared(Bank.ALPHA, "")).isEmpty();
        assertThat(prepared.listPrepared(Bank.BETA, "")).isEmpty();
        assertThat(JdbcClient.create(alphaDataSource).sql("SELECT count(*) FROM twophase_decision")
                .query(Long.class).single()).isZero();
        assertThat(ledger.getTotalMoney()).isEqualByComparingTo(LedgerService.EXPECTED_TOTAL);
    }

    private void prepareBoth(TransferRequest request) {
        try (PreparedBranch alpha = prepared.begin(Bank.ALPHA, "t-" + request.idempotencyKey() + "-alpha");
             PreparedBranch beta = prepared.begin(Bank.BETA, "t-" + request.idempotencyKey() + "-beta")) {
            alpha.debitAndRecord(request);
            beta.creditAndRecord(request);
            alpha.prepare();
            beta.prepare();
        }
    }

    private static TransferRequest request(String key, BigDecimal amount) {
        return new TransferRequest(key, Bank.ALPHA, 1, Bank.BETA, 2, amount);
    }
}
