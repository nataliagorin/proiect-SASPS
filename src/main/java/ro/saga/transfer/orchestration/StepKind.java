package ro.saga.transfer.orchestration;

/**
 * Where a step sits relative to the pivot of the saga.
 */
public enum StepKind {
    /** Has an effect that can be undone by {@link TransferStep#compensate(SagaContext)}. */
    COMPENSABLE,
    /** The point of no return: once it succeeds the saga only moves forward. */
    PIVOT,
    /** After the pivot; safe to repeat until it succeeds. */
    RETRIABLE,
    /** No effect, nothing to undo. */
    NO_EFFECT
}
