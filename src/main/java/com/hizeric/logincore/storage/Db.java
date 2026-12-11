package com.hizeric.logincore.storage;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;

/**
 * Seam over Storage's single SQLite connection. Every call runs on the one SQLite thread, so
 * implementations never need their own locking. Storage implements this interface; tests
 * implement it over an in-memory connection.
 *
 * <p>Commit convention (mirrors Storage's internal multi-statement operations): inside
 * {@link #runInTransaction} the work itself calls {@code connection.commit()} before returning
 * (or {@code connection.rollback()} for an early exit). The wrapper only sets auto-commit off,
 * rolls back when the work throws, and restores the prior auto-commit state; it never commits,
 * so there is exactly one commit owner per transaction and double-commit is impossible by
 * construction. Plain {@link #run} work runs in auto-commit mode (single statements).
 */
public interface Db {

    @FunctionalInterface
    interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }

    <T> CompletableFuture<T> run(SqlWork<T> work);

    /** The work owns commit/rollback (see class Javadoc); any throw rolls back here. */
    <T> CompletableFuture<T> runInTransaction(SqlWork<T> work);
}
