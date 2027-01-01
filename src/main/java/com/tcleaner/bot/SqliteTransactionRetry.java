package com.tcleaner.bot;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

@Component
final class SqliteTransactionRetry {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(SqliteTransactionRetry.class);
    private static final int[] DELAYS = {25, 75, 200, 500};
    private final TransactionTemplate transactions;
    private final MeterRegistry metrics;
    private final Runnable reserve;

    SqliteTransactionRetry(PlatformTransactionManager manager, JdbcTemplate db, MeterRegistry metrics) {
        var template = new TransactionTemplate(manager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions = template;
        this.metrics = metrics;
        this.reserve = () -> reserveWriter(db);
    }

    // Same SQLite writer reservation as ExportEventRepository and AiVault. A zero-row
    // write first gives BEGIN IMMEDIATE semantics without replacing Spring's transaction.
    private static void reserveWriter(JdbcTemplate db) {
        db.execute((ConnectionCallback<Void>) connection -> {
            if (connection.getAutoCommit()) throw new IllegalStateException("Missing Spring transaction");
            var sqlite = connection.unwrap(SQLiteConnection.class);
            int previous = sqlite.getBusyTimeout();
            try (var statement = connection.createStatement()) {
                // Release the controller monitor between short lock waits.
                sqlite.setBusyTimeout(Math.min(previous, 300));
                statement.executeUpdate("UPDATE ai_schedules SET id=id WHERE 0");
            } finally {
                sqlite.setBusyTimeout(previous);
            }
            return null;
        });
    }

    <T> T run(String operation, Object monitor, Supplier<T> action) {
        return execute(operation, monitor, action, Function.identity(), false);
    }

    <T, R> R prepare(String operation, Object monitor, Supplier<T> action, Function<T, R> committed) {
        return execute(operation, monitor, action, committed, true);
    }

    private <T, R> R execute(String operation, Object monitor, Supplier<T> action,
                             Function<T, R> committed, boolean immediate) {
        for (int index = 0; ; index++) {
            var attempt = new Attempt();
            long start = System.nanoTime();
            try {
                synchronized (monitor) {
                    T value = transactions.execute(status -> attempt.call(action, immediate));
                    if (index > 0) metrics.counter("recap.sqlite.recovered", "operation", operation).increment();
                    return committed.apply(value);
                }
            } catch (RuntimeException failure) {
                // TransactionTemplate rethrows the callback exception after rollback.
                // Never replay commit, rollback or generator failures.
                if (failure != attempt.failure && (attempt.started || !(failure instanceof CannotCreateTransactionException))) {
                    throw failure;
                }
                var code = busy(failure);
                if (code == null) throw failure;
                boolean exhausted = index == DELAYS.length;
                metrics.counter("recap.sqlite.busy", "operation", operation, "code", code.name(),
                        "outcome", exhausted ? "exhausted" : "retry").increment();
                LOG.warn("SQLite contention operation={} code={} attempt={} elapsedMs={} exhausted={}",
                        operation, code, index + 1, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), exhausted);
                if (exhausted) throw new Exhausted(failure);
                pause(DELAYS[index]);
            }
        }
    }

    private final class Attempt {
        private boolean started;
        private RuntimeException failure;

        <T> T call(Supplier<T> action, boolean immediate) {
            started = true;
            try {
                if (immediate) metrics.timer("recap.sqlite.writer.wait").record(reserve);
                return action.get();
            } catch (RuntimeException error) {
                failure = error;
                throw error;
            }
        }
    }

    private static SQLiteErrorCode busy(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLiteException sqlite) {
                var code = sqlite.getResultCode();
                if (code == SQLiteErrorCode.SQLITE_BUSY || code == SQLiteErrorCode.SQLITE_BUSY_SNAPSHOT) return code;
            }
        }
        return null;
    }

    private static void pause(int base) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(base - base / 4, base + base / 4 + 1));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during SQLite retry", interrupted);
        }
    }

    static final class Exhausted extends RuntimeException {
        Exhausted(Throwable cause) { super(cause); }
    }
}
