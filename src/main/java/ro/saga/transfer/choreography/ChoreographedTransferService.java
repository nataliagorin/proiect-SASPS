package ro.saga.transfer.choreography;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ro.saga.transfer.bank.Banks;
import ro.saga.transfer.bank.TransferRecord;
import ro.saga.transfer.common.TransferOutcome;
import ro.saga.transfer.common.TransferRequest;
import ro.saga.transfer.common.TransferResult;
import ro.saga.transfer.common.TransferService;
import ro.saga.transfer.common.TransferStatus;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Starts the choreography with TransferRequested and waits for the final event of the transfer. Concurrent calls
 * with the same key share one pending result, so only the first one starts the saga.
 */
@Service("V3")
public class ChoreographedTransferService implements TransferService {

    private final TransferEventBus bus;
    private final Banks banks;
    private final long resultTimeoutMs;
    private final ConcurrentMap<String, CompletableFuture<TransferResult>> pendingResults = new ConcurrentHashMap<>();

    public ChoreographedTransferService(
            TransferEventBus bus,
            Banks banks,
            @Value("${app.choreography.result-timeout-ms:2500}") long resultTimeoutMs) {
        if (resultTimeoutMs <= 0) {
            throw new IllegalArgumentException("app.choreography.result-timeout-ms must be positive");
        }
        this.bus = bus;
        this.banks = banks;
        this.resultTimeoutMs = resultTimeoutMs;
    }

    @PostConstruct
    public void register() {
        bus.subscribe(Audited.class, event -> finish(event, TransferResult.completed(event.transferId())));
        bus.subscribe(Compensated.class, event -> finish(event, compensated(event.transferId(), event.reason())));
        bus.subscribe(DebitFailed.class, event -> finish(event, debitFailed(event)));
        bus.subscribe(AlreadyProcessed.class,
                event -> finish(event, resultOf(event.record(), "Transfer still pending")));
        bus.subscribe(RecoveryNeeded.class,
                event -> finish(event, TransferResult.awaitingRecovery(event.transferId(), event.reason())));
    }

    @Override
    public TransferResult transfer(TransferRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        CompletableFuture<TransferResult> started = new CompletableFuture<>();
        CompletableFuture<TransferResult> running = pendingResults.putIfAbsent(request.idempotencyKey(), started);
        if (running != null) {
            return await(request, running);
        }
        try {
            bus.publish(new TransferRequested(request));
        } catch (IllegalStateException e) {
            return abandon(request, started, TransferResult.failedBeforeDebit(e.getMessage()));
        }
        return await(request, started);
    }

    int pendingResultCount() {
        return pendingResults.size();
    }

    boolean isAwaitingResult(String idempotencyKey) {
        return pendingResults.containsKey(idempotencyKey);
    }

    long resultTimeoutMs() {
        return resultTimeoutMs;
    }

    private TransferResult await(TransferRequest request, CompletableFuture<TransferResult> result) {
        try {
            return result.get(resultTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return abandon(request, result, timedOut(request));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return abandon(request, result, pendingWithoutId("Interrupted while waiting for the result"));
        } catch (ExecutionException e) {
            throw new IllegalStateException("The result of transfer " + request.idempotencyKey() + " failed", e);
        }
    }

    // Every caller sharing the future gets the same answer, whichever of the event and the fallback came first.
    private TransferResult abandon(
            TransferRequest request, CompletableFuture<TransferResult> result, TransferResult fallback) {
        pendingResults.remove(request.idempotencyKey(), result);
        result.complete(fallback);
        return result.join();
    }

    private void finish(TransferEvent event, TransferResult result) {
        CompletableFuture<TransferResult> pending = pendingResults.remove(event.transferKey());
        if (pending != null) {
            pending.complete(result);
        }
    }

    private TransferResult timedOut(TransferRequest request) {
        String reason = "No final event within " + resultTimeoutMs + " ms";
        try {
            return banks.of(request.fromBank()).findTransfer(request.idempotencyKey())
                    .map(record -> resultOf(record, reason))
                    .orElseGet(() -> pendingWithoutId(reason));
        } catch (RuntimeException e) {
            return pendingWithoutId(reason);
        }
    }

    private static TransferResult resultOf(TransferRecord record, String pendingReason) {
        String reason = record.failureReason();
        return switch (record.status()) {
            case COMPLETED -> TransferResult.completed(record.id());
            case COMPENSATED -> compensated(record.id(), reason != null ? reason : "Compensated");
            case FAILED -> TransferResult.failedBeforeDebit(reason != null ? reason : "Transfer failed");
            case PENDING -> TransferResult.awaitingRecovery(record.id(), pendingReason);
        };
    }

    private static TransferResult compensated(long transferId, String reason) {
        return FraudRejected.REJECTED_BY_FRAUD_CHECK.equals(reason)
                ? TransferResult.rejectedFraud(transferId)
                : TransferResult.compensated(transferId, reason);
    }

    private static TransferResult debitFailed(DebitFailed event) {
        return event.outcome() == TransferOutcome.REJECTED_INSUFFICIENT_FUNDS
                ? TransferResult.rejectedInsufficientFunds()
                : TransferResult.failedBeforeDebit(event.reason());
    }

    // Nothing was debited yet, but a queued TransferRequested may still debit, so the transfer is not final.
    private static TransferResult pendingWithoutId(String reason) {
        return new TransferResult(null, TransferOutcome.FAILED_TECHNICAL, TransferStatus.PENDING,
                "Transfer awaiting recovery: " + reason);
    }
}
