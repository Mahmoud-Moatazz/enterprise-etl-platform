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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared real-PostgreSQL integration test support for Phase 2 Step 2.9.
 *
 * <p>Supports Mode A (explicit external PostgreSQL via {@code -Dhop.it.pg.url} or {@code
 * HOP_IT_PG_URL}) and Mode B (Testcontainers {@link PostgreSQLContainer} defaulting to {@code
 * postgres:16-alpine}, shared per JVM fork). When neither mode is available, aborts cleanly via
 * JUnit assumptions unless {@code -Dhop.it.pg.required=true} (or {@code HOP_IT_PG_REQUIRED=true}),
 * in which case unavailability fails the test suite.
 */
final class PostgresIntegrationSupport {

  static final String PROP_URL = "hop.it.pg.url";
  static final String PROP_USER = "hop.it.pg.user";
  static final String PROP_PASSWORD = "hop.it.pg.password";
  static final String PROP_REQUIRED = "hop.it.pg.required";
  static final String PROP_IMAGE = "hop.it.pg.image";

  static final String ENV_URL = "HOP_IT_PG_URL";
  static final String ENV_USER = "HOP_IT_PG_USER";
  static final String ENV_PASSWORD = "HOP_IT_PG_PASSWORD";
  static final String ENV_REQUIRED = "HOP_IT_PG_REQUIRED";
  static final String ENV_IMAGE = "HOP_IT_PG_IMAGE";

  private static final String DEFAULT_PG_IMAGE = "postgres:16-alpine";
  private static final Logger LOG = Logger.getLogger(PostgresIntegrationSupport.class.getName());
  private static final Object INIT_LOCK = new Object();

  private static PostgresBackend sharedBackend;

  private PostgresIntegrationSupport() {}

  /**
   * Acquires the active real-PostgreSQL backend or aborts/fails cleanly according to {@code
   * hop.it.pg.required} and explicit external-URL rules.
   */
  static PostgresBackend acquireBackend() {
    synchronized (INIT_LOCK) {
      boolean required =
          Boolean.parseBoolean(firstConfigured(PROP_REQUIRED, ENV_REQUIRED, "false"));
      String externalUrl = firstConfigured(PROP_URL, ENV_URL, null);

      if (externalUrl != null) {
        if (sharedBackend != null && sharedBackend.externalMode) {
          return sharedBackend;
        }
        String externalUser = firstConfigured(PROP_USER, ENV_USER, null);
        if (externalUser == null) {
          throw new IllegalStateException(
              "External PostgreSQL integration URL was configured ("
                  + PROP_URL
                  + "), but username ("
                  + PROP_USER
                  + " / "
                  + ENV_USER
                  + ") is missing.");
        }
        String externalPassword = firstConfiguredNullable(PROP_PASSWORD, ENV_PASSWORD);
        String serverVersion = probeServerVersion(externalUrl, externalUser, externalPassword);
        LOG.info(
            "Connected to external PostgreSQL integration server [version=" + serverVersion + "].");
        sharedBackend =
            new PostgresBackend(
                true, externalUrl, externalUser, externalPassword, serverVersion, null);
        return sharedBackend;
      }

      if (sharedBackend != null && !sharedBackend.externalMode) {
        return sharedBackend;
      }

      boolean dockerAvailable;
      try {
        dockerAvailable = DockerClientFactory.instance().isDockerAvailable();
      } catch (RuntimeException | LinkageError e) {
        dockerAvailable = false;
      }

      if (!dockerAvailable) {
        String message =
            "No external PostgreSQL configured ("
                + PROP_URL
                + ") and Docker is unavailable for Testcontainers PostgreSQL execution.";
        if (required) {
          throw new IllegalStateException(message + " (" + PROP_REQUIRED + "=true)");
        }
        Assumptions.abort(message);
      }

      String imageName = firstConfigured(PROP_IMAGE, ENV_IMAGE, DEFAULT_PG_IMAGE);
      @SuppressWarnings("resource")
      PostgreSQLContainer<?> container =
          new PostgreSQLContainer<>(DockerImageName.parse(imageName))
              .withDatabaseName("hop_it")
              .withUsername("hop_it_user")
              .withPassword("hop_it_pass");
      try {
        container.start();
      } catch (RuntimeException e) {
        try {
          container.stop();
        } catch (RuntimeException ignored) {
          // Best-effort cleanup
        }
        throw new IllegalStateException(
            "Failed to start PostgreSQL Testcontainer [image=" + imageName + "].");
      }

      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    try {
                      container.stop();
                    } catch (RuntimeException ignored) {
                      // Best-effort container shutdown at JVM exit
                    }
                  },
                  "hop-pg-it-container-shutdown"));

      String serverVersion =
          probeServerVersion(
              container.getJdbcUrl(), container.getUsername(), container.getPassword());
      LOG.info(
          "Started shared PostgreSQL Testcontainer [image="
              + imageName
              + ", version="
              + serverVersion
              + "].");
      sharedBackend =
          new PostgresBackend(
              false,
              container.getJdbcUrl(),
              container.getUsername(),
              container.getPassword(),
              serverVersion,
              container);
      return sharedBackend;
    }
  }

  private static String probeServerVersion(String url, String user, String password) {
    try (Connection conn =
            DriverManager.getConnection(url, user, password != null ? password : "");
        PreparedStatement stmt = conn.prepareStatement("SELECT current_setting('server_version')");
        ResultSet rs = stmt.executeQuery()) {
      if (rs.next()) {
        return rs.getString(1);
      }
      throw new IllegalStateException("PostgreSQL server_version probe returned no rows.");
    } catch (SQLException e) {
      throw new IllegalStateException(
          "Failed to connect to PostgreSQL integration server [SQLState="
              + JdbcHopUserRepository.sanitizeSqlState(e.getSQLState())
              + ", ErrorCode="
              + e.getErrorCode()
              + "].");
    }
  }

  static void awaitCondition(BooleanSupplier condition, long timeoutMillis, String failureMessage) {
    long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (System.nanoTime() < deadlineNanos) {
      if (condition.getAsBoolean()) {
        return;
      }
      try {
        Thread.sleep(25L);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Interrupted while awaiting condition: " + failureMessage);
      }
    }
    if (!condition.getAsBoolean()) {
      throw new AssertionError("Timed out awaiting condition: " + failureMessage);
    }
  }

  static void assertThrowableGraphSanitized(
      Throwable root, PostgresBackend backend, String... extraSecrets) {
    assertNoRawSecretsInThrowableGraph(root, backend, true, extraSecrets);
  }

  static void assertComponentExceptionSanitized(
      Throwable root, PostgresBackend backend, String... extraSecrets) {
    assertNoRawSecretsInThrowableGraph(root, backend, false, extraSecrets);
  }

  private static void assertNoRawSecretsInThrowableGraph(
      Throwable root,
      PostgresBackend backend,
      boolean forbidAnySqlException,
      String... extraSecrets) {
    assertNotNull(root);
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    List<Throwable> stack = new ArrayList<>();
    stack.add(root);

    while (!stack.isEmpty()) {
      Throwable current = stack.remove(stack.size() - 1);
      if (current == null || !visited.add(current)) {
        continue;
      }
      if (forbidAnySqlException) {
        assertFalse(
            current instanceof SQLException,
            "No SQLException may appear in exception graph: " + current.getClass());
        assertNull(current.getCause(), "Exception graph must not expose raw cause");
        assertEquals(
            0, current.getSuppressed().length, "Exception graph must not expose suppressed");
      } else if (current instanceof SQLException sqlEx) {
        assertNull(sqlEx.getNextException(), "Sanitized SQLException must not have nextException");
      }

      String msg = current.getMessage() != null ? current.getMessage() : "";
      assertFalse(msg.contains("jdbc:postgresql://"), "Leaked JDBC URL in message: " + msg);
      if (backend != null) {
        if (backend.jdbcUrl != null && !backend.jdbcUrl.isEmpty()) {
          assertFalse(msg.contains(backend.jdbcUrl), "Leaked backend JDBC URL in message");
        }
        if (backend.password != null && backend.password.length() >= 3) {
          assertFalse(msg.contains(backend.password), "Leaked backend DB password in message");
        }
      }
      for (String secret : extraSecrets) {
        if (secret != null && !secret.isEmpty()) {
          assertFalse(msg.contains(secret), "Leaked secret token in message");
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

  static void closeQuietly(AutoCloseable resource) {
    if (resource != null) {
      try {
        resource.close();
      } catch (Exception ignored) {
        // Best-effort cleanup
      }
    }
  }

  private static String firstConfigured(String propKey, String envKey, String fallback) {
    String propVal = System.getProperty(propKey);
    if (propVal != null && !propVal.isBlank()) {
      return propVal.trim();
    }
    String envVal = System.getenv(envKey);
    if (envVal != null && !envVal.isBlank()) {
      return envVal.trim();
    }
    return fallback;
  }

  private static String firstConfiguredNullable(String propKey, String envKey) {
    String propVal = System.getProperty(propKey);
    if (propVal != null && !propVal.isEmpty()) {
      return propVal;
    }
    String envVal = System.getenv(envKey);
    return (envVal != null) ? envVal : "";
  }

  static final class PostgresBackend {
    final boolean externalMode;
    final String jdbcUrl;
    final String username;
    final String password;
    final String serverVersion;
    final PostgreSQLContainer<?> container;

    PostgresBackend(
        boolean externalMode,
        String jdbcUrl,
        String username,
        String password,
        String serverVersion,
        PostgreSQLContainer<?> container) {
      this.externalMode = externalMode;
      this.jdbcUrl = jdbcUrl;
      this.username = username;
      this.password = (password != null) ? password : "";
      this.serverVersion = serverVersion;
      this.container = container;
    }

    Connection openBaseConnection() throws SQLException {
      return DriverManager.getConnection(jdbcUrl, username, password);
    }

    String buildUrlWithSchema(String schemaName) {
      String sep = jdbcUrl.contains("?") ? "&" : "?";
      return jdbcUrl + sep + "currentSchema=" + schemaName;
    }

    SchemaScope createIsolatedSchema() throws SQLException {
      String schemaName = "it_step29_" + UUID.randomUUID().toString().replace("-", "");
      try (Connection conn = openBaseConnection();
          Statement stmt = conn.createStatement()) {
        stmt.execute("CREATE SCHEMA \"" + schemaName + "\"");
      }
      return new SchemaScope(this, schemaName);
    }
  }

  static final class SchemaScope implements AutoCloseable {
    private final PostgresBackend backend;
    private final String schemaName;
    private final Set<String> extraOwnedSchemas = new LinkedHashSet<>();
    private final List<AppDbPool> trackedPools = new ArrayList<>();

    SchemaScope(PostgresBackend backend, String schemaName) {
      this.backend = backend;
      this.schemaName = schemaName;
    }

    String schemaName() {
      return schemaName;
    }

    String qualifiedUsersTable() {
      return "\"" + schemaName + "\".\"hop_users\"";
    }

    String qualifiedVersionTable() {
      return "\"" + schemaName + "\".\"hop_schema_version\"";
    }

    String jdbcUrl() {
      return backend.buildUrlWithSchema(schemaName);
    }

    String createAdditionalSchema() throws SQLException {
      String extra = "it_step29_" + UUID.randomUUID().toString().replace("-", "");
      try (Connection conn = backend.openBaseConnection();
          Statement stmt = conn.createStatement()) {
        stmt.execute("CREATE SCHEMA \"" + extra + "\"");
      }
      extraOwnedSchemas.add(extra);
      return extra;
    }

    Map<String, String> configProps() {
      return configPropsForSchema(schemaName, Map.of());
    }

    Map<String, String> configProps(Map<String, String> overrides) {
      return configPropsForSchema(schemaName, overrides);
    }

    Map<String, String> configPropsForSchema(String targetSchema, Map<String, String> overrides) {
      Map<String, String> map = new HashMap<>();
      map.put(AppDbConfig.ENV_USER_STORE_MODE, "DATABASE");
      map.put(AppDbConfig.ENV_AUTH_DB_URL, backend.buildUrlWithSchema(targetSchema));
      map.put(AppDbConfig.ENV_AUTH_DB_USER, backend.username);
      map.put(AppDbConfig.ENV_AUTH_DB_PASSWORD, backend.password);
      map.put(AppDbConfig.ENV_AUTH_DB_DRIVER, "org.postgresql.Driver");
      map.put(AppDbConfig.ENV_AUTH_DB_TYPE, "postgresql");
      map.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "1");
      map.put(AppDbConfig.ENV_POOL_MIN_IDLE, "1");
      map.put(AppDbConfig.ENV_POOL_MAX_ACTIVE, "10");
      map.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "5");
      if (overrides != null) {
        map.putAll(overrides);
      }
      return map;
    }

    AppDbConfig appDbConfig() {
      return AppDbConfig.fromMap(configProps());
    }

    AppDbPool newInitializedPool() {
      return newInitializedPoolForSchema(schemaName, Map.of());
    }

    AppDbPool newInitializedPool(Map<String, String> overrides) {
      return newInitializedPoolForSchema(schemaName, overrides);
    }

    AppDbPool newInitializedPoolForSchema(String targetSchema, Map<String, String> overrides) {
      AppDbPool pool =
          new AppDbPool(AppDbConfig.fromMap(configPropsForSchema(targetSchema, overrides)));
      trackedPools.add(pool);
      pool.initialize();
      return pool;
    }

    Connection openSchemaConnection() throws SQLException {
      return DriverManager.getConnection(jdbcUrl(), backend.username, backend.password);
    }

    Connection openSchemaConnection(String targetSchema) throws SQLException {
      return DriverManager.getConnection(
          backend.buildUrlWithSchema(targetSchema), backend.username, backend.password);
    }

    Connection openBaseConnection() throws SQLException {
      return backend.openBaseConnection();
    }

    @Override
    public void close() {
      for (int i = trackedPools.size() - 1; i >= 0; i--) {
        closeQuietly(trackedPools.get(i));
      }
      trackedPools.clear();

      List<String> schemasToDrop = new ArrayList<>();
      schemasToDrop.add(schemaName);
      schemasToDrop.addAll(extraOwnedSchemas);

      try (Connection conn = backend.openBaseConnection();
          Statement stmt = conn.createStatement()) {
        for (String schema : schemasToDrop) {
          stmt.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
      } catch (SQLException e) {
        LOG.warning(
            "Failed to drop isolated PostgreSQL IT schema [SQLState="
                + JdbcHopUserRepository.sanitizeSqlState(e.getSQLState())
                + ", ErrorCode="
                + e.getErrorCode()
                + "].");
      }
    }
  }
}
