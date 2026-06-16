package com.mrchcoin.ledger;

import java.time.Instant;

/**
 * One immutable line in the ledger. Amounts are integer minor units (cents,
 * rials, satoshi); never use floating point for money.
 *
 * @param seq       1-based monotonic position in the append-only log
 * @param txId      groups the two legs (debit + credit) of a single transfer
 * @param account   the account this leg affects
 * @param direction debit decreases, credit increases the account
 * @param amount    always positive
 * @param balance   the account's balance immediately after this entry
 * @param memo      free-text note
 * @param time      when the entry was recorded
 */
public record Entry(
        long seq,
        String txId,
        String account,
        Direction direction,
        long amount,
        long balance,
        String memo,
        Instant time) {
}
