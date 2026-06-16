package com.mrchcoin.ledger;

import java.util.List;

/**
 * The outcome of a write.
 *
 * @param txId     the transaction id linking the two legs
 * @param entries  the debit and credit entries, in that order (immutable)
 * @param replayed true when this result came from the idempotency cache rather
 *                 than a freshly-applied transfer
 */
public record TransferResult(String txId, List<Entry> entries, boolean replayed) {
    public TransferResult {
        entries = List.copyOf(entries);
    }

    /** Returns a copy of this result flagged as replayed. */
    TransferResult asReplayed() {
        return new TransferResult(txId, entries, true);
    }
}
