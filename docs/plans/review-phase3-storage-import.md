# Plan: Phase 3 — Storage transaction safety & import hardening

Scope: `Storage.java`, `LegacyAuthMeImport.java`, `ConfigUpdater.java` (backup). No source changes yet; this is the implementation plan.

## 1. Catch-all rollback wrapper (H8)

Transactional methods that open their own transaction:
- `commitPremiumIdentity`
- `migratePremiumRename`
- `restoreEvicted`
- (constructor migration already has rollback; leave as-is)

Each wraps its body in:

```java
boolean autoCommit = connection.getAutoCommit();
connection.setAutoCommit(false);
try {
    ...
    connection.commit();
    return result;
} catch (Throwable t) {
    try { connection.rollback(); } catch (SQLException rb) { t.addSuppressed(rb); }
    if (t instanceof SQLException se) throw se;
    if (t instanceof RuntimeException re) throw re;
    if (t instanceof Error e) throw e;
    throw new IllegalStateException(t);
} finally {
    try { connection.setAutoCommit(autoCommit); } catch (SQLException ignored) { }
}
```

Rationale: current code only catches `SQLException`/`RuntimeException`, so an `Error` (or any other `Throwable`) escapes without rollback and leaves the connection mid-transaction. Catching `Throwable` guarantees rollback, then rethrows preserving type.

## 2. Validate `databaseName` in `LegacyAuthMeImport` (H9)

Validation rule (new helper `isValidDatabaseName`):
- non-null, non-blank
- no path separators (`/`, `\`) and no `..`
- `Path.of(name).getFileName().toString().equals(name)` (single path element)
- matches `[A-Za-z0-9][A-Za-z0-9_.-]*`

On failure: log severe and throw `IOException("Invalid legacy database name: " + databaseName)`.

Sidecars: `copySibling` must use `resolveSibling`, not string concatenation:
```java
Path source = legacyDb.resolveSibling(legacyDb.getFileName() + suffix);
...
Files.copy(source, authmeDb.resolveSibling(authmeDb.getFileName() + suffix));
```

Also re-check the resolved legacy DB stays inside `dataFolder` (normalize + `startsWith`).

## 3. Atomic `registerPlayer`

Remove check-then-insert race. Direct `INSERT`; on unique-constraint failure return `false`:

```java
try (PreparedStatement insert = ...) { ...; insert.executeUpdate(); return true; }
catch (SQLException ex) {
    if (isUniqueViolation(ex)) return false;
    throw ex;
}
```

`isUniqueViolation`: `ex.getMessage() != null && ex.getMessage().toLowerCase().contains("unique")` (SQLite reports `UNIQUE constraint failed`). BCrypt hashing stays before insert (unchanged).

## 4. Normalize name in `authmePassword`

Use `normalize(name)` for the bind parameter (currently binds raw `name`), and add a blank guard returning `completedFuture(Optional.empty())` to match `authmeToken`/`isRegistered`.

## 5. Check `insertClassification` result in `restoreEvicted`

Replace ignored call:
```java
if (insertClassification(normalized, "OFFLINE") == 0) {
    connection.rollback();
    return RestoreResult.COLLISION;
}
```
(Any pre-existing classification for a name with no authme row is treated as a collision.)

## 6. `close()` ordering: rollback before close

```java
if (connection != null) {
    try {
        if (!connection.isClosed() && !connection.getAutoCommit()) {
            connection.rollback();
        }
    } catch (SQLException ignored) { }
    try { connection.close(); } catch (SQLException ex) { throw new IllegalStateException(...); }
}
```
Executor shutdown remains first (waits for in-flight tasks); rollback runs before `connection.close()`.

## 7. JDBC URL construction hardening (optional)

No change required for correctness (local SQLite path). If pursued, build via `databasePath.toAbsolutePath().toUri()` and strip scheme, or validate no `:`/`?` in path. Deferred unless tests demand.

## 8. Backup staleness fix

`backupDatabase()`: on name collision generate a unique sibling name instead of skipping the copy:

```java
Path backup = databasePath.resolveSibling(databasePath.getFileName() + ".bak-" + timestamp);
int attempt = 0;
while (Files.exists(backup)) {
    backup = databasePath.resolveSibling(databasePath.getFileName() + ".bak-" + timestamp + "-" + (++attempt));
}
Files.copy(databasePath, backup); // no REPLACE_EXISTING needed
```

Keeps prior backups intact while guaranteeing a fresh copy.

## 9. Tests

- `LegacyAuthMeImportTest`: path traversal — config with `DataSource.mySQLDatabase: ../../evil` (or `../x`) must throw `IOException` and create no file outside `dataFolder`.
- `StorageTest`: rollback-on-RuntimeException — inject a failing operation inside a transactional method (e.g. force `writeLink`/insert to throw a `RuntimeException`) and assert DB state unchanged (no partial classification/link/authme rows). May use a subclass or reflection; simplest: call `migratePremiumRename` with a token collision (already covered) plus a new test asserting no `evicted_accounts` row added on failure (existing `renameRollsBackEverythingOnEvictedTokenConflict` covers SQL; add a RuntimeException variant by stubbing). 
- `StorageTest`: atomic register — two concurrent `registerPlayer("SameName", ...)` calls yield exactly one `true`, and only one authme row exists.
- Existing tests must remain green.

## Risks / not done
- Live 1.21.11 E2E unavailable; unit tests only.
- Optional JDBC URL hardening deferred.