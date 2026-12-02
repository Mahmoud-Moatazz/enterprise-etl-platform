/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hop.ui.hopgui.security.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.DuplicateUserException;
import org.junit.jupiter.api.Test;

class JdbcHopUserRepositoryTest {

  private static final String SENSITIVE_DRIVER_SECRET =
      "RAW_DRIVER_SECRET jdbc:postgresql://db-host:5432/hop?password=super_secret_password";
  private static final String SENSITIVE_HASH = "$pbkdf2-sha256$100000$SensitiveSalt$SensitiveHash";

  // =========================================================================
  // Constructor, Pool Ownership & Input Validation
  // =========================================================================

  @Test
  void testConstructorRejectsNullPool() {
    AppDbException ex = assertThrows(AppDbException.class, () -> new JdbcHopUserRepository(null));
    assertThrowableGraphSanitized(ex);
  }

  @Test
  void testRepositoryBorrowsOnlyNeverInitializesOrClosesPool() {
    FakeRepoEnv env = new FakeRepoEnv("public");
    AppDbPool pool = mockPoolFor(env);
    JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);

    repo.reload();
    repo.saveUser(new HopUser("alice", SENSITIVE_HASH, List.of("admin")));
    assertFalse(repo.isEmpty());
    assertTrue(repo.findByUsername("alice").isPresent());
    assertEquals(1, repo.listUsers().size());
    repo.replaceAllUsers(List.of(new HopUser("bob", SENSITIVE_HASH, List.of("user"))));
    assertTrue(repo.deleteUser("bob"));

    verify(pool, never()).initialize();
    verify(pool, never()).close();
  }

  @Test
  void testNullOrBlankLookupAndDeleteDoNotBorrowConnection() {
    AppDbPool pool = mock(AppDbPool.class);
    JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);

    assertEquals(Optional.empty(), repo.findByUsername(null));
    assertEquals(Optional.empty(), repo.findByUsername(""));
    assertEquals(Optional.empty(), repo.findByUsername("   "));
    assertFalse(repo.deleteUser(null));
    assertFalse(repo.deleteUser(""));
    assertFalse(repo.deleteUser("   "));

    verify(pool, never()).getConnection();
  }

  @Test
  void testSaveUserRejectsInvalidInputsBeforeBorrowingConnection() {
    AppDbPool pool = mock(AppDbPool.class);
    JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);

    assertThrows(IllegalArgumentException.class, () -> repo.saveUser(null));
    assertThrows(IllegalArgumentException.class, () -> repo.saveUser(new HopUser()));
    assertThrows(
        IllegalArgumentException.class,
        () -> repo.saveUser(new HopUser("   ", SENSITIVE_HASH, List.of("user"))));
    assertThrows(
        IllegalArgumentException.class,
        () -> repo.saveUser(new HopUser("alice", null, List.of("user"))));
    assertThrows(
        IllegalArgumentException.class,
        () -> repo.saveUser(new HopUser("alice", "   ", List.of("user"))));
    assertThrows(IllegalArgumentException.class, () -> repo.createUserIfAbsent(null));
    assertThrows(
        IllegalArgumentException.class,
        () -> repo.createUserIfAbsent(new HopUser("   ", SENSITIVE_HASH, List.of("user"))));
    assertThrows(
        IllegalArgumentException.class,
        () -> repo.createUserIfAbsent(new HopUser("alice", "   ", List.of("user"))));
    assertThrows(
        IllegalArgumentException.class,
        () -> repo.saveUser(new HopUser("alice", SENSITIVE_HASH, Arrays.asList("admin", null))));

    verify(pool, never()).getConnection();
  }

  // =========================================================================
  // Roles Compatibility & Database JSON Mapping
  // =========================================================================

  @Test
  void testRolesNullEmptyAndBlankStringsPreserved() {
    FakeRepoEnv env = new FakeRepoEnv("public");
    JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

    // Null roles list -> []
    HopUser nullRolesUser = new HopUser();
    nullRolesUser.setUsername("nullroles");
    nullRolesUser.setPasswordHash(SENSITIVE_HASH);
    nullRolesUser.setRoles(null);
    HopUser savedNull = repo.saveUser(nullRolesUser);
    assertEquals("[]", env.storedRows.get("nullroles").rolesJson);
    assertEquals(List.of(), savedNull.getRoles());
    savedNull.getRoles().add("mutated"); // Returned list must be mutable

    // Empty roles list -> []
    HopUser savedEmpty = repo.saveUser(new HopUser("emptyroles", SENSITIVE_HASH, List.of()));
    assertEquals("[]", env.storedRows.get("emptyroles").rolesJson);
    assertEquals(List.of(), savedEmpty.getRoles());

    // Blank and whitespace-only strings allowed & preserved verbatim without trimming/filtering
    List<String> preservedRoles = Arrays.asList("", "   ", " admin ", "custom-role");
    HopUser savedBlank = repo.saveUser(new HopUser("blankroles", SENSITIVE_HASH, preservedRoles));
    assertEquals(preservedRoles, savedBlank.getRoles());
    assertEquals(preservedRoles, repo.findByUsername("blankroles").orElseThrow().getRoles());
  }

  @Test
  void testRejectsMalformedDatabaseRolesAndRowFieldsWithoutLeakingRawJson() {
    List<String> badRoles =
        Arrays.asList(
            null,
            "",
            "   ",
            "{invalid_json",
            "{\"role\":\"admin\"}",
            "null",
            "\"admin\"",
            "123",
            "true",
            "[123]",
            "[true]",
            "[\"admin\", null]");

    for (String badJson : badRoles) {
      FakeRepoEnv env = new FakeRepoEnv("public");
      env.storedRows.put("alice", new StoredRow("alice", SENSITIVE_HASH, badJson, true));
      JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

      AppDbException ex = assertThrows(AppDbException.class, repo::listUsers);
      assertThrowableGraphSanitized(ex, badJson, SENSITIVE_HASH);
    }

    // Null/blank username or password_hash in DB record
    FakeRepoEnv badUserEnv = new FakeRepoEnv("public");
    badUserEnv.storedRows.put("k1", new StoredRow("   ", SENSITIVE_HASH, "[\"user\"]", true));
    AppDbException userEx =
        assertThrows(
            AppDbException.class,
            () -> new JdbcHopUserRepository(mockPoolFor(badUserEnv)).listUsers());
    assertThrowableGraphSanitized(userEx, SENSITIVE_HASH);

    FakeRepoEnv badHashEnv = new FakeRepoEnv("public");
    badHashEnv.storedRows.put("alice", new StoredRow("alice", "   ", "[\"user\"]", true));
    AppDbException hashEx =
        assertThrows(
            AppDbException.class,
            () -> new JdbcHopUserRepository(mockPoolFor(badHashEnv)).listUsers());
    assertThrowableGraphSanitized(hashEx);
  }

  // =========================================================================
  // replaceAllUsers Input Handling & Compatibility
  // =========================================================================

  @Test
  void testReplaceAllUsersNullAndEmptyListClearTableAndSkipBatchInsert() {
    FakeRepoEnv env = new FakeRepoEnv("public");
    env.storedRows.put("alice", new StoredRow("alice", SENSITIVE_HASH, "[\"admin\"]", true));
    JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

    repo.replaceAllUsers(null);
    assertTrue(env.storedRows.isEmpty());
    assertTrue(env.committed);
    assertEquals(
        List.of(
            "SELECT pg_catalog.current_schema()",
            "LOCK TABLE \"public\".\"hop_users\" IN SHARE ROW EXCLUSIVE MODE",
            "DELETE FROM \"public\".\"hop_users\""),
        env.executedSql);
    assertFalse(env.batchExecuted);

    env.resetTrace();
    env.storedRows.put("bob", new StoredRow("bob", SENSITIVE_HASH, "[\"user\"]", true));
    repo.replaceAllUsers(List.of());
    assertTrue(env.storedRows.isEmpty());
    assertTrue(env.committed);
    assertFalse(env.batchExecuted);
  }

  @Test
  void testReplaceAllUsersSkipsNullAndBlankEntriesAndRejectsInvalidRemainingOrDuplicates() {
    FakeRepoEnv env = new FakeRepoEnv("public");
    JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

    List<HopUser> mixed =
        Arrays.asList(
            null,
            new HopUser(),
            new HopUser("   ", SENSITIVE_HASH, List.of("user")),
            new HopUser("  Alice  ", SENSITIVE_HASH, Arrays.asList("admin", "   ")),
            new HopUser("Bob", SENSITIVE_HASH, null));
    repo.replaceAllUsers(mixed);

    assertEquals(2, env.storedRows.size());
    assertEquals("Alice", env.storedRows.get("Alice").username);
    assertEquals(
        Arrays.asList("admin", "   "), repo.findByUsername("alice").orElseThrow().getRoles());
    assertEquals(List.of(), repo.findByUsername("bob").orElseThrow().getRoles());

    // Early Locale.ROOT duplicate rejection & invalid remaining passwordHash / null role before
    // borrow
    AppDbPool neverBorrowPool = mock(AppDbPool.class);
    JdbcHopUserRepository noBorrowRepo = new JdbcHopUserRepository(neverBorrowPool);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            noBorrowRepo.replaceAllUsers(
                List.of(
                    new HopUser("Alice", SENSITIVE_HASH, List.of("admin")),
                    new HopUser("  aLiCe ", SENSITIVE_HASH, List.of("user")))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            noBorrowRepo.replaceAllUsers(
                Arrays.asList(null, new HopUser("alice", "   ", List.of("user")))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            noBorrowRepo.replaceAllUsers(
                List.of(new HopUser("alice", SENSITIVE_HASH, Arrays.asList("user", null)))));

    verify(neverBorrowPool, never()).getConnection();
  }

  @Test
  void testReplaceAllUsersPostgresDetectedDuplicateTriggersRollbackAndSanitizedException() {
    FakeRepoEnv env = new FakeRepoEnv("public");
    env.storedRows.put("existing", new StoredRow("existing", SENSITIVE_HASH, "[\"admin\"]", true));
    // Simulate PostgreSQL functional unique index detecting duplicate (23505) on batch insert
    // when Java Locale.ROOT check did not classify inputs as identical
    env.batchInsertException =
        chainedSqlException(
            "23505",
            0,
            "duplicate key value violates unique constraint idx_hop_users_username_lower");

    JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

    AppDbException ex =
        assertThrows(
            AppDbException.class,
            () ->
                repo.replaceAllUsers(
                    List.of(
                        new HopUser("\u0130stanbul", SENSITIVE_HASH, List.of("user")),
                        new HopUser("istanbul", SENSITIVE_HASH, List.of("user")))));

    assertTrue(ex.getMessage().contains("SQLState=23505"));
    assertTrue(env.rolledBack);
    assertFalse(env.committed);
    assertTrue(env.autoCommitRestored);
    assertTrue(env.lastConnClosed);
    // Existing state remains untouched due to rollback
    assertTrue(env.storedRows.containsKey("existing"));
    assertThrowableGraphSanitized(ex, SENSITIVE_HASH, "\u0130stanbul");
  }

  // =========================================================================
  // Transaction Ownership Guard (autoCommit == false)
  // =========================================================================

  @Test
  void testAllMethodsRejectExternallyManagedTransactionBeforeAnySql() {
    List<java.util.function.Consumer<JdbcHopUserRepository>> operations =
        List.of(
            JdbcHopUserRepository::reload,
            JdbcHopUserRepository::listUsers,
            JdbcHopUserRepository::isEmpty,
            r -> r.findByUsername("alice"),
            r -> r.saveUser(new HopUser("alice", SENSITIVE_HASH, List.of("admin"))),
            r -> r.replaceAllUsers(List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin")))),
            r -> r.deleteUser("alice"));

    for (java.util.function.Consumer<JdbcHopUserRepository> op : operations) {
      FakeRepoEnv env = new FakeRepoEnv("public");
      env.autoCommit = false;
      JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

      AppDbException ex = assertThrows(AppDbException.class, () -> op.accept(repo));
      assertTrue(ex.getMessage().contains("externally managed transaction"));
      assertTrue(env.executedSql.isEmpty(), "No SQL may run before autoCommit check");
      assertEquals(0, env.setAutoCommitCallCount);
      assertFalse(env.committed);
      assertFalse(env.rolledBack);
      assertTrue(env.lastConnClosed);
      assertThrowableGraphSanitized(ex, SENSITIVE_HASH);
    }
  }

  // =========================================================================
  // Per-Connection Schema Resolution & Identifier Quoting
  // =========================================================================

  @Test
  void testResolvesCurrentSchemaPerCallAndQuotesEmbeddedDoubleQuotes() {
    FakeRepoEnv env = new FakeRepoEnv("custom_schema");
    JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

    repo.reload();
    assertTrue(env.executedSql.contains("SELECT 1 FROM \"custom_schema\".\"hop_users\" LIMIT 1"));

    // Dynamic schema switch per pooled connection without mutable repo cache
    env.resetTrace();
    env.currentSchema = "my\"app\"schema";
    repo.saveUser(new HopUser("alice", SENSITIVE_HASH, List.of("admin")));
    assertTrue(
        env.executedSql.stream()
            .anyMatch(s -> s.contains("\"my\"\"app\"\"schema\".\"hop_users\"")));
  }

  @Test
  void testRejectsNullBlankAndTempCurrentSchemaWithoutRunningUsersSql() {
    for (String badSchema : new String[] {null, "", "   ", "pg_temp_1", "PG_TEMP_9"}) {
      FakeRepoEnv env = new FakeRepoEnv(badSchema);
      JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

      AppDbException ex = assertThrows(AppDbException.class, repo::listUsers);
      assertEquals(List.of("SELECT pg_catalog.current_schema()"), env.executedSql);
      assertTrue(env.lastConnClosed);
      assertThrowableGraphSanitized(ex);
    }
  }

  // =========================================================================
  // SQL Semantics, Upsert Casing Preservation & Ordering
  // =========================================================================

  @Test
  void testSaveUserUpsertSyntaxPreservesExistingUsernameCasing() {
    FakeRepoEnv env = new FakeRepoEnv("app_auth");
    JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

    HopUser initial = repo.saveUser(new HopUser("  Bob  ", SENSITIVE_HASH, List.of("user")));
    assertEquals("Bob", initial.getUsername());
    assertTrue(
        env.executedSql.stream()
            .anyMatch(
                sql ->
                    sql.contains("INSERT INTO \"app_auth\".\"hop_users\"")
                        && sql.contains("ON CONFLICT ((LOWER(username))) DO UPDATE")
                        && sql.contains("RETURNING username, password_hash, roles, enabled")));

    // Case-variant update ("BOB") must keep stored "Bob" casing while updating fields
    HopUser updatedInput = new HopUser("BOB", "$pbkdf2-sha256$new", List.of("admin"));
    updatedInput.setEnabled(false);
    HopUser persisted = repo.saveUser(updatedInput);

    assertEquals("Bob", persisted.getUsername());
    assertEquals("$pbkdf2-sha256$new", persisted.getPasswordHash());
    assertEquals(List.of("admin"), persisted.getRoles());
    assertFalse(persisted.isEnabled());
    assertEquals(1, env.storedRows.size());
  }

  @Test
  void testFindDeleteListAndLightweightReadinessSqlSemantics() {
    FakeRepoEnv env = new FakeRepoEnv("public");
    JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

    assertTrue(repo.isEmpty());
    repo.reload();
    assertFalse(env.databaseMetaDataAccessed);

    repo.saveUser(new HopUser("zara", SENSITIVE_HASH, List.of("user")));
    repo.saveUser(new HopUser("Alice", SENSITIVE_HASH, List.of("admin")));
    repo.saveUser(new HopUser("bob", SENSITIVE_HASH, List.of("operator")));

    assertFalse(repo.isEmpty());

    // Ordering SQL
    env.resetTrace();
    List<HopUser> listed = repo.listUsers();
    assertEquals(
        List.of("Alice", "bob", "zara"), listed.stream().map(HopUser::getUsername).toList());
    assertTrue(env.executedSql.get(1).endsWith("ORDER BY LOWER(username), username"));

    // Case-insensitive trimmed find
    env.resetTrace();
    HopUser found = repo.findByUsername("  aLiCe  ").orElseThrow();
    assertEquals("Alice", found.getUsername());
    assertTrue(env.executedSql.get(1).contains("WHERE LOWER(username) = LOWER(?)"));
    assertEquals(List.of("aLiCe"), env.lastBindParams);

    // Case-insensitive trimmed delete
    env.resetTrace();
    assertTrue(repo.deleteUser("  BOB "));
    assertTrue(
        env.executedSql
            .get(1)
            .contains("DELETE FROM \"public\".\"hop_users\" WHERE LOWER(username) = LOWER(?)"));
    assertFalse(repo.deleteUser("BOB"));
    assertFalse(env.databaseMetaDataAccessed);
  }

  // =========================================================================
  // replaceAllUsers Transaction Lifecycle & Failure Matrix
  // =========================================================================

  @Test
  void testReplaceAllUsersExactOperationSequence() {
    FakeRepoEnv env = new FakeRepoEnv("hop_sec");
    JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

    repo.replaceAllUsers(List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin"))));

    assertEquals(
        List.of(
            "getAutoCommit",
            "SQL:SELECT pg_catalog.current_schema()",
            "setAutoCommit(false)",
            "SQL:LOCK TABLE \"hop_sec\".\"hop_users\" IN SHARE ROW EXCLUSIVE MODE",
            "SQL:DELETE FROM \"hop_sec\".\"hop_users\"",
            "BATCH_INSERT(1)",
            "commit",
            "setAutoCommit(true)",
            "close"),
        env.lifecycleEvents);
  }

  @Test
  void testSetAutoCommitFalseFailureMutatingStateAttemptsRollback() {
    // Subcase A: setAutoCommit(false) flips state and throws; rollback succeeds ->
    // setAutoCommit(true) allowed
    FakeRepoEnv okRollbackEnv = new FakeRepoEnv("public");
    okRollbackEnv.setAutoCommitFalseException =
        chainedSqlException("08003", 10, SENSITIVE_DRIVER_SECRET);
    okRollbackEnv.mutateAutoCommitBeforeThrowingFalse = true;
    JdbcHopUserRepository okRepo = new JdbcHopUserRepository(mockPoolFor(okRollbackEnv));

    AppDbException exA =
        assertThrows(
            AppDbException.class,
            () ->
                okRepo.replaceAllUsers(
                    List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin")))));
    assertTrue(okRollbackEnv.rolledBack);
    assertTrue(okRollbackEnv.autoCommitRestored);
    assertTrue(okRollbackEnv.lastConnClosed);
    assertThrowableGraphSanitized(exA, SENSITIVE_HASH);

    // Subcase B: setAutoCommit(false) flips state and throws AND rollback throws -> NEVER call
    // setAutoCommit(true)
    FakeRepoEnv failRollbackEnv = new FakeRepoEnv("public");
    failRollbackEnv.setAutoCommitFalseException =
        chainedSqlException("08003", 10, SENSITIVE_DRIVER_SECRET);
    failRollbackEnv.mutateAutoCommitBeforeThrowingFalse = true;
    failRollbackEnv.rollbackException = chainedSqlException("08006", 20, SENSITIVE_DRIVER_SECRET);
    JdbcHopUserRepository failRepo = new JdbcHopUserRepository(mockPoolFor(failRollbackEnv));

    AppDbException exB =
        assertThrows(
            AppDbException.class,
            () ->
                failRepo.replaceAllUsers(
                    List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin")))));
    assertFalse(
        failRollbackEnv.autoCommitRestored,
        "Must NEVER call setAutoCommit(true) after rollback failure");
    assertTrue(failRollbackEnv.lastConnClosed);
    assertThrowableGraphSanitized(exB, SENSITIVE_HASH);
  }

  @Test
  void testPreCommitFailuresAndRollbackFailurePreventSetAutoCommitTrue() {
    String[] stages = {"lock", "delete", "insert"};
    for (String stage : stages) {
      // Pre-commit failure + successful rollback -> setAutoCommit(true) allowed
      FakeRepoEnv env = new FakeRepoEnv("public");
      env.storedRows.put("orig", new StoredRow("orig", SENSITIVE_HASH, "[\"admin\"]", true));
      assignStageException(env, stage, chainedSqlException("40P01", 99, SENSITIVE_DRIVER_SECRET));

      AppDbException ex =
          assertThrows(
              AppDbException.class,
              () ->
                  new JdbcHopUserRepository(mockPoolFor(env))
                      .replaceAllUsers(
                          List.of(new HopUser("newuser", SENSITIVE_HASH, List.of("user")))));
      assertTrue(env.rolledBack);
      assertFalse(env.committed);
      assertTrue(env.autoCommitRestored);
      assertTrue(env.lastConnClosed);
      assertTrue(env.storedRows.containsKey("orig"));
      assertThrowableGraphSanitized(ex, SENSITIVE_HASH);

      // Same stage failure + rollback failure -> setAutoCommit(true) NEVER called
      FakeRepoEnv envRbFail = new FakeRepoEnv("public");
      assignStageException(
          envRbFail, stage, chainedSqlException("40P01", 99, SENSITIVE_DRIVER_SECRET));
      envRbFail.rollbackException = chainedSqlException("08006", 55, SENSITIVE_DRIVER_SECRET);

      AppDbException exRbFail =
          assertThrows(
              AppDbException.class,
              () ->
                  new JdbcHopUserRepository(mockPoolFor(envRbFail))
                      .replaceAllUsers(
                          List.of(new HopUser("newuser", SENSITIVE_HASH, List.of("user")))));
      assertFalse(
          envRbFail.autoCommitRestored, "setAutoCommit(true) MUST NOT run after failed rollback");
      assertTrue(envRbFail.lastConnClosed);
      assertThrowableGraphSanitized(exRbFail, SENSITIVE_HASH);
    }
  }

  @Test
  void testAmbiguousCommitFailureWithRollbackSuccessAndFailure() {
    // 1. commit() fails + rollback() succeeds
    FakeRepoEnv envCommitFail = new FakeRepoEnv("public");
    envCommitFail.commitException = chainedSqlException("08006", 77, SENSITIVE_DRIVER_SECRET);
    JdbcHopUserRepository repo1 = new JdbcHopUserRepository(mockPoolFor(envCommitFail));

    AppDbException ex1 =
        assertThrows(
            AppDbException.class,
            () ->
                repo1.replaceAllUsers(
                    List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin")))));
    String msg1 = ex1.getMessage().toLowerCase(Locale.ROOT);
    assertTrue(msg1.contains("ambiguous"));
    assertFalse(msg1.contains("definitely rolled back"));
    assertTrue(envCommitFail.rollbackAttempted);
    assertTrue(envCommitFail.autoCommitRestored);
    assertTrue(envCommitFail.lastConnClosed);
    assertThrowableGraphSanitized(ex1, SENSITIVE_HASH);

    // 2. commit() fails + rollback() fails -> NEVER restore autoCommit(true)
    FakeRepoEnv envBothFail = new FakeRepoEnv("public");
    envBothFail.commitException = chainedSqlException("08006", 77, SENSITIVE_DRIVER_SECRET);
    envBothFail.rollbackException = chainedSqlException("08003", 88, SENSITIVE_DRIVER_SECRET);
    JdbcHopUserRepository repo2 = new JdbcHopUserRepository(mockPoolFor(envBothFail));

    AppDbException ex2 =
        assertThrows(
            AppDbException.class,
            () ->
                repo2.replaceAllUsers(
                    List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin")))));
    assertTrue(ex2.getMessage().toLowerCase(Locale.ROOT).contains("ambiguous"));
    assertTrue(envBothFail.rollbackAttempted);
    assertFalse(
        envBothFail.autoCommitRestored, "Must NEVER call setAutoCommit(true) on rollback failure");
    assertTrue(envBothFail.lastConnClosed);
    assertThrowableGraphSanitized(ex2, SENSITIVE_HASH);

    // 3. RuntimeException during commit() -> also treated as ambiguous
    FakeRepoEnv envRuntimeCommitFail = new FakeRepoEnv("public");
    envRuntimeCommitFail.commitRuntimeException =
        new IllegalStateException(SENSITIVE_DRIVER_SECRET);
    AppDbException ex3 =
        assertThrows(
            AppDbException.class,
            () ->
                new JdbcHopUserRepository(mockPoolFor(envRuntimeCommitFail))
                    .replaceAllUsers(
                        List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin")))));
    assertTrue(ex3.getMessage().toLowerCase(Locale.ROOT).contains("ambiguous"));
    assertThrowableGraphSanitized(ex3, SENSITIVE_HASH);
  }

  @Test
  void testConfirmedCommitFollowedByCleanupFailuresNeverRollsBackAndSanitizesLogs() {
    Logger repoLogger = Logger.getLogger(JdbcHopUserRepository.class.getName());
    List<LogRecord> records = new ArrayList<>();
    Handler capture = capturingHandler(records);
    repoLogger.addHandler(capture);
    try {
      // 1. Confirmed commit + setAutoCommit(true) fails
      FakeRepoEnv envAcFail = new FakeRepoEnv("public");
      envAcFail.restoreAutoCommitException =
          chainedSqlException("08003", 31, SENSITIVE_DRIVER_SECRET);
      new JdbcHopUserRepository(mockPoolFor(envAcFail))
          .replaceAllUsers(List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin"))));

      assertTrue(envAcFail.committed);
      assertFalse(envAcFail.rollbackAttempted, "Must NEVER roll back after confirmed commit");
      assertTrue(envAcFail.lastConnClosed);

      // 2. Confirmed commit + close() fails
      FakeRepoEnv envCloseFail = new FakeRepoEnv("public");
      envCloseFail.closeException = chainedSqlException("08006", 42, SENSITIVE_DRIVER_SECRET);
      new JdbcHopUserRepository(mockPoolFor(envCloseFail))
          .replaceAllUsers(List.of(new HopUser("bob", SENSITIVE_HASH, List.of("user"))));

      assertTrue(envCloseFail.committed);
      assertFalse(envCloseFail.rollbackAttempted, "Must NEVER roll back after confirmed commit");
      assertTrue(envCloseFail.autoCommitRestored);

      for (LogRecord record : records) {
        assertFalse(record.getMessage().contains(SENSITIVE_DRIVER_SECRET));
        assertFalse(record.getMessage().contains(SENSITIVE_HASH));
      }
    } finally {
      repoLogger.removeHandler(capture);
    }
  }

  // =========================================================================
  // Resource Cleanup Policy & Exception Graph Sanitization
  // =========================================================================

  @Test
  void
      testNormalPathResultSetAndStatementCloseFailuresPropagateSanitizedAndTriggerPreCommitRollback() {
    // 1. ResultSet.close() failure on normal path (findByUsername) is NOT swallowed
    FakeRepoEnv rsCloseFailEnv = new FakeRepoEnv("public");
    rsCloseFailEnv.storedRows.put(
        "alice", new StoredRow("alice", SENSITIVE_HASH, "[\"admin\"]", true));
    rsCloseFailEnv.resultSetCloseException =
        chainedSqlException("08006", 11, SENSITIVE_DRIVER_SECRET);
    JdbcHopUserRepository rsRepo = new JdbcHopUserRepository(mockPoolFor(rsCloseFailEnv));

    AppDbException rsEx = assertThrows(AppDbException.class, () -> rsRepo.findByUsername("alice"));
    assertTrue(rsEx.getMessage().contains("SQLState=08006"));
    assertTrue(rsCloseFailEnv.lastConnClosed);
    assertThrowableGraphSanitized(rsEx, SENSITIVE_HASH);

    // 2. Pre-commit Statement.close() failure on normal path in replaceAllUsers triggers rollback
    FakeRepoEnv stmtCloseFailEnv = new FakeRepoEnv("public");
    stmtCloseFailEnv.storedRows.put(
        "orig", new StoredRow("orig", SENSITIVE_HASH, "[\"admin\"]", true));
    stmtCloseFailEnv.batchStmtCloseException =
        chainedSqlException("08006", 12, SENSITIVE_DRIVER_SECRET);
    JdbcHopUserRepository stmtRepo = new JdbcHopUserRepository(mockPoolFor(stmtCloseFailEnv));

    AppDbException stmtEx =
        assertThrows(
            AppDbException.class,
            () ->
                stmtRepo.replaceAllUsers(
                    List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin")))));
    assertTrue(stmtEx.getMessage().contains("SQLState=08006"));
    assertTrue(stmtCloseFailEnv.rolledBack);
    assertFalse(stmtCloseFailEnv.committed);
    assertTrue(stmtCloseFailEnv.storedRows.containsKey("orig"));
    assertTrue(stmtCloseFailEnv.lastConnClosed);
    assertThrowableGraphSanitized(stmtEx, SENSITIVE_HASH);
  }

  @Test
  void testSecondaryResourceAndConnectionCloseFailuresDoNotReplacePrimaryOrLeakSuppressed() {
    FakeRepoEnv env = new FakeRepoEnv("public");
    // Primary failure with SQLState 23505
    env.batchInsertException = chainedSqlException("23505", 1, SENSITIVE_DRIVER_SECRET);
    // Secondary failures during error cleanup with different SQLState 08006
    env.batchStmtCloseException = chainedSqlException("08006", 2, SENSITIVE_DRIVER_SECRET);
    env.closeException = chainedSqlException("08003", 3, SENSITIVE_DRIVER_SECRET);

    Logger repoLogger = Logger.getLogger(JdbcHopUserRepository.class.getName());
    List<LogRecord> records = new ArrayList<>();
    Handler capture = capturingHandler(records);
    repoLogger.addHandler(capture);
    try {
      AppDbException ex =
          assertThrows(
              AppDbException.class,
              () ->
                  new JdbcHopUserRepository(mockPoolFor(env))
                      .replaceAllUsers(
                          List.of(new HopUser("alice", SENSITIVE_HASH, List.of("admin")))));

      // Primary failure preserved
      assertTrue(ex.getMessage().contains("SQLState=23505"));
      assertThrowableGraphSanitized(ex, SENSITIVE_HASH);
      // Secondary cleanup diagnostics sanitized in logs
      assertTrue(
          records.stream()
              .anyMatch(
                  r ->
                      r.getMessage().contains("SQLState=08006")
                          || r.getMessage().contains("SQLState=08003")));
      for (LogRecord record : records) {
        assertFalse(record.getMessage().contains(SENSITIVE_DRIVER_SECRET));
        assertFalse(record.getMessage().contains(SENSITIVE_HASH));
      }
    } finally {
      repoLogger.removeHandler(capture);
    }
  }

  // =========================================================================
  // Helpers & Exception-Graph Verification
  // =========================================================================

  @Test
  void testCreateUserIfAbsentConflictAndConstraintClassification() {
    FakeRepoEnv env = new FakeRepoEnv("public");
    JdbcHopUserRepository repo = new JdbcHopUserRepository(mockPoolFor(env));

    HopUser created =
        repo.createUserIfAbsent(new HopUser("alice", SENSITIVE_HASH, List.of("user")));
    assertEquals("alice", created.getUsername());
    assertEquals(SENSITIVE_HASH, created.getPasswordHash());

    // Conflict via empty RETURNING result (case-insensitive)
    DuplicateUserException conflict =
        assertThrows(
            DuplicateUserException.class,
            () ->
                repo.createUserIfAbsent(new HopUser("ALICE", "different_hash", List.of("admin"))));
    assertEquals("Username already exists.", conflict.getMessage());
    assertEquals(SENSITIVE_HASH, repo.findByUsername("alice").orElseThrow().getPasswordHash());

    // SQLState 23505 on known username constraints -> DuplicateUserException
    for (String knownConstraint : List.of("idx_hop_users_username_lower", "hop_users_pkey")) {
      FakeRepoEnv uniqueEnv = new FakeRepoEnv("public");
      uniqueEnv.insertQueryException =
          new SQLException(
              "duplicate key value violates unique constraint \""
                  + knownConstraint
                  + "\" "
                  + SENSITIVE_DRIVER_SECRET,
              "23505",
              0);
      JdbcHopUserRepository uniqueRepo = new JdbcHopUserRepository(mockPoolFor(uniqueEnv));
      DuplicateUserException dupEx =
          assertThrows(
              DuplicateUserException.class,
              () ->
                  uniqueRepo.createUserIfAbsent(
                      new HopUser("bob", SENSITIVE_HASH, List.of("user"))));
      assertThrowableGraphSanitized(dupEx, SENSITIVE_HASH);
    }

    // SQLState 23505 on unknown constraint -> base AppDbException (NOT DuplicateUserException)
    FakeRepoEnv unknownUniqueEnv = new FakeRepoEnv("public");
    unknownUniqueEnv.insertQueryException =
        new SQLException(
            "duplicate key value violates unique constraint \"some_other_unique_constraint\" "
                + SENSITIVE_DRIVER_SECRET,
            "23505",
            0);
    JdbcHopUserRepository unknownUniqueRepo =
        new JdbcHopUserRepository(mockPoolFor(unknownUniqueEnv));
    AppDbException nonUserDup =
        assertThrows(
            AppDbException.class,
            () ->
                unknownUniqueRepo.createUserIfAbsent(
                    new HopUser("bob", SENSITIVE_HASH, List.of("user"))));
    assertFalse(
        nonUserDup instanceof DuplicateUserException,
        "Unknown constraint 23505 must not be misclassified as DuplicateUserException");
    assertThrowableGraphSanitized(nonUserDup, SENSITIVE_HASH);

    // Other SQL failures (08006 / 42P01) -> base AppDbException
    FakeRepoEnv connFailEnv = new FakeRepoEnv("public");
    connFailEnv.insertQueryException = chainedSqlException("08006", 77, SENSITIVE_DRIVER_SECRET);
    AppDbException dbEx =
        assertThrows(
            AppDbException.class,
            () ->
                new JdbcHopUserRepository(mockPoolFor(connFailEnv))
                    .createUserIfAbsent(new HopUser("bob", SENSITIVE_HASH, List.of("user"))));
    assertFalse(dbEx instanceof DuplicateUserException);
    assertThrowableGraphSanitized(dbEx, SENSITIVE_HASH);
  }

  private static void assignStageException(FakeRepoEnv env, String stage, SQLException ex) {
    switch (stage) {
      case "lock" -> env.lockException = ex;
      case "delete" -> env.deleteException = ex;
      case "insert" -> env.batchInsertException = ex;
      default -> throw new IllegalArgumentException(stage);
    }
  }

  private static SQLException chainedSqlException(String sqlState, int errorCode, String message) {
    SQLException root = new SQLException(message, sqlState, errorCode);
    SQLException next = new SQLException("NEXT_" + message, "08006", errorCode + 1);
    root.setNextException(next);
    return root;
  }

  private static void assertThrowableGraphSanitized(Throwable root, String... extraSecrets) {
    assertNotNull(root);
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    List<Throwable> stack = new ArrayList<>();
    stack.add(root);

    while (!stack.isEmpty()) {
      Throwable current = stack.remove(stack.size() - 1);
      if (current == null || !visited.add(current)) {
        continue;
      }
      assertFalse(
          current instanceof SQLException,
          "No SQLException may appear anywhere in exception graph: " + current.getClass());
      assertNull(
          current.getCause(),
          "Sanitized exception graph must not expose raw causes: " + current.getClass());
      assertEquals(
          0,
          current.getSuppressed().length,
          "Sanitized exception graph must not expose suppressed exceptions");

      String msg = current.getMessage() != null ? current.getMessage() : "";
      assertFalse(msg.contains(SENSITIVE_DRIVER_SECRET), "Leaked driver message: " + msg);
      assertFalse(msg.contains("jdbc:postgresql://"), "Leaked JDBC URL: " + msg);
      assertFalse(msg.contains("super_secret_password"), "Leaked password: " + msg);
      for (String secret : extraSecrets) {
        if (secret != null && !secret.isEmpty()) {
          assertFalse(msg.contains(secret), "Leaked secret token: " + msg);
        }
      }

      if (current.getCause() != null) {
        stack.add(current.getCause());
      }
      Collections.addAll(stack, current.getSuppressed());
      if (current instanceof SQLException sqlEx && sqlEx.getNextException() != null) {
        stack.add(sqlEx.getNextException());
      }
    }
  }

  private static Handler capturingHandler(List<LogRecord> records) {
    return new Handler() {
      @Override
      public void publish(LogRecord record) {
        records.add(record);
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
  }

  private static AppDbPool mockPoolFor(FakeRepoEnv env) {
    AppDbPool pool = mock(AppDbPool.class);
    when(pool.getConnection()).thenAnswer(inv -> env.openConnection());
    return pool;
  }

  // =========================================================================
  // In-Memory JDBC Harness
  // =========================================================================

  private record StoredRow(
      String username, String passwordHash, String rolesJson, boolean enabled) {}

  private static class FakeRepoEnv {
    String currentSchema;
    boolean autoCommit = true;
    int setAutoCommitCallCount;
    boolean autoCommitRestored;
    boolean committed;
    boolean rolledBack;
    boolean rollbackAttempted;
    boolean lastConnClosed;
    boolean batchExecuted;
    boolean databaseMetaDataAccessed;

    boolean mutateAutoCommitBeforeThrowingFalse;
    SQLException setAutoCommitFalseException;
    SQLException lockException;
    SQLException deleteException;
    SQLException insertQueryException;
    SQLException batchInsertException;
    SQLException commitException;
    RuntimeException commitRuntimeException;
    SQLException rollbackException;
    SQLException restoreAutoCommitException;
    SQLException closeException;
    SQLException resultSetCloseException;
    SQLException batchStmtCloseException;

    final Map<String, StoredRow> storedRows = new LinkedHashMap<>();
    final Map<String, StoredRow> txSnapshot = new LinkedHashMap<>();
    final List<String> executedSql = new ArrayList<>();
    final List<String> lifecycleEvents = new ArrayList<>();
    List<Object> lastBindParams = List.of();

    FakeRepoEnv(String currentSchema) {
      this.currentSchema = currentSchema;
    }

    void resetTrace() {
      executedSql.clear();
      lifecycleEvents.clear();
      lastBindParams = List.of();
      batchExecuted = false;
      committed = false;
      rolledBack = false;
      rollbackAttempted = false;
      autoCommitRestored = false;
    }

    Connection openConnection() {
      lastConnClosed = false;
      AtomicBoolean closed = new AtomicBoolean(false);
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, args) -> {
                String name = method.getName();
                switch (name) {
                  case "getAutoCommit" -> {
                    lifecycleEvents.add("getAutoCommit");
                    return autoCommit;
                  }
                  case "setAutoCommit" -> {
                    boolean val = (Boolean) args[0];
                    setAutoCommitCallCount++;
                    lifecycleEvents.add("setAutoCommit(" + val + ")");
                    if (!val) {
                      if (setAutoCommitFalseException != null) {
                        if (mutateAutoCommitBeforeThrowingFalse) {
                          autoCommit = false;
                          snapshotForTx();
                        }
                        throw setAutoCommitFalseException;
                      }
                      autoCommit = false;
                      snapshotForTx();
                      return null;
                    } else {
                      if (restoreAutoCommitException != null) {
                        throw restoreAutoCommitException;
                      }
                      autoCommit = true;
                      autoCommitRestored = true;
                      return null;
                    }
                  }
                  case "commit" -> {
                    lifecycleEvents.add("commit");
                    if (commitException != null) {
                      throw commitException;
                    }
                    if (commitRuntimeException != null) {
                      throw commitRuntimeException;
                    }
                    committed = true;
                    txSnapshot.clear();
                    return null;
                  }
                  case "rollback" -> {
                    lifecycleEvents.add("rollback");
                    rollbackAttempted = true;
                    if (rollbackException != null) {
                      throw rollbackException;
                    }
                    rolledBack = true;
                    restoreTxSnapshot();
                    return null;
                  }
                  case "close" -> {
                    lifecycleEvents.add("close");
                    closed.set(true);
                    lastConnClosed = true;
                    if (closeException != null) {
                      throw closeException;
                    }
                    return null;
                  }
                  case "isClosed" -> {
                    return closed.get();
                  }
                  case "getMetaData" -> {
                    databaseMetaDataAccessed = true;
                    throw new AssertionError("DatabaseMetaData must not be queried per call");
                  }
                  case "createStatement" -> {
                    return createStatementProxy(null);
                  }
                  case "prepareStatement" -> {
                    return createStatementProxy((String) args[0]);
                  }
                  default -> {
                    return defaultReturn(method.getReturnType());
                  }
                }
              });
    }

    private void snapshotForTx() {
      txSnapshot.clear();
      txSnapshot.putAll(storedRows);
    }

    private void restoreTxSnapshot() {
      if (!txSnapshot.isEmpty() || storedRows.isEmpty()) {
        storedRows.clear();
        storedRows.putAll(txSnapshot);
      } else {
        storedRows.clear();
        storedRows.putAll(txSnapshot);
      }
    }

    private PreparedStatement createStatementProxy(String initialSql) {
      List<Object> params = new ArrayList<>();
      List<List<Object>> batchParams = new ArrayList<>();
      final String[] activeSql = {initialSql};

      return (PreparedStatement)
          Proxy.newProxyInstance(
              PreparedStatement.class.getClassLoader(),
              new Class<?>[] {PreparedStatement.class, Statement.class},
              (proxy, method, args) -> {
                String name = method.getName();
                switch (name) {
                  case "setString", "setBoolean" -> {
                    int idx = (Integer) args[0];
                    while (params.size() < idx) {
                      params.add(null);
                    }
                    params.set(idx - 1, args[1]);
                    return null;
                  }
                  case "addBatch" -> {
                    batchParams.add(new ArrayList<>(params));
                    params.clear();
                    return null;
                  }
                  case "executeBatch" -> {
                    batchExecuted = true;
                    lifecycleEvents.add("BATCH_INSERT(" + batchParams.size() + ")");
                    if (batchInsertException != null) {
                      throw batchInsertException;
                    }
                    int[] counts = new int[batchParams.size()];
                    for (int i = 0; i < batchParams.size(); i++) {
                      List<Object> rowParams = batchParams.get(i);
                      String uname = (String) rowParams.get(0);
                      String hash = (String) rowParams.get(1);
                      String rolesJson = (String) rowParams.get(2);
                      boolean enabled = (Boolean) rowParams.get(3);
                      storedRows.put(uname, new StoredRow(uname, hash, rolesJson, enabled));
                      counts[i] = 1;
                    }
                    return counts;
                  }
                  case "execute" -> {
                    String sql = (String) args[0];
                    executedSql.add(sql);
                    lifecycleEvents.add("SQL:" + sql);
                    if (sql.contains("LOCK TABLE") && lockException != null) {
                      throw lockException;
                    }
                    return false;
                  }
                  case "executeUpdate" -> {
                    String sql =
                        (args != null && args.length > 0) ? (String) args[0] : activeSql[0];
                    executedSql.add(sql);
                    lifecycleEvents.add("SQL:" + sql);
                    lastBindParams = new ArrayList<>(params);
                    if (sql.startsWith("DELETE FROM") && !sql.contains("WHERE")) {
                      if (deleteException != null) {
                        throw deleteException;
                      }
                      int count = storedRows.size();
                      storedRows.clear();
                      return count;
                    }
                    if (sql.contains("WHERE LOWER(username) = LOWER(?)")) {
                      String target = ((String) params.get(0)).toLowerCase(Locale.ROOT);
                      String foundKey = findKeyLower(target);
                      if (foundKey != null) {
                        storedRows.remove(foundKey);
                        return 1;
                      }
                      return 0;
                    }
                    return 0;
                  }
                  case "executeQuery" -> {
                    String sql = activeSql[0];
                    executedSql.add(sql);
                    lifecycleEvents.add("SQL:" + sql);
                    lastBindParams = new ArrayList<>(params);
                    return handleQuery(sql, params);
                  }
                  case "close" -> {
                    if (activeSql[0] != null
                        && activeSql[0].startsWith("INSERT INTO")
                        && activeSql[0].contains("VALUES (?, ?, ?, ?)")
                        && !activeSql[0].contains("ON CONFLICT")
                        && batchStmtCloseException != null) {
                      throw batchStmtCloseException;
                    }
                    return null;
                  }
                  default -> {
                    return defaultReturn(method.getReturnType());
                  }
                }
              });
    }

    private ResultSet handleQuery(String sql, List<Object> params) throws SQLException {
      if ("SELECT pg_catalog.current_schema()".equals(sql)) {
        return singleScalarResultSet(currentSchema);
      }
      if (sql.startsWith("SELECT 1 FROM ")) {
        if (storedRows.isEmpty()) {
          return rowsResultSet(List.of());
        }
        return singleScalarResultSet(1);
      }
      if (sql.startsWith("INSERT INTO") && sql.contains("ON CONFLICT ((LOWER(username)))")) {
        if (insertQueryException != null) {
          throw insertQueryException;
        }
        String incomingUsername = (String) params.get(0);
        String hash = (String) params.get(1);
        String rolesJson = (String) params.get(2);
        boolean enabled = (Boolean) params.get(3);

        String existingKey = findKeyLower(incomingUsername.toLowerCase(Locale.ROOT));
        if (sql.contains("DO NOTHING")) {
          if (existingKey != null) {
            return rowsResultSet(List.of());
          }
          StoredRow row = new StoredRow(incomingUsername, hash, rolesJson, enabled);
          storedRows.put(incomingUsername, row);
          return rowsResultSet(List.of(row));
        }

        String storedUsername =
            (existingKey != null) ? storedRows.get(existingKey).username : incomingUsername;
        String mapKey = (existingKey != null) ? existingKey : storedUsername;
        StoredRow row = new StoredRow(storedUsername, hash, rolesJson, enabled);
        storedRows.put(mapKey, row);
        return rowsResultSet(List.of(row));
      }
      if (sql.contains("ORDER BY LOWER(username), username")) {
        List<StoredRow> sorted = new ArrayList<>(storedRows.values());
        sorted.sort(
            Comparator.comparing((StoredRow r) -> r.username.toLowerCase(Locale.ROOT))
                .thenComparing(StoredRow::username));
        return rowsResultSet(sorted);
      }
      if (sql.contains("WHERE LOWER(username) = LOWER(?)")) {
        String key = findKeyLower(((String) params.get(0)).toLowerCase(Locale.ROOT));
        if (key == null) {
          return rowsResultSet(List.of());
        }
        return rowsResultSet(List.of(storedRows.get(key)));
      }
      return rowsResultSet(List.of());
    }

    private String findKeyLower(String lowerTarget) {
      for (Map.Entry<String, StoredRow> entry : storedRows.entrySet()) {
        if (entry.getValue().username.toLowerCase(Locale.ROOT).equals(lowerTarget)) {
          return entry.getKey();
        }
      }
      return null;
    }

    private ResultSet singleScalarResultSet(Object value) {
      final int[] index = {-1};
      return (ResultSet)
          Proxy.newProxyInstance(
              ResultSet.class.getClassLoader(),
              new Class<?>[] {ResultSet.class},
              (proxy, method, args) -> {
                switch (method.getName()) {
                  case "next" -> {
                    index[0]++;
                    return index[0] == 0;
                  }
                  case "getString" -> {
                    return value != null ? value.toString() : null;
                  }
                  case "getInt" -> {
                    return value instanceof Number n ? n.intValue() : 0;
                  }
                  case "close" -> {
                    return null;
                  }
                  default -> {
                    return defaultReturn(method.getReturnType());
                  }
                }
              });
    }

    private ResultSet rowsResultSet(List<StoredRow> rows) {
      final int[] index = {-1};
      return (ResultSet)
          Proxy.newProxyInstance(
              ResultSet.class.getClassLoader(),
              new Class<?>[] {ResultSet.class},
              (proxy, method, args) -> {
                switch (method.getName()) {
                  case "next" -> {
                    index[0]++;
                    return index[0] < rows.size();
                  }
                  case "getString" -> {
                    StoredRow row = rows.get(index[0]);
                    String col = (String) args[0];
                    return switch (col) {
                      case "username" -> row.username;
                      case "password_hash" -> row.passwordHash;
                      case "roles" -> row.rolesJson;
                      default -> null;
                    };
                  }
                  case "getBoolean" -> {
                    StoredRow row = rows.get(index[0]);
                    return "enabled".equals(args[0]) && row.enabled;
                  }
                  case "close" -> {
                    if (resultSetCloseException != null) {
                      throw resultSetCloseException;
                    }
                    return null;
                  }
                  default -> {
                    return defaultReturn(method.getReturnType());
                  }
                }
              });
    }

    private static Object defaultReturn(Class<?> type) {
      if (type == boolean.class) {
        return false;
      }
      if (type == int.class) {
        return 0;
      }
      if (type == long.class) {
        return 0L;
      }
      return null;
    }
  }
}
