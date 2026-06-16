package com.mrchcoin.ledger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.mrchcoin.ledger.LedgerException.Reason.EMPTY_IDEMPOTENCY_KEY;
import static com.mrchcoin.ledger.LedgerException.Reason.IDEMPOTENCY_CONFLICT;
import static com.mrchcoin.ledger.LedgerException.Reason.INSUFFICIENT_FUNDS;
import static com.mrchcoin.ledger.LedgerException.Reason.NON_POSITIVE_AMOUNT;
import static com.mrchcoin.ledger.LedgerException.Reason.SAME_ACCOUNT;

/**
 * An append-only, double-entry ledger with idempotent writes — the core of how
 * a financial system records money correctly.
 *
 * <ul>
 *   <li><b>Append-only:</b> entries are never updated or deleted, so every
 *       balance is reconstructable from the log and the history is auditable.</li>
 *   <li><b>Double-entry:</b> each transfer writes a matching debit and credit,
 *       so all balances always sum to zero — a broken invariant is detectable
 *       (see {@link #audit()}).</li>
 *   <li><b>Idempotent:</b> each write carries a caller-supplied key. Replaying a
 *       key (a retried request, a redelivered message) returns the original
 *       result and applies the money once; reusing a key for a <i>different</i>
 *       transfer is rejected.</li>
 * </ul>
 *
 * <p>Amounts are integer minor units. The class is safe for concurrent use.
 *
 * <p>This is a clean-room, original implementation of well-known patterns.
 */
public final class Ledger {

    /** Sentinel counter-account for the outside world; exempt from the non-negative rule. */
    public static final String EXTERNAL = "@external";

    private final Object lock = new Object();
    private final List<Entry> log = new ArrayList<>();
    private final Map<String, Long> balances = new HashMap<>();
    private final Map<String, IdemRecord> idempotency = new HashMap<>();
    private final Supplier<Instant> clock;
    private final boolean allowNegative;
    private long seq = 0;

    private record IdemRecord(String fingerprint, TransferResult result) {
    }

    /** Creates a ledger using the system clock that forbids negative balances. */
    public Ledger() {
        this(Instant::now, false);
    }

    /**
     * @param clock         time source (inject a fixed clock in tests)
     * @param allowNegative whether ordinary accounts may go negative (External always may)
     */
    public Ledger(Supplier<Instant> clock, boolean allowNegative) {
        this.clock = clock;
        this.allowNegative = allowNegative;
    }

    /**
     * Atomically moves {@code amount} from one account to another, writing a
     * debit and a credit. Idempotent on {@code idemKey}.
     *
     * @throws LedgerException on validation failure, insufficient funds, or an
     *                         idempotency-key conflict
     */
    public TransferResult transfer(String idemKey, String from, String to, long amount, String memo) {
        if (idemKey == null || idemKey.isEmpty()) {
            throw new LedgerException(EMPTY_IDEMPOTENCY_KEY, "idempotency key is required");
        }
        if (amount <= 0) {
            throw new LedgerException(NON_POSITIVE_AMOUNT, "amount must be positive, got " + amount);
        }
        if (from.equals(to)) {
            throw new LedgerException(SAME_ACCOUNT, "from and to are identical: " + from);
        }

        var fingerprint = from + "|" + to + "|" + amount;

        synchronized (lock) {
            var existing = idempotency.get(idemKey);
            if (existing != null) {
                if (!existing.fingerprint().equals(fingerprint)) {
                    throw new LedgerException(IDEMPOTENCY_CONFLICT,
                            "idempotency key '" + idemKey + "' reused with different parameters");
                }
                return existing.result().asReplayed();
            }

            if (!allowNegative && !from.equals(EXTERNAL)
                    && balances.getOrDefault(from, 0L) - amount < 0) {
                throw new LedgerException(INSUFFICIENT_FUNDS,
                        "account '" + from + "' has " + balances.getOrDefault(from, 0L) + ", need " + amount);
            }

            var now = clock.get();
            var txId = "tx-" + (seq + 1);

            balances.merge(from, -amount, Long::sum);
            var debit = append(txId, from, Direction.DEBIT, amount, balances.get(from), memo, now);

            balances.merge(to, amount, Long::sum);
            var credit = append(txId, to, Direction.CREDIT, amount, balances.get(to), memo, now);

            var result = new TransferResult(txId, List.of(debit, credit), false);
            idempotency.put(idemKey, new IdemRecord(fingerprint, result));
            return result;
        }
    }

    /** Credits an account from the External world. */
    public TransferResult deposit(String idemKey, String account, long amount, String memo) {
        return transfer(idemKey, EXTERNAL, account, amount, memo);
    }

    /** Debits an account back to the External world. */
    public TransferResult withdraw(String idemKey, String account, long amount, String memo) {
        return transfer(idemKey, account, EXTERNAL, amount, memo);
    }

    /** Returns the current balance of an account (zero if unknown). */
    public long balance(String account) {
        synchronized (lock) {
            return balances.getOrDefault(account, 0L);
        }
    }

    /** Returns an immutable snapshot of the full append-only log, in order. */
    public List<Entry> entries() {
        synchronized (lock) {
            return List.copyOf(log);
        }
    }

    /** Returns the entries affecting one account, in order. */
    public List<Entry> history(String account) {
        synchronized (lock) {
            return log.stream().filter(e -> e.account().equals(account)).toList();
        }
    }

    /**
     * Recomputes balances from the log and verifies they match the maintained
     * state and that double-entry conservation holds (all balances sum to zero).
     *
     * @throws IllegalStateException if the ledger is inconsistent
     */
    public void audit() {
        synchronized (lock) {
            var recomputed = new HashMap<String, Long>();
            long total = 0;
            for (var e : log) {
                long signed = switch (e.direction()) {
                    case DEBIT -> -e.amount();
                    case CREDIT -> e.amount();
                };
                recomputed.merge(e.account(), signed, Long::sum);
                total += signed;
            }
            if (total != 0) {
                throw new IllegalStateException("conservation violated: entries sum to " + total + ", want 0");
            }
            for (var entry : recomputed.entrySet()) {
                long current = balances.getOrDefault(entry.getKey(), 0L);
                if (current != entry.getValue()) {
                    throw new IllegalStateException("account '" + entry.getKey() + "' balance "
                            + current + " != recomputed " + entry.getValue());
                }
            }
        }
    }

    private Entry append(String txId, String account, Direction dir, long amount, long balance, String memo, Instant time) {
        seq++;
        var entry = new Entry(seq, txId, account, dir, amount, balance, memo, time);
        log.add(entry);
        return entry;
    }
}
