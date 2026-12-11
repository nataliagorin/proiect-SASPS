package ro.saga.transfer.orchestration;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.common.AuditService;
import ro.saga.transfer.common.FaultInjector;
import ro.saga.transfer.common.FraudCheckService;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferService;

/**
 * V2: Orchestrated Saga implemented with Command (steps) and State (transfer states).
 */
@Service("V2")
public class OrchestratedTransferService implements TransferService {

    private final TransferOrchestrator orchestrator;

    @Autowired
    public OrchestratedTransferService(
            Banks banks,
            FaultInjector faults,
            FraudCheckService fraud,
            AuditService audit,
            @Value("${app.compensation.max-attempts:3}") int maxCompensationAttempts,
            @Value("${app.compensation.backoff-ms:50}") long compensationBackoffMs) {
        this.orchestrator = new TransferOrchestrator(
                banks, faults, fraud, audit, maxCompensationAttempts, compensationBackoffMs);
    }

    @Override
    public TransferResult transfer(TransferRequest request) {
        return orchestrator.execute(request);
    }

    TransferOrchestrator orchestrator() {
        return orchestrator;
    }
}
