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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.hop.core.security.repository.AppDbException;
import org.junit.jupiter.api.Test;

class AppDbSchemaManagerTest {

  // =========================================================================
  // Constructor & Pool Lifecycle Ownership Guards
  // =========================================================================

  @Test
  void testConstructorRejectsNullArguments() {
    assertThrows(AppDbException.class, () -> new AppDbSchemaManager(null));
    AppDbPool mockPool = mock(AppDbPool.class);
    assertThrows(AppDbException.class, () -> new AppDbSchemaManager(mockPool, null));
  }

  @Test
  void testDoesNotInitializeOrCloseAppDbPool() {
    FakePostgresEnv env = new FakePostgresEnv("public");
    AppDbPool pool = mock(AppDbPool.class);
    when(pool.getConnection()).thenAnswer(inv -> env.openConnection());

    AppDbSchemaManager manager = new AppDbSchemaManager(pool);
    int version = manager.ensureSchemaInitialized();

    assertEquals(1, version);
    verify(pool, never()).initialize();
    verify(pool, never()).close();
  }

  // =========================================================================
  // PostgreSQL Product & Schema Resolution Enforcement
  // =========================================================================

  @Test
  void testNonPostgreSqlProductRejectedBeforeAdvisoryLock() {
    for (String product : new String[] {"H2", "MySQL", "Oracle", null, ""}) {
      FakePostgresEnv env = new FakePostgresEnv("public");
      env.productName = product;
      AppDbPool pool = mockPoolFor(env);
      AppDbSchemaManager manager = new AppDbSchemaManager(pool);

      AppDbException ex = assertThrows(AppDbException.class, manager::ensureSchemaInitialized);
      assertTrue(ex.getMessage().contains("PostgreSQL is required"));
      assertFalse(env.advisoryLocked);
      assertTrue(env.executedDdl.isEmpty());
      assertTrue(env.lastConnClosed);
    }
  }

  @Test
  void testRejectsNullBlankOrTempCurrentSchema() {
    for (String badSchema : new String[] {null, "", "   ", "pg_temp_1", "PG_TEMP_42"}) {
      FakePostgresEnv env = new FakePostgresEnv(badSchema);
      AppDbPool pool = mockPoolFor(env);
      AppDbSchemaManager manager = new AppDbSchemaManager(pool);

      assertThrows(AppDbException.class, manager::ensureSchemaInitialized);
      assertTrue(env.rolledBack);
      assertTrue(env.autoCommitRestored);
      assertTrue(env.lastConnClosed);
    }
  }

  @Test
  void testObjectsInOtherSchemaDoNotSatisfyTargetSchemaValidation() {
    FakePostgresEnv env = new FakePostgresEnv("app_auth");
    // Pre-populate tables ONLY inside a different schema ("public"), leaving "app_auth" empty
    env.installValidV1("public");

    AppDbPool pool = mockPoolFor(env);
    AppDbSchemaManager manager = new AppDbSchemaManager(pool);

    int version = manager.ensureSchemaInitialized();
    assertEquals(1, version);
    assertTrue(env.committed);
    assertEquals(3, env.executedDdl.size()); // Executed fresh DDL in targetSchema app_auth
    assertEquals("\"app_auth\"", env.pinnedSearchPath);
    assertTrue(env.tablesBySchemaAndName.containsKey("app_auth.hop_schema_version"));
    assertTrue(env.tablesBySchemaAndName.containsKey("app_auth.hop_users"));
  }

  @Test
  void testSearchPathIsolationPreventsSplitTablesAcrossSchemas() {
    FakePostgresEnv env = new FakePostgresEnv("app_auth");
    // Only hop_users exists in app_auth, while hop_schema_version exists in another schema
    env.installTable(
        "other_schema",
        "hop_schema_version",
        FakePostgresEnv.validVersionTable("other_schema", 10L));
    env.installTable("app_auth", "hop_users", FakePostgresEnv.validUsersTable("app_auth", 20L));

    AppDbPool pool = mockPoolFor(env);
    AppDbSchemaManager manager = new AppDbSchemaManager(pool);

    AppDbException ex = assertThrows(AppDbException.class, manager::ensureSchemaInitialized);
    assertTrue(ex.getMessage().contains("Partial or inconsistent"));
    assertTrue(env.rolledBack);
    assertFalse(env.committed);
    assertTrue(env.executedDdl.isEmpty());
  }

  // =========================================================================
  // Fresh Creation & Repeated Idempotent Execution
  // =========================================================================

  @Test
  void testFreshSchemaCreationAndSubsequentIdempotentRun() {
    FakePostgresEnv env = new FakePostgresEnv("app_security");
    AppDbPool pool = mockPoolFor(env);
    AppDbSchemaManager manager = new AppDbSchemaManager(pool);

    // 1. Fresh initialization
    int v1 = manager.ensureSchemaInitialized();
    assertEquals(1, v1);
    assertTrue(env.advisoryLocked);
    assertEquals("\"app_security\"", env.pinnedSearchPath);
    assertTrue(env.committed);
    assertFalse(env.rolledBack);
    assertTrue(env.autoCommitRestored);
    assertTrue(env.lastConnClosed);
    assertEquals(3, env.executedDdl.size());
    assertTrue(env.executedDdl.get(0).contains("CREATE TABLE hop_schema_version"));
    assertTrue(env.executedDdl.get(1).contains("CREATE TABLE hop_users"));
    assertTrue(env.executedDdl.get(2).contains("CREATE UNIQUE INDEX idx_hop_users_username_lower"));

    // 2. Repeated invocation is strictly idempotent (zero DDL executed)
    env.resetRunFlags();
    int v2 = manager.ensureSchemaInitialized();
    assertEquals(1, v2);
    assertTrue(env.advisoryLocked);
    assertTrue(env.executedDdl.isEmpty());
    assertTrue(env.committed);
    assertFalse(env.rolledBack);
    assertTrue(env.autoCommitRestored);
    assertTrue(env.lastConnClosed);
  }

  // =========================================================================
  // Deep Catalog Schema Validation Failures
  // =========================================================================

  @Test
  void testSchemaValidationFailsOnMissingOrExtraOrInvalidColumns() {
    // Missing column
    FakePostgresEnv env1 = new FakePostgresEnv("public");
    env1.installValidV1("public");
    env1.tablesBySchemaAndName.get("public.hop_users").columns.remove("enabled");
    assertValidationFailsAndRollsBack(env1, "hop_users");

    // Wrong column type
    FakePostgresEnv env2 = new FakePostgresEnv("public");
    env2.installValidV1("public");
    env2.tablesBySchemaAndName
        .get("public.hop_users")
        .columns
        .put("username", new ColumnInfo("username", "text", true));
    assertValidationFailsAndRollsBack(env2, "hop_users.username");

    // Nullable column
    FakePostgresEnv env3 = new FakePostgresEnv("public");
    env3.installValidV1("public");
    env3.tablesBySchemaAndName
        .get("public.hop_users")
        .columns
        .put("password_hash", new ColumnInfo("password_hash", "character varying(255)", false));
    assertValidationFailsAndRollsBack(env3, "hop_users.password_hash");

    // Wrong version column type
    FakePostgresEnv env4 = new FakePostgresEnv("public");
    env4.installValidV1("public");
    env4.tablesBySchemaAndName
        .get("public.hop_schema_version")
        .columns
        .put("applied_at", new ColumnInfo("applied_at", "timestamp without time zone", true));
    assertValidationFailsAndRollsBack(env4, "hop_schema_version.applied_at");
  }

  @Test
  void testSchemaValidationFailsOnMissingPrimaryKeysOrUnvalidatedCheckConstraints() {
    // Missing PK on hop_users
    FakePostgresEnv env1 = new FakePostgresEnv("public");
    env1.installValidV1("public");
    env1.tablesBySchemaAndName.get("public.hop_users").pkColumns = List.of();
    assertValidationFailsAndRollsBack(env1, "primary key validation failed");

    // Missing positive version check constraint or convalidated = false
    FakePostgresEnv env2 = new FakePostgresEnv("public");
    env2.installValidV1("public");
    env2.tablesBySchemaAndName.get("public.hop_schema_version").checkConstraints =
        List.of(new CheckInfo("chk_pos", "CHECK ((version > 0))", false));
    assertValidationFailsAndRollsBack(env2, "positive version constraint");

    // Unvalidated username CHECK constraint (convalidated = false)
    FakePostgresEnv env3 = new FakePostgresEnv("public");
    env3.installValidV1("public");
    FakeTable users3 = env3.tablesBySchemaAndName.get("public.hop_users");
    users3.checkConstraints.set(
        0,
        new CheckInfo(
            "chk_u",
            "CHECK (((username)::text = btrim((username)::text)) AND (char_length((username)::text) > 0))",
            false));
    assertValidationFailsAndRollsBack(env3, "validated CHECK constraints");

    // Missing roles CHECK constraint
    FakePostgresEnv env4 = new FakePostgresEnv("public");
    env4.installValidV1("public");
    FakeTable users4 = env4.tablesBySchemaAndName.get("public.hop_users");
    users4.checkConstraints.remove(2);
    assertValidationFailsAndRollsBack(env4, "validated CHECK constraints");
  }

  @Test
  void testSchemaValidationRejectsNegatedOrWeakenedCheckConstraints() {
    // 1. Negated version > 0
    FakePostgresEnv envNegVersion = new FakePostgresEnv("public");
    envNegVersion.installValidV1("public");
    envNegVersion.tablesBySchemaAndName.get("public.hop_schema_version").checkConstraints =
        List.of(new CheckInfo("chk_pos", "CHECK (NOT (version > 0))", true));
    assertValidationFailsAndRollsBack(envNegVersion, "positive version constraint");

    // 2. Weakened OR on version > 0
    FakePostgresEnv envOrVersion = new FakePostgresEnv("public");
    envOrVersion.installValidV1("public");
    envOrVersion.tablesBySchemaAndName.get("public.hop_schema_version").checkConstraints =
        List.of(new CheckInfo("chk_pos", "CHECK ((version > 0) OR (version = -1))", true));
    assertValidationFailsAndRollsBack(envOrVersion, "positive version constraint");

    // 3. Negated username CHECK containing expected substring
    FakePostgresEnv envNegUser = new FakePostgresEnv("public");
    envNegUser.installValidV1("public");
    envNegUser
        .tablesBySchemaAndName
        .get("public.hop_users")
        .checkConstraints
        .set(
            0,
            new CheckInfo(
                "chk_u",
                "CHECK (NOT (((username)::text = btrim((username)::text)) AND (char_length((username)::text) > 0)))",
                true));
    assertValidationFailsAndRollsBack(envNegUser, "validated CHECK constraints");

    // 4. Weakened OR on username CHECK containing expected expression as substring
    FakePostgresEnv envOrUser = new FakePostgresEnv("public");
    envOrUser.installValidV1("public");
    envOrUser
        .tablesBySchemaAndName
        .get("public.hop_users")
        .checkConstraints
        .set(
            0,
            new CheckInfo(
                "chk_u",
                "CHECK ((((username)::text = btrim((username)::text)) AND (char_length((username)::text) > 0)) OR ((username)::text = ' '::text))",
                true));
    assertValidationFailsAndRollsBack(envOrUser, "validated CHECK constraints");

    // 5. Negated password_hash CHECK
    FakePostgresEnv envNegPass = new FakePostgresEnv("public");
    envNegPass.installValidV1("public");
    envNegPass
        .tablesBySchemaAndName
        .get("public.hop_users")
        .checkConstraints
        .set(
            1,
            new CheckInfo(
                "chk_p", "CHECK (NOT (char_length(btrim((password_hash)::text)) > 0))", true));
    assertValidationFailsAndRollsBack(envNegPass, "validated CHECK constraints");

    // 6. Weakened OR on roles CHECK
    FakePostgresEnv envOrRoles = new FakePostgresEnv("public");
    envOrRoles.installValidV1("public");
    envOrRoles
        .tablesBySchemaAndName
        .get("public.hop_users")
        .checkConstraints
        .set(
            2,
            new CheckInfo(
                "chk_r",
                "CHECK ((char_length(btrim((roles)::text)) > 0) OR (roles IS NOT NULL))",
                true));
    assertValidationFailsAndRollsBack(envOrRoles, "validated CHECK constraints");
  }

  @Test
  void testSchemaValidationAcceptsEquivalentPostgreSqlCheckPredicates() {
    FakePostgresEnv env = new FakePostgresEnv("public");
    env.installValidV1("public");
    env.tablesBySchemaAndName.get("public.hop_schema_version").checkConstraints =
        List.of(new CheckInfo("chk_pos", "CHECK (0 < version)", true));
    env.tablesBySchemaAndName.get("public.hop_users").checkConstraints =
        List.of(
            new CheckInfo(
                "chk_u",
                "CHECK ((0 < length((username)::character varying)) AND (btrim((username)::varchar) = (username)::text))",
                true),
            new CheckInfo("chk_p", "CHECK (0 < length(btrim((password_hash)::text)))", true),
            new CheckInfo("chk_r", "CHECK (char_length(btrim(roles)) > 0)", true));

    AppDbSchemaManager manager = new AppDbSchemaManager(mockPoolFor(env));
    int version = manager.ensureSchemaInitialized();
    assertEquals(1, version);
    assertTrue(env.committed);
    assertFalse(env.rolledBack);
  }

  @Test
  void testSchemaValidationFailsOnInvalidLowerUsernameUniqueIndexVariants() {
    // Missing index entirely
    FakePostgresEnv envMissing = new FakePostgresEnv("public");
    envMissing.installValidV1("public");
    envMissing.tablesBySchemaAndName.get("public.hop_users").indexes.clear();
    assertValidationFailsAndRollsBack(envMissing, "unique index on LOWER(username)");

    // Non-unique index
    FakePostgresEnv envNonUnique = new FakePostgresEnv("public");
    envNonUnique.installValidV1("public");
    envNonUnique.tablesBySchemaAndName.get("public.hop_users").indexes =
        List.of(new IndexInfo(false, true, true, true, 1, 1, "lower((username)::text)"));
    assertValidationFailsAndRollsBack(envNonUnique, "unique index on LOWER(username)");

    // Invalid (indisvalid = false)
    FakePostgresEnv envInvalid = new FakePostgresEnv("public");
    envInvalid.installValidV1("public");
    envInvalid.tablesBySchemaAndName.get("public.hop_users").indexes =
        List.of(new IndexInfo(true, false, true, true, 1, 1, "lower((username)::text)"));
    assertValidationFailsAndRollsBack(envInvalid, "unique index on LOWER(username)");

    // Not ready (indisready = false)
    FakePostgresEnv envNotReady = new FakePostgresEnv("public");
    envNotReady.installValidV1("public");
    envNotReady.tablesBySchemaAndName.get("public.hop_users").indexes =
        List.of(new IndexInfo(true, true, false, true, 1, 1, "lower((username)::text)"));
    assertValidationFailsAndRollsBack(envNotReady, "unique index on LOWER(username)");

    // Partial index (isNonPartial = false)
    FakePostgresEnv envPartial = new FakePostgresEnv("public");
    envPartial.installValidV1("public");
    envPartial.tablesBySchemaAndName.get("public.hop_users").indexes =
        List.of(new IndexInfo(true, true, true, false, 1, 1, "lower((username)::text)"));
    assertValidationFailsAndRollsBack(envPartial, "unique index on LOWER(username)");

    // Multi-column index (indnatts = 2, indnkeyatts = 2)
    FakePostgresEnv envComposite = new FakePostgresEnv("public");
    envComposite.installValidV1("public");
    envComposite.tablesBySchemaAndName.get("public.hop_users").indexes =
        List.of(new IndexInfo(true, true, true, true, 2, 2, "lower((username)::text)"));
    assertValidationFailsAndRollsBack(envComposite, "unique index on LOWER(username)");

    // Wrong column expression (LOWER(email) instead of LOWER(username))
    FakePostgresEnv envWrongCol = new FakePostgresEnv("public");
    envWrongCol.installValidV1("public");
    envWrongCol.tablesBySchemaAndName.get("public.hop_users").indexes =
        List.of(new IndexInfo(true, true, true, true, 1, 1, "lower((email)::text)"));
    assertValidationFailsAndRollsBack(envWrongCol, "unique index on LOWER(username)");

    // Case-sensitive plain column index (expression is null/empty)
    FakePostgresEnv envPlain = new FakePostgresEnv("public");
    envPlain.installValidV1("public");
    envPlain.tablesBySchemaAndName.get("public.hop_users").indexes =
        List.of(new IndexInfo(true, true, true, true, 1, 1, null));
    assertValidationFailsAndRollsBack(envPlain, "unique index on LOWER(username)");
  }

  // =========================================================================
  // Migration Version History Integrity
  // =========================================================================

  @Test
  void testVersionHistoryIntegrityFailures() {
    // 1. Empty history
    FakePostgresEnv envEmpty = new FakePostgresEnv("public");
    envEmpty.installValidV1("public");
    envEmpty.setVersionRows("public", List.of());
    assertValidationFailsAndRollsBack(envEmpty, "Missing schema migration history");

    // 2. NULL version
    FakePostgresEnv envNull = new FakePostgresEnv("public");
    envNull.installValidV1("public");
    envNull.setVersionRows("public", List.of(new VersionRow(null, "bad")));
    assertValidationFailsAndRollsBack(envNull, "Invalid NULL version record");

    // 3. Negative version
    FakePostgresEnv envNeg = new FakePostgresEnv("public");
    envNeg.installValidV1("public");
    envNeg.setVersionRows("public", List.of(new VersionRow(-1, "neg")));
    assertValidationFailsAndRollsBack(envNeg, "non-positive schema version");

    // 4. Blank description
    FakePostgresEnv envBlankDesc = new FakePostgresEnv("public");
    envBlankDesc.installValidV1("public");
    envBlankDesc.setVersionRows("public", List.of(new VersionRow(1, "   ")));
    assertValidationFailsAndRollsBack(envBlankDesc, "blank description");

    // 5. Duplicate versions
    FakePostgresEnv envDup = new FakePostgresEnv("public");
    envDup.installValidV1("public");
    envDup.setVersionRows("public", List.of(new VersionRow(1, "v1"), new VersionRow(1, "v1 dup")));
    assertValidationFailsAndRollsBack(envDup, "Duplicate schema version");

    // 6. Non-contiguous starting at 2
    FakePostgresEnv envStart2 = new FakePostgresEnv("public");
    envStart2.installValidV1("public");
    envStart2.setVersionRows("public", List.of(new VersionRow(2, "skipped 1")));
    assertValidationFailsAndRollsBack(envStart2, "Non-contiguous schema migration history");

    // 7. Gap [1, 3]
    FakePostgresEnv envGap = new FakePostgresEnv("public");
    envGap.installValidV1("public");
    envGap.setVersionRows("public", List.of(new VersionRow(1, "v1"), new VersionRow(3, "v3")));
    assertValidationFailsAndRollsBack(envGap, "Non-contiguous schema migration history");

    // 8. Unsupported newer version [1, 2]
    FakePostgresEnv envNewer = new FakePostgresEnv("public");
    envNewer.installValidV1("public");
    envNewer.setVersionRows("public", List.of(new VersionRow(1, "v1"), new VersionRow(2, "v2")));
    assertValidationFailsAndRollsBack(envNewer, "Unsupported database schema version 2");
  }

  // =========================================================================
  // SQL Resource Scanner & Execution Safety
  // =========================================================================

  @Test
  void testSqlStatementScannerParsesRealScriptAndHandlesEdgeCases() {
    String script =
        "-- Header comment; ignored\n"
            + "/* Block comment with ; semicolon */\n"
            + "INSERT INTO test VALUES ('semi;colon', 'it''s;still--literal');\n"
            + "CREATE TABLE \"weird\"\"name\" (id INT);   \n"
            + "-- Trailing comment only\n";

    List<String> stmts = AppDbSchemaManager.parseSqlStatements(script);
    assertEquals(2, stmts.size());
    assertEquals("INSERT INTO test VALUES ('semi;colon', 'it''s;still--literal')", stmts.get(0));
    assertEquals("CREATE TABLE \"weird\"\"name\" (id INT)", stmts.get(1));

    // Reject dangerous / unsupported constructs cleanly
    assertThrows(AppDbException.class, () -> AppDbSchemaManager.parseSqlStatements(null));
    assertThrows(
        AppDbException.class, () -> AppDbSchemaManager.parseSqlStatements("SELECT 'unclosed;"));
    assertThrows(
        AppDbException.class,
        () -> AppDbSchemaManager.parseSqlStatements("CREATE TABLE \"unclosed"));
    assertThrows(
        AppDbException.class,
        () -> AppDbSchemaManager.parseSqlStatements("/* unclosed block comment"));
    assertThrows(
        AppDbException.class,
        () -> AppDbSchemaManager.parseSqlStatements("/* nested /* block */ */ SELECT 1;"));
    assertThrows(
        AppDbException.class,
        () -> AppDbSchemaManager.parseSqlStatements("DO $$ BEGIN NULL; END $$;"));
  }

  @Test
  void testSqlStatementScannerRejectsAllDollarQuoteFormsAndPreservesOrdinaryDollarSigns() {
    // Reject untagged $$ ... $$
    AppDbException untagged =
        assertThrows(
            AppDbException.class,
            () -> AppDbSchemaManager.parseSqlStatements("SELECT $$semi;colon$$; SELECT 1;"));
    assertTrue(untagged.getMessage().contains("dollar-quoted"));

    // Reject tagged $body$ ... $body$
    AppDbException bodyTag =
        assertThrows(
            AppDbException.class,
            () ->
                AppDbSchemaManager.parseSqlStatements(
                    "DO $body$ BEGIN RAISE NOTICE 'x;y'; END $body$;"));
    assertTrue(bodyTag.getMessage().contains("dollar-quoted"));

    // Reject tag with underscore and digits $fn_1$ ... $fn_1$ and $_$
    AppDbException fnTag =
        assertThrows(
            AppDbException.class,
            () ->
                AppDbSchemaManager.parseSqlStatements(
                    "CREATE FUNCTION f() RETURNS void AS $fn_1$ BEGIN NULL; END; $fn_1$ LANGUAGE plpgsql;"));
    assertTrue(fnTag.getMessage().contains("dollar-quoted"));

    assertThrows(
        AppDbException.class,
        () -> AppDbSchemaManager.parseSqlStatements("SELECT $_$hello;world$_$;"));

    // Ordinary $ uses (positional params, identifier suffix/infix, dollar inside single quotes)
    // remain allowed
    List<String> validStatements =
        AppDbSchemaManager.parseSqlStatements(
            "SELECT $1 + $2; SELECT col$1 FROM tbl; SELECT a$b FROM tbl; SELECT '$body$;$$fn_1$$' FROM tbl;");
    assertEquals(4, validStatements.size());
    assertEquals("SELECT $1 + $2", validStatements.get(0));
    assertEquals("SELECT col$1 FROM tbl", validStatements.get(1));
    assertEquals("SELECT a$b FROM tbl", validStatements.get(2));
    assertEquals("SELECT '$body$;$$fn_1$$' FROM tbl", validStatements.get(3));
  }

  @Test
  void testMissingOrUnreadableSqlResourceFailsAndRollsBackCleanly() {
    FakePostgresEnv envMissing = new FakePostgresEnv("public");
    AppDbSchemaManager mgrMissing = new AppDbSchemaManager(mockPoolFor(envMissing), () -> null);
    AppDbException exMissing =
        assertThrows(AppDbException.class, mgrMissing::ensureSchemaInitialized);
    assertTrue(exMissing.getMessage().contains("not found"));
    assertTrue(envMissing.rolledBack);
    assertTrue(envMissing.autoCommitRestored);
    assertTrue(envMissing.lastConnClosed);

    FakePostgresEnv envIoFail = new FakePostgresEnv("public");
    InputStream failingStream =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("disk read secret failure");
          }
        };
    AppDbSchemaManager mgrIo = new AppDbSchemaManager(mockPoolFor(envIoFail), () -> failingStream);
    AppDbException exIo = assertThrows(AppDbException.class, mgrIo::ensureSchemaInitialized);
    assertFalse(exIo.getMessage().contains("secret failure"));
    assertNull(exIo.getCause());
    assertTrue(envIoFail.rolledBack);
    assertTrue(envIoFail.lastConnClosed);

    // Empty script rejection
    FakePostgresEnv envEmpty = new FakePostgresEnv("public");
    AppDbSchemaManager mgrEmpty =
        new AppDbSchemaManager(
            mockPoolFor(envEmpty),
            () -> new ByteArrayInputStream("-- only comments\n".getBytes(StandardCharsets.UTF_8)));
    assertThrows(AppDbException.class, mgrEmpty::ensureSchemaInitialized);
    assertTrue(envEmpty.rolledBack);
    assertTrue(envEmpty.lastConnClosed);
  }

  // =========================================================================
  // Transaction Failures, Commit Failures, Rollback Cleanup & Sanitization
  // =========================================================================

  @Test
  void testDdlFailureBeforeCommitRollsBackAndSanitizesNestedSqlExceptions() {
    FakePostgresEnv env = new FakePostgresEnv("public");
    SQLException nextEx =
        new SQLException("next secret user=dbAdmin password=nextPass", "42501", 102);
    SQLException rootEx =
        new SQLException(
            "DDL failed for jdbc:postgresql://dbAdmin:topSecret@dbhost:5432/hop SQL: CREATE TABLE ...",
            "42P01",
            404);
    rootEx.setNextException(nextEx);
    env.ddlException = rootEx;

    // Also cause rollback(), setAutoCommit(), and close() to throw sensitive SQLExceptions
    env.rollbackException = new SQLException("rollback failed secret=rollbackSecret", "08006", 701);
    env.restoreAutoCommitException =
        new SQLException("autoCommit failed secret=acSecret", "08006", 702);
    env.closeException = new SQLException("close failed secret=closeSecret", "08006", 703);

    Logger schemaLogger = Logger.getLogger(AppDbSchemaManager.class.getName());
    List<LogRecord> logs = Collections.synchronizedList(new ArrayList<>());
    Handler logCapture =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            logs.add(record);
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    schemaLogger.addHandler(logCapture);

    try {
      AppDbSchemaManager manager = new AppDbSchemaManager(mockPoolFor(env));
      AppDbException thrown = assertThrows(AppDbException.class, manager::ensureSchemaInitialized);

      assertTrue(env.rolledBack);
      assertFalse(env.committed);
      assertTrue(env.autoCommitRestored);
      assertTrue(env.lastConnClosed);

      // Valid SQLState and ErrorCode preserved on synthetic SQLException cause
      assertTrue(thrown.getMessage().contains("SQLState=42P01"));
      assertTrue(thrown.getMessage().contains("ErrorCode=404"));
      assertNotNull(thrown.getCause());
      assertEquals(SQLException.class, thrown.getCause().getClass());
      assertEquals("42P01", ((SQLException) thrown.getCause()).getSQLState());
      assertEquals(404, ((SQLException) thrown.getCause()).getErrorCode());

      // Cycle-safe graph inspection: no leaked credentials, raw messages, or suppressed
      // SQLExceptions
      assertExceptionGraphSanitized(
          thrown,
          "dbAdmin",
          "topSecret",
          "dbhost:5432",
          "nextPass",
          "rollbackSecret",
          "acSecret",
          "closeSecret");

      assertFalse(logs.isEmpty());
      for (LogRecord rec : logs) {
        assertNull(rec.getThrown());
        assertNotContainsForbiddenTokens(
            rec.getMessage(),
            "dbAdmin",
            "topSecret",
            "dbhost:5432",
            "nextPass",
            "rollbackSecret",
            "acSecret",
            "closeSecret");
      }
    } finally {
      schemaLogger.removeHandler(logCapture);
    }
  }

  @Test
  void testCommitFailureAttemptsRollbackRestoresAutoCommitAndSanitizes() {
    FakePostgresEnv env = new FakePostgresEnv("public");
    env.commitException =
        new SQLException("Commit failure at host=dbhost password=commitSecret", "bad-state!", 9009);

    AppDbSchemaManager manager = new AppDbSchemaManager(mockPoolFor(env));
    AppDbException ex = assertThrows(AppDbException.class, manager::ensureSchemaInitialized);

    assertTrue(env.rolledBack);
    assertFalse(env.committed);
    assertTrue(env.autoCommitRestored);
    assertTrue(env.lastConnClosed);
    assertTrue(ex.getMessage().contains("SQLState=UNKNOWN"));
    assertTrue(ex.getMessage().contains("ErrorCode=9009"));
    assertExceptionGraphSanitized(ex, "dbhost", "commitSecret", "bad-state!");
  }

  @Test
  void testUnexpectedRuntimeExceptionRollsBackAndSanitizes() {
    FakePostgresEnv env = new FakePostgresEnv("public");
    env.runtimeFailureOnCommit = new IllegalStateException("internal secretToken=xyz");

    AppDbSchemaManager manager = new AppDbSchemaManager(mockPoolFor(env));
    AppDbException ex = assertThrows(AppDbException.class, manager::ensureSchemaInitialized);

    assertTrue(env.rolledBack);
    assertFalse(env.committed);
    assertTrue(env.autoCommitRestored);
    assertTrue(env.lastConnClosed);
    assertNull(ex.getCause());
    assertEquals(0, ex.getSuppressed().length);
    assertFalse(ex.getMessage().contains("secretToken"));
  }

  @Test
  void testCommitSucceedsThenRestoreAutoCommitFailsDoesNotRollbackAndReValidates() {
    FakePostgresEnv env = new FakePostgresEnv("public");
    env.restoreAutoCommitException =
        new SQLException("autoCommit restore failure password=acSecret host=dbhost", "08006", 704);

    Logger schemaLogger = Logger.getLogger(AppDbSchemaManager.class.getName());
    List<LogRecord> logs = Collections.synchronizedList(new ArrayList<>());
    Handler capture =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            logs.add(record);
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    schemaLogger.addHandler(capture);

    try {
      AppDbSchemaManager manager = new AppDbSchemaManager(mockPoolFor(env));
      int v1 = manager.ensureSchemaInitialized();

      assertEquals(1, v1);
      assertTrue(env.committed);
      assertFalse(env.rolledBack); // Never rolls back after successful commit
      assertTrue(env.autoCommitRestored);
      assertTrue(env.lastConnClosed);
      assertEquals(3, env.executedDdl.size());

      for (LogRecord rec : logs) {
        assertNull(rec.getThrown());
        assertNotContainsForbiddenTokens(rec.getMessage(), "acSecret", "dbhost");
      }

      // Subsequent invocation validates committed schema cleanly without re-running DDL
      env.restoreAutoCommitException = null;
      env.resetRunFlags();
      int v2 = manager.ensureSchemaInitialized();
      assertEquals(1, v2);
      assertTrue(env.committed);
      assertFalse(env.rolledBack);
      assertTrue(env.executedDdl.isEmpty());
    } finally {
      schemaLogger.removeHandler(capture);
    }
  }

  @Test
  void testCommitSucceedsThenConnectionCloseFailsDoesNotRollbackAndReValidates() {
    FakePostgresEnv env = new FakePostgresEnv("public");
    env.closeException =
        new SQLException("connection close failure password=closeSecret host=dbhost", "08006", 705);

    Logger schemaLogger = Logger.getLogger(AppDbSchemaManager.class.getName());
    List<LogRecord> logs = Collections.synchronizedList(new ArrayList<>());
    Handler capture =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            logs.add(record);
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    schemaLogger.addHandler(capture);

    try {
      AppDbSchemaManager manager = new AppDbSchemaManager(mockPoolFor(env));
      int v1 = manager.ensureSchemaInitialized();

      assertEquals(1, v1);
      assertTrue(env.committed);
      assertFalse(env.rolledBack); // Never rolls back after successful commit
      assertTrue(env.autoCommitRestored);
      assertTrue(env.lastConnClosed);
      assertEquals(3, env.executedDdl.size());

      for (LogRecord rec : logs) {
        assertNull(rec.getThrown());
        assertNotContainsForbiddenTokens(rec.getMessage(), "closeSecret", "dbhost");
      }

      // Subsequent invocation validates committed schema cleanly without re-running DDL
      env.closeException = null;
      env.resetRunFlags();
      int v2 = manager.ensureSchemaInitialized();
      assertEquals(1, v2);
      assertTrue(env.committed);
      assertFalse(env.rolledBack);
      assertTrue(env.executedDdl.isEmpty());
    } finally {
      schemaLogger.removeHandler(capture);
    }
  }

  @Test
  void testRejectsExternallyManagedTransactionWhenInitialAutoCommitFalse() {
    FakePostgresEnv env = new FakePostgresEnv("public");
    env.autoCommit = false;
    // Ensure a cleanup failure on close() does not expose sensitive SQL details either
    env.closeException =
        new SQLException("close failed for password=secretClose user=dbAdmin", "08006", 706);

    AppDbSchemaManager manager = new AppDbSchemaManager(mockPoolFor(env));
    AppDbException ex = assertThrows(AppDbException.class, manager::ensureSchemaInitialized);

    assertTrue(ex.getMessage().contains("externally managed transaction"));
    assertFalse(env.anySqlExecuted);
    assertFalse(env.advisoryLocked);
    assertFalse(env.committed);
    assertFalse(env.rolledBack);
    assertEquals(0, env.setAutoCommitCallCount);
    assertFalse(env.autoCommitRestored);
    assertTrue(env.lastConnClosed);
    assertNull(ex.getCause());
    assertEquals(0, ex.getSuppressed().length);
    assertExceptionGraphSanitized(ex, "secretClose", "dbAdmin");
  }

  // =========================================================================
  // Helpers & Assertions
  // =========================================================================

  private static AppDbPool mockPoolFor(FakePostgresEnv env) {
    AppDbPool pool = mock(AppDbPool.class);
    when(pool.getConnection()).thenAnswer(inv -> env.openConnection());
    return pool;
  }

  private static void assertValidationFailsAndRollsBack(
      FakePostgresEnv env, String expectedMessageFragment) {
    AppDbSchemaManager manager = new AppDbSchemaManager(mockPoolFor(env));
    AppDbException ex = assertThrows(AppDbException.class, manager::ensureSchemaInitialized);
    assertTrue(
        ex.getMessage().contains(expectedMessageFragment),
        "Expected fragment '" + expectedMessageFragment + "' in: " + ex.getMessage());
    assertTrue(env.rolledBack);
    assertFalse(env.committed);
    assertTrue(env.autoCommitRestored);
    assertTrue(env.lastConnClosed);
  }

  private static void assertExceptionGraphSanitized(Throwable root, String... forbiddenTokens) {
    assertExceptionGraphSanitized(
        root, Collections.newSetFromMap(new IdentityHashMap<>()), forbiddenTokens);
  }

  private static void assertExceptionGraphSanitized(
      Throwable current, Set<Throwable> visited, String... forbiddenTokens) {
    if (current == null || !visited.add(current)) {
      return;
    }
    assertNotContainsForbiddenTokens(current.getMessage(), forbiddenTokens);
    if (current instanceof SQLException sqlEx) {
      String state = sqlEx.getSQLState();
      assertTrue(
          "UNKNOWN".equals(state) || (state != null && state.matches("[0-9A-Z]{5}")),
          "Unsanitized SQLState in synthetic cause: " + state);
      assertExceptionGraphSanitized(sqlEx.getNextException(), visited, forbiddenTokens);
    }
    assertExceptionGraphSanitized(current.getCause(), visited, forbiddenTokens);
    for (Throwable suppressed : current.getSuppressed()) {
      assertExceptionGraphSanitized(suppressed, visited, forbiddenTokens);
    }
  }

  private static void assertNotContainsForbiddenTokens(String text, String... forbiddenTokens) {
    if (text == null) {
      return;
    }
    for (String token : forbiddenTokens) {
      assertFalse(text.contains(token), "Exposed forbidden token '" + token + "' in: " + text);
    }
  }

  // =========================================================================
  // In-Memory PostgreSQL Catalog & Transaction Test Harness
  // =========================================================================

  private record ColumnInfo(String name, String type, boolean notNull) {}

  private record CheckInfo(String name, String def, boolean validated) {}

  private record IndexInfo(
      boolean unique,
      boolean valid,
      boolean ready,
      boolean nonPartial,
      int indnatts,
      int indnkeyatts,
      String exprs) {}

  private record VersionRow(Integer version, String description) {}

  private static class FakeTable {
    final long oid;
    final String schema;
    final String name;
    final Map<String, ColumnInfo> columns = new LinkedHashMap<>();
    List<String> pkColumns = new ArrayList<>();
    List<CheckInfo> checkConstraints = new ArrayList<>();
    List<IndexInfo> indexes = new ArrayList<>();
    List<VersionRow> versionRows = new ArrayList<>();

    FakeTable(long oid, String schema, String name) {
      this.oid = oid;
      this.schema = schema;
      this.name = name;
    }
  }

  private static class FakePostgresEnv {
    String productName = "PostgreSQL";
    String currentSchema;
    String pinnedSearchPath;
    boolean advisoryLocked;
    boolean anySqlExecuted;
    boolean autoCommit = true;
    int setAutoCommitCallCount;
    boolean autoCommitRestored;
    boolean committed;
    boolean rolledBack;
    boolean lastConnClosed;

    SQLException ddlException;
    SQLException commitException;
    SQLException rollbackException;
    SQLException restoreAutoCommitException;
    SQLException closeException;
    RuntimeException runtimeFailureOnCommit;

    final List<String> executedDdl = new ArrayList<>();
    final Map<String, FakeTable> tablesBySchemaAndName = new LinkedHashMap<>();
    final Map<Long, FakeTable> tablesByOid = new LinkedHashMap<>();
    final AtomicInteger nextOid = new AtomicInteger(100);

    FakePostgresEnv(String currentSchema) {
      this.currentSchema = currentSchema;
    }

    void resetRunFlags() {
      advisoryLocked = false;
      anySqlExecuted = false;
      committed = false;
      rolledBack = false;
      setAutoCommitCallCount = 0;
      autoCommitRestored = false;
      lastConnClosed = false;
      executedDdl.clear();
    }

    void installValidV1(String schema) {
      FakeTable verTable = validVersionTable(schema, nextOid.incrementAndGet());
      verTable.versionRows =
          new ArrayList<>(List.of(new VersionRow(1, AppDbSchemaManager.V1_DESCRIPTION)));
      installTable(schema, "hop_schema_version", verTable);
      installTable(schema, "hop_users", validUsersTable(schema, nextOid.incrementAndGet()));
    }

    void setVersionRows(String schema, List<VersionRow> rows) {
      FakeTable verTable = tablesBySchemaAndName.get(schema + ".hop_schema_version");
      if (verTable != null) {
        verTable.versionRows = new ArrayList<>(rows);
      }
    }

    void installTable(String schema, String name, FakeTable table) {
      tablesBySchemaAndName.put(schema + "." + name, table);
      tablesByOid.put(table.oid, table);
    }

    static FakeTable validVersionTable(String schema, long oid) {
      FakeTable t = new FakeTable(oid, schema, "hop_schema_version");
      t.columns.put("version", new ColumnInfo("version", "integer", true));
      t.columns.put("description", new ColumnInfo("description", "character varying(255)", true));
      t.columns.put("applied_at", new ColumnInfo("applied_at", "timestamp with time zone", true));
      t.pkColumns = new ArrayList<>(List.of("version"));
      t.checkConstraints =
          new ArrayList<>(
              List.of(
                  new CheckInfo("chk_hop_schema_version_positive", "CHECK ((version > 0))", true)));
      return t;
    }

    static FakeTable validUsersTable(String schema, long oid) {
      FakeTable t = new FakeTable(oid, schema, "hop_users");
      t.columns.put("username", new ColumnInfo("username", "character varying(255)", true));
      t.columns.put(
          "password_hash", new ColumnInfo("password_hash", "character varying(255)", true));
      t.columns.put("roles", new ColumnInfo("roles", "text", true));
      t.columns.put("enabled", new ColumnInfo("enabled", "boolean", true));
      t.pkColumns = new ArrayList<>(List.of("username"));
      t.checkConstraints =
          new ArrayList<>(
              List.of(
                  new CheckInfo(
                      "chk_hop_users_username_trimmed_nonblank",
                      "CHECK (((username)::text = btrim((username)::text)) AND (char_length((username)::text) > 0))",
                      true),
                  new CheckInfo(
                      "chk_hop_users_password_hash_nonblank",
                      "CHECK ((char_length(btrim((password_hash)::text)) > 0))",
                      true),
                  new CheckInfo(
                      "chk_hop_users_roles_nonblank",
                      "CHECK ((char_length(btrim((roles)::text)) > 0))",
                      true)));
      t.indexes =
          new ArrayList<>(
              List.of(new IndexInfo(true, true, true, true, 1, 1, "lower((username)::text)")));
      return t;
    }

    Connection openConnection() {
      DatabaseMetaData meta =
          (DatabaseMetaData)
              Proxy.newProxyInstance(
                  FakePostgresEnv.class.getClassLoader(),
                  new Class<?>[] {DatabaseMetaData.class},
                  (p, m, args) -> {
                    if ("getDatabaseProductName".equals(m.getName())) {
                      return productName;
                    }
                    return null;
                  });

      return (Connection)
          Proxy.newProxyInstance(
              FakePostgresEnv.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              (p, m, args) -> {
                switch (m.getName()) {
                  case "getMetaData":
                    return meta;
                  case "getAutoCommit":
                    return autoCommit;
                  case "setAutoCommit":
                    setAutoCommitCallCount++;
                    boolean val = (Boolean) args[0];
                    if (val && !autoCommit && restoreAutoCommitException != null) {
                      autoCommit = true;
                      autoCommitRestored = true;
                      throw restoreAutoCommitException;
                    }
                    autoCommit = val;
                    if (val) {
                      autoCommitRestored = true;
                    }
                    return null;
                  case "commit":
                    if (runtimeFailureOnCommit != null) {
                      throw runtimeFailureOnCommit;
                    }
                    if (commitException != null) {
                      throw commitException;
                    }
                    committed = true;
                    return null;
                  case "rollback":
                    rolledBack = true;
                    if (rollbackException != null) {
                      throw rollbackException;
                    }
                    return null;
                  case "close":
                    lastConnClosed = true;
                    if (closeException != null) {
                      throw closeException;
                    }
                    return null;
                  case "prepareStatement":
                    return createPreparedStatement((String) args[0]);
                  case "createStatement":
                    return createStatement();
                  default:
                    return defaultVal(m.getReturnType());
                }
              });
    }

    private Statement createStatement() {
      return (Statement)
          Proxy.newProxyInstance(
              FakePostgresEnv.class.getClassLoader(),
              new Class<?>[] {Statement.class},
              (p, m, args) -> {
                if ("execute".equals(m.getName())) {
                  anySqlExecuted = true;
                  if (ddlException != null) {
                    throw ddlException;
                  }
                  String sql = (String) args[0];
                  executedDdl.add(sql);
                  if (sql.contains("CREATE TABLE hop_schema_version")) {
                    installTable(
                        currentSchema,
                        "hop_schema_version",
                        validVersionTable(currentSchema, nextOid.incrementAndGet()));
                  } else if (sql.contains("CREATE TABLE hop_users")) {
                    FakeTable usersOnly = validUsersTable(currentSchema, nextOid.incrementAndGet());
                    usersOnly.indexes.clear();
                    installTable(currentSchema, "hop_users", usersOnly);
                  } else if (sql.contains("CREATE UNIQUE INDEX idx_hop_users_username_lower")) {
                    FakeTable users = tablesBySchemaAndName.get(currentSchema + ".hop_users");
                    if (users != null) {
                      users.indexes =
                          new ArrayList<>(
                              List.of(
                                  new IndexInfo(
                                      true, true, true, true, 1, 1, "lower((username)::text)")));
                    }
                  }
                  return false;
                }
                return defaultVal(m.getReturnType());
              });
    }

    private PreparedStatement createPreparedStatement(String sql) {
      Map<Integer, Object> params = new LinkedHashMap<>();
      return (PreparedStatement)
          Proxy.newProxyInstance(
              FakePostgresEnv.class.getClassLoader(),
              new Class<?>[] {PreparedStatement.class},
              (p, m, args) -> {
                switch (m.getName()) {
                  case "setLong":
                  case "setInt":
                  case "setString":
                    params.put((Integer) args[0], args[1]);
                    return null;
                  case "executeQuery":
                    anySqlExecuted = true;
                    return executePreparedQuery(sql, params);
                  case "executeUpdate":
                    anySqlExecuted = true;
                    if (sql.startsWith("INSERT INTO")) {
                      String targetSch = extractQuotedSchema(sql);
                      FakeTable verTable =
                          tablesBySchemaAndName.get(targetSch + ".hop_schema_version");
                      if (verTable != null) {
                        verTable.versionRows.add(
                            new VersionRow((Integer) params.get(1), (String) params.get(2)));
                      }
                    }
                    return 1;
                  default:
                    return defaultVal(m.getReturnType());
                }
              });
    }

    private ResultSet executePreparedQuery(String sql, Map<Integer, Object> params) {
      if (sql.contains("pg_advisory_xact_lock")) {
        advisoryLocked = true;
        return singleRowResultSet(new Object[] {null});
      }
      if (sql.contains("pg_catalog.current_schema()")) {
        return singleRowResultSet(new Object[] {currentSchema});
      }
      if (sql.contains("pg_catalog.set_config('search_path'")) {
        pinnedSearchPath = (String) params.get(1);
        return singleRowResultSet(new Object[] {pinnedSearchPath});
      }
      if (sql.contains("FROM pg_catalog.pg_class c") && sql.contains("c.relname = ?")) {
        String schema = (String) params.get(1);
        String table = (String) params.get(2);
        FakeTable found = tablesBySchemaAndName.get(schema + "." + table);
        if (found == null) {
          return rowsResultSet(List.of());
        }
        return singleRowResultSet(new Object[] {found.oid});
      }
      if (sql.contains("FROM pg_catalog.pg_attribute a")) {
        long oid = (Long) params.get(1);
        FakeTable table = tablesByOid.get(oid);
        List<Object[]> rows = new ArrayList<>();
        if (table != null) {
          for (ColumnInfo col : table.columns.values()) {
            rows.add(new Object[] {col.name, col.type, col.notNull});
          }
        }
        return rowsResultSet(rows);
      }
      if (sql.contains("c.contype = 'p'")) {
        long oid = (Long) params.get(1);
        FakeTable table = tablesByOid.get(oid);
        List<Object[]> rows = new ArrayList<>();
        if (table != null) {
          for (String pk : table.pkColumns) {
            rows.add(new Object[] {pk});
          }
        }
        return rowsResultSet(rows);
      }
      if (sql.contains("c.contype = 'c'")) {
        long oid = (Long) params.get(1);
        FakeTable table = tablesByOid.get(oid);
        List<Object[]> rows = new ArrayList<>();
        if (table != null) {
          for (CheckInfo chk : table.checkConstraints) {
            rows.add(new Object[] {chk.name, chk.def, chk.validated});
          }
        }
        return rowsResultSet(rows);
      }
      if (sql.contains("FROM pg_catalog.pg_index i")) {
        long oid = (Long) params.get(1);
        FakeTable table = tablesByOid.get(oid);
        List<Object[]> rows = new ArrayList<>();
        if (table != null) {
          for (IndexInfo idx : table.indexes) {
            rows.add(
                new Object[] {
                  idx.unique,
                  idx.valid,
                  idx.ready,
                  idx.nonPartial,
                  idx.indnatts,
                  idx.indnkeyatts,
                  idx.exprs
                });
          }
        }
        return rowsResultSet(rows);
      }
      if (sql.contains("ORDER BY version ASC")) {
        String targetSch = extractQuotedSchema(sql);
        FakeTable verTable = tablesBySchemaAndName.get(targetSch + ".hop_schema_version");
        List<Object[]> rows = new ArrayList<>();
        if (verTable != null) {
          for (VersionRow row : verTable.versionRows) {
            rows.add(new Object[] {row.version, row.description});
          }
        }
        return rowsResultSet(rows);
      }
      return rowsResultSet(List.of());
    }

    private String extractQuotedSchema(String sql) {
      int firstQuote = sql.indexOf('"');
      if (firstQuote >= 0) {
        int secondQuote = sql.indexOf('"', firstQuote + 1);
        if (secondQuote > firstQuote) {
          return sql.substring(firstQuote + 1, secondQuote);
        }
      }
      return currentSchema;
    }

    private static ResultSet singleRowResultSet(Object[] row) {
      return rowsResultSet(Collections.singletonList(row));
    }

    private static ResultSet rowsResultSet(List<Object[]> rows) {
      AtomicInteger idx = new AtomicInteger(-1);
      AtomicBoolean lastWasNull = new AtomicBoolean(false);
      return (ResultSet)
          Proxy.newProxyInstance(
              FakePostgresEnv.class.getClassLoader(),
              new Class<?>[] {ResultSet.class},
              (p, m, args) -> {
                switch (m.getName()) {
                  case "next":
                    return idx.incrementAndGet() < rows.size();
                  case "wasNull":
                    return lastWasNull.get();
                  case "getString":
                    {
                      Object val = rows.get(idx.get())[(Integer) args[0] - 1];
                      lastWasNull.set(val == null);
                      return (val != null) ? val.toString() : null;
                    }
                  case "getInt":
                    {
                      Object val = rows.get(idx.get())[(Integer) args[0] - 1];
                      lastWasNull.set(val == null);
                      return (val != null) ? ((Number) val).intValue() : 0;
                    }
                  case "getLong":
                    {
                      Object val = rows.get(idx.get())[(Integer) args[0] - 1];
                      lastWasNull.set(val == null);
                      return (val != null) ? ((Number) val).longValue() : 0L;
                    }
                  case "getBoolean":
                    {
                      Object val = rows.get(idx.get())[(Integer) args[0] - 1];
                      lastWasNull.set(val == null);
                      return val != null && (Boolean) val;
                    }
                  default:
                    return defaultVal(m.getReturnType());
                }
              });
    }

    private static Object defaultVal(Class<?> rt) {
      if (rt == boolean.class) {
        return false;
      }
      if (rt == int.class) {
        return 0;
      }
      if (rt == long.class) {
        return 0L;
      }
      return null;
    }
  }
}
