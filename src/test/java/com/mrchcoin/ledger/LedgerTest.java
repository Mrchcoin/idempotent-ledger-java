package com.mrchcoin.ledger;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LedgerTest {

    private static Ledger newLedger() {
        var fixed = Instant.parse("2026-01-01T00:00:00Z");
        return new Ledger(() -> fixed, false);
    }

    @Test
    void depositAndBalance() {
        var l = newLedger();
        l.deposit("d1", "alice", 1000, "seed");
        assertEquals(1000, l.balance("alice"));
        assertEquals(-1000, l.balance(Ledger.EXTERNAL));
        l.audit();
    }

    @Test
    void transferMovesFundsAndConserves() {
        var l = newLedger();
        l.deposit("d1", "alice", 1000, "seed");

        var res = l.transfer("t1", "alice", "bob", 400, "rent");
        assertFalse(res.replayed());
        assertEquals(600, l.balance("alice"));
        assertEquals(400, l.balance("bob"));
        assertEquals(Direction.DEBIT, res.entries().get(0).direction());
        assertEquals(Direction.CREDIT, res.entries().get(1).direction());
        l.audit();
    }

    @Test
    void idempotentReplayAppliesOnce() {
        var l = newLedger();
        l.deposit("d1", "alice", 1000, "seed");

        var first = l.transfer("pay-42", "alice", "bob", 250, "invoice 42");
        var retry = l.transfer("pay-42", "alice", "bob", 250, "invoice 42");

        assertFalse(first.replayed());
        assertTrue(retry.replayed());
        assertEquals(first.txId(), retry.txId());
        assertEquals(250, l.balance("bob"), "amount must apply exactly once");
    }

    @Test
    void idempotencyConflictRejected() {
        var l = newLedger();
        l.deposit("d1", "alice", 1000, "seed");
        l.transfer("k", "alice", "bob", 100, "");

        var ex = assertThrows(LedgerException.class,
                () -> l.transfer("k", "alice", "bob", 200, ""));
        assertSame(LedgerException.Reason.IDEMPOTENCY_CONFLICT, ex.reason());
        assertEquals(100, l.balance("bob"), "a conflicting key must not apply");
    }

    @Test
    void insufficientFunds() {
        var l = newLedger();
        l.deposit("d1", "alice", 100, "seed");
        var ex = assertThrows(LedgerException.class,
                () -> l.transfer("t", "alice", "bob", 101, ""));
        assertSame(LedgerException.Reason.INSUFFICIENT_FUNDS, ex.reason());
        assertEquals(100, l.balance("alice"));
    }

    @Test
    void validationRules() {
        var l = newLedger();
        assertSame(LedgerException.Reason.EMPTY_IDEMPOTENCY_KEY,
                assertThrows(LedgerException.class, () -> l.transfer("", "a", "b", 1, "")).reason());
        assertSame(LedgerException.Reason.NON_POSITIVE_AMOUNT,
                assertThrows(LedgerException.class, () -> l.transfer("k", "a", "b", 0, "")).reason());
        assertSame(LedgerException.Reason.NON_POSITIVE_AMOUNT,
                assertThrows(LedgerException.class, () -> l.transfer("k", "a", "b", -5, "")).reason());
        assertSame(LedgerException.Reason.SAME_ACCOUNT,
                assertThrows(LedgerException.class, () -> l.transfer("k", "a", "a", 5, "")).reason());
    }

    @Test
    void appendOnlyAndMonotonic() {
        var l = newLedger();
        l.deposit("d1", "alice", 1000, "seed");
        l.transfer("t1", "alice", "bob", 100, "");
        var entries = l.entries();
        assertEquals(4, entries.size(), "deposit (2 legs) + transfer (2 legs)");
        for (int i = 0; i < entries.size(); i++) {
            assertEquals(i + 1, entries.get(i).seq());
        }
    }

    @Test
    void concurrentDistinctTransfers() throws InterruptedException {
        var l = newLedger();
        l.deposit("seed", "bank", 1_000_000, "");

        int n = 500;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        for (int i = 0; i < n; i++) {
            final int idx = i;
            pool.submit(() -> l.transfer("payout-" + idx, "bank", "user-" + (idx % 50), 100, ""));
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));

        assertEquals(1_000_000 - n * 100L, l.balance("bank"));
        l.audit();
    }

    @Test
    void concurrentSameKeyAppliesExactlyOnce() throws InterruptedException {
        var l = newLedger();
        l.deposit("seed", "alice", 1000, "");

        int n = 100;
        var applied = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        for (int i = 0; i < n; i++) {
            pool.submit(() -> {
                var res = l.transfer("dup-key", "alice", "bob", 300, "");
                if (!res.replayed()) {
                    applied.incrementAndGet();
                }
            });
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));

        assertEquals(1, applied.get(), "exactly one thread should apply the transfer");
        assertEquals(300, l.balance("bob"));
        l.audit();
    }
}
