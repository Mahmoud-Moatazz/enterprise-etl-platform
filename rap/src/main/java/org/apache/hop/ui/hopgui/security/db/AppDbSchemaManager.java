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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.apache.hop.core.security.repository.AppDbException;

/**
 * Manages lightweight, transactional PostgreSQL schema initialization and validation for Hop Web's
 * application database.
 *
 * <p>Uses {@link AppDbPool} exclusively to borrow connections (never owning or closing the pool),
 * serializes concurrent startups via a PostgreSQL transaction-level advisory lock, resolves both
 * application tables strictly within {@code current_schema()}, and performs deep {@code pg_catalog}
 * structural and contiguous version-history validation.
 */
public class AppDbSchemaManager {

  public static final int CURRENT_SCHEMA_VERSION = 1;

  static final long ADVISORY_LOCK_KEY = 83729104820194821L;
  static final String V1_SCHEMA_RESOURCE = "/schema/postgresql/v1__initial_schema.sql";
  static final String V1_DESCRIPTION = "Initial Hop user store schema";
  static final String TABLE_SCHEMA_VERSION = "hop_schema_version";
  static final String TABLE_USERS = "hop_users";

  private static final Logger LOG = Logger.getLogger(AppDbSchemaManager.class.getName());
  private static final Pattern VALID_SQLSTATE_PATTERN = Pattern.compile("[0-9A-Z]{5}");
  private static final Pattern REDUNDANT_IDENT_PARENS =
      Pattern.compile("(?<![a-z0-9_])\\((username|password_hash|roles|version)\\)");
  private static final Pattern SQL_TYPE_CAST_PATTERN =
      Pattern.compile("::(?:character\\s+varying|varchar|text)");

  private static final Set<String> VALID_POSITIVE_VERSION_PREDICATES =
      Set.of("version>0", "0<version");
  private static final Set<String> VALID_USERNAME_TRIM_PREDICATES =
      Set.of("username=btrim(username)", "btrim(username)=username");
  private static final Set<String> VALID_USERNAME_LEN_PREDICATES =
      Set.of(
          "char_length(username)>0",
          "length(username)>0",
          "0<char_length(username)",
          "0<length(username)");
  private static final Set<String> VALID_PASSWORD_HASH_NONBLANK_PREDICATES =
      Set.of(
          "char_length(btrim(password_hash))>0",
          "length(btrim(password_hash))>0",
          "0<char_length(btrim(password_hash))",
          "0<length(btrim(password_hash))");
  private static final Set<String> VALID_ROLES_NONBLANK_PREDICATES =
      Set.of(
          "char_length(btrim(roles))>0",
          "length(btrim(roles))>0",
          "0<char_length(btrim(roles))",
          "0<length(btrim(roles))");

  private static final Map<String, ColumnSpec> EXPECTED_VERSION_COLUMNS =
      Map.of(
          "version", new ColumnSpec("integer", true),
          "description", new ColumnSpec("character varying(255)", true),
          "applied_at", new ColumnSpec("timestamp with time zone", true));

  private static final Map<String, ColumnSpec> EXPECTED_USER_COLUMNS =
      Map.of(
          "username", new ColumnSpec("character varying(255)", true),
          "password_hash", new ColumnSpec("character varying(255)", true),
          "roles", new ColumnSpec("text", true),
          "enabled", new ColumnSpec("boolean", true));

  private final AppDbPool pool;
  private final Supplier<InputStream> v1ScriptSupplier;

  /**
   * Creates a schema manager using the supplied initialized connection pool.
   *
   * @param pool active {@link AppDbPool} (lifecycle remains owned by caller)
   * @throws AppDbException if pool is null
   */
  public AppDbSchemaManager(AppDbPool pool) {
    this(pool, () -> AppDbSchemaManager.class.getResourceAsStream(V1_SCHEMA_RESOURCE));
  }

  /** Package-private constructor allowing script-source injection in unit tests. */
  AppDbSchemaManager(AppDbPool pool, Supplier<InputStream> v1ScriptSupplier) {
    if (pool == null) {
      throw new AppDbException("AppDbPool cannot be null.");
    }
    if (v1ScriptSupplier == null) {
      throw new AppDbException("Schema script supplier cannot be null.");
    }
    this.pool = pool;
    this.v1ScriptSupplier = v1ScriptSupplier;
  }

  /**
   * Verifies PostgreSQL database identity, acquires a transaction-level advisory lock, initializes
   * the schema on a fresh database or deeply validates an existing schema and contiguous version
   * history, and commits atomically.
   *
   * @return validated active schema version
   * @throws AppDbException if database is not PostgreSQL, schema state is partial/corrupted, schema
   *     version is invalid/unsupported, or SQL execution fails
   */
  public int ensureSchemaInitialized() throws AppDbException {
    Connection conn = pool.getConnection();
    boolean autoCommitModified = false;
    boolean committed = false;

    try {
      if (!conn.getAutoCommit()) {
        throw new AppDbException(
            "Refusing schema initialization on connection with externally managed transaction.");
      }

      verifyPostgreSqlProduct(conn);

      conn.setAutoCommit(false);
      autoCommitModified = true;

      acquireAdvisoryLock(conn);

      String targetSchema = resolveTargetSchema(conn);
      pinTransactionSearchPath(conn, targetSchema);
      Long versionTableOid = resolveTableOid(conn, targetSchema, TABLE_SCHEMA_VERSION);
      Long usersTableOid = resolveTableOid(conn, targetSchema, TABLE_USERS);

      int activeVersion;
      if (versionTableOid == null && usersTableOid == null) {
        activeVersion = initializeFreshSchema(conn, targetSchema);
      } else if (versionTableOid == null || usersTableOid == null) {
        throw new AppDbException(
            "Partial or inconsistent database schema state detected in active schema.");
      } else {
        validateExistingSchema(conn, versionTableOid, usersTableOid);
        activeVersion = validateVersionHistory(conn, targetSchema);
      }

      conn.commit();
      committed = true;
      return activeVersion;

    } catch (AppDbException e) {
      if (autoCommitModified && !committed) {
        rollbackQuietly(conn);
      }
      throw e;
    } catch (SQLException e) {
      if (autoCommitModified && !committed) {
        rollbackQuietly(conn);
      }
      throw createSanitizedSqlException("Database schema initialization failed", e);
    } catch (RuntimeException e) {
      if (autoCommitModified && !committed) {
        rollbackQuietly(conn);
      }
      LOG.warning("Unexpected runtime failure during database schema initialization.");
      throw new AppDbException("Unexpected error during database schema initialization.");
    } finally {
      if (autoCommitModified) {
        restoreAutoCommitQuietly(conn, true);
      }
      closeConnectionQuietly(conn);
    }
  }

  private void verifyPostgreSqlProduct(Connection conn) throws SQLException {
    DatabaseMetaData meta = conn.getMetaData();
    String productName = (meta != null) ? meta.getDatabaseProductName() : null;
    if (productName == null || !productName.toLowerCase(Locale.ROOT).contains("postgresql")) {
      throw new AppDbException(
          "Unsupported database product for schema initialization; PostgreSQL is required.");
    }
  }

  private void acquireAdvisoryLock(Connection conn) throws SQLException {
    boolean locked = false;
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT pg_catalog.pg_advisory_xact_lock(?)")) {
      stmt.setLong(1, ADVISORY_LOCK_KEY);
      try (ResultSet rs = stmt.executeQuery()) {
        locked = rs.next();
      }
    }
    if (!locked) {
      throw new AppDbException("Failed to acquire PostgreSQL schema initialization lock.");
    }
  }

  private String resolveTargetSchema(Connection conn) throws SQLException {
    String targetSchema = null;
    try (PreparedStatement stmt = conn.prepareStatement("SELECT pg_catalog.current_schema()");
        ResultSet rs = stmt.executeQuery()) {
      if (rs.next()) {
        targetSchema = rs.getString(1);
      }
    }
    if (targetSchema == null || targetSchema.isBlank()) {
      throw new AppDbException("No active PostgreSQL current_schema() is configured.");
    }
    String normalized = targetSchema.trim();
    if (normalized.toLowerCase(Locale.ROOT).startsWith("pg_temp")) {
      throw new AppDbException(
          "Refusing schema initialization against temporary PostgreSQL schema.");
    }
    return normalized;
  }

  private void pinTransactionSearchPath(Connection conn, String targetSchema) throws SQLException {
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT pg_catalog.set_config('search_path', ?, true)")) {
      stmt.setString(1, quoteIdentifier(targetSchema));
      try (ResultSet rs = stmt.executeQuery()) {
        // Local transaction search_path pinned strictly to targetSchema
      }
    }
  }

  private Long resolveTableOid(Connection conn, String targetSchema, String tableName)
      throws SQLException {
    String sql =
        "SELECT c.oid "
            + "FROM pg_catalog.pg_class c "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
            + "WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN ('r', 'p')";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, targetSchema);
      stmt.setString(2, tableName);
      try (ResultSet rs = stmt.executeQuery()) {
        if (rs.next()) {
          long oid = rs.getLong(1);
          return rs.wasNull() ? null : oid;
        }
        return null;
      }
    }
  }

  private int initializeFreshSchema(Connection conn, String targetSchema) throws SQLException {
    List<String> statements = loadV1Statements();
    if (statements.isEmpty()) {
      throw new AppDbException("Initial PostgreSQL schema script contains no SQL statements.");
    }

    for (String sql : statements) {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute(sql);
      }
    }

    String insertVersionSql =
        "INSERT INTO "
            + quoteIdentifier(targetSchema)
            + "."
            + quoteIdentifier(TABLE_SCHEMA_VERSION)
            + " (version, description) VALUES (?, ?)";
    try (PreparedStatement insertStmt = conn.prepareStatement(insertVersionSql)) {
      insertStmt.setInt(1, CURRENT_SCHEMA_VERSION);
      insertStmt.setString(2, V1_DESCRIPTION);
      insertStmt.executeUpdate();
    }

    Long versionOid = resolveTableOid(conn, targetSchema, TABLE_SCHEMA_VERSION);
    Long usersOid = resolveTableOid(conn, targetSchema, TABLE_USERS);
    if (versionOid == null || usersOid == null) {
      throw new AppDbException(
          "Schema initialization did not produce required tables in active schema.");
    }

    validateExistingSchema(conn, versionOid, usersOid);
    return validateVersionHistory(conn, targetSchema);
  }

  private void validateExistingSchema(Connection conn, long versionTableOid, long usersTableOid)
      throws SQLException {
    // 1. Validate hop_schema_version columns, PK, and positive version CHECK
    validateColumns(conn, versionTableOid, TABLE_SCHEMA_VERSION, EXPECTED_VERSION_COLUMNS);
    validateSingleColumnPrimaryKey(conn, versionTableOid, TABLE_SCHEMA_VERSION, "version");
    validateSchemaVersionCheckConstraints(conn, versionTableOid);

    // 2. Validate hop_users columns, PK, CHECK constraints, and LOWER(username) unique index
    validateColumns(conn, usersTableOid, TABLE_USERS, EXPECTED_USER_COLUMNS);
    validateSingleColumnPrimaryKey(conn, usersTableOid, TABLE_USERS, "username");
    validateUsersCheckConstraints(conn, usersTableOid);
    validateUsersLowerUniqueIndex(conn, usersTableOid);
  }

  private void validateColumns(
      Connection conn, long tableOid, String tableName, Map<String, ColumnSpec> expectedColumns)
      throws SQLException {
    Map<String, ColumnSpec> actualColumns = new LinkedHashMap<>();
    String sql =
        "SELECT a.attname, "
            + "pg_catalog.format_type(a.atttypid, a.atttypmod) AS col_type, "
            + "a.attnotnull "
            + "FROM pg_catalog.pg_attribute a "
            + "WHERE a.attrelid = ? AND a.attnum > 0 AND NOT a.attisdropped "
            + "ORDER BY a.attnum ASC";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, tableOid);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          String name = rs.getString(1);
          String type = rs.getString(2);
          boolean notNull = rs.getBoolean(3);
          if (name != null) {
            actualColumns.put(name, new ColumnSpec(type, notNull));
          }
        }
      }
    }

    if (actualColumns.size() != expectedColumns.size()) {
      throw new AppDbException("Schema validation failed for table '" + tableName + "'.");
    }
    for (Map.Entry<String, ColumnSpec> entry : expectedColumns.entrySet()) {
      ColumnSpec actual = actualColumns.get(entry.getKey());
      ColumnSpec expected = entry.getValue();
      if (actual == null
          || actual.type() == null
          || !expected.type().equalsIgnoreCase(actual.type().trim())
          || expected.notNull() != actual.notNull()) {
        throw new AppDbException(
            "Schema column validation failed for '" + tableName + "." + entry.getKey() + "'.");
      }
    }
  }

  private void validateSingleColumnPrimaryKey(
      Connection conn, long tableOid, String tableName, String expectedPkColumn)
      throws SQLException {
    List<String> pkColumns = new ArrayList<>();
    String sql =
        "SELECT a.attname "
            + "FROM pg_catalog.pg_constraint c "
            + "JOIN pg_catalog.pg_attribute a "
            + "  ON a.attrelid = c.conrelid AND a.attnum = ANY(c.conkey) "
            + "WHERE c.conrelid = ? AND c.contype = 'p' "
            + "ORDER BY array_position(c.conkey, a.attnum) ASC";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, tableOid);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          pkColumns.add(rs.getString(1));
        }
      }
    }

    if (pkColumns.size() != 1 || !expectedPkColumn.equals(pkColumns.get(0))) {
      throw new AppDbException(
          "Schema primary key validation failed for table '" + tableName + "'.");
    }
  }

  private void validateSchemaVersionCheckConstraints(Connection conn, long versionTableOid)
      throws SQLException {
    List<CheckConstraintSpec> checks = loadCheckConstraints(conn, versionTableOid);
    boolean hasPositiveVersionCheck = false;
    for (CheckConstraintSpec check : checks) {
      if (!check.validated()) {
        continue;
      }
      List<String> conjunctiveParts = extractNormalizedCheckConjuncts(check.definition());
      if (conjunctiveParts.size() == 1
          && VALID_POSITIVE_VERSION_PREDICATES.contains(conjunctiveParts.get(0))) {
        hasPositiveVersionCheck = true;
        break;
      }
    }
    if (!hasPositiveVersionCheck) {
      throw new AppDbException(
          "Schema validation failed: missing validated positive version constraint.");
    }
  }

  private void validateUsersCheckConstraints(Connection conn, long usersTableOid)
      throws SQLException {
    List<CheckConstraintSpec> checks = loadCheckConstraints(conn, usersTableOid);
    boolean hasUsernameCheck = false;
    boolean hasPasswordHashCheck = false;
    boolean hasRolesCheck = false;

    for (CheckConstraintSpec check : checks) {
      if (!check.validated()) {
        continue;
      }
      List<String> conjunctiveParts = extractNormalizedCheckConjuncts(check.definition());
      if (conjunctiveParts.size() == 2) {
        String p0 = conjunctiveParts.get(0);
        String p1 = conjunctiveParts.get(1);
        if ((VALID_USERNAME_TRIM_PREDICATES.contains(p0)
                && VALID_USERNAME_LEN_PREDICATES.contains(p1))
            || (VALID_USERNAME_TRIM_PREDICATES.contains(p1)
                && VALID_USERNAME_LEN_PREDICATES.contains(p0))) {
          hasUsernameCheck = true;
        }
      } else if (conjunctiveParts.size() == 1) {
        String single = conjunctiveParts.get(0);
        if (VALID_PASSWORD_HASH_NONBLANK_PREDICATES.contains(single)) {
          hasPasswordHashCheck = true;
        } else if (VALID_ROLES_NONBLANK_PREDICATES.contains(single)) {
          hasRolesCheck = true;
        }
      }
    }

    if (!hasUsernameCheck || !hasPasswordHashCheck || !hasRolesCheck) {
      throw new AppDbException(
          "Schema validation failed: missing required validated CHECK constraints on '"
              + TABLE_USERS
              + "'.");
    }
  }

  private List<CheckConstraintSpec> loadCheckConstraints(Connection conn, long tableOid)
      throws SQLException {
    List<CheckConstraintSpec> checks = new ArrayList<>();
    String sql =
        "SELECT c.conname, "
            + "pg_catalog.pg_get_constraintdef(c.oid, true) AS condef, "
            + "c.convalidated "
            + "FROM pg_catalog.pg_constraint c "
            + "WHERE c.conrelid = ? AND c.contype = 'c'";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, tableOid);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          checks.add(new CheckConstraintSpec(rs.getString(1), rs.getString(2), rs.getBoolean(3)));
        }
      }
    }
    return checks;
  }

  private void validateUsersLowerUniqueIndex(Connection conn, long usersTableOid)
      throws SQLException {
    boolean foundValidIndex = false;
    String sql =
        "SELECT i.indisunique, "
            + "i.indisvalid, "
            + "i.indisready, "
            + "(i.indpred IS NULL) AS is_non_partial, "
            + "i.indnatts, "
            + "i.indnkeyatts, "
            + "pg_catalog.pg_get_expr(i.indexprs, i.indrelid, true) AS index_exprs "
            + "FROM pg_catalog.pg_index i "
            + "WHERE i.indrelid = ? AND NOT i.indisprimary";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, usersTableOid);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          boolean unique = rs.getBoolean(1);
          boolean valid = rs.getBoolean(2);
          boolean ready = rs.getBoolean(3);
          boolean nonPartial = rs.getBoolean(4);
          int indnatts = rs.getInt(5);
          int indnkeyatts = rs.getInt(6);
          String exprs = rs.getString(7);

          if (unique
              && valid
              && ready
              && nonPartial
              && indnatts == 1
              && indnkeyatts == 1
              && isLowerUsernameOnlyExpression(exprs)) {
            foundValidIndex = true;
            break;
          }
        }
      }
    }

    if (!foundValidIndex) {
      throw new AppDbException(
          "Schema validation failed: missing valid, non-partial unique index on LOWER(username).");
    }
  }

  private int validateVersionHistory(Connection conn, String targetSchema) throws SQLException {
    List<VersionRecord> records = new ArrayList<>();
    boolean foundNullVersion = false;
    String sql =
        "SELECT version, description FROM "
            + quoteIdentifier(targetSchema)
            + "."
            + quoteIdentifier(TABLE_SCHEMA_VERSION)
            + " ORDER BY version ASC";
    try (PreparedStatement stmt = conn.prepareStatement(sql);
        ResultSet rs = stmt.executeQuery()) {
      while (rs.next()) {
        int version = rs.getInt(1);
        if (rs.wasNull()) {
          foundNullVersion = true;
          break;
        }
        String description = rs.getString(2);
        records.add(new VersionRecord(version, description));
      }
    }

    if (foundNullVersion) {
      throw new AppDbException("Invalid NULL version record in schema version history.");
    }

    if (records.isEmpty()) {
      throw new AppDbException(
          "Missing schema migration history in '" + TABLE_SCHEMA_VERSION + "'.");
    }

    int expectedVersion = 1;
    int maxVersion = 0;
    for (VersionRecord record : records) {
      int version = record.version();
      if (version <= 0) {
        throw new AppDbException("Invalid non-positive schema version detected: " + version);
      }
      if (record.description() == null || record.description().isBlank()) {
        throw new AppDbException("Invalid schema version record with blank description.");
      }
      if (version == maxVersion) {
        throw new AppDbException("Duplicate schema version record detected: " + version);
      }
      if (version != expectedVersion) {
        throw new AppDbException(
            "Non-contiguous schema migration history: expected version "
                + expectedVersion
                + " but found "
                + version
                + ".");
      }
      if (version > CURRENT_SCHEMA_VERSION) {
        throw new AppDbException(
            "Unsupported database schema version "
                + version
                + "; maximum supported version is "
                + CURRENT_SCHEMA_VERSION
                + ".");
      }
      maxVersion = version;
      expectedVersion++;
    }

    return maxVersion;
  }

  private List<String> loadV1Statements() {
    InputStream rawStream;
    try {
      rawStream = v1ScriptSupplier.get();
    } catch (RuntimeException e) {
      throw new AppDbException("Unable to read PostgreSQL schema migration resource.");
    }
    if (rawStream == null) {
      throw new AppDbException("Required PostgreSQL schema resource was not found.");
    }
    String rawSql;
    try (InputStream in = rawStream) {
      rawSql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException | RuntimeException e) {
      throw new AppDbException("Unable to read PostgreSQL schema migration resource.");
    }
    return parseSqlStatements(rawSql);
  }

  /**
   * Deterministic scanner splitting standalone PostgreSQL statements on top-level semicolons while
   * skipping line/block comments and preserving quoted literals/identifiers.
   *
   * <p>Supported syntax: standalone DDL/DML statements terminated by {@code ;}, {@code --} line
   * comments, non-nested {@code /* ... *\/} block comments, single-quoted strings with {@code ''}
   * escapes, and double-quoted identifiers with {@code ""} escapes. Rejects unclosed quotes,
   * unclosed or nested block comments, and PostgreSQL {@code $$} dollar-quoted blocks.
   */
  static List<String> parseSqlStatements(String sql) {
    if (sql == null) {
      throw new AppDbException("SQL migration script cannot be null.");
    }
    List<String> statements = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    int len = sql.length();

    boolean inSingleQuote = false;
    boolean inDoubleQuote = false;
    boolean inLineComment = false;
    boolean inBlockComment = false;

    for (int i = 0; i < len; i++) {
      char c = sql.charAt(i);
      char next = (i + 1 < len) ? sql.charAt(i + 1) : '\0';

      if (inLineComment) {
        if (c == '\n') {
          inLineComment = false;
          current.append('\n');
        }
        continue;
      }

      if (inBlockComment) {
        if (c == '/' && next == '*') {
          throw new AppDbException("Nested block comments are not supported in schema scripts.");
        }
        if (c == '*' && next == '/') {
          inBlockComment = false;
          i++;
          current.append(' ');
        }
        continue;
      }

      if (inSingleQuote) {
        current.append(c);
        if (c == '\'') {
          if (next == '\'') {
            current.append(next);
            i++;
          } else {
            inSingleQuote = false;
          }
        }
        continue;
      }

      if (inDoubleQuote) {
        current.append(c);
        if (c == '"') {
          if (next == '"') {
            current.append(next);
            i++;
          } else {
            inDoubleQuote = false;
          }
        }
        continue;
      }

      if (c == '-' && next == '-') {
        inLineComment = true;
        i++;
        continue;
      }

      if (c == '/' && next == '*') {
        inBlockComment = true;
        i++;
        continue;
      }

      if (isDollarQuoteStart(sql, i)) {
        throw new AppDbException(
            "PostgreSQL dollar-quoted blocks are not supported in schema scripts.");
      }

      if (c == '\'') {
        inSingleQuote = true;
        current.append(c);
        continue;
      }

      if (c == '"') {
        inDoubleQuote = true;
        current.append(c);
        continue;
      }

      if (c == ';') {
        String trimmed = current.toString().trim();
        if (!trimmed.isEmpty()) {
          statements.add(trimmed);
        }
        current.setLength(0);
        continue;
      }

      current.append(c);
    }

    if (inSingleQuote) {
      throw new AppDbException("Unterminated single-quoted string literal in schema script.");
    }
    if (inDoubleQuote) {
      throw new AppDbException("Unterminated double-quoted identifier in schema script.");
    }
    if (inBlockComment) {
      throw new AppDbException("Unterminated block comment in schema script.");
    }

    String trailing = current.toString().trim();
    if (!trailing.isEmpty()) {
      statements.add(trailing);
    }
    return statements;
  }

  private static boolean isDollarQuoteStart(String sql, int dollarIndex) {
    int len = sql.length();
    if (dollarIndex + 1 >= len || sql.charAt(dollarIndex) != '$') {
      return false;
    }
    char second = sql.charAt(dollarIndex + 1);
    if (second == '$') {
      return true;
    }
    if (!isDollarTagStartChar(second)) {
      return false;
    }
    for (int j = dollarIndex + 2; j < len; j++) {
      char ch = sql.charAt(j);
      if (ch == '$') {
        return true;
      }
      if (!isDollarTagPartChar(ch)) {
        return false;
      }
    }
    return false;
  }

  private static boolean isDollarTagStartChar(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
  }

  private static boolean isDollarTagPartChar(char c) {
    return isDollarTagStartChar(c) || (c >= '0' && c <= '9');
  }

  static List<String> extractNormalizedCheckConjuncts(String rawDefinition) {
    if (rawDefinition == null || rawDefinition.isBlank()) {
      return List.of();
    }
    String expr = rawDefinition.trim().toLowerCase(Locale.ROOT);
    expr = SQL_TYPE_CAST_PATTERN.matcher(expr).replaceAll("");
    expr = expr.replaceAll("\\s+", " ").trim();
    if (expr.startsWith("check")) {
      int afterCheck = 5;
      if (afterCheck == expr.length() || !Character.isLetterOrDigit(expr.charAt(afterCheck))) {
        expr = expr.substring(afterCheck).trim();
      }
    }
    expr = stripBalancedOuterParens(expr);
    List<String> rawParts = splitTopLevelAnd(expr);
    List<String> normalizedParts = new ArrayList<>(rawParts.size());
    for (String part : rawParts) {
      normalizedParts.add(stripBalancedOuterParens(normalizeSqlExpression(part)));
    }
    return normalizedParts;
  }

  private static List<String> splitTopLevelAnd(String expr) {
    List<String> parts = new ArrayList<>();
    int depth = 0;
    int start = 0;
    int len = expr.length();
    for (int i = 0; i < len; i++) {
      char c = expr.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      } else if (depth == 0
          && i + 3 <= len
          && expr.startsWith("and", i)
          && (i == 0 || !isIdentChar(expr.charAt(i - 1)))
          && (i + 3 == len || !isIdentChar(expr.charAt(i + 3)))) {
        parts.add(expr.substring(start, i).trim());
        start = i + 3;
        i += 2;
      }
    }
    parts.add(expr.substring(start).trim());
    return parts;
  }

  private static boolean isIdentChar(char c) {
    return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
  }

  private static String stripBalancedOuterParens(String raw) {
    String s = raw.trim();
    while (s.length() >= 2 && s.charAt(0) == '(' && s.charAt(s.length() - 1) == ')') {
      int depth = 0;
      boolean matchesOuter = true;
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        if (c == '(') {
          depth++;
        } else if (c == ')') {
          depth--;
          if (depth == 0 && i < s.length() - 1) {
            matchesOuter = false;
            break;
          }
        }
      }
      if (!matchesOuter || depth != 0) {
        break;
      }
      s = s.substring(1, s.length() - 1).trim();
    }
    return s;
  }

  static boolean isLowerUsernameOnlyExpression(String rawExpr) {
    if (rawExpr == null || rawExpr.isBlank()) {
      return false;
    }
    String norm = normalizeSqlExpression(rawExpr);
    return "lower(username)".equals(norm);
  }

  static String normalizeSqlExpression(String rawExpr) {
    if (rawExpr == null) {
      return "";
    }
    String norm = rawExpr.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    norm = norm.replace("::charactervarying", "").replace("::varchar", "").replace("::text", "");
    String previous;
    do {
      previous = norm;
      norm = REDUNDANT_IDENT_PARENS.matcher(norm).replaceAll("$1");
    } while (!norm.equals(previous));
    return norm;
  }

  private static String quoteIdentifier(String identifier) {
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  static String sanitizeSqlState(String rawSqlState) {
    if (rawSqlState != null && VALID_SQLSTATE_PATTERN.matcher(rawSqlState).matches()) {
      return rawSqlState;
    }
    return "UNKNOWN";
  }

  private static AppDbException createSanitizedSqlException(String prefix, SQLException raw) {
    String sqlState = (raw != null) ? sanitizeSqlState(raw.getSQLState()) : "UNKNOWN";
    int errorCode = (raw != null) ? raw.getErrorCode() : 0;
    LOG.warning(String.format("%s [SQLState=%s, ErrorCode=%d]", prefix, sqlState, errorCode));
    SQLException safeCause = new SQLException("Schema initialization failure", sqlState, errorCode);
    return new AppDbException(
        String.format("%s [SQLState=%s, ErrorCode=%d]", prefix, sqlState, errorCode), safeCause);
  }

  private static void rollbackQuietly(Connection conn) {
    if (conn != null) {
      try {
        conn.rollback();
      } catch (SQLException | RuntimeException ignored) {
        LOG.warning("Database transaction rollback encountered an error during schema cleanup.");
      }
    }
  }

  private static void restoreAutoCommitQuietly(Connection conn, boolean previousAutoCommit) {
    if (conn != null) {
      try {
        conn.setAutoCommit(previousAutoCommit);
      } catch (SQLException | RuntimeException ignored) {
        LOG.warning("Failed to restore connection autoCommit state during schema cleanup.");
      }
    }
  }

  private static void closeConnectionQuietly(Connection conn) {
    if (conn != null) {
      try {
        conn.close();
      } catch (SQLException | RuntimeException ignored) {
        LOG.warning("Failed to close database connection cleanly during schema cleanup.");
      }
    }
  }

  private record ColumnSpec(String type, boolean notNull) {}

  private record CheckConstraintSpec(String name, String definition, boolean validated) {}

  private record VersionRecord(int version, String description) {}
}
