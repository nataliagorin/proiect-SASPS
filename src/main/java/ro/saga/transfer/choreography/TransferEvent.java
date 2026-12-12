package ro.saga.transfer.choreography;

import ro.saga.transfer.common.TransferRequest;

public sealed interface TransferEvent permits TransferRequested, DebitFailed, Debited, FraudApproved,
        FraudRejected, Credited, CreditFailed, Completed, Audited, Compensated, AlreadyProcessed, RecoveryNeeded,
        ReplayCompensationRequested {

    TransferRequest request();

    default String transferKey() {
        return request().idempotencyKey();
    }
}
