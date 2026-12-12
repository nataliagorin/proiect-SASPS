package ro.saga.transfer.twophase;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.bank.PreparedBranch;
import ro.saga.transfer.bank.PreparedTransactions;
import ro.saga.transfer.common.Bank;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.contract.AbstractTransferServiceContractTest;

@TestPropertySource(properties = {"app.recovery.enabled=false", "app.twophase.recovery.enabled=true"})
class V4ContractTest extends AbstractTransferServiceContractTest {

    @Autowired
    private TwoPhaseRecovery recovery;

    @Autowired
    private PreparedTransactions prepared;

    @Autowired
    private DecisionLog decisions;

    @Override
    protected String variant() {
        return "V4";
    }

    @Override
    protected String recoveryFlag() {
        return "app.twophase.recovery.enabled";
    }

    @Override
    protected void runRecovery() {
        recovery.run();
    }

    @Override
    protected CommitModel commitModel() {
        return CommitModel.TWO_PHASE;
    }

    /** The source branch is prepared and no decision was logged, so recovery presumes abort and rolls it back. */
    @Override
    protected void simulateCrashAfterDebit(TransferRequest request) {
        prepareDebit(request);
    }

    /** Both branches are prepared and COMMIT was logged, so recovery must finish the commit. */
    @Override
    protected void simulateCrashAfterCredit(TransferRequest request) {
        prepareDebit(request);
        try (PreparedBranch target = prepared.begin(request.toBank(), gid(request, request.toBank()))) {
            target.creditAndRecord(request);
            target.prepare();
        }
        decisions.decide(request.idempotencyKey(), DecisionLog.Decision.COMMIT);
    }

    private void prepareDebit(TransferRequest request) {
        try (PreparedBranch source = prepared.begin(request.fromBank(), gid(request, request.fromBank()))) {
            source.debitAndRecord(request);
            source.prepare();
        }
    }

    private static String gid(TransferRequest request, Bank bank) {
        return TransactionIds.of(request.idempotencyKey(), bank);
    }
}
