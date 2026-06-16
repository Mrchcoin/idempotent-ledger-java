package com.mrchcoin.ledger;

/**
 * Unchecked exception for all ledger rule violations. The {@link Reason} lets
 * callers branch on the specific failure without string matching.
 */
public final class LedgerException extends RuntimeException {

    public enum Reason {
        NON_POSITIVE_AMOUNT,
        SAME_ACCOUNT,
        INSUFFICIENT_FUNDS,
        EMPTY_IDEMPOTENCY_KEY,
        IDEMPOTENCY_CONFLICT
    }

    private final Reason reason;

    public LedgerException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
