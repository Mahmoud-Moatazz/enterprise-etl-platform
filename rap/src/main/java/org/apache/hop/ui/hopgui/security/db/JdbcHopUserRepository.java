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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.DuplicateUserException;
import org.apache.hop.core.security.repository.IHopUserRepository;

/**
 * PostgreSQL-backed {@link IHopUserRepository} persisting Hop web users in {@code hop_users}.
 *
 * <p>Relies on application initialization having executed {@link
 * AppDbSchemaManager#ensureSchemaInitialized()} prior to activation. Uses {@link AppDbPool} solely
 * to borrow connections (never initializing or closing the pool), resolves {@code
 * pg_catalog.current_schema()} per borrowed connection, rejects externally managed transactions
 * ({@code autoCommit == false}), and strictly sanitizes all exceptions and diagnostics.
 */
public class JdbcHopUserRepository implements IHopUserRepository {

  enum TxState {
    UNSTARTED,
    TX_UNCERTAIN_PRE_COMMIT,
    COMMIT_IN_FLIGHT,
    COMMIT_CONFIRMED,
    COMMIT_AMBIGUOUS,
    ROLLED_BACK,
    ROLLBACK_FAILED,
    CLOSED
  }

  private static final Logger LOG = Logger.getLogger(JdbcHopUserRepository.class.getName());
  private static final Pattern VALID_SQLSTATE_PATTERN = Pattern.compile("[0-9A-Z]{5}");
  private static final String TABLE_USERS = "hop_users";

  private final AppDbPool pool;
  private final ObjectMapper objectMapper;

  /**
   * Creates a PostgreSQL user repository backed by the given initialized {@link AppDbPool}.
   *
   * @param pool shared database connection pool
   */
  public JdbcHopUserRepository(AppDbPool pool) {
    if (pool == null) {
      throw new AppDbException("AppDbPool cannot be null.");
    }
    this.pool = pool;
    this.objectMapper = HopJson.newMapper();
  }

  @Override
  public void reload() throws AppDbException {
    Connection conn = null;
    try {
      conn = borrowAndVerifyConnection();
      String qualifiedTable = resolveQualifiedUsersTable(conn);
      String sql = "SELECT 1 FROM " + qualifiedTable + " LIMIT 1";
      executeReadinessProbe(conn, sql);
    } catch (SQLException e) {
      throw createSanitizedSqlException("Failed to verify PostgreSQL user repository readiness", e);
    } catch (AppDbException e) {
      throw e;
    } catch (RuntimeException e) {
      LOG.warning("Unexpected runtime failure during user repository readiness check.");
      throw new AppDbException("Unexpected error during user repository readiness check.");
    } finally {
      closeConnectionQuietly(conn);
    }
  }

  @Override
  public List<HopUser> listUsers() throws AppDbException {
    Connection conn = null;
    try {
      conn = borrowAndVerifyConnection();
      String qualifiedTable = resolveQualifiedUsersTable(conn);
      String sql =
          "SELECT username, password_hash, roles, enabled FROM "
              + qualifiedTable
              + " ORDER BY LOWER(username), username";

      List<HopUser> users = new ArrayList<>();
      PreparedStatement stmt = conn.prepareStatement(sql);
      boolean stmtCloseAttempted = false;
      try {
        ResultSet rs = stmt.executeQuery();
        boolean rsCloseAttempted = false;
        try {
          while (rs.next()) {
            users.add(mapRow(rs));
          }
          rsCloseAttempted = true;
          rs.close();
        } finally {
          if (!rsCloseAttempted) {
            closeResultSetQuietly(rs);
          }
        }
        stmtCloseAttempted = true;
        stmt.close();
      } finally {
        if (!stmtCloseAttempted) {
          closeStatementQuietly(stmt);
        }
      }
      return List.copyOf(users);
    } catch (SQLException e) {
      throw createSanitizedSqlException("Failed to list users from PostgreSQL repository", e);
    } catch (AppDbException e) {
      throw e;
    } catch (RuntimeException e) {
      LOG.warning("Unexpected runtime failure while listing users.");
      throw new AppDbException("Unexpected error while listing users from PostgreSQL repository.");
    } finally {
      closeConnectionQuietly(conn);
    }
  }

  @Override
  public boolean isEmpty() throws AppDbException {
    Connection conn = null;
    try {
      conn = borrowAndVerifyConnection();
      String qualifiedTable = resolveQualifiedUsersTable(conn);
      String sql = "SELECT 1 FROM " + qualifiedTable + " LIMIT 1";
      return executeReadinessProbe(conn, sql);
    } catch (SQLException e) {
      throw createSanitizedSqlException(
          "Failed to check whether PostgreSQL user repository is empty", e);
    } catch (AppDbException e) {
      throw e;
    } catch (RuntimeException e) {
      LOG.warning("Unexpected runtime failure while checking repository emptiness.");
      throw new AppDbException(
          "Unexpected error while checking whether PostgreSQL user repository is empty.");
    } finally {
      closeConnectionQuietly(conn);
    }
  }

  @Override
  public Optional<HopUser> findByUsername(String username) throws AppDbException {
    if (username == null || username.isBlank()) {
      return Optional.empty();
    }
    String trimmed = username.trim();

    Connection conn = null;
    try {
      conn = borrowAndVerifyConnection();
      String qualifiedTable = resolveQualifiedUsersTable(conn);
      String sql =
          "SELECT username, password_hash, roles, enabled FROM "
              + qualifiedTable
              + " WHERE LOWER(username) = LOWER(?)";

      HopUser found = null;
      PreparedStatement stmt = conn.prepareStatement(sql);
      boolean stmtCloseAttempted = false;
      try {
        stmt.setString(1, trimmed);
        ResultSet rs = stmt.executeQuery();
        boolean rsCloseAttempted = false;
        try {
          if (rs.next()) {
            found = mapRow(rs);
            if (rs.next()) {
              throw new AppDbException(
                  "Expected at most one user row matching username in PostgreSQL repository.");
            }
          }
          rsCloseAttempted = true;
          rs.close();
        } finally {
          if (!rsCloseAttempted) {
            closeResultSetQuietly(rs);
          }
        }
        stmtCloseAttempted = true;
        stmt.close();
      } finally {
        if (!stmtCloseAttempted) {
          closeStatementQuietly(stmt);
        }
      }
      return Optional.ofNullable(found);
    } catch (SQLException e) {
      throw createSanitizedSqlException("Failed to look up user in PostgreSQL repository", e);
    } catch (AppDbException e) {
      throw e;
    } catch (RuntimeException e) {
      LOG.warning("Unexpected runtime failure while looking up user.");
      throw new AppDbException("Unexpected error while looking up user in PostgreSQL repository.");
    } finally {
      closeConnectionQuietly(conn);
    }
  }

  @Override
  public HopUser saveUser(HopUser user) throws AppDbException {
    return executeSingleUserInsert(user, true);
  }

  @Override
  public HopUser createUserIfAbsent(HopUser user) throws AppDbException {
    return executeSingleUserInsert(user, false);
  }

  private HopUser executeSingleUserInsert(HopUser user, boolean overwriteOnConflict)
      throws AppDbException {
    ValidatedUserRow row = validateSingleUser(user);

    Connection conn = null;
    try {
      conn = borrowAndVerifyConnection();
      String qualifiedTable = resolveQualifiedUsersTable(conn);
      String conflictClause =
          overwriteOnConflict
              ? "ON CONFLICT ((LOWER(username))) DO UPDATE "
                  + "SET password_hash = EXCLUDED.password_hash, "
                  + "    roles = EXCLUDED.roles, "
                  + "    enabled = EXCLUDED.enabled "
              : "ON CONFLICT ((LOWER(username))) DO NOTHING ";
      String sql =
          "INSERT INTO "
              + qualifiedTable
              + " (username, password_hash, roles, enabled) "
              + "VALUES (?, ?, ?, ?) "
              + conflictClause
              + "RETURNING username, password_hash, roles, enabled";

      HopUser persisted;
      PreparedStatement stmt = conn.prepareStatement(sql);
      boolean stmtCloseAttempted = false;
      try {
        stmt.setString(1, row.username());
        stmt.setString(2, row.passwordHash());
        stmt.setString(3, row.rolesJson());
        stmt.setBoolean(4, row.enabled());
        ResultSet rs = stmt.executeQuery();
        boolean rsCloseAttempted = false;
        try {
          if (!rs.next()) {
            if (!overwriteOnConflict) {
              throw new DuplicateUserException("Username already exists.");
            }
            throw new AppDbException("PostgreSQL saveUser did not return a persisted user row.");
          }
          persisted = mapRow(rs);
          rsCloseAttempted = true;
          rs.close();
        } finally {
          if (!rsCloseAttempted) {
            closeResultSetQuietly(rs);
          }
        }
        stmtCloseAttempted = true;
        stmt.close();
      } finally {
        if (!stmtCloseAttempted) {
          closeStatementQuietly(stmt);
        }
      }
      return persisted;
    } catch (SQLException e) {
      if (!overwriteOnConflict && isKnownUsernameUniqueViolation(e)) {
        throw new DuplicateUserException("Username already exists.");
      }
      throw createSanitizedSqlException(
          overwriteOnConflict
              ? "Failed to save user in PostgreSQL repository"
              : "Failed to create user in PostgreSQL repository",
          e);
    } catch (DuplicateUserException e) {
      throw e;
    } catch (AppDbException e) {
      throw e;
    } catch (RuntimeException e) {
      LOG.warning(
          overwriteOnConflict
              ? "Unexpected runtime failure while saving user."
              : "Unexpected runtime failure while creating user.");
      throw new AppDbException(
          overwriteOnConflict
              ? "Unexpected error while saving user in PostgreSQL repository."
              : "Unexpected error while creating user in PostgreSQL repository.");
    } finally {
      closeConnectionQuietly(conn);
    }
  }

  @Override
  public void replaceAllUsers(List<HopUser> users) throws AppDbException {
    List<ValidatedUserRow> rows = prepareBatchRows(users);

    Connection conn = null;
    TxState txState = TxState.UNSTARTED;
    AppDbException primaryFailure = null;

    try {
      conn = borrowAndVerifyConnection();
      String qualifiedTable = resolveQualifiedUsersTable(conn);

      // Transition BEFORE setAutoCommit(false) so any exception after state mutation enters cleanup
      txState = TxState.TX_UNCERTAIN_PRE_COMMIT;
      conn.setAutoCommit(false);

      executeLockTableShareRowExclusive(conn, qualifiedTable);
      executeDeleteAll(conn, qualifiedTable);
      if (!rows.isEmpty()) {
        executeBatchInsert(conn, qualifiedTable, rows);
      }

      txState = TxState.COMMIT_IN_FLIGHT;
      conn.commit();
      txState = TxState.COMMIT_CONFIRMED;
    } catch (SQLException e) {
      if (txState == TxState.COMMIT_IN_FLIGHT) {
        txState = TxState.COMMIT_AMBIGUOUS;
        primaryFailure =
            createSanitizedSqlException(
                "Commit failed during replaceAllUsers; database commit outcome is ambiguous", e);
      } else {
        primaryFailure =
            createSanitizedSqlException("Failed to replace users in PostgreSQL repository", e);
      }
    } catch (AppDbException e) {
      if (txState == TxState.COMMIT_IN_FLIGHT) {
        txState = TxState.COMMIT_AMBIGUOUS;
      }
      primaryFailure = e;
    } catch (RuntimeException e) {
      if (txState == TxState.COMMIT_IN_FLIGHT) {
        txState = TxState.COMMIT_AMBIGUOUS;
        LOG.warning(
            "Unexpected runtime failure during replaceAllUsers commit; outcome is ambiguous.");
        primaryFailure =
            new AppDbException(
                "Unexpected error during replaceAllUsers commit; database commit outcome is ambiguous.");
      } else {
        LOG.warning("Unexpected runtime failure during replaceAllUsers.");
        primaryFailure =
            new AppDbException("Unexpected error while replacing users in PostgreSQL repository.");
      }
    } finally {
      if (conn != null) {
        if (txState == TxState.TX_UNCERTAIN_PRE_COMMIT || txState == TxState.COMMIT_AMBIGUOUS) {
          if (rollbackQuietly(conn)) {
            if (txState == TxState.COMMIT_AMBIGUOUS && primaryFailure != null) {
              primaryFailure =
                  new AppDbException(
                      primaryFailure.getMessage()
                          + " (cleanup rollback completed; prior server commit state remains unknown)");
            }
            txState = TxState.ROLLED_BACK;
          } else {
            if (primaryFailure != null) {
              primaryFailure =
                  new AppDbException(primaryFailure.getMessage() + " (cleanup rollback failed)");
            }
            txState = TxState.ROLLBACK_FAILED;
          }
        }

        // Only restore autoCommit(true) after confirmed commit or confirmed rollback.
        // Never restore after ROLLBACK_FAILED to avoid an implicit commit side effect.
        // Note: AppDbPool does not expose a connection eviction API; closing returns the handle,
        // and the next borrower's !getAutoCommit() check rejects dirty handles safely.
        if (txState == TxState.COMMIT_CONFIRMED || txState == TxState.ROLLED_BACK) {
          restoreAutoCommitQuietly(conn, true);
        }

        closeConnectionQuietly(conn);
        txState = TxState.CLOSED;
      }
    }

    if (primaryFailure != null) {
      throw primaryFailure;
    }
  }

  @Override
  public boolean deleteUser(String username) throws AppDbException {
    if (username == null || username.isBlank()) {
      return false;
    }
    String trimmed = username.trim();

    Connection conn = null;
    try {
      conn = borrowAndVerifyConnection();
      String qualifiedTable = resolveQualifiedUsersTable(conn);
      String sql = "DELETE FROM " + qualifiedTable + " WHERE LOWER(username) = LOWER(?)";

      int updated;
      PreparedStatement stmt = conn.prepareStatement(sql);
      boolean stmtCloseAttempted = false;
      try {
        stmt.setString(1, trimmed);
        updated = stmt.executeUpdate();
        stmtCloseAttempted = true;
        stmt.close();
      } finally {
        if (!stmtCloseAttempted) {
          closeStatementQuietly(stmt);
        }
      }
      return updated > 0;
    } catch (SQLException e) {
      throw createSanitizedSqlException("Failed to delete user from PostgreSQL repository", e);
    } catch (AppDbException e) {
      throw e;
    } catch (RuntimeException e) {
      LOG.warning("Unexpected runtime failure while deleting user.");
      throw new AppDbException("Unexpected error while deleting user from PostgreSQL repository.");
    } finally {
      closeConnectionQuietly(conn);
    }
  }

  private Connection borrowAndVerifyConnection() throws SQLException {
    Connection conn = pool.getConnection();
    if (conn == null) {
      throw new AppDbException("Database pool returned a null connection.");
    }
    try {
      if (!conn.getAutoCommit()) {
        throw new AppDbException(
            "Refusing repository operation on connection with externally managed transaction.");
      }
    } catch (SQLException | RuntimeException e) {
      closeConnectionQuietly(conn);
      throw e;
    }
    return conn;
  }

  private String resolveQualifiedUsersTable(Connection conn) throws SQLException {
    String currentSchema = null;
    PreparedStatement stmt = conn.prepareStatement("SELECT pg_catalog.current_schema()");
    boolean stmtCloseAttempted = false;
    try {
      ResultSet rs = stmt.executeQuery();
      boolean rsCloseAttempted = false;
      try {
        if (rs.next()) {
          currentSchema = rs.getString(1);
        }
        rsCloseAttempted = true;
        rs.close();
      } finally {
        if (!rsCloseAttempted) {
          closeResultSetQuietly(rs);
        }
      }
      stmtCloseAttempted = true;
      stmt.close();
    } finally {
      if (!stmtCloseAttempted) {
        closeStatementQuietly(stmt);
      }
    }

    if (currentSchema == null || currentSchema.isBlank()) {
      throw new AppDbException("No active PostgreSQL current_schema() is configured.");
    }
    if (currentSchema.trim().toLowerCase(Locale.ROOT).startsWith("pg_temp")) {
      throw new AppDbException(
          "Refusing repository operation against temporary PostgreSQL schema.");
    }
    return quoteIdentifier(currentSchema) + "." + quoteIdentifier(TABLE_USERS);
  }

  private boolean executeReadinessProbe(Connection conn, String sql) throws SQLException {
    boolean empty;
    PreparedStatement stmt = conn.prepareStatement(sql);
    boolean stmtCloseAttempted = false;
    try {
      ResultSet rs = stmt.executeQuery();
      boolean rsCloseAttempted = false;
      try {
        empty = !rs.next();
        rsCloseAttempted = true;
        rs.close();
      } finally {
        if (!rsCloseAttempted) {
          closeResultSetQuietly(rs);
        }
      }
      stmtCloseAttempted = true;
      stmt.close();
    } finally {
      if (!stmtCloseAttempted) {
        closeStatementQuietly(stmt);
      }
    }
    return empty;
  }

  private void executeLockTableShareRowExclusive(Connection conn, String qualifiedTable)
      throws SQLException {
    String sql = "LOCK TABLE " + qualifiedTable + " IN SHARE ROW EXCLUSIVE MODE";
    Statement stmt = conn.createStatement();
    boolean stmtCloseAttempted = false;
    try {
      stmt.execute(sql);
      stmtCloseAttempted = true;
      stmt.close();
    } finally {
      if (!stmtCloseAttempted) {
        closeStatementQuietly(stmt);
      }
    }
  }

  private void executeDeleteAll(Connection conn, String qualifiedTable) throws SQLException {
    String sql = "DELETE FROM " + qualifiedTable;
    Statement stmt = conn.createStatement();
    boolean stmtCloseAttempted = false;
    try {
      stmt.executeUpdate(sql);
      stmtCloseAttempted = true;
      stmt.close();
    } finally {
      if (!stmtCloseAttempted) {
        closeStatementQuietly(stmt);
      }
    }
  }

  private void executeBatchInsert(
      Connection conn, String qualifiedTable, List<ValidatedUserRow> rows) throws SQLException {
    String sql =
        "INSERT INTO "
            + qualifiedTable
            + " (username, password_hash, roles, enabled) VALUES (?, ?, ?, ?)";
    PreparedStatement stmt = conn.prepareStatement(sql);
    boolean stmtCloseAttempted = false;
    try {
      for (ValidatedUserRow row : rows) {
        stmt.setString(1, row.username());
        stmt.setString(2, row.passwordHash());
        stmt.setString(3, row.rolesJson());
        stmt.setBoolean(4, row.enabled());
        stmt.addBatch();
      }
      stmt.executeBatch();
      stmtCloseAttempted = true;
      stmt.close();
    } finally {
      if (!stmtCloseAttempted) {
        closeStatementQuietly(stmt);
      }
    }
  }

  private ValidatedUserRow validateSingleUser(HopUser user) {
    if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
      throw new IllegalArgumentException("User and non-blank username are required.");
    }
    if (user.getPasswordHash() == null || user.getPasswordHash().isBlank()) {
      throw new IllegalArgumentException("Non-blank password hash is required.");
    }
    String trimmedUsername = user.getUsername().trim();
    String rolesJson = serializeRoles(user.getRoles());
    return new ValidatedUserRow(
        trimmedUsername, user.getPasswordHash(), rolesJson, user.isEnabled());
  }

  private List<ValidatedUserRow> prepareBatchRows(List<HopUser> users) {
    if (users == null || users.isEmpty()) {
      return List.of();
    }
    List<ValidatedUserRow> rows = new ArrayList<>(users.size());
    Set<String> seenKeys = new HashSet<>();
    for (HopUser user : users) {
      if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
        continue;
      }
      String trimmedUsername = user.getUsername().trim();
      String key = trimmedUsername.toLowerCase(Locale.ROOT);
      if (!seenKeys.add(key)) {
        throw new IllegalArgumentException("Duplicate username in replaceAllUsers batch.");
      }
      if (user.getPasswordHash() == null || user.getPasswordHash().isBlank()) {
        throw new IllegalArgumentException("Non-blank password hash is required.");
      }
      String rolesJson = serializeRoles(user.getRoles());
      rows.add(
          new ValidatedUserRow(
              trimmedUsername, user.getPasswordHash(), rolesJson, user.isEnabled()));
    }
    return rows;
  }

  private String serializeRoles(List<String> roles) {
    if (roles == null || roles.isEmpty()) {
      return "[]";
    }
    List<String> safeCopy = new ArrayList<>(roles.size());
    for (String role : roles) {
      if (role == null) {
        throw new IllegalArgumentException("User roles list must not contain null entries.");
      }
      safeCopy.add(role);
    }
    try {
      return objectMapper.writeValueAsString(safeCopy);
    } catch (JsonProcessingException | RuntimeException e) {
      throw new IllegalArgumentException("Failed to serialize user roles.");
    }
  }

  private HopUser mapRow(ResultSet rs) throws SQLException {
    String username = rs.getString("username");
    String passwordHash = rs.getString("password_hash");
    String rolesJson = rs.getString("roles");
    boolean enabled = rs.getBoolean("enabled");

    if (username == null || username.isBlank()) {
      throw new AppDbException("Database user record contains a null or blank username.");
    }
    if (passwordHash == null || passwordHash.isBlank()) {
      throw new AppDbException("Database user record contains a null or blank password hash.");
    }
    List<String> roles = parseRolesJson(rolesJson);
    HopUser user = new HopUser(username, passwordHash, roles);
    user.setEnabled(enabled);
    return user;
  }

  private List<String> parseRolesJson(String rolesJson) {
    if (rolesJson == null || rolesJson.isBlank()) {
      throw new AppDbException("Database user record contains a null or blank roles value.");
    }
    JsonNode root;
    try {
      root = objectMapper.readTree(rolesJson);
    } catch (JsonProcessingException | RuntimeException e) {
      throw new AppDbException("Database user record contains malformed roles JSON.");
    }
    if (root == null || !root.isArray()) {
      throw new AppDbException("Database user roles value must be a JSON array.");
    }
    List<String> roles = new ArrayList<>(root.size());
    for (JsonNode element : root) {
      if (element == null || !element.isTextual()) {
        throw new AppDbException(
            "Database user roles array must contain strictly string elements.");
      }
      roles.add(element.asText());
    }
    return roles;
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

  private static boolean isKnownUsernameUniqueViolation(SQLException raw) {
    SQLException current = raw;
    while (current != null) {
      if ("23505".equals(sanitizeSqlState(current.getSQLState()))) {
        String message = current.getMessage();
        if (message != null) {
          String lower = message.toLowerCase(Locale.ROOT);
          if (lower.contains("idx_hop_users_username_lower") || lower.contains("hop_users_pkey")) {
            return true;
          }
        }
      }
      current = current.getNextException();
    }
    return false;
  }

  private static AppDbException createSanitizedSqlException(String prefix, SQLException raw) {
    String sqlState = (raw != null) ? sanitizeSqlState(raw.getSQLState()) : "UNKNOWN";
    int errorCode = (raw != null) ? raw.getErrorCode() : 0;
    String safeMessage =
        String.format("%s [SQLState=%s, ErrorCode=%d].", prefix, sqlState, errorCode);
    LOG.warning(safeMessage);
    return new AppDbException(safeMessage);
  }

  private static boolean rollbackQuietly(Connection conn) {
    if (conn == null) {
      return false;
    }
    try {
      conn.rollback();
      return true;
    } catch (SQLException | RuntimeException e) {
      logSanitizedCleanupError("Database transaction rollback failed during cleanup", e);
      return false;
    }
  }

  private static void restoreAutoCommitQuietly(Connection conn, boolean autoCommit) {
    if (conn == null) {
      return;
    }
    try {
      conn.setAutoCommit(autoCommit);
    } catch (SQLException | RuntimeException e) {
      logSanitizedCleanupError("Failed to restore connection autoCommit state during cleanup", e);
    }
  }

  private static void closeResultSetQuietly(ResultSet rs) {
    if (rs == null) {
      return;
    }
    try {
      rs.close();
    } catch (SQLException | RuntimeException e) {
      logSanitizedCleanupError("Failed to close database ResultSet during error cleanup", e);
    }
  }

  private static void closeStatementQuietly(Statement stmt) {
    if (stmt == null) {
      return;
    }
    try {
      stmt.close();
    } catch (SQLException | RuntimeException e) {
      logSanitizedCleanupError("Failed to close database Statement during error cleanup", e);
    }
  }

  private static void closeConnectionQuietly(Connection conn) {
    if (conn == null) {
      return;
    }
    try {
      conn.close();
    } catch (SQLException | RuntimeException e) {
      logSanitizedCleanupError("Failed to close database Connection during cleanup", e);
    }
  }

  private static void logSanitizedCleanupError(String action, Exception e) {
    if (e instanceof SQLException sqlEx) {
      LOG.warning(
          String.format(
              "%s [SQLState=%s, ErrorCode=%d].",
              action, sanitizeSqlState(sqlEx.getSQLState()), sqlEx.getErrorCode()));
    } else {
      LOG.warning(action + " due to unexpected runtime error.");
    }
  }

  private record ValidatedUserRow(
      String username, String passwordHash, String rolesJson, boolean enabled) {}
}
