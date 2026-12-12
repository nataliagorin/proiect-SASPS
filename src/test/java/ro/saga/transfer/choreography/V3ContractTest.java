package ro.saga.transfer.choreography;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import ro.saga.transfer.contract.AbstractTransferServiceContractTest;

@TestPropertySource(properties = {"app.recovery.enabled=false", "app.choreography.replay.enabled=true"})
class V3ContractTest extends AbstractTransferServiceContractTest {

    @Autowired
    private ChoreographyReplay replay;

    @Override
    protected String variant() {
        return "V3";
    }

    @Override
    protected String recoveryFlag() {
        return "app.choreography.replay.enabled";
    }

    @Override
    protected void runRecovery() {
        replay.runOnce();
    }
}
