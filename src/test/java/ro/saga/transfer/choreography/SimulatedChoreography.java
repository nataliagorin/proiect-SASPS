package ro.saga.transfer.choreography;

import ro.saga.transfer.audit.SimulatedAuditService;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.benchmark.AccountDistribution;
import ro.saga.transfer.benchmark.WorkloadGenerator;
import ro.saga.transfer.common.FaultPoint;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.fault.FaultProperties;
import ro.saga.transfer.fault.SimulatedFaultInjector;
import ro.saga.transfer.fraud.FraudProperties;
import ro.saga.transfer.fraud.SimulatedFraudCheckService;

import java.util.EnumSet;
import java.util.List;

/**
 * V3 wired as in production: the simulated fault, fraud and audit services draw their faults on the bus threads.
 */
final class SimulatedChoreography {

    static final int BUS_THREADS = 16;
    static final long RESULT_TIMEOUT_MS = 2_500;
    static final long STALE_AFTER_MS = 5_000;

    private static final long BUS_SHUTDOWN_TIMEOUT_MS = 10_000;
    private static final int MAX_COMPENSATION_ATTEMPTS = 3;
    private static final long COMPENSATION_BACKOFF_MS = 50;
    private static final int MIN_AMOUNT = 1;
    private static final int MAX_AMOUNT = 50;
    private static final int UNUSED_HOT_ACCOUNTS = 10;
    private static final double UNUSED_ZIPF_EXPONENT = 1.0;
    private static final int REPETITION = 0;

    private SimulatedChoreography() {
    }

    static TransferEventBus newBus() {
        return new TransferEventBus(new EventBusProperties(BUS_THREADS, BUS_SHUTDOWN_TIMEOUT_MS));
    }

    static ChoreographedTransferService start(TransferEventBus bus, Banks banks, long seed, double faultRate) {
        SimulatedFaultInjector faults =
                new SimulatedFaultInjector(new FaultProperties(seed, faultRate, EnumSet.allOf(FaultPoint.class)));
        new SourceBankParticipant(bus, banks, faults, MAX_COMPENSATION_ATTEMPTS, COMPENSATION_BACKOFF_MS).register();
        new FraudParticipant(bus, faults,
                new SimulatedFraudCheckService(faults, new FraudProperties(0, null, null))).register();
        new TargetBankParticipant(bus, banks).register();
        new AuditParticipant(bus, new SimulatedAuditService(faults)).register();
        ChoreographedTransferService service = new ChoreographedTransferService(bus, banks, RESULT_TIMEOUT_MS);
        service.register();
        return service;
    }

    static List<List<TransferRequest>> workload(long seed, int threads, int transfersPerThread, String keyPrefix) {
        return new WorkloadGenerator(AccountDistribution.UNIFORM, UNUSED_HOT_ACCOUNTS, UNUSED_ZIPF_EXPONENT,
                MIN_AMOUNT, MAX_AMOUNT)
                .generate(seed, REPETITION, threads, threads * transfersPerThread, keyPrefix);
    }
}
