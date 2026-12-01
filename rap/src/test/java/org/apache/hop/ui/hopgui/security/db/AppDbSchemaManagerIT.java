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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.PostgresBackend;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.SchemaScope;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Real PostgreSQL integration tests for {@link AppDbSchemaManager}. */
class AppDbSchemaManagerIT {

  private static PostgresBackend backend;

  @BeforeAll
  static void initBackend() {
    backend = PostgresIntegrationSupport.acquireBackend();
  }

  @Test
  void testFreshInitializationCatalogMetadataAndIdempotency() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool pool = scope.newInitializedPool();
      AppDbSchemaManager manager = new AppDbSchemaManager(pool);

      assertEquals(1, manager.ensureSchemaInitialized());
      assertEquals(1, manager.ensureSchemaInitialized());

      try (Connection conn = scope.openSchemaConnection()) {
        // Verify version 1 record
        try (PreparedStatement ps =
                conn.prepareStatement(
                    "SELECT version, description, applied_at FROM "
                        + scope.qualifiedVersionTable());
            ResultSet rs = ps.executeQuery()) {
          assertTrue(rs.next());
          assertEquals(1, rs.getInt("version"));
          assertEquals(AppDbSchemaManager.V1_DESCRIPTION, rs.getString("description"));
          assertNotNull(rs.getTimestamp("applied_at"));
          assertFalse(rs.next());
        }

        // Verify real PostgreSQL catalog structures
        long versionOid = resolveOid(conn, scope.schemaName(), "hop_schema_version");
        long usersOid = resolveOid(conn, scope.schemaName(), "hop_users");

        Map<String, String> versionCols = loadColumnTypes(conn, versionOid);
        assertEquals("integer", versionCols.get("version"));
        assertEquals("character varying(255)", versionCols.get("description"));
        assertEquals("timestamp with time zone", versionCols.get("applied_at"));

        Map<String, String> userCols = loadColumnTypes(conn, usersOid);
        assertEquals("character varying(255)", userCols.get("username"));
        assertEquals("character varying(255)", userCols.get("password_hash"));
        assertEquals("text", userCols.get("roles"));
        assertEquals("boolean", userCols.get("enabled"));

        assertEquals("username", loadPrimaryKeyColumn(conn, usersOid));
        assertEquals("version", loadPrimaryKeyColumn(conn, versionOid));
        assertTrue(hasValidLowerUniqueIndex(conn, usersOid));
        assertEquals(3, loadValidatedCheckDefs(conn, usersOid).size());
        assertEquals(1, loadValidatedCheckDefs(conn, versionOid).size());
      }
    }
  }

  @Test
  void testRealPostgreSqlCheckAndFunctionalUniqueConstraintsEnforced() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbSchemaManager manager = new AppDbSchemaManager(scope.newInitializedPool());
      assertEquals(1, manager.ensureSchemaInitialized());

      try (Connection conn = scope.openSchemaConnection();
          Statement stmt = conn.createStatement()) {
        // Untrimmed / blank username -> CHECK violation 23514
        assertSqlState(
            "23514",
            () ->
                stmt.executeUpdate(
                    "INSERT INTO "
                        + scope.qualifiedUsersTable()
                        + " VALUES (' alice', 'h', '[]', true)"));
        assertSqlState(
            "23514",
            () ->
                stmt.executeUpdate(
                    "INSERT INTO "
                        + scope.qualifiedUsersTable()
                        + " VALUES ('', 'h', '[]', true)"));

        // Blank password_hash -> 23514
        assertSqlState(
            "23514",
            () ->
                stmt.executeUpdate(
                    "INSERT INTO "
                        + scope.qualifiedUsersTable()
                        + " VALUES ('alice', '   ', '[]', true)"));

        // Blank roles -> 23514
        assertSqlState(
            "23514",
            () ->
                stmt.executeUpdate(
                    "INSERT INTO "
                        + scope.qualifiedUsersTable()
                        + " VALUES ('alice', 'validhash', '   ', true)"));

        // Non-positive schema version -> 23514
        assertSqlState(
            "23514",
            () ->
                stmt.executeUpdate(
                    "INSERT INTO "
                        + scope.qualifiedVersionTable()
                        + " (version, description) VALUES (0, 'bad')"));

        // Functional unique index LOWER(username) -> 23505
        stmt.executeUpdate(
            "INSERT INTO "
                + scope.qualifiedUsersTable()
                + " VALUES ('Alice', 'validhash', '[\"admin\"]', true)");
        assertSqlState(
            "23505",
            () ->
                stmt.executeUpdate(
                    "INSERT INTO "
                        + scope.qualifiedUsersTable()
                        + " VALUES ('alice', 'validhash', '[\"admin\"]', true)"));
      }
    }
  }

  @Test
  void testManuallyCreatedValidSchemaAccepted() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      try (Connection conn = scope.openSchemaConnection();
          Statement stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE "
                + scope.qualifiedVersionTable()
                + " ("
                + "version INTEGER PRIMARY KEY, "
                + "description VARCHAR(255) NOT NULL, "
                + "applied_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                + "CHECK (version > 0))");
        stmt.execute(
            "CREATE TABLE "
                + scope.qualifiedUsersTable()
                + " ("
                + "username VARCHAR(255) PRIMARY KEY, "
                + "password_hash VARCHAR(255) NOT NULL, "
                + "roles TEXT NOT NULL, "
                + "enabled BOOLEAN NOT NULL DEFAULT TRUE, "
                + "CHECK (username = BTRIM(username) AND CHAR_LENGTH(username) > 0), "
                + "CHECK (CHAR_LENGTH(BTRIM(password_hash)) > 0), "
                + "CHECK (CHAR_LENGTH(BTRIM(roles)) > 0))");
        stmt.execute(
            "CREATE UNIQUE INDEX idx_manual_lower ON "
                + scope.qualifiedUsersTable()
                + " (LOWER(username))");
        stmt.execute(
            "INSERT INTO "
                + scope.qualifiedVersionTable()
                + " (version, description) VALUES (1, 'v1')");
      }

      AppDbSchemaManager manager = new AppDbSchemaManager(scope.newInitializedPool());
      assertEquals(1, manager.ensureSchemaInitialized());
    }
  }

  @Test
  void testDetectsCorruptedSchemasAndInvalidVersionHistories() throws Exception {
    // 1. Missing functional unique index
    assertRejectedAfterMutation(
        (conn, scope) ->
            conn.createStatement()
                .execute(
                    "DROP INDEX "
                        + "\""
                        + scope.schemaName()
                        + "\".\"idx_hop_users_username_lower\""));

    // 2. Partial index replacing required full unique index
    assertRejectedAfterMutation(
        (conn, scope) -> {
          Statement st = conn.createStatement();
          st.execute("DROP INDEX \"" + scope.schemaName() + "\".\"idx_hop_users_username_lower\"");
          st.execute(
              "CREATE UNIQUE INDEX idx_partial_lower ON "
                  + scope.qualifiedUsersTable()
                  + " (LOWER(username)) WHERE enabled");
        });

    // 3. Non-unique index replacing unique index
    assertRejectedAfterMutation(
        (conn, scope) -> {
          Statement st = conn.createStatement();
          st.execute("DROP INDEX \"" + scope.schemaName() + "\".\"idx_hop_users_username_lower\"");
          st.execute(
              "CREATE INDEX idx_nonunique_lower ON "
                  + scope.qualifiedUsersTable()
                  + " (LOWER(username))");
        });

    // 4. Missing or unvalidated CHECK constraint
    assertRejectedAfterMutation(
        (conn, scope) ->
            conn.createStatement()
                .execute(
                    "ALTER TABLE "
                        + scope.qualifiedUsersTable()
                        + " DROP CONSTRAINT chk_hop_users_roles_nonblank"));
    assertRejectedAfterMutation(
        (conn, scope) -> {
          Statement st = conn.createStatement();
          st.execute(
              "ALTER TABLE "
                  + scope.qualifiedUsersTable()
                  + " DROP CONSTRAINT chk_hop_users_roles_nonblank");
          st.execute(
              "ALTER TABLE "
                  + scope.qualifiedUsersTable()
                  + " ADD CONSTRAINT chk_roles_unvalidated CHECK (CHAR_LENGTH(BTRIM(roles)) > 0) NOT VALID");
        });

    // 5. Altered column type / nullability
    assertRejectedAfterMutation(
        (conn, scope) ->
            conn.createStatement()
                .execute(
                    "ALTER TABLE "
                        + scope.qualifiedUsersTable()
                        + " ALTER COLUMN password_hash DROP NOT NULL"));
    assertRejectedAfterMutation(
        (conn, scope) ->
            conn.createStatement()
                .execute(
                    "ALTER TABLE "
                        + scope.qualifiedUsersTable()
                        + " ALTER COLUMN password_hash TYPE TEXT"));

    // 6. Partial schema (missing hop_users)
    assertRejectedAfterMutation(
        (conn, scope) ->
            conn.createStatement().execute("DROP TABLE " + scope.qualifiedUsersTable()));

    // 7. Unsupported version 2
    assertRejectedAfterMutation(
        (conn, scope) ->
            conn.createStatement()
                .execute(
                    "INSERT INTO "
                        + scope.qualifiedVersionTable()
                        + " (version, description) VALUES (2, 'future')"));

    // 8. Non-contiguous version history (1, 3)
    assertRejectedAfterMutation(
        (conn, scope) ->
            conn.createStatement()
                .execute(
                    "INSERT INTO "
                        + scope.qualifiedVersionTable()
                        + " (version, description) VALUES (3, 'gap')"));

    // 9. Duplicate version row (drop PK on test table first so corrupt duplicate can be inserted)
    assertRejectedAfterMutation(
        (conn, scope) -> {
          Statement st = conn.createStatement();
          st.execute(
              "ALTER TABLE "
                  + scope.qualifiedVersionTable()
                  + " DROP CONSTRAINT hop_schema_version_pkey");
          st.execute(
              "INSERT INTO "
                  + scope.qualifiedVersionTable()
                  + " (version, description) VALUES (1, 'dup')");
        });

    // 10. Blank version description
    assertRejectedAfterMutation(
        (conn, scope) ->
            conn.createStatement()
                .execute(
                    "UPDATE "
                        + scope.qualifiedVersionTable()
                        + " SET description = '   ' WHERE version = 1"));

    // 11. Non-positive version (drop CHECK on test table first so version=0 can be inserted)
    assertRejectedAfterMutation(
        (conn, scope) -> {
          Statement st = conn.createStatement();
          st.execute(
              "ALTER TABLE "
                  + scope.qualifiedVersionTable()
                  + " DROP CONSTRAINT chk_hop_schema_version_positive");
          st.execute("UPDATE " + scope.qualifiedVersionTable() + " SET version = 0");
        });
  }

  @Test
  void testSchemaIsolationAndTemporarySchemaRejection() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      String otherSchema = scope.createAdditionalSchema();
      AppDbSchemaManager managerA = new AppDbSchemaManager(scope.newInitializedPool());
      assertEquals(1, managerA.ensureSchemaInitialized());

      // otherSchema remains completely untouched
      try (Connection conn = scope.openBaseConnection()) {
        assertEquals(0L, resolveOidOrZero(conn, otherSchema, "hop_users"));
        assertEquals(0L, resolveOidOrZero(conn, otherSchema, "hop_schema_version"));
      }

      // Initializing otherSchema initializes independently without modifying schemaA
      AppDbSchemaManager managerB =
          new AppDbSchemaManager(scope.newInitializedPoolForSchema(otherSchema, Map.of()));
      assertEquals(1, managerB.ensureSchemaInitialized());
      assertEquals(1, managerA.ensureSchemaInitialized());

      // Temporary schema search_path must be rejected cleanly
      AppDbPool tempPool =
          scope.newInitializedPoolForSchema(
              "pg_temp", Map.of(AppDbConfig.ENV_POOL_INITIAL_SIZE, "1"));
      AppDbSchemaManager tempManager = new AppDbSchemaManager(tempPool);
      AppDbException tempEx =
          assertThrows(AppDbException.class, tempManager::ensureSchemaInitialized);
      assertTrue(tempEx.getMessage().toLowerCase().contains("temporary"));
      PostgresIntegrationSupport.assertComponentExceptionSanitized(tempEx, backend);
    }
  }

  @Test
  void testConcurrentInitializationWithAdvisoryLockOnFreshSchema() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      int workers = 4;
      CountDownLatch startGate = new CountDownLatch(1);
      ExecutorService executor = Executors.newFixedThreadPool(workers);
      List<AppDbPool> pools = new ArrayList<>();
      try {
        for (int i = 0; i < workers; i++) {
          pools.add(scope.newInitializedPool(Map.of(AppDbConfig.ENV_POOL_MAX_ACTIVE, "2")));
        }

        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
          AppDbPool pool = pools.get(i);
          tasks.add(
              () -> {
                assertTrue(startGate.await(5, TimeUnit.SECONDS));
                return new AppDbSchemaManager(pool).ensureSchemaInitialized();
              });
        }

        List<Future<Integer>> futures = new ArrayList<>(workers);
        for (Callable<Integer> task : tasks) {
          futures.add(executor.submit(task));
        }
        startGate.countDown();

        for (Future<Integer> future : futures) {
          assertEquals(1, future.get(20, TimeUnit.SECONDS));
        }
      } finally {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  private interface SchemaMutator {
    void mutate(Connection conn, SchemaScope scope) throws SQLException;
  }

  private void assertRejectedAfterMutation(SchemaMutator mutator) throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool pool = scope.newInitializedPool();
      AppDbSchemaManager manager = new AppDbSchemaManager(pool);
      assertEquals(1, manager.ensureSchemaInitialized());

      try (Connection conn = scope.openSchemaConnection()) {
        mutator.mutate(conn, scope);
      }

      AppDbException ex = assertThrows(AppDbException.class, manager::ensureSchemaInitialized);
      PostgresIntegrationSupport.assertComponentExceptionSanitized(ex, backend);
    }
  }

  private static void assertSqlState(String expectedState, SqlAction action) {
    SQLException ex = assertThrows(SQLException.class, action::run);
    assertEquals(expectedState, ex.getSQLState());
  }

  private interface SqlAction {
    void run() throws SQLException;
  }

  private static long resolveOid(Connection conn, String schema, String table) throws SQLException {
    long oid = resolveOidOrZero(conn, schema, table);
    assertTrue(oid > 0L, "Expected table " + schema + "." + table + " to exist");
    return oid;
  }

  private static long resolveOidOrZero(Connection conn, String schema, String table)
      throws SQLException {
    String sql =
        "SELECT c.oid FROM pg_catalog.pg_class c "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
            + "WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN ('r', 'p')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, schema);
      ps.setString(2, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static Map<String, String> loadColumnTypes(Connection conn, long oid)
      throws SQLException {
    Map<String, String> map = new LinkedHashMap<>();
    String sql =
        "SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod) "
            + "FROM pg_catalog.pg_attribute a "
            + "WHERE a.attrelid = ? AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          map.put(rs.getString(1), rs.getString(2));
        }
      }
    }
    return map;
  }

  private static String loadPrimaryKeyColumn(Connection conn, long oid) throws SQLException {
    String sql =
        "SELECT a.attname FROM pg_catalog.pg_constraint c "
            + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY(c.conkey) "
            + "WHERE c.conrelid = ? AND c.contype = 'p'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        String col = rs.getString(1);
        assertFalse(rs.next());
        return col;
      }
    }
  }

  private static boolean hasValidLowerUniqueIndex(Connection conn, long oid) throws SQLException {
    String sql =
        "SELECT i.indisunique, i.indisvalid, i.indisready, (i.indpred IS NULL), "
            + "pg_catalog.pg_get_expr(i.indexprs, i.indrelid, true) "
            + "FROM pg_catalog.pg_index i WHERE i.indrelid = ? AND NOT i.indisprimary";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (rs.getBoolean(1)
              && rs.getBoolean(2)
              && rs.getBoolean(3)
              && rs.getBoolean(4)
              && AppDbSchemaManager.isLowerUsernameOnlyExpression(rs.getString(5))) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static List<String> loadValidatedCheckDefs(Connection conn, long oid)
      throws SQLException {
    List<String> defs = new ArrayList<>();
    String sql =
        "SELECT pg_catalog.pg_get_constraintdef(c.oid, true) "
            + "FROM pg_catalog.pg_constraint c "
            + "WHERE c.conrelid = ? AND c.contype = 'c' AND c.convalidated";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          defs.add(rs.getString(1));
        }
      }
    }
    return defs;
  }
}
