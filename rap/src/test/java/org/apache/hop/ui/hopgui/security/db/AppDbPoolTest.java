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

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.tomcat.jdbc.pool.DataSource;
import org.apache.tomcat.jdbc.pool.PoolConfiguration;
import org.apache.tomcat.jdbc.pool.PoolProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class AppDbPoolTest {

  private final List<String> registeredUrls = new ArrayList<>();

  @AfterEach
  void cleanupRegistry() {
    for (String url : registeredUrls) {
      StubJdbcDriver.unregister(url);
    }
    registeredUrls.clear();
  }

  private String uniqueTestUrl() {
    String url = "jdbc:postgresql://localhost:5432/hop_test_" + UUID.randomUUID();
    registeredUrls.add(url);
    return url;
  }

  private Map<String, String> baseDbProps(String url) {
    Map<String, String> map = new HashMap<>();
    map.put(AppDbConfig.ENV_USER_STORE_MODE, "DATABASE");
    map.put(AppDbConfig.ENV_AUTH_DB_URL, url);
    map.put(AppDbConfig.ENV_AUTH_DB_USER, "hop_user");
    map.put(AppDbConfig.ENV_AUTH_DB_PASSWORD, "hop_pass");
    map.put(AppDbConfig.ENV_AUTH_DB_DRIVER, StubJdbcDriver.class.getName());
    return map;
  }

  // =========================================================================
  // Configuration Mapping & FILE Mode Guards
  // =========================================================================

  @Test
  void testConfigurationMapping() {
    String url = uniqueTestUrl();
    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_MAX_ACTIVE, "12");
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "4");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "3");
    props.put(AppDbConfig.ENV_POOL_MAX_WAIT_MS, "2500");
    props.put(AppDbConfig.ENV_POOL_VALIDATION_INTERVAL_MS, "15000");
    props.put(AppDbConfig.ENV_POOL_TEST_ON_BORROW, "false");
    props.put(AppDbConfig.ENV_POOL_VALIDATION_QUERY, "SELECT 42");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "20");

    AppDbConfig config = AppDbConfig.fromMap(props);
    try (AppDbPool pool = new AppDbPool(config)) {
      assertEquals(AppDbPool.LifecycleState.UNINITIALIZED, pool.getState());
      assertFalse(pool.isInitialized());
      assertFalse(pool.isClosed());

      PoolConfiguration poolConfig = pool.getPoolPropertiesForTest();
      assertEquals(url, poolConfig.getUrl());
      assertEquals(StubJdbcDriver.class.getName(), poolConfig.getDriverClassName());
      assertEquals("hop_user", poolConfig.getUsername());
      assertEquals("hop_pass", poolConfig.getPassword());
      assertEquals(12, poolConfig.getMaxActive());
      assertEquals(4, poolConfig.getInitialSize());
      assertEquals(3, poolConfig.getMinIdle());
      assertEquals(12, poolConfig.getMaxIdle());
      assertEquals(2500, poolConfig.getMaxWait());
      assertEquals(15000L, poolConfig.getValidationInterval());
      assertFalse(poolConfig.isTestOnBorrow());
      assertEquals("SELECT 42", poolConfig.getValidationQuery());
      assertFalse(poolConfig.isJmxEnabled());
      assertTrue(poolConfig.isFairQueue());
      assertFalse(poolConfig.getLogValidationErrors());
      assertFalse(poolConfig.isLogAbandoned());
      assertTrue(poolConfig.isIgnoreExceptionOnPreLoad());
    }
  }

  @Test
  void testNullConfigAndFileModeRejectedImmediately() {
    AppDbException nullEx = assertThrows(AppDbException.class, () -> new AppDbPool(null));
    assertTrue(nullEx.getMessage().contains("cannot be null"));

    AppDbConfig fileConfig = AppDbConfig.fromMap(Map.of());
    assertTrue(fileConfig.isFileMode());
    AppDbException fileEx = assertThrows(AppDbException.class, () -> new AppDbPool(fileConfig));
    assertTrue(fileEx.getMessage().contains("storage mode is FILE"));
  }

  // =========================================================================
  // Initialization, Validation & Runtime Connection Acquisition
  // =========================================================================

  @Test
  void testSuccessfulInitializationAndConnectionAcquisition() throws Exception {
    String url = uniqueTestUrl();
    List<StubConnectionHandle> createdConnections = Collections.synchronizedList(new ArrayList<>());
    StubJdbcDriver.register(
        url,
        () -> {
          StubConnectionHandle handle = new StubConnectionHandle(false);
          createdConnections.add(handle);
          return handle.proxy;
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_POOL_VALIDATION_QUERY, "SELECT 42");
    AppDbConfig config = AppDbConfig.fromMap(props);

    try (AppDbPool pool = new AppDbPool(config)) {
      pool.initialize();
      assertTrue(pool.isInitialized());
      assertEquals(AppDbPool.LifecycleState.INITIALIZED, pool.getState());

      // Validation query executed during initialize()
      assertFalse(createdConnections.isEmpty());
      assertTrue(createdConnections.get(0).executedQueries.contains("SELECT 42"));

      // Idempotent second initialize() does not re-fail or reset state
      pool.initialize();
      assertEquals(AppDbPool.LifecycleState.INITIALIZED, pool.getState());

      try (Connection conn = pool.getConnection()) {
        assertNotNull(conn);
        assertFalse(conn.isClosed());
      }
    }

    // All underlying physical connections are closed when pool closes
    for (StubConnectionHandle handle : createdConnections) {
      assertTrue(handle.closed.get());
    }
  }

  @Test
  void testValidationFailureDuringInitializeClosesConnectionAndRetries() {
    String url = uniqueTestUrl();
    List<StubConnectionHandle> createdConnections = Collections.synchronizedList(new ArrayList<>());
    AtomicInteger attempts = new AtomicInteger();

    StubJdbcDriver.register(
        url,
        () -> {
          int current = attempts.incrementAndGet();
          StubConnectionHandle handle = new StubConnectionHandle(current <= 2);
          createdConnections.add(handle);
          return handle.proxy;
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_POOL_TEST_ON_BORROW, "false");

    FakeClock clock = new FakeClock();
    try (AppDbPool pool = new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L)) {
      pool.initialize();
      assertTrue(pool.isInitialized());
      assertEquals(3, attempts.get());
      assertEquals(2, clock.getSleepCalls());
      assertEquals(3, createdConnections.size());
    }

    for (StubConnectionHandle handle : createdConnections) {
      assertTrue(handle.closed.get());
    }
  }

  // =========================================================================
  // Startup Retry Budget, Deterministic FakeClock & Interrupt Handling
  // =========================================================================

  @Test
  void testTransientFailureAndSuccessfulRecovery() {
    String url = uniqueTestUrl();
    AtomicInteger attempts = new AtomicInteger();

    StubJdbcDriver.register(
        url,
        () -> {
          int attempt = attempts.incrementAndGet();
          if (attempt < 3) {
            throw new SQLException("Transient connection refused", "08001", 1001);
          }
          return new StubConnectionHandle(false).proxy;
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "30");

    FakeClock clock = new FakeClock();
    try (AppDbPool pool = new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L)) {
      pool.initialize();
      assertTrue(pool.isInitialized());
      assertEquals(3, attempts.get());
      assertEquals(2, clock.getSleepCalls());
    }
  }

  @Test
  void testStartupTimeoutExhaustionDeterministicAndWording() {
    String url = uniqueTestUrl();
    AtomicInteger attempts = new AtomicInteger();
    AtomicInteger dsCloseCount = new AtomicInteger();

    StubJdbcDriver.register(
        url,
        () -> {
          attempts.incrementAndGet();
          throw new SQLException("Connection refused", "08001", 5001);
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "30");

    FakeClock clock = new FakeClock();
    AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(properties, dsCloseCount, null, null);
          }
        };

    AppDbException ex = assertThrows(AppDbException.class, pool::initialize);
    assertEquals(AppDbPool.LifecycleState.FAILED, pool.getState());
    assertEquals(15, attempts.get());
    assertEquals(15, clock.getSleepCalls()); // 0..28s: 15 attempts, 15 x 2s sleeps reaching 30s
    assertEquals(1, dsCloseCount.get());

    // Exact retry-budget wording without implying hard wall-clock termination
    assertTrue(ex.getMessage().contains("Startup retry budget expired (configured timeout: 30s)"));
    assertFalse(ex.getMessage().contains("within 30s startup timeout"));

    // Subsequent close transitions FAILED -> CLOSED without double-closing DataSource
    pool.close();
    assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
    assertEquals(1, dsCloseCount.get());
  }

  @Test
  void testAttemptStartingBeforeDeadlineFailingAfterDeadline() {
    String url = uniqueTestUrl();
    AtomicInteger attempts = new AtomicInteger();
    FakeClock clock = new FakeClock();

    StubJdbcDriver.register(
        url,
        () -> {
          attempts.incrementAndGet();
          clock.advanceSeconds(31); // Attempt started before deadline (0s) and fails after (31s)
          throw new SQLException("Timed out after long TCP hang", "08006", 777);
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "30");

    try (AppDbPool pool = new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L)) {
      AppDbException ex = assertThrows(AppDbException.class, pool::initialize);
      assertEquals(AppDbPool.LifecycleState.FAILED, pool.getState());
      assertEquals(1, attempts.get());
      assertEquals(0, clock.getSleepCalls()); // Never sleeps or starts new attempt after deadline
      assertTrue(
          ex.getMessage().contains("Startup retry budget expired (configured timeout: 30s)"));
    }
  }

  @Test
  void testAttemptStartingBeforeDeadlineSucceedingAfterDeadlineClosesConnectionAndFails() {
    String url = uniqueTestUrl();
    AtomicInteger attempts = new AtomicInteger();
    FakeClock clock = new FakeClock();
    StubConnectionHandle lateHandle = new StubConnectionHandle(false);

    StubJdbcDriver.register(
        url,
        () -> {
          attempts.incrementAndGet();
          clock.advanceSeconds(31); // Attempt completes past deadline (31s > 30s)
          return lateHandle.proxy;
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "30");

    try (AppDbPool pool = new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L)) {
      AppDbException ex = assertThrows(AppDbException.class, pool::initialize);
      assertEquals(AppDbPool.LifecycleState.FAILED, pool.getState());
      assertEquals(1, attempts.get());
      assertEquals(0, clock.getSleepCalls());
      assertTrue(lateHandle.closed.get());
      assertTrue(
          ex.getMessage().contains("Startup retry budget expired (configured timeout: 30s)"));
    }
  }

  @Test
  void testStartupDeadlineBoundaryExactExpirationCleansUpAndFails() {
    String url = uniqueTestUrl();
    AtomicInteger attempts = new AtomicInteger();
    AtomicInteger dsCloseCount = new AtomicInteger();
    FakeClock clock = new FakeClock();
    StubConnectionHandle boundaryHandle = new StubConnectionHandle(false);

    StubJdbcDriver.register(
        url,
        () -> {
          attempts.incrementAndGet();
          clock.advanceSeconds(30); // Completes at exact deadline (now == deadlineNanos)
          return boundaryHandle.proxy;
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "30");

    try (AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(properties, dsCloseCount, null, null);
          }
        }) {
      AppDbException ex = assertThrows(AppDbException.class, pool::initialize);
      assertFalse(pool.isInitialized());
      assertEquals(AppDbPool.LifecycleState.FAILED, pool.getState());
      assertEquals(1, attempts.get());
      assertEquals(0, clock.getSleepCalls());
      assertTrue(boundaryHandle.closed.get());
      assertEquals(1, dsCloseCount.get());
      assertTrue(
          ex.getMessage().contains("Startup retry budget expired (configured timeout: 30s)"));
    }
  }

  @Test
  void testValidationConnectionCloseFailureDoesNotTransitionToInitializedAndRetriesCleanly() {
    String url = uniqueTestUrl();
    List<StubConnectionHandle> handles = Collections.synchronizedList(new ArrayList<>());
    StubJdbcDriver.register(
        url,
        () -> {
          StubConnectionHandle handle = new StubConnectionHandle(false);
          handles.add(handle);
          return handle.proxy;
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "10");

    AtomicInteger borrowCalls = new AtomicInteger();
    FakeClock clock = new FakeClock();
    try (AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new DataSource(properties) {
              @Override
              public Connection getConnection() throws SQLException {
                Connection real = super.getConnection();
                int call = borrowCalls.incrementAndGet();
                if (call == 1) {
                  return wrapCloseThrowingConnection(real, "08003", 888);
                }
                return real;
              }
            };
          }
        }) {
      pool.initialize();
      assertTrue(pool.isInitialized());
      assertEquals(AppDbPool.LifecycleState.INITIALIZED, pool.getState());
      assertEquals(2, borrowCalls.get());
      assertEquals(1, clock.getSleepCalls());
    }

    for (StubConnectionHandle handle : handles) {
      assertTrue(handle.closed.get());
    }
  }

  @Test
  void testValidationConnectionCloseFailureExhaustingBudgetNeverTransitionsToInitialized() {
    String url = uniqueTestUrl();
    StubConnectionHandle handle = new StubConnectionHandle(false);
    StubJdbcDriver.register(url, () -> handle.proxy);

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "4");

    AtomicInteger dsCloseCount = new AtomicInteger();
    AtomicInteger borrowCalls = new AtomicInteger();
    FakeClock clock = new FakeClock();
    try (AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(properties, dsCloseCount, null, null) {
              @Override
              public Connection getConnection() throws SQLException {
                borrowCalls.incrementAndGet();
                return wrapCloseThrowingConnection(super.getConnection(), "08003", 888);
              }
            };
          }
        }) {
      AppDbException ex = assertThrows(AppDbException.class, pool::initialize);
      assertFalse(pool.isInitialized());
      assertEquals(AppDbPool.LifecycleState.FAILED, pool.getState());
      assertEquals(2, borrowCalls.get());
      assertEquals(1, dsCloseCount.get());
      assertTrue(ex.getMessage().contains("SQLState=08003"));
      assertTrue(ex.getMessage().contains("ErrorCode=888"));
    }

    assertTrue(handle.closed.get());
  }

  private static Connection wrapCloseThrowingConnection(
      Connection delegate, String sqlState, int errorCode) {
    return (Connection)
        Proxy.newProxyInstance(
            AppDbPoolTest.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (p, method, args) -> {
              if ("close".equals(method.getName())) {
                try {
                  delegate.close();
                } catch (SQLException ignored) {
                  // Underlying return/release completed
                }
                throw new SQLException("Validation close failure", sqlState, errorCode);
              }
              return method.invoke(delegate, args);
            });
  }

  @Test
  void testSubMillisecondRemainingTimeAvoidsBusySpin() {
    String url = uniqueTestUrl();
    AtomicInteger attempts = new AtomicInteger();
    FakeClock clock = new FakeClock();

    StubJdbcDriver.register(
        url,
        () -> {
          attempts.incrementAndGet();
          // Advance to 500 microseconds before 5s deadline -> remaining < 1ms
          clock.setNanos(TimeUnit.SECONDS.toNanos(5) - TimeUnit.MICROSECONDS.toNanos(500));
          throw new SQLException("Transient error", "08001");
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "5");

    try (AppDbPool pool = new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L)) {
      assertThrows(AppDbException.class, pool::initialize);
      assertEquals(1, attempts.get());
      assertEquals(0, clock.getSleepCalls()); // Broke cleanly without sleeping or busy spinning
    }
  }

  @Test
  void testInterruptedExceptionRestoresFlagAndAborts() {
    String url = uniqueTestUrl();
    AtomicInteger dsCloseCount = new AtomicInteger();
    StubJdbcDriver.register(
        url,
        () -> {
          throw new SQLException("DB unavailable", "08001");
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");

    FakeClock clock = new FakeClock();
    AppDbPool.Sleeper interruptingSleeper =
        millis -> {
          throw new InterruptedException("simulated external interrupt secret=xyz");
        };

    try (AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props), clock, interruptingSleeper, 2000L) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(properties, dsCloseCount, null, null);
          }
        }) {
      AppDbException ex = assertThrows(AppDbException.class, pool::initialize);
      assertTrue(Thread.currentThread().isInterrupted());
      assertEquals(AppDbPool.LifecycleState.FAILED, pool.getState());
      assertEquals(1, dsCloseCount.get());
      assertFalse(ex.getMessage().contains("secret=xyz"));
      assertNull(ex.getCause());
    } finally {
      Thread.interrupted(); // Clear interrupt flag for test runner hygiene
    }
  }

  // =========================================================================
  // Database Type Allowlist, SQLState Validation & Strict Credential Protection
  // =========================================================================

  @Test
  void testDatabaseTypeAllowlistNormalization() {
    assertEquals("postgresql", AppDbPool.sanitizeDatabaseType("PostgreSQL"));
    assertEquals("postgresql", AppDbPool.sanitizeDatabaseType("  postgresql  "));
    assertEquals("mysql", AppDbPool.sanitizeDatabaseType("MySQL"));
    assertEquals("unknown", AppDbPool.sanitizeDatabaseType(null));
    assertEquals("unknown", AppDbPool.sanitizeDatabaseType("   "));
    assertEquals("unknown", AppDbPool.sanitizeDatabaseType("postgresql://user:pass@host/db"));
    assertEquals("unknown", AppDbPool.sanitizeDatabaseType("custom-vendor-db"));
  }

  @Test
  void testSqlStateValidationNormalization() {
    assertEquals("08001", AppDbPool.sanitizeSqlState("08001"));
    assertEquals("28P01", AppDbPool.sanitizeSqlState("28P01"));
    assertEquals("HY000", AppDbPool.sanitizeSqlState("HY000"));

    assertEquals("UNKNOWN", AppDbPool.sanitizeSqlState(null));
    assertEquals("UNKNOWN", AppDbPool.sanitizeSqlState(""));
    assertEquals("UNKNOWN", AppDbPool.sanitizeSqlState("0800"));
    assertEquals("UNKNOWN", AppDbPool.sanitizeSqlState("080012"));
    assertEquals("UNKNOWN", AppDbPool.sanitizeSqlState("08001 "));
    assertEquals("UNKNOWN", AppDbPool.sanitizeSqlState("abcde"));
    assertEquals("UNKNOWN", AppDbPool.sanitizeSqlState("08-01"));
    assertEquals("UNKNOWN", AppDbPool.sanitizeSqlState("08001 password=secret"));
  }

  @Test
  void testCompleteCredentialRedactionForUsernameAndPasswordInExceptionsAndLogs() {
    String sensitiveUrl =
        "jdbc:postgresql://secretAdminUser:superSecretPass@dbhost:5432/hop"
            + "?user=queryAdmin&password=queryPass";
    registeredUrls.add(sensitiveUrl);

    // Custom driver exception embedding secrets in message and private fields
    class SensitiveDriverException extends SQLException {
      @SuppressWarnings("unused")
      private final String internalSecretPayload = "internalPrivateKey=abc12345";

      SensitiveDriverException(String reason, String sqlState, int vendorCode) {
        super(reason, sqlState, vendorCode);
      }
    }

    AtomicInteger attempts = new AtomicInteger();
    StubJdbcDriver.register(
        sensitiveUrl,
        () -> {
          int attempt = attempts.incrementAndGet();
          if (attempt == 1) {
            throw new SensitiveDriverException(
                "FATAL: password authentication failed for user \"secretAdminUser\" "
                    + "at jdbc:postgresql://secretAdminUser:superSecretPass@dbhost:5432/hop",
                "28P01",
                4242);
          }
          throw new SensitiveDriverException(
              "Connection error with queryPass and rawSecretToken", "invalid-sql-state!", 9001);
        });

    Map<String, String> props = baseDbProps(sensitiveUrl);
    props.put(AppDbConfig.ENV_AUTH_DB_USER, "secretAdminUser");
    props.put(AppDbConfig.ENV_AUTH_DB_PASSWORD, "superSecretPass");
    props.put(AppDbConfig.ENV_AUTH_DB_TYPE, "injected_secret_type");
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "4");

    Logger poolLogger = Logger.getLogger(AppDbPool.class.getName());
    List<LogRecord> capturedLogs = Collections.synchronizedList(new ArrayList<>());
    Handler captureHandler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            capturedLogs.add(record);
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    poolLogger.addHandler(captureHandler);

    try {
      FakeClock clock = new FakeClock();
      try (AppDbPool pool = new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L)) {
        AppDbException ex = assertThrows(AppDbException.class, pool::initialize);

        // Verify valid startup exception metadata preserved while secrets are omitted
        assertTrue(ex.getMessage().contains("type=unknown"));
        assertTrue(ex.getMessage().contains("SQLState=UNKNOWN"));
        assertTrue(ex.getMessage().contains("ErrorCode=9001"));

        // Verify neither username, password, URL, nor raw driver text is present in exception/cause
        assertNotContainsSensitiveData(ex.getMessage());
        assertNotNull(ex.getCause());
        assertEquals(
            SQLException.class, ex.getCause().getClass()); // Never SensitiveDriverException
        SQLException cause = (SQLException) ex.getCause();
        assertEquals("UNKNOWN", cause.getSQLState());
        assertEquals(9001, cause.getErrorCode());
        assertNotContainsSensitiveData(cause.getMessage());

        // Verify captured retry log messages preserved valid first attempt's SQLState/ErrorCode
        // without exposing username, password, or raw driver text
        assertFalse(capturedLogs.isEmpty());
        String firstLog = capturedLogs.get(0).getMessage();
        assertTrue(firstLog.contains("type=unknown"));
        assertTrue(firstLog.contains("SQLState=28P01"));
        assertTrue(firstLog.contains("ErrorCode=4242"));
        for (LogRecord record : capturedLogs) {
          assertNull(record.getThrown()); // Raw driver exception never passed to logger
          assertNotContainsSensitiveData(record.getMessage());
        }
      }
    } finally {
      poolLogger.removeHandler(captureHandler);
    }
  }

  @Test
  void testRuntimeGetConnectionSqlAndRuntimeExceptionSanitization() throws Exception {
    String url = uniqueTestUrl();
    AtomicBoolean failDriverWithSql = new AtomicBoolean(false);
    AtomicBoolean throwRuntimeOnBorrow = new AtomicBoolean(false);
    StubJdbcDriver.register(
        url,
        () -> {
          if (failDriverWithSql.get()) {
            throw new SQLException("FATAL: raw secretPassword=xyz user=admin", "08006", 777);
          }
          return new StubConnectionHandle(false).proxy;
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_POOL_MAX_ACTIVE, "2");
    props.put(AppDbConfig.ENV_POOL_MAX_WAIT_MS, "500");

    try (AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props)) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new DataSource(properties) {
              @Override
              public Connection getConnection() throws SQLException {
                if (throwRuntimeOnBorrow.get()) {
                  throw new IllegalStateException("Unexpected internal secret token=abc123");
                }
                return super.getConnection();
              }
            };
          }
        }) {
      pool.initialize();

      // Hold the pooled initial connection so next getConnection() opens a new physical connection
      try (Connection held = pool.getConnection()) {
        assertNotNull(held);

        failDriverWithSql.set(true);
        AppDbException sqlEx = assertThrows(AppDbException.class, pool::getConnection);
        assertFalse(sqlEx.getMessage().contains("secretPassword"));
        assertFalse(sqlEx.getMessage().contains("admin"));
        assertTrue(sqlEx.getMessage().contains("type=postgresql"));
        assertTrue(sqlEx.getMessage().contains("SQLState=08006"));
        assertTrue(sqlEx.getMessage().contains("ErrorCode=777"));
        assertNotNull(sqlEx.getCause());
        assertEquals(SQLException.class, sqlEx.getCause().getClass());
        assertFalse(sqlEx.getCause().getMessage().contains("secretPassword"));

        throwRuntimeOnBorrow.set(true);
        AppDbException rtEx = assertThrows(AppDbException.class, pool::getConnection);
        assertFalse(rtEx.getMessage().contains("abc123"));
        assertNull(rtEx.getCause());
        assertEquals(
            "Unexpected error while acquiring database connection from pool.", rtEx.getMessage());
      }
    }
  }

  @Test
  void testInitializeUnexpectedRuntimeExceptionSanitized() {
    String url = uniqueTestUrl();
    AtomicInteger dsCloseCount = new AtomicInteger();
    StubJdbcDriver.register(url, () -> new StubConnectionHandle(false).proxy);

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");

    FakeClock clock = new FakeClock();
    try (AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(properties, dsCloseCount, null, null) {
              @Override
              public Connection getConnection() {
                throw new IllegalArgumentException("secretConnectionString=user:pass@host");
              }
            };
          }
        }) {
      AppDbException ex = assertThrows(AppDbException.class, pool::initialize);
      assertEquals(AppDbPool.LifecycleState.FAILED, pool.getState());
      assertEquals(1, dsCloseCount.get());
      assertFalse(ex.getMessage().contains("secretConnectionString"));
      assertNull(ex.getCause());
      assertEquals(
          "Unexpected error during database connection pool initialization.", ex.getMessage());
    }
  }

  // =========================================================================
  // Lifecycle Guards & Deterministic Concurrency Interleavings
  // =========================================================================

  @Test
  void testLifecycleStateGuards() {
    String url = uniqueTestUrl();
    StubJdbcDriver.register(url, () -> new StubConnectionHandle(false).proxy);

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");

    AppDbPool pool = new AppDbPool(AppDbConfig.fromMap(props));
    AppDbException preInit = assertThrows(AppDbException.class, pool::getConnection);
    assertTrue(preInit.getMessage().contains("not initialized"));

    pool.close();
    assertTrue(pool.isClosed());

    AppDbException afterCloseGet = assertThrows(AppDbException.class, pool::getConnection);
    assertTrue(afterCloseGet.getMessage().contains("closed"));

    AppDbException afterCloseInit = assertThrows(AppDbException.class, pool::initialize);
    assertTrue(afterCloseInit.getMessage().contains("closed"));
  }

  @Test
  void testCloseDuringStartupRetryLeavesClosedAsTerminal() throws Exception {
    String url = uniqueTestUrl();
    CountDownLatch inRetrySleep = new CountDownLatch(1);
    CountDownLatch allowSleepExit = new CountDownLatch(1);
    AtomicInteger dsCloseCount = new AtomicInteger();

    StubJdbcDriver.register(
        url,
        () -> {
          throw new SQLException("Not ready", "08001");
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");

    FakeClock clock = new FakeClock();
    AppDbPool.Sleeper blockingSleeper =
        millis -> {
          inRetrySleep.countDown();
          allowSleepExit.await();
        };

    AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props), clock, blockingSleeper, 2000L) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(properties, dsCloseCount, null, null);
          }
        };

    ExecutorService exec = Executors.newSingleThreadExecutor();
    try {
      Future<AppDbException> initFuture =
          exec.submit(() -> assertThrows(AppDbException.class, pool::initialize));

      assertTrue(inRetrySleep.await(5, TimeUnit.SECONDS));
      pool.close();
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
      assertEquals(1, dsCloseCount.get());

      allowSleepExit.countDown();
      AppDbException thrown = initFuture.get(5, TimeUnit.SECONDS);
      assertTrue(thrown.getMessage().contains("closed"));
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
      assertEquals(1, dsCloseCount.get()); // Never double-closed
    } finally {
      exec.shutdownNow();
    }
  }

  @Test
  void testCloseWhileInitializeCleaningUpDoesNotDeadlockOrDoubleClose() throws Exception {
    String url = uniqueTestUrl();
    CountDownLatch cleanupEntered = new CountDownLatch(1);
    CountDownLatch allowCleanupFinish = new CountDownLatch(1);
    AtomicInteger dsCloseCount = new AtomicInteger();

    StubJdbcDriver.register(
        url,
        () -> {
          throw new SQLException("DB down", "08001");
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "2");

    FakeClock clock = new FakeClock();
    AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(
                properties, dsCloseCount, cleanupEntered, allowCleanupFinish);
          }
        };

    ExecutorService exec = Executors.newSingleThreadExecutor();
    try {
      Future<AppDbException> initFuture =
          exec.submit(() -> assertThrows(AppDbException.class, pool::initialize));

      assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS));

      // Call close() from main thread while cleanup is paused inside DataSource.close(true).
      // Must return immediately without blocking on lifecycleLock or ds.close().
      pool.close();
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());

      allowCleanupFinish.countDown();
      initFuture.get(5, TimeUnit.SECONDS);

      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
      assertTrue(pool.isClosed());
      assertEquals(1, dsCloseCount.get());
    } finally {
      exec.shutdownNow();
    }
  }

  @Test
  void testExternalCloseBeforeInitializeFailureCleanupPreventsDoubleClose() throws Exception {
    String url = uniqueTestUrl();
    CountDownLatch insideConnect = new CountDownLatch(1);
    CountDownLatch allowConnectFail = new CountDownLatch(1);
    AtomicInteger dsCloseCount = new AtomicInteger();
    FakeClock clock = new FakeClock();

    StubJdbcDriver.register(
        url,
        () -> {
          insideConnect.countDown();
          try {
            allowConnectFail.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          clock.advanceSeconds(31);
          throw new SQLException("Aborted", "08001");
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_STARTUP_RETRY_TIMEOUT_SECONDS, "30");

    AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props), clock, clock, 2000L) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(properties, dsCloseCount, null, null);
          }
        };

    ExecutorService exec = Executors.newSingleThreadExecutor();
    try {
      Future<AppDbException> initFuture =
          exec.submit(() -> assertThrows(AppDbException.class, pool::initialize));

      assertTrue(insideConnect.await(5, TimeUnit.SECONDS));
      pool.close();
      assertEquals(1, dsCloseCount.get());
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());

      allowConnectFail.countDown();
      initFuture.get(5, TimeUnit.SECONDS);

      assertEquals(1, dsCloseCount.get());
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
    } finally {
      exec.shutdownNow();
    }
  }

  @Test
  void testConcurrentShutdownDuringValidationAttemptNeverLeaksSuppressedSqlException()
      throws Exception {
    String sensitiveUrl =
        "jdbc:postgresql://secretAdminUser:leakedCloseSecret@dbhost:5432/hop_test";
    registeredUrls.add(sensitiveUrl);
    StubConnectionHandle physicalHandle = new StubConnectionHandle(false);
    StubJdbcDriver.register(sensitiveUrl, () -> physicalHandle.proxy);

    CountDownLatch connectionBorrowed = new CountDownLatch(1);
    CountDownLatch allowAttemptProceed = new CountDownLatch(1);
    AtomicInteger dsCloseCount = new AtomicInteger();

    Map<String, String> props = baseDbProps(sensitiveUrl);
    props.put(AppDbConfig.ENV_AUTH_DB_USER, "secretAdminUser");
    props.put(AppDbConfig.ENV_AUTH_DB_PASSWORD, "leakedCloseSecret");
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");

    AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props)) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(properties, dsCloseCount, null, null) {
              @Override
              public Connection getConnection() throws SQLException {
                Connection real = super.getConnection();
                connectionBorrowed.countDown();
                try {
                  allowAttemptProceed.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                return wrapCloseThrowingSensitiveConnection(
                    real,
                    "FATAL: close failed for user=secretAdminUser password=leakedCloseSecret "
                        + "at jdbc:postgresql://secretAdminUser:leakedCloseSecret@dbhost:5432/hop_test",
                    "08003",
                    999);
              }
            };
          }
        };

    ExecutorService exec = Executors.newSingleThreadExecutor();
    try {
      Future<AppDbException> initFuture =
          exec.submit(() -> assertThrows(AppDbException.class, pool::initialize));

      assertTrue(connectionBorrowed.await(5, TimeUnit.SECONDS));

      // Shutdown occurs after initialize() borrowed the connection but before attempt completes
      pool.close();
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
      assertEquals(1, dsCloseCount.get());

      allowAttemptProceed.countDown();

      AppDbException thrown = initFuture.get(5, TimeUnit.SECONDS);
      assertEquals(
          "Database connection pool was closed during initialization.", thrown.getMessage());
      assertNull(thrown.getCause());
      assertEquals(0, thrown.getSuppressed().length);

      // Recursive inspection: no raw SQLException or sensitive text in cause, suppressed, or nested
      assertThrowableGraphFreeOfSensitiveSqlException(
          thrown, "leakedCloseSecret", "secretAdminUser", "dbhost:5432", "FATAL:");

      assertFalse(pool.isInitialized());
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
      assertEquals(1, dsCloseCount.get());
      assertTrue(physicalHandle.closed.get());
    } finally {
      exec.shutdownNow();
    }
  }

  private static Connection wrapCloseThrowingSensitiveConnection(
      Connection delegate, String sensitiveMessage, String sqlState, int errorCode) {
    return (Connection)
        Proxy.newProxyInstance(
            AppDbPoolTest.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (p, method, args) -> {
              if ("close".equals(method.getName())) {
                try {
                  delegate.close();
                } catch (SQLException ignored) {
                  // Underlying connection closed/released
                }
                throw new SQLException(sensitiveMessage, sqlState, errorCode);
              }
              return method.invoke(delegate, args);
            });
  }

  private static void assertThrowableGraphFreeOfSensitiveSqlException(
      Throwable root, String... forbiddenTokens) {
    assertThrowableGraphFreeOfSensitiveSqlException(
        root, Collections.newSetFromMap(new IdentityHashMap<>()), forbiddenTokens);
  }

  private static void assertThrowableGraphFreeOfSensitiveSqlException(
      Throwable current, Set<Throwable> visited, String... forbiddenTokens) {
    if (current == null || !visited.add(current)) {
      return;
    }
    String msg = current.getMessage();
    if (msg != null) {
      for (String token : forbiddenTokens) {
        assertFalse(msg.contains(token), "Exposed sensitive token '" + token + "' in: " + msg);
      }
    }
    if (current instanceof SQLException sqlEx) {
      assertThrowableGraphFreeOfSensitiveSqlException(
          sqlEx.getNextException(), visited, forbiddenTokens);
    }
    assertThrowableGraphFreeOfSensitiveSqlException(current.getCause(), visited, forbiddenTokens);
    for (Throwable suppressed : current.getSuppressed()) {
      assertThrowableGraphFreeOfSensitiveSqlException(suppressed, visited, forbiddenTokens);
    }
    if (current instanceof SQLException) {
      throw new AssertionError(
          "Raw SQLException leaked into exception graph: " + current.getClass());
    }
  }

  @Test
  void testConcurrentCloseCallsInvokeDataSourceCloseExactlyOnce() throws Exception {
    String url = uniqueTestUrl();
    StubJdbcDriver.register(url, () -> new StubConnectionHandle(false).proxy);

    AtomicInteger dsCloseCount = new AtomicInteger();
    CountDownLatch winningCloseEntered = new CountDownLatch(1);
    CountDownLatch releaseWinningClose = new CountDownLatch(1);

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");

    AppDbPool pool =
        new AppDbPool(AppDbConfig.fromMap(props)) {
          @Override
          DataSource createDataSource(PoolProperties properties) {
            return new CountingDataSource(
                properties, dsCloseCount, winningCloseEntered, releaseWinningClose);
          }
        };
    pool.initialize();

    int threadCount = 8;
    ExecutorService exec = Executors.newFixedThreadPool(threadCount);
    CountDownLatch startBarrier = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();

    try {
      for (int i = 0; i < threadCount; i++) {
        futures.add(
            exec.submit(
                () -> {
                  try {
                    startBarrier.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  pool.close();
                }));
      }

      startBarrier.countDown();
      assertTrue(winningCloseEntered.await(5, TimeUnit.SECONDS));
      releaseWinningClose.countDown();

      for (Future<?> f : futures) {
        f.get(5, TimeUnit.SECONDS);
      }

      assertEquals(1, dsCloseCount.get());
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
    } finally {
      exec.shutdownNow();
    }
  }

  @Test
  void testDeterministicBorrowVsShutdownInterleavingPreventsLeaks() throws Exception {
    String url = uniqueTestUrl();
    AtomicInteger connectCount = new AtomicInteger();
    CountDownLatch borrowInConnect = new CountDownLatch(1);
    CountDownLatch allowConnectReturn = new CountDownLatch(1);
    StubConnectionHandle racedHandle = new StubConnectionHandle(false);

    StubJdbcDriver.register(
        url,
        () -> {
          int count = connectCount.incrementAndGet();
          if (count == 1) {
            return new StubConnectionHandle(false).proxy; // initialize() uses and returns
          }
          borrowInConnect.countDown();
          try {
            allowConnectReturn.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return racedHandle.proxy;
        });

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "0");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "0");
    props.put(AppDbConfig.ENV_POOL_MAX_ACTIVE, "2");

    AppDbPool pool = new AppDbPool(AppDbConfig.fromMap(props));
    pool.initialize();

    ExecutorService exec = Executors.newSingleThreadExecutor();
    try {
      // Saturate or force new physical connection by borrowing first without closing
      Connection firstConn = pool.getConnection();

      // Second borrow blocks inside StubJdbcDriver.connect() without holding lifecycleLock
      Future<AppDbException> racedFuture =
          exec.submit(() -> assertThrows(AppDbException.class, pool::getConnection));

      assertTrue(borrowInConnect.await(5, TimeUnit.SECONDS));

      // Shutdown wins while second borrow is in flight (must NOT deadlock)
      pool.close();
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());

      // Unblock second borrow so it reaches post-borrow handoff check
      allowConnectReturn.countDown();
      AppDbException ex = racedFuture.get(5, TimeUnit.SECONDS);
      assertTrue(ex.getMessage().contains("closed"));

      // Borrowed connection obtained during race was closed immediately (no leak!)
      assertTrue(racedHandle.closed.get());
      firstConn.close();
    } finally {
      exec.shutdownNow();
    }
  }

  @Test
  void testConcurrentBorrowAndShutdownStress() throws Exception {
    String url = uniqueTestUrl();

    StubJdbcDriver.register(url, () -> new StubConnectionHandle(false).proxy);

    Map<String, String> props = baseDbProps(url);
    props.put(AppDbConfig.ENV_POOL_INITIAL_SIZE, "1");
    props.put(AppDbConfig.ENV_POOL_MIN_IDLE, "1");
    props.put(AppDbConfig.ENV_POOL_MAX_ACTIVE, "5");
    props.put(AppDbConfig.ENV_POOL_MAX_WAIT_MS, "2000");

    AppDbPool pool = new AppDbPool(AppDbConfig.fromMap(props));
    pool.initialize();

    int workers = 6;
    ExecutorService exec = Executors.newFixedThreadPool(workers);
    CountDownLatch initialBorrowsCompleted = new CountDownLatch(workers);
    AtomicBoolean running = new AtomicBoolean(true);
    List<Connection> returnedConnections = Collections.synchronizedList(new ArrayList<>());
    List<Future<?>> futures = new ArrayList<>();

    try {
      for (int i = 0; i < workers; i++) {
        futures.add(
            exec.submit(
                () -> {
                  boolean counted = false;
                  while (running.get()) {
                    try (Connection c = pool.getConnection()) {
                      assertNotNull(c);
                      returnedConnections.add(c);
                      if (!counted) {
                        initialBorrowsCompleted.countDown();
                        counted = true;
                      }
                    } catch (AppDbException expectedOnShutdown) {
                      if (!counted) {
                        initialBorrowsCompleted.countDown();
                        counted = true;
                      }
                      assertTrue(expectedOnShutdown.getMessage().contains("closed"));
                      break;
                    } catch (SQLException e) {
                      throw new AssertionError("Unexpected raw SQLException escaped AppDbPool", e);
                    }
                  }
                }));
      }

      assertTrue(initialBorrowsCompleted.await(5, TimeUnit.SECONDS));
      pool.close();
      running.set(false);

      for (Future<?> f : futures) {
        f.get(5, TimeUnit.SECONDS);
      }

      assertFalse(returnedConnections.isEmpty());
      assertEquals(AppDbPool.LifecycleState.CLOSED, pool.getState());
      assertThrows(AppDbException.class, pool::getConnection);

      for (Connection conn : returnedConnections) {
        assertTrue(conn.isClosed());
      }
    } finally {
      exec.shutdownNow();
    }
  }

  private static void assertNotContainsSensitiveData(String text) {
    assertNotNull(text);
    assertFalse(text.contains("secretAdminUser"), "Exposed username in: " + text);
    assertFalse(text.contains("queryAdmin"), "Exposed query username in: " + text);
    assertFalse(text.contains("superSecretPass"), "Exposed password in: " + text);
    assertFalse(text.contains("queryPass"), "Exposed query password in: " + text);
    assertFalse(text.contains("rawSecretToken"), "Exposed driver token in: " + text);
    assertFalse(text.contains("dbhost:5432"), "Exposed JDBC URL host in: " + text);
  }

  // =========================================================================
  // Deterministic Test Doubles
  // =========================================================================

  private static class FakeClock implements LongSupplier, AppDbPool.Sleeper {
    private final AtomicLong nanos = new AtomicLong(0);
    private final AtomicInteger sleepCalls = new AtomicInteger(0);

    @Override
    public long getAsLong() {
      return nanos.get();
    }

    @Override
    public void sleep(long millis) {
      sleepCalls.incrementAndGet();
      nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
    }

    void advanceSeconds(long seconds) {
      nanos.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    }

    void setNanos(long value) {
      nanos.set(value);
    }

    int getSleepCalls() {
      return sleepCalls.get();
    }
  }

  private static class CountingDataSource extends DataSource {
    private final AtomicInteger closeCount;
    private final CountDownLatch onCloseEntered;
    private final CountDownLatch releaseClose;

    CountingDataSource(
        PoolProperties properties,
        AtomicInteger closeCount,
        CountDownLatch onCloseEntered,
        CountDownLatch releaseClose) {
      super(properties);
      this.closeCount = closeCount;
      this.onCloseEntered = onCloseEntered;
      this.releaseClose = releaseClose;
    }

    @Override
    public void close(boolean all) {
      closeCount.incrementAndGet();
      if (onCloseEntered != null) {
        onCloseEntered.countDown();
      }
      if (releaseClose != null) {
        try {
          releaseClose.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      super.close(all);
    }
  }

  @FunctionalInterface
  interface ConnectBehavior {
    Connection connect() throws SQLException;
  }

  public static class StubJdbcDriver implements Driver {
    private static final Map<String, ConnectBehavior> BEHAVIORS = new ConcurrentHashMap<>();

    public StubJdbcDriver() {}

    static void register(String url, ConnectBehavior behavior) {
      BEHAVIORS.put(url, behavior);
    }

    static void unregister(String url) {
      BEHAVIORS.remove(url);
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
      ConnectBehavior behavior = BEHAVIORS.get(url);
      if (behavior == null) {
        return null;
      }
      return behavior.connect();
    }

    @Override
    public boolean acceptsURL(String url) {
      return url != null && BEHAVIORS.containsKey(url);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
      return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() {
      return 1;
    }

    @Override
    public int getMinorVersion() {
      return 0;
    }

    @Override
    public boolean jdbcCompliant() {
      return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
      throw new SQLFeatureNotSupportedException();
    }
  }

  private static class StubConnectionHandle {
    final AtomicBoolean closed = new AtomicBoolean(false);
    final List<String> executedQueries = Collections.synchronizedList(new ArrayList<>());
    final Connection proxy;

    StubConnectionHandle(boolean failValidation) {
      this.proxy =
          (Connection)
              Proxy.newProxyInstance(
                  StubConnectionHandle.class.getClassLoader(),
                  new Class<?>[] {Connection.class},
                  (p, method, args) -> {
                    switch (method.getName()) {
                      case "isClosed":
                        return closed.get();
                      case "close":
                        closed.set(true);
                        return null;
                      case "isValid":
                        return !closed.get() && !failValidation;
                      case "createStatement":
                        return createStatementProxy(failValidation);
                      case "getAutoCommit":
                        return true;
                      case "getReadOnly":
                        return false;
                      case "getTransactionIsolation":
                        return Connection.TRANSACTION_READ_COMMITTED;
                      case "getHoldability":
                        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
                      case "isWrapperFor":
                        return false;
                      default:
                        return defaultReturnValue(method.getReturnType());
                    }
                  });
    }

    private Statement createStatementProxy(boolean failValidation) {
      AtomicBoolean stmtClosed = new AtomicBoolean(false);
      return (Statement)
          Proxy.newProxyInstance(
              StubConnectionHandle.class.getClassLoader(),
              new Class<?>[] {Statement.class},
              (p, method, args) -> {
                switch (method.getName()) {
                  case "executeQuery":
                    String sql = (args != null && args.length > 0) ? String.valueOf(args[0]) : "";
                    executedQueries.add(sql);
                    if (failValidation) {
                      throw new SQLException("Validation query failed", "08001");
                    }
                    return createResultSetProxy();
                  case "isClosed":
                    return stmtClosed.get();
                  case "close":
                    stmtClosed.set(true);
                    return null;
                  default:
                    return defaultReturnValue(method.getReturnType());
                }
              });
    }

    private static ResultSet createResultSetProxy() {
      AtomicBoolean rsClosed = new AtomicBoolean(false);
      return (ResultSet)
          Proxy.newProxyInstance(
              StubConnectionHandle.class.getClassLoader(),
              new Class<?>[] {ResultSet.class},
              (p, method, args) -> {
                switch (method.getName()) {
                  case "next":
                    return false;
                  case "isClosed":
                    return rsClosed.get();
                  case "close":
                    rsClosed.set(true);
                    return null;
                  default:
                    return defaultReturnValue(method.getReturnType());
                }
              });
    }

    private static Object defaultReturnValue(Class<?> returnType) {
      if (returnType == boolean.class) {
        return false;
      }
      if (returnType == int.class) {
        return 0;
      }
      if (returnType == long.class) {
        return 0L;
      }
      if (returnType == double.class) {
        return 0.0d;
      }
      if (returnType == float.class) {
        return 0.0f;
      }
      return null;
    }
  }
}
