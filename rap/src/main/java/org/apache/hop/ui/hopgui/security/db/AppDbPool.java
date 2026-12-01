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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.tomcat.jdbc.pool.DataSource;
import org.apache.tomcat.jdbc.pool.PoolConfiguration;
import org.apache.tomcat.jdbc.pool.PoolProperties;

/**
 * Encapsulates the Tomcat JDBC {@link DataSource} lifecycle for application database access.
 *
 * <p>Provides startup retry-budget handling, thread-safe lifecycle guards, deadlock-free shutdown,
 * and strict credential redaction in all logs and exception diagnostics.
 *
 * <p>Note on timeout semantics: {@code startupRetryTimeoutSeconds} enforces a monotonic
 * retry-initiation budget (no new attempt or backoff sleep starts at or after the deadline). An
 * already in-flight physical JDBC driver {@code connect()} call cannot be preemptively aborted by
 * pool-level {@code maxWait}; if it completes after the deadline, initialization fails cleanly
 * after the driver call returns.
 */
public class AppDbPool implements AutoCloseable {

  /** Lifecycle states of {@link AppDbPool}. {@link #CLOSED} is strictly terminal. */
  public enum LifecycleState {
    UNINITIALIZED,
    INITIALIZING,
    INITIALIZED,
    FAILED,
    CLOSED
  }

  /** Injectable sleep strategy enabling deterministic startup-timeout unit tests. */
  @FunctionalInterface
  public interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  private static final Logger LOG = Logger.getLogger(AppDbPool.class.getName());

  static final long DEFAULT_RETRY_BACKOFF_MS = 2000L;
  private static final long MIN_REMAINING_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
  private static final Pattern VALID_SQLSTATE_PATTERN = Pattern.compile("[0-9A-Z]{5}");
  private static final Set<String> ALLOWED_DB_TYPES =
      Set.of("postgresql", "mysql", "mariadb", "oracle", "sqlserver", "h2", "sqlite");

  private final AppDbConfig config;
  private final LongSupplier nanoTimeSupplier;
  private final Sleeper sleeper;
  private final long backoffMillis;
  private final String safeDbType;
  private final PoolProperties poolProperties;

  private final Object lifecycleLock = new Object();
  private volatile LifecycleState state = LifecycleState.UNINITIALIZED;
  private DataSource dataSource;

  /**
   * Creates a new {@link AppDbPool} for the supplied validated configuration.
   *
   * @param config validated configuration in {@link AppDbConfig.UserStoreMode#DATABASE} mode
   * @throws AppDbException if config is null or configured for FILE mode
   */
  public AppDbPool(AppDbConfig config) {
    this(config, System::nanoTime, Thread::sleep, DEFAULT_RETRY_BACKOFF_MS);
  }

  /**
   * Package-private constructor accepting injectable clock and sleeper hooks for deterministic
   * tests.
   */
  AppDbPool(
      AppDbConfig config, LongSupplier nanoTimeSupplier, Sleeper sleeper, long backoffMillis) {
    if (config == null) {
      throw new AppDbException("AppDbConfig cannot be null.");
    }
    if (!config.isDatabaseMode()) {
      throw new AppDbException("Cannot create AppDbPool when storage mode is FILE.");
    }
    if (nanoTimeSupplier == null) {
      throw new AppDbException("Monotonic time supplier cannot be null.");
    }
    if (sleeper == null) {
      throw new AppDbException("Sleeper cannot be null.");
    }
    this.config = config;
    this.nanoTimeSupplier = nanoTimeSupplier;
    this.sleeper = sleeper;
    this.backoffMillis = Math.max(1L, backoffMillis);
    this.safeDbType = sanitizeDatabaseType(config.getDatabaseType());
    this.poolProperties = createPoolProperties(config);
    this.dataSource = createDataSource(this.poolProperties);
  }

  /** Package-private factory seam allowing deterministic shutdown instrumentation in tests. */
  DataSource createDataSource(PoolProperties properties) {
    return new DataSource(properties);
  }

  /**
   * Establishes and validates the initial connection within the configured startup retry budget.
   *
   * <p>Idempotent if already {@link LifecycleState#INITIALIZED}.
   *
   * @throws AppDbException if initialization fails, times out, is interrupted, or the pool is
   *     closed
   */
  public void initialize() throws AppDbException {
    DataSource activeDataSource;
    synchronized (lifecycleLock) {
      if (state == LifecycleState.INITIALIZED) {
        return;
      }
      if (state == LifecycleState.CLOSED) {
        throw new AppDbException("Database connection pool is closed.");
      }
      if (state == LifecycleState.INITIALIZING) {
        throw new AppDbException("Database connection pool initialization is already in progress.");
      }
      if (state == LifecycleState.FAILED || this.dataSource == null) {
        throw new AppDbException(
            "Database connection pool is in FAILED state and cannot be reused.");
      }
      state = LifecycleState.INITIALIZING;
      activeDataSource = this.dataSource;
    }

    int timeoutSeconds = config.getStartupRetryTimeoutSeconds();
    long timeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds);
    long deadlineNanos = nanoTimeSupplier.getAsLong() + timeoutNanos;
    SQLException lastException = null;

    try {
      while (true) {
        if (isClosed()) {
          throw new AppDbException("Database connection pool was closed during initialization.");
        }
        if (Thread.currentThread().isInterrupted()) {
          throw new InterruptedException("Interrupted before database connection attempt.");
        }

        long remainingBeforeAttempt = deadlineNanos - nanoTimeSupplier.getAsLong();
        if (remainingBeforeAttempt < MIN_REMAINING_NANOS) {
          break;
        }

        boolean postDeadlineCompletion = false;
        boolean attemptValidated = false;
        boolean connectionBorrowed = false;
        boolean closedDuringAttempt = false;
        try (Connection conn = activeDataSource.getConnection()) {
          connectionBorrowed = true;
          if (isClosed()) {
            closedDuringAttempt = true;
          } else {
            validateConnection(conn);
            if (isClosed()) {
              closedDuringAttempt = true;
            } else if (nanoTimeSupplier.getAsLong() >= deadlineNanos) {
              postDeadlineCompletion = true;
            } else {
              attemptValidated = true;
            }
          }
        } catch (SQLException e) {
          lastException = e;
          attemptValidated = false;
          if (connectionBorrowed) {
            purgeDataSourceQuietly(activeDataSource);
          }
        }

        if (closedDuringAttempt || isClosed()) {
          throw new AppDbException("Database connection pool was closed during initialization.");
        }

        if (attemptValidated) {
          boolean transitioned;
          synchronized (lifecycleLock) {
            if (state == LifecycleState.INITIALIZING && this.dataSource == activeDataSource) {
              state = LifecycleState.INITIALIZED;
              transitioned = true;
            } else {
              transitioned = false;
            }
          }
          if (!transitioned) {
            throw new AppDbException("Database connection pool was closed during initialization.");
          }
          return;
        }

        if (postDeadlineCompletion) {
          break;
        }

        long remainingAfterAttempt = deadlineNanos - nanoTimeSupplier.getAsLong();
        if (remainingAfterAttempt < MIN_REMAINING_NANOS) {
          break;
        }

        long sleepMs =
            Math.min(backoffMillis, TimeUnit.NANOSECONDS.toMillis(remainingAfterAttempt));
        if (sleepMs < 1L) {
          break;
        }

        String sqlState =
            (lastException != null) ? sanitizeSqlState(lastException.getSQLState()) : "UNKNOWN";
        int errorCode = (lastException != null) ? lastException.getErrorCode() : 0;
        LOG.warning(
            String.format(
                "Database startup connection attempt failed [type=%s, SQLState=%s, ErrorCode=%d]. "
                    + "Retrying after %d ms...",
                safeDbType, sqlState, errorCode, sleepMs));

        sleeper.sleep(sleepMs);
      }

      DataSource dsToClose = detachDataSourceForFailureCleanup();
      closeDataSourceQuietly(dsToClose);
      if (isClosed()) {
        throw new AppDbException("Database connection pool was closed during initialization.");
      }
      throw createSanitizedStartupTimeoutException(timeoutSeconds, lastException);

    } catch (AppDbException e) {
      DataSource dsToClose = detachDataSourceForFailureCleanup();
      closeDataSourceQuietly(dsToClose);
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      DataSource dsToClose = detachDataSourceForFailureCleanup();
      closeDataSourceQuietly(dsToClose);
      if (isClosed()) {
        throw new AppDbException("Database connection pool was closed during initialization.");
      }
      throw new AppDbException("Database connection pool initialization was interrupted.");
    } catch (RuntimeException e) {
      DataSource dsToClose = detachDataSourceForFailureCleanup();
      closeDataSourceQuietly(dsToClose);
      if (isClosed()) {
        throw new AppDbException("Database connection pool was closed during initialization.");
      }
      throw new AppDbException("Unexpected error during database connection pool initialization.");
    }
  }

  /**
   * Acquires a connection from the initialized pool without holding lifecycle locks during pool
   * borrowing.
   *
   * <p>Re-verifies after borrowing that the pool remains {@link LifecycleState#INITIALIZED} with
   * the same active {@link DataSource}; if shutdown occurred concurrently, the borrowed connection
   * is closed immediately and {@link AppDbException} is thrown.
   *
   * @return active {@link Connection}
   * @throws AppDbException if the pool is uninitialized, failed, closed, or acquisition fails
   */
  public Connection getConnection() throws AppDbException {
    DataSource ds;
    synchronized (lifecycleLock) {
      if (state == LifecycleState.CLOSED) {
        throw new AppDbException("Database connection pool is closed.");
      }
      if (state != LifecycleState.INITIALIZED || this.dataSource == null) {
        throw new AppDbException(
            "Database connection pool is not initialized. Call initialize() first.");
      }
      ds = this.dataSource;
    }

    Connection conn;
    try {
      conn = ds.getConnection();
    } catch (SQLException e) {
      if (isClosed()) {
        throw new AppDbException("Database connection pool is closed.");
      }
      throw createSanitizedAcquireException(e);
    } catch (RuntimeException e) {
      if (isClosed()) {
        throw new AppDbException("Database connection pool is closed.");
      }
      throw new AppDbException("Unexpected error while acquiring database connection from pool.");
    }

    boolean validHandoff;
    synchronized (lifecycleLock) {
      validHandoff = (state == LifecycleState.INITIALIZED && this.dataSource == ds);
    }
    if (!validHandoff) {
      closeConnectionQuietly(conn);
      if (isClosed()) {
        throw new AppDbException("Database connection pool is closed.");
      }
      throw new AppDbException("Database connection pool is no longer available.");
    }
    return conn;
  }

  /**
   * Transitions the pool permanently to {@link LifecycleState#CLOSED} and releases underlying pool
   * resources outside {@code lifecycleLock}. Idempotent across concurrent invocations.
   */
  @Override
  public void close() {
    DataSource dsToClose;
    synchronized (lifecycleLock) {
      state = LifecycleState.CLOSED;
      dsToClose = this.dataSource;
      this.dataSource = null;
    }
    closeDataSourceQuietly(dsToClose);
  }

  public boolean isInitialized() {
    return state == LifecycleState.INITIALIZED;
  }

  public boolean isClosed() {
    return state == LifecycleState.CLOSED;
  }

  public LifecycleState getState() {
    return state;
  }

  PoolConfiguration getPoolPropertiesForTest() {
    return poolProperties;
  }

  private DataSource detachDataSourceForFailureCleanup() {
    synchronized (lifecycleLock) {
      if (state != LifecycleState.CLOSED) {
        state = LifecycleState.FAILED;
      }
      DataSource ds = this.dataSource;
      this.dataSource = null;
      return ds;
    }
  }

  private void validateConnection(Connection conn) throws SQLException {
    String query = config.getValidationQuery();
    if (query == null || query.isBlank()) {
      if (!conn.isValid(5)) {
        throw new SQLException("Connection validation failed", "08001");
      }
      return;
    }
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(query)) {
      // Query execution confirms live database connectivity
    }
  }

  private AppDbException createSanitizedStartupTimeoutException(
      int timeoutSeconds, SQLException raw) {
    String sqlState = (raw != null) ? sanitizeSqlState(raw.getSQLState()) : "UNKNOWN";
    int errorCode = (raw != null) ? raw.getErrorCode() : 0;
    SQLException safeCause =
        new SQLException("Database startup connection failure", sqlState, errorCode);
    return new AppDbException(
        String.format(
            "Failed to establish initial database connection [type=%s, SQLState=%s, ErrorCode=%d]: "
                + "Startup retry budget expired (configured timeout: %ds)",
            safeDbType, sqlState, errorCode, timeoutSeconds),
        safeCause);
  }

  private AppDbException createSanitizedAcquireException(SQLException raw) {
    String sqlState = (raw != null) ? sanitizeSqlState(raw.getSQLState()) : "UNKNOWN";
    int errorCode = (raw != null) ? raw.getErrorCode() : 0;
    SQLException safeCause =
        new SQLException("Database connection acquisition failure", sqlState, errorCode);
    return new AppDbException(
        String.format(
            "Failed to acquire database connection from pool [type=%s, SQLState=%s, ErrorCode=%d]",
            safeDbType, sqlState, errorCode),
        safeCause);
  }

  static String sanitizeSqlState(String rawSqlState) {
    if (rawSqlState != null && VALID_SQLSTATE_PATTERN.matcher(rawSqlState).matches()) {
      return rawSqlState;
    }
    return "UNKNOWN";
  }

  static String sanitizeDatabaseType(String rawDbType) {
    if (rawDbType == null || rawDbType.isBlank()) {
      return "unknown";
    }
    String normalized = rawDbType.trim().toLowerCase(Locale.ROOT);
    return ALLOWED_DB_TYPES.contains(normalized) ? normalized : "unknown";
  }

  private static PoolProperties createPoolProperties(AppDbConfig config) {
    PoolProperties props = new PoolProperties();
    props.setUrl(config.getUrl());
    props.setDriverClassName(config.getDriverClassName());
    props.setUsername(config.getUser());
    props.setPassword(config.getPassword());
    props.setMaxActive(config.getMaxActive());
    props.setInitialSize(config.getInitialSize());
    props.setMinIdle(config.getMinIdle());
    props.setMaxIdle(config.getMaxActive());
    props.setMaxWait((int) config.getMaxWaitMillis());
    props.setValidationInterval(config.getValidationIntervalMillis());
    props.setTestOnBorrow(config.isTestOnBorrow());
    props.setValidationQuery(config.getValidationQuery());
    props.setJmxEnabled(false);
    props.setFairQueue(true);
    props.setLogValidationErrors(false);
    props.setLogAbandoned(false);
    props.setIgnoreExceptionOnPreLoad(true);
    return props;
  }

  private static void purgeDataSourceQuietly(DataSource ds) {
    if (ds != null) {
      try {
        ds.purge();
      } catch (Exception ignored) {
        // Best-effort purge of failed validation connection
      }
    }
  }

  private static void closeDataSourceQuietly(DataSource ds) {
    if (ds != null) {
      try {
        ds.close(true);
      } catch (Exception ignored) {
        // Best-effort cleanup
      }
    }
  }

  private static void closeConnectionQuietly(Connection conn) {
    if (conn != null) {
      try {
        conn.close();
      } catch (Exception ignored) {
        // Best-effort leak prevention
      }
    }
  }
}
