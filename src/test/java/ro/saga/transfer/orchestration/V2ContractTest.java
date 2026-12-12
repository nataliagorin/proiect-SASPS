package ro.saga.transfer.orchestration;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.contract.AbstractTransferServiceContractTest;

@TestPropertySource(properties = {"app.recovery.enabled=false", "app.orchestration.recovery.enabled=true"})
class V2ContractTest extends AbstractTransferServiceContractTest {

    @Autowired
    private OrchestratorRecovery recovery;

    @Override
    protected String variant() {
        return "V2";
    }

    @Override
    protected String recoveryFlag() {
        return "app.orchestration.recovery.enabled";
    }

    @Override
    protected void runRecovery() {
        recovery.run();
    }
}
