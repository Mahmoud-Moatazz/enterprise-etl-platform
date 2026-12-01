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

import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.PostgresBackend;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.SchemaScope;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Real PostgreSQL connection lifecycle integration tests for {@link AppDbPool}. */
class AppDbPoolLifecycleIT {

  private static PostgresBackend backend;

  @BeforeAll
  static void initBackend() {
    backend = PostgresIntegrationSupport.acquireBackend();
  }

  @Test
  void testPoolInitializeBorrowValidateQueryAndCloseLifecycle() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool pool = new AppDbPool(scope.appDbConfig());
      assertEquals(AppDbPool.LifecycleState.UNINITIALIZED, pool.getState());
      assertThrows(AppDbException.class, pool::getConnection);

      pool.initialize();
      assertEquals(AppDbPool.LifecycleState.INITIALIZED, pool.getState());
      assertTrue(pool.isInitialized());

      try (Connection conn = pool.getConnection();
          PreparedStatement stmt = conn.prepareStatement("SELECT 1");
          ResultSet rs = stmt.executeQuery()) {
        assertTrue(rs.next());
        assertEquals(1, rs.getInt(1));
        assertTrue(conn.getAutoCommit());
      }

      pool.close();
      assertTrue(pool.isClosed());
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
      AppDbException closedEx = assertThrows(AppDbException.class, pool::getConnection);
      PostgresIntegrationSupport.assertComponentExceptionSanitized(closedEx, backend);
    }
  }

  @Test
  void testStartupRetryExhaustionAgainstUnreachablePortIsSanitized() throws Exception {
    int unusedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      unusedPort = socket.getLocalPort();
    }

    String unreachableUrl = "jdbc:postgresql://127.0.0.1:" + unusedPort + "/hop_missing";
    AppDbConfig config =
        AppDbConfig.fromMap(
            Map.of(
                AppDbConfig.ENV_USER_STORE_MODE, "DATABASE",
                AppDbConfig.ENV_AUTH_DB_URL, unreachableUrl,
                AppDbConfig.ENV_AUTH_DB_USER, "secret_it_user",
                AppDbConfig.ENV_AUTH_DB_PASSWORD, "secret_it_pass",
                AppDbConfig.ENV_AUTH_DB_DRIVER, "org.postgresql.Driver",
                AppDbConfig.ENV_AUTH_DB_TYPE, "postgresql",
                AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "1"));

    AppDbPool pool = new AppDbPool(config);
    try {
      AppDbException ex = assertThrows(AppDbException.class, pool::initialize);
      assertEquals(AppDbPool.LifecycleState.FAILED, pool.getState());
      PostgresIntegrationSupport.assertComponentExceptionSanitized(
          ex, backend, unreachableUrl, "secret_it_user", "secret_it_pass");
    } finally {
      pool.close();
    }
  }

  @Test
  void testBorrowVersusConcurrentShutdownRace() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      for (int attempt = 0; attempt < 5; attempt++) {
        AppDbPool pool = scope.newInitializedPool(Map.of(AppDbConfig.ENV_POOL_MAX_ACTIVE, "4"));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch fire = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
          Future<Void> borrower =
              executor.submit(
                  () -> {
                    ready.countDown();
                    fire.await(5, TimeUnit.SECONDS);
                    try (Connection conn = pool.getConnection()) {
                      // Borrow succeeded strictly prior to close transition
                      assertFalse(conn.isClosed());
                    } catch (AppDbException expectedDuringRace) {
                      PostgresIntegrationSupport.assertComponentExceptionSanitized(
                          expectedDuringRace, backend);
                    }
                    return null;
                  });
          Future<Void> closer =
              executor.submit(
                  () -> {
                    ready.countDown();
                    fire.await(5, TimeUnit.SECONDS);
                    pool.close();
                    return null;
                  });
          assertTrue(ready.await(5, TimeUnit.SECONDS));
          fire.countDown();
          borrower.get(10, TimeUnit.SECONDS);
          closer.get(10, TimeUnit.SECONDS);
          assertTrue(pool.isClosed());
          assertThrows(AppDbException.class, pool::getConnection);
        } finally {
          executor.shutdownNow();
          executor.awaitTermination(5, TimeUnit.SECONDS);
        }
      }
    }
  }

  @Test
  void testDirtyAutoCommitFalseReturnRemainsProtectedByOwnershipGuardsWithoutImplicitCommit()
      throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool singleConnPool =
          scope.newInitializedPool(
              Map.of(
                  AppDbConfig.ENV_POOL_MAX_ACTIVE, "1",
                  AppDbConfig.ENV_POOL_INITIAL_SIZE, "1",
                  AppDbConfig.ENV_POOL_MIN_IDLE, "1"));

      new AppDbSchemaManager(singleConnPool).ensureSchemaInitialized();
      JdbcHopUserRepository repo = new JdbcHopUserRepository(singleConnPool);

      // Simulate an external caller returning the sole physical connection with autoCommit=false
      // and an uncommitted INSERT without committing, rolling back, or resetting autoCommit.
      Connection conn1 = singleConnPool.getConnection();
      conn1.setAutoCommit(false);
      try (PreparedStatement ps =
          conn1.prepareStatement(
              "INSERT INTO "
                  + scope.qualifiedUsersTable()
                  + " (username, password_hash, roles, enabled) VALUES (?, ?, ?, ?)")) {
        ps.setString(1, "uncommitted_ghost");
        ps.setString(2, "$pbkdf2$hash");
        ps.setString(3, "[\"user\"]");
        ps.setBoolean(4, true);
        ps.executeUpdate();
      }
      conn1.close(); // AppDbPool currently does not enable rollbackOnReturn or eviction

      // Borrow again on maxActive=1 and inspect actual Tomcat JDBC Pool state
      Connection conn2 = singleConnPool.getConnection();
      boolean returnedDirty = !conn2.getAutoCommit();
      conn2.close();

      assertTrue(
          returnedDirty,
          "Observed current AppDbPool Tomcat JDBC configuration retains autoCommit=false on returned connection");

      // Both JdbcHopUserRepository and AppDbSchemaManager MUST reject the dirty handle BEFORE any
      // SQL
      AppDbException repoEx =
          assertThrows(
              AppDbException.class,
              () ->
                  repo.saveUser(new HopUser("alice", "$pbkdf2$hash", java.util.List.of("admin"))));
      assertTrue(repoEx.getMessage().contains("externally managed transaction"));
      PostgresIntegrationSupport.assertThrowableGraphSanitized(repoEx, backend);

      AppDbSchemaManager schemaManager = new AppDbSchemaManager(singleConnPool);
      AppDbException schemaEx =
          assertThrows(AppDbException.class, schemaManager::ensureSchemaInitialized);
      assertTrue(schemaEx.getMessage().contains("externally managed transaction"));
      PostgresIntegrationSupport.assertComponentExceptionSanitized(schemaEx, backend);

      // Closing the pool terminates the physical backend session; independent session never saw
      // uncommitted row
      singleConnPool.close();
      try (AppDbPool verifyPool = scope.newInitializedPool()) {
        JdbcHopUserRepository cleanRepo = new JdbcHopUserRepository(verifyPool);
        assertTrue(cleanRepo.findByUsername("uncommitted_ghost").isEmpty());
        assertTrue(cleanRepo.isEmpty());
      }
    }
  }
}
