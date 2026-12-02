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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.DuplicateUserException;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.PostgresBackend;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.SchemaScope;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Real PostgreSQL integration tests for {@link JdbcHopUserRepository}. */
class JdbcHopUserRepositoryIT {

  private static final String HASH_1 = "$pbkdf2-sha256$100000$SaltOne$HashValueOne";
  private static final String HASH_2 = "$pbkdf2-sha256$100000$SaltTwo$HashValueTwo";

  private static PostgresBackend backend;

  @BeforeAll
  static void initBackend() {
    backend = PostgresIntegrationSupport.acquireBackend();
  }

  @Test
  void testCrudUpsertCasingPreservationRolesAndOrdering() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool pool = scope.newInitializedPool();
      new AppDbSchemaManager(pool).ensureSchemaInitialized();
      JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);

      assertTrue(repo.isEmpty());
      assertEquals(List.of(), repo.listUsers());
      repo.reload();

      // Null roles -> []
      HopUser nullRoles = new HopUser();
      nullRoles.setUsername("  Alice  ");
      nullRoles.setPasswordHash(HASH_1);
      nullRoles.setRoles(null);
      HopUser created = repo.saveUser(nullRoles);
      assertEquals("Alice", created.getUsername());
      assertEquals(List.of(), created.getRoles());
      assertTrue(created.isEnabled());
      assertFalse(repo.isEmpty());

      // Case-variant UPSERT preserves "Alice" casing while updating fields & preserving blank roles
      List<String> preservedRoles = Arrays.asList("", "   ", " admin ", "custom-role");
      HopUser variantUpdate = new HopUser("ALICE", HASH_2, preservedRoles);
      variantUpdate.setEnabled(false);
      HopUser updated = repo.saveUser(variantUpdate);
      assertEquals("Alice", updated.getUsername());
      assertEquals(HASH_2, updated.getPasswordHash());
      assertEquals(preservedRoles, updated.getRoles());
      assertFalse(updated.isEnabled());

      // Empty roles round-trip and ordering check
      repo.saveUser(new HopUser("zara", HASH_1, List.of()));
      repo.saveUser(new HopUser("bob", HASH_1, List.of("operator")));

      List<HopUser> listed = repo.listUsers();
      assertEquals(
          List.of("Alice", "bob", "zara"), listed.stream().map(HopUser::getUsername).toList());
      assertEquals(List.of(), repo.findByUsername("ZARA").orElseThrow().getRoles());
      assertEquals(preservedRoles, repo.findByUsername("  aLiCe  ").orElseThrow().getRoles());

      assertTrue(repo.deleteUser("  BOB "));
      assertFalse(repo.deleteUser("bob"));
      assertEquals(2, repo.listUsers().size());
    }
  }

  @Test
  void testConcurrentCaseVariantUpsertsConvergeToSingleLogicalUser() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool schemaPool = scope.newInitializedPool();
      new AppDbSchemaManager(schemaPool).ensureSchemaInitialized();

      List<String> variants = List.of("Charlie", "charlie", "CHARLIE", "cHaRlIe", "  ChArLiE ");
      CountDownLatch startGate = new CountDownLatch(1);
      ExecutorService executor = Executors.newFixedThreadPool(variants.size());
      List<AppDbPool> pools = new ArrayList<>();
      try {
        for (int i = 0; i < variants.size(); i++) {
          pools.add(scope.newInitializedPool(Map.of(AppDbConfig.ENV_POOL_MAX_ACTIVE, "2")));
        }

        List<Future<HopUser>> futures = new ArrayList<>();
        for (int i = 0; i < variants.size(); i++) {
          String variant = variants.get(i);
          String hash = HASH_1 + "_" + i;
          JdbcHopUserRepository repo = new JdbcHopUserRepository(pools.get(i));
          futures.add(
              executor.submit(
                  () -> {
                    assertTrue(startGate.await(5, TimeUnit.SECONDS));
                    return repo.saveUser(new HopUser(variant, hash, List.of("user")));
                  }));
        }
        startGate.countDown();

        for (Future<HopUser> future : futures) {
          HopUser saved = future.get(20, TimeUnit.SECONDS);
          assertEquals("charlie", saved.getUsername().toLowerCase());
        }

        JdbcHopUserRepository verifyRepo = new JdbcHopUserRepository(schemaPool);
        List<HopUser> all = verifyRepo.listUsers();
        assertEquals(1, all.size());
      } finally {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  void testMalformedPersistedJsonRejectedWithSanitizedException() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool pool = scope.newInitializedPool();
      new AppDbSchemaManager(pool).ensureSchemaInitialized();
      JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);
      repo.saveUser(new HopUser("alice", HASH_1, List.of("admin")));

      String malformedPayload = "{corrupt_roles_json_payload";
      try (Connection conn = scope.openSchemaConnection();
          PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE "
                      + scope.qualifiedUsersTable()
                      + " SET roles = ? WHERE username = 'alice'")) {
        ps.setString(1, malformedPayload);
        assertEquals(1, ps.executeUpdate());
      }

      AppDbException findEx =
          assertThrows(AppDbException.class, () -> repo.findByUsername("alice"));
      PostgresIntegrationSupport.assertThrowableGraphSanitized(
          findEx, backend, malformedPayload, HASH_1);

      AppDbException listEx = assertThrows(AppDbException.class, repo::listUsers);
      PostgresIntegrationSupport.assertThrowableGraphSanitized(
          listEx, backend, malformedPayload, HASH_1);
    }
  }

  @Test
  void testSchemaIsolationAcrossTwoSchemasAndDynamicSearchPath() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      String secondSchema = scope.createAdditionalSchema();
      AppDbPool poolA = scope.newInitializedPool();
      AppDbPool poolB = scope.newInitializedPoolForSchema(secondSchema, Map.of());

      new AppDbSchemaManager(poolA).ensureSchemaInitialized();
      new AppDbSchemaManager(poolB).ensureSchemaInitialized();

      JdbcHopUserRepository repoA = new JdbcHopUserRepository(poolA);
      JdbcHopUserRepository repoB = new JdbcHopUserRepository(poolB);

      repoA.saveUser(new HopUser("onlyA", HASH_1, List.of("admin")));
      repoB.saveUser(new HopUser("onlyB", HASH_2, List.of("user")));

      assertTrue(repoA.findByUsername("onlyA").isPresent());
      assertTrue(repoA.findByUsername("onlyB").isEmpty());
      assertTrue(repoB.findByUsername("onlyB").isPresent());
      assertTrue(repoB.findByUsername("onlyA").isEmpty());

      // Dynamic search_path switch on a borrowed connection without mutable repo schema cache
      AppDbPool dynamicPool =
          scope.newInitializedPool(
              Map.of(
                  AppDbConfig.ENV_POOL_MAX_ACTIVE, "1",
                  AppDbConfig.ENV_POOL_INITIAL_SIZE, "1",
                  AppDbConfig.ENV_POOL_MIN_IDLE, "1"));
      JdbcHopUserRepository dynamicRepo = new JdbcHopUserRepository(dynamicPool);
      assertTrue(dynamicRepo.findByUsername("onlyA").isPresent());

      try (Connection borrowed = dynamicPool.getConnection();
          Statement stmt = borrowed.createStatement()) {
        stmt.execute("SET search_path TO \"" + secondSchema + "\"");
      }
      assertTrue(dynamicRepo.findByUsername("onlyB").isPresent());
      assertTrue(dynamicRepo.findByUsername("onlyA").isEmpty());
    }
  }

  @Test
  void testReplaceAllUsersAtomicNullEmptyAndRollbackOnPostgres22001() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool pool = scope.newInitializedPool();
      new AppDbSchemaManager(pool).ensureSchemaInitialized();
      JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);

      repo.saveUser(new HopUser("alice", HASH_1, List.of("admin")));
      repo.saveUser(new HopUser("bob", HASH_2, List.of("user")));

      // Overlong password_hash (> VARCHAR(255)) passes Java pre-validation and fails in PostgreSQL
      // with 22001
      String overlongHash = "$pbkdf2$" + "x".repeat(300);
      AppDbException ex =
          assertThrows(
              AppDbException.class,
              () ->
                  repo.replaceAllUsers(
                      List.of(
                          new HopUser("valid_first_insert", HASH_1, List.of("user")),
                          new HopUser("failing_second_insert", overlongHash, List.of("user")))));

      assertTrue(ex.getMessage().contains("SQLState=22001"));
      PostgresIntegrationSupport.assertThrowableGraphSanitized(ex, backend, overlongHash, HASH_1);

      // Entire previous snapshot remains intact; valid_first_insert was rolled back
      List<String> remaining = repo.listUsers().stream().map(HopUser::getUsername).toList();
      assertEquals(List.of("alice", "bob"), remaining);

      // Empty list & null list clear table
      repo.replaceAllUsers(List.of());
      assertTrue(repo.isEmpty());

      repo.saveUser(new HopUser("temp", HASH_1, List.of("user")));
      repo.replaceAllUsers(null);
      assertTrue(repo.isEmpty());
    }
  }

  @Test
  void testReplaceAllUsersRealShareRowExclusiveLockConcurrency() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool adminPool = scope.newInitializedPool();
      new AppDbSchemaManager(adminPool).ensureSchemaInitialized();
      JdbcHopUserRepository setupRepo = new JdbcHopUserRepository(adminPool);
      setupRepo.saveUser(new HopUser("anchor", HASH_1, List.of("admin")));

      AppDbPool poolT1 = scope.newInitializedPool(Map.of(AppDbConfig.ENV_POOL_MAX_ACTIVE, "2"));
      AppDbPool poolReader = scope.newInitializedPool(Map.of(AppDbConfig.ENV_POOL_MAX_ACTIVE, "2"));
      AppDbPool poolT2 = scope.newInitializedPool(Map.of(AppDbConfig.ENV_POOL_MAX_ACTIVE, "2"));

      ExecutorService executor = Executors.newFixedThreadPool(2);
      Connection holderConn = null;
      Connection observerConn = null;
      Future<Void> t1Future = null;
      Future<HopUser> t2Future = null;

      try {
        holderConn = scope.openSchemaConnection();
        holderConn.setAutoCommit(false);
        try (PreparedStatement ps =
            holderConn.prepareStatement(
                "SELECT username FROM "
                    + scope.qualifiedUsersTable()
                    + " WHERE username = 'anchor' FOR UPDATE")) {
          try (ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
          }
        }

        observerConn = scope.openBaseConnection();
        final Connection obs = observerConn;

        // Start T1: replaceAllUsers acquires ShareRowExclusiveLock then blocks deleting 'anchor'
        JdbcHopUserRepository repoT1 = new JdbcHopUserRepository(poolT1);
        t1Future =
            executor.submit(
                () -> {
                  repoT1.replaceAllUsers(List.of(new HopUser("replaced", HASH_2, List.of("user"))));
                  return null;
                });

        PostgresIntegrationSupport.awaitCondition(
            () ->
                countTableLocks(obs, scope.schemaName(), "ShareRowExclusiveLock", true) >= 1
                    && hasLockWaiterOnSchema(obs),
            5000L,
            "T1 did not acquire ShareRowExclusiveLock and block on anchor row lock");

        // Independent reader queries MUST NOT block while T1 holds ShareRowExclusiveLock
        JdbcHopUserRepository readerRepo = new JdbcHopUserRepository(poolReader);
        assertFalse(readerRepo.isEmpty());
        assertEquals("anchor", readerRepo.findByUsername("anchor").orElseThrow().getUsername());
        assertEquals(
            List.of("anchor"), readerRepo.listUsers().stream().map(HopUser::getUsername).toList());

        // Start T2: concurrent saveUser must wait behind T1's ShareRowExclusiveLock
        JdbcHopUserRepository repoT2 = new JdbcHopUserRepository(poolT2);
        t2Future =
            executor.submit(
                () ->
                    repoT2.saveUser(new HopUser("concurrent_writer", HASH_1, List.of("operator"))));

        PostgresIntegrationSupport.awaitCondition(
            () -> countTableLocks(obs, scope.schemaName(), "RowExclusiveLock", false) >= 1,
            5000L,
            "Writer T2 did not queue on RowExclusiveLock behind T1 ShareRowExclusiveLock");
        assertFalse(t1Future.isDone());
        assertFalse(t2Future.isDone());

        // Release holder row lock -> T1 commits replacement snapshot, then T2 completes
        holderConn.commit();
        holderConn.close();
        holderConn = null;

        t1Future.get(15, TimeUnit.SECONDS);
        HopUser writerSaved = t2Future.get(15, TimeUnit.SECONDS);
        assertEquals("concurrent_writer", writerSaved.getUsername());

        List<String> finalUsers = setupRepo.listUsers().stream().map(HopUser::getUsername).toList();
        assertEquals(List.of("concurrent_writer", "replaced"), finalUsers);
      } finally {
        if (holderConn != null) {
          try {
            holderConn.rollback();
          } catch (SQLException ignored) {
            // Best-effort cleanup if assertions fail mid-lock
          }
          PostgresIntegrationSupport.closeQuietly(holderConn);
        }
        PostgresIntegrationSupport.closeQuietly(observerConn);
        if (t1Future != null) {
          cancelAndAwaitQuietly(t1Future);
        }
        if (t2Future != null) {
          cancelAndAwaitQuietly(t2Future);
        }
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  void testTwoConcurrentReplaceAllUsersSerializeCleanly() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool adminPool = scope.newInitializedPool();
      new AppDbSchemaManager(adminPool).ensureSchemaInitialized();
      JdbcHopUserRepository setupRepo = new JdbcHopUserRepository(adminPool);
      setupRepo.saveUser(new HopUser("anchor", HASH_1, List.of("admin")));

      AppDbPool poolT1 = scope.newInitializedPool(Map.of(AppDbConfig.ENV_POOL_MAX_ACTIVE, "2"));
      AppDbPool poolT2 = scope.newInitializedPool(Map.of(AppDbConfig.ENV_POOL_MAX_ACTIVE, "2"));
      ExecutorService executor = Executors.newFixedThreadPool(2);
      Connection holderConn = null;
      Connection observerConn = null;
      Future<Void> t1Future = null;
      Future<Void> t2Future = null;

      try {
        holderConn = scope.openSchemaConnection();
        holderConn.setAutoCommit(false);
        try (PreparedStatement ps =
                holderConn.prepareStatement(
                    "SELECT username FROM "
                        + scope.qualifiedUsersTable()
                        + " WHERE username = 'anchor' FOR UPDATE");
            ResultSet rs = ps.executeQuery()) {
          assertTrue(rs.next());
        }

        observerConn = scope.openBaseConnection();
        final Connection obs = observerConn;

        t1Future =
            executor.submit(
                (Callable<Void>)
                    () -> {
                      new JdbcHopUserRepository(poolT1)
                          .replaceAllUsers(List.of(new HopUser("snap1", HASH_1, List.of("user"))));
                      return null;
                    });

        PostgresIntegrationSupport.awaitCondition(
            () ->
                countTableLocks(obs, scope.schemaName(), "ShareRowExclusiveLock", true) >= 1
                    && hasLockWaiterOnSchema(obs),
            5000L,
            "First replaceAllUsers did not hold ShareRowExclusiveLock");

        t2Future =
            executor.submit(
                (Callable<Void>)
                    () -> {
                      new JdbcHopUserRepository(poolT2)
                          .replaceAllUsers(List.of(new HopUser("snap2", HASH_2, List.of("admin"))));
                      return null;
                    });

        PostgresIntegrationSupport.awaitCondition(
            () -> countTableLocks(obs, scope.schemaName(), "ShareRowExclusiveLock", false) >= 1,
            5000L,
            "Second replaceAllUsers did not queue for ShareRowExclusiveLock");

        holderConn.commit();
        holderConn.close();
        holderConn = null;

        t1Future.get(15, TimeUnit.SECONDS);
        t2Future.get(15, TimeUnit.SECONDS);

        List<String> finalUsers = setupRepo.listUsers().stream().map(HopUser::getUsername).toList();
        assertEquals(List.of("snap2"), finalUsers);
      } finally {
        if (holderConn != null) {
          try {
            holderConn.rollback();
          } catch (SQLException ignored) {
            // Best-effort cleanup
          }
          PostgresIntegrationSupport.closeQuietly(holderConn);
        }
        PostgresIntegrationSupport.closeQuietly(observerConn);
        if (t1Future != null) {
          cancelAndAwaitQuietly(t1Future);
        }
        if (t2Future != null) {
          cancelAndAwaitQuietly(t2Future);
        }
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  private static int countTableLocks(
      Connection observerConn, String schema, String mode, boolean granted) {
    String sql =
        "SELECT COUNT(*) FROM pg_catalog.pg_locks l "
            + "JOIN pg_catalog.pg_class c ON c.oid = l.relation "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
            + "WHERE n.nspname = ? AND c.relname = 'hop_users' AND l.mode = ? AND l.granted = ?";
    try (PreparedStatement ps = observerConn.prepareStatement(sql)) {
      ps.setString(1, schema);
      ps.setString(2, mode);
      ps.setBoolean(3, granted);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    } catch (SQLException e) {
      return 0;
    }
  }

  private static boolean hasLockWaiterOnSchema(Connection observerConn) {
    String sql =
        "SELECT COUNT(*) FROM pg_catalog.pg_locks l "
            + "JOIN pg_catalog.pg_stat_activity a ON a.pid = l.pid "
            + "WHERE NOT l.granted AND a.wait_event_type = 'Lock' AND l.locktype IN ('transactionid', 'tuple')";
    try (PreparedStatement ps = observerConn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) >= 1;
    } catch (SQLException e) {
      return false;
    }
  }

  @Test
  void testCreateUserIfAbsentSuccessCaseInsensitiveDuplicateAndNoOverwrite() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema();
        AppDbPool pool = scope.newInitializedPool()) {
      new AppDbSchemaManager(pool).ensureSchemaInitialized();
      JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);

      HopUser created = repo.createUserIfAbsent(new HopUser("Alice", HASH_1, List.of("operator")));
      assertEquals("Alice", created.getUsername());

      HopUser conflicting = new HopUser("ALICE", HASH_2, List.of("admin"));
      conflicting.setEnabled(false);
      assertThrows(DuplicateUserException.class, () -> repo.createUserIfAbsent(conflicting));

      HopUser persisted = repo.findByUsername("alice").orElseThrow();
      assertEquals("Alice", persisted.getUsername());
      assertEquals(HASH_1, persisted.getPasswordHash());
      assertEquals(List.of("operator"), List.copyOf(persisted.getRoles()));
      assertTrue(persisted.isEnabled());
    }
  }

  @Test
  void testCreateUserIfAbsentConcurrentDuplicatesStrictlyOneWinner() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema();
        AppDbPool pool = scope.newInitializedPool()) {
      new AppDbSchemaManager(pool).ensureSchemaInitialized();
      JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);

      int threads = 6;
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger winners = new AtomicInteger();
      AtomicInteger duplicates = new AtomicInteger();
      ExecutorService executor = Executors.newFixedThreadPool(threads);
      try {
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          final int idx = i;
          futures.add(
              executor.submit(
                  () -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                      throw new AssertionError("Timed out waiting to start race");
                    }
                    String candidateUsername = idx % 2 == 0 ? "raceuser" : "RaceUser";
                    try {
                      repo.createUserIfAbsent(
                          new HopUser(candidateUsername, HASH_1 + idx, List.of("user")));
                      winners.incrementAndGet();
                    } catch (DuplicateUserException dup) {
                      duplicates.incrementAndGet();
                    }
                    return null;
                  }));
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        for (Future<?> future : futures) {
          future.get(15, TimeUnit.SECONDS);
        }
      } finally {
        executor.shutdownNow();
      }

      assertEquals(1, winners.get());
      assertEquals(threads - 1, duplicates.get());
      assertEquals(1, repo.listUsers().size());
    }
  }

  @Test
  void testCreateUserIfAbsentRealSqlFailureNotMisclassifiedAsDuplicate() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema();
        AppDbPool pool = scope.newInitializedPool()) {
      new AppDbSchemaManager(pool).ensureSchemaInitialized();
      JdbcHopUserRepository repo = new JdbcHopUserRepository(pool);

      try (Connection conn = scope.openSchemaConnection();
          Statement st = conn.createStatement()) {
        st.execute("DROP TABLE " + scope.qualifiedUsersTable());
      }

      AppDbException ex =
          assertThrows(
              AppDbException.class,
              () -> repo.createUserIfAbsent(new HopUser("broken", HASH_1, List.of("user"))));
      assertFalse(ex instanceof DuplicateUserException);
      PostgresIntegrationSupport.assertThrowableGraphSanitized(ex, backend);
    }
  }

  private static void cancelAndAwaitQuietly(Future<?> future) {
    if (!future.isDone()) {
      future.cancel(true);
    }
  }
}
