package ro.saga.transfer.contract;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.plain.RecoveryJob;

@TestPropertySource(properties = "app.recovery.enabled=true")
class V1ContractTest extends AbstractTransferServiceContractTest {

    @Autowired
    private RecoveryJob recoveryJob;

    @Override
    protected String variant() {
        return "V1";
    }

    @Override
    protected String recoveryFlag() {
        return "app.recovery.enabled";
    }

    @Override
    protected void runRecovery() {
        recoveryJob.recoverPendingTransfers();
    }
}
