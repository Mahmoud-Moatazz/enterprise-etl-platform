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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.ServletContextEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.HopLogStore;
import org.apache.hop.core.security.HopSecurityBootstrap;
import org.apache.hop.core.security.HopSecurityBootstrapTestSupport;
import org.apache.hop.core.security.HopSecurityConfig;
import org.apache.hop.core.security.HopUserStore;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.IHopUserRepository;
import org.apache.hop.ui.hopgui.HopWebServletContextListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated
class AppDbLifecycleManagerTest {

  private static final String SENSITIVE_PASS = "super_secret_db_pw";
  private static final String SENSITIVE_URL =
      "jdbc:postgresql://secret-db-host:5432/hop?password=" + SENSITIVE_PASS;

  @TempDir Path tempDir;

  private String previousConfigFolder;
  private String previousSecurityMode;
  private String previousAllowDefaultAdmin;

  @BeforeAll
  static void initLogging() {
    HopLogStore.init();
  }

  @BeforeEach
  void setupIsolatedState() {
    previousConfigFolder = System.getProperty("HOP_CONFIG_FOLDER");
    previousSecurityMode = System.getProperty(HopSecurityBootstrap.ENV_SECURITY_MODE);
    previousAllowDefaultAdmin = System.getProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN);

    System.setProperty("HOP_CONFIG_FOLDER", tempDir.toAbsolutePath().toString());
    System.clearProperty(HopSecurityBootstrap.ENV_SECURITY_MODE);
    System.clearProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN);

    HopSecurityBootstrapTestSupport.resetBootstrap();
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
  }

  @AfterEach
  void restoreIsolatedState() {
    HopSecurityBootstrapTestSupport.resetBootstrap();
    HopUserStore.reset();
    HopSecurityConfig.clearCache();

    restoreProperty("HOP_CONFIG_FOLDER", previousConfigFolder);
    restoreProperty(HopSecurityBootstrap.ENV_SECURITY_MODE, previousSecurityMode);
    restoreProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN, previousAllowDefaultAdmin);
  }

  @Test
  void testFileModeSkipsPoolSchemaRepositoryAndPreservesStore() {
    AtomicBoolean poolCreated = new AtomicBoolean(false);
    AtomicBoolean schemaCalled = new AtomicBoolean(false);
    AtomicBoolean repoCreated = new AtomicBoolean(false);
    AtomicBoolean storeInitialized = new AtomicBoolean(false);
    AtomicBoolean storeReset = new AtomicBoolean(false);
    AtomicBoolean bootstrapCalled = new AtomicBoolean(false);

    AppDbLifecycleManager manager =
        AppDbLifecycleManagerFactory.create(
            () -> AppDbConfig.fromMap(Map.of(AppDbConfig.ENV_USER_STORE_MODE, "FILE")),
            cfg -> {
              poolCreated.set(true);
              return mock(AppDbPool.class);
            },
            pool -> {
              schemaCalled.set(true);
              return mock(AppDbSchemaManager.class);
            },
            pool -> {
              repoCreated.set(true);
              return mock(IHopUserRepository.class);
            },
            repo -> {
              storeInitialized.set(true);
              return null;
            },
            () -> storeReset.set(true),
            () -> bootstrapCalled.set(true));

    assertEquals(AppDbLifecycleManager.State.STOPPED, manager.getState());
    manager.start();
    assertEquals(AppDbLifecycleManager.State.ACTIVE_FILE, manager.getState());
    assertFalse(manager.isDatabaseMode());

    // Repeated start is idempotent no-op
    manager.start();
    assertEquals(AppDbLifecycleManager.State.ACTIVE_FILE, manager.getState());

    manager.stopQuietly();
    manager.stopQuietly();
    assertEquals(AppDbLifecycleManager.State.SHUTDOWN, manager.getState());

    assertFalse(poolCreated.get());
    assertFalse(schemaCalled.get());
    assertFalse(repoCreated.get());
    assertFalse(storeInitialized.get());
    assertFalse(storeReset.get());
    assertFalse(bootstrapCalled.get());
  }

  @Test
  void testDatabaseModeStartupOrderingAndIdempotentShutdown() {
    List<String> events = new ArrayList<>();
    AppDbConfig dbConfig = validDbConfig();
    AppDbPool pool = mock(AppDbPool.class);
    AppDbSchemaManager schemaManager = mock(AppDbSchemaManager.class);
    IHopUserRepository repository = mock(IHopUserRepository.class);

    when(schemaManager.ensureSchemaInitialized())
        .thenAnswer(
            inv -> {
              events.add("schema");
              return 1;
            });

    AppDbLifecycleManager manager =
        AppDbLifecycleManagerFactory.create(
            () -> {
              events.add("config");
              return dbConfig;
            },
            cfg -> {
              events.add("createPool");
              return new RecordingPoolWrapper(pool, events);
            },
            p -> {
              events.add("createSchemaManager");
              return schemaManager;
            },
            p -> {
              events.add("createRepo");
              return repository;
            },
            repo -> {
              events.add("initUserStore");
              return null;
            },
            () -> events.add("resetUserStore"),
            () -> events.add("strictBootstrap"));

    manager.start();
    assertEquals(AppDbLifecycleManager.State.ACTIVE_DATABASE, manager.getState());
    assertTrue(manager.isDatabaseMode());

    // Repeated start does not re-run initialization
    manager.start();

    assertEquals(
        List.of(
            "config",
            "createPool",
            "initPool",
            "createSchemaManager",
            "schema",
            "createRepo",
            "initUserStore",
            "strictBootstrap"),
        events);

    // Repeated stopQuietly resets store and closes pool strictly once
    manager.stopQuietly();
    manager.stopQuietly();
    assertEquals(AppDbLifecycleManager.State.SHUTDOWN, manager.getState());
    assertFalse(manager.isDatabaseMode());

    verify(pool, times(1)).close();
    assertEquals(
        List.of(
            "config",
            "createPool",
            "initPool",
            "createSchemaManager",
            "schema",
            "createRepo",
            "initUserStore",
            "strictBootstrap",
            "resetUserStore",
            "closePool"),
        events);

    // Restart after SHUTDOWN is refused
    assertThrows(AppDbException.class, manager::start);
  }

  @Test
  void testInvalidDatabaseConfigFailsWithoutCreatingPoolOrFallback() {
    AtomicBoolean poolCreated = new AtomicBoolean(false);
    AppDbLifecycleManager manager =
        AppDbLifecycleManagerFactory.create(
            () ->
                AppDbConfig.fromMap(
                    Map.of(AppDbConfig.ENV_USER_STORE_MODE, "DATABASE")), // missing URL & user
            cfg -> {
              poolCreated.set(true);
              return mock(AppDbPool.class);
            },
            pool -> mock(AppDbSchemaManager.class),
            pool -> mock(IHopUserRepository.class),
            repo -> null,
            () -> {},
            () -> {});

    assertThrows(AppDbException.class, manager::start);
    assertEquals(AppDbLifecycleManager.State.FAILED, manager.getState());
    assertFalse(poolCreated.get());

    // Subsequent start refuses silent fallback to FILE mode
    assertThrows(AppDbException.class, manager::start);
    manager.stopQuietly();
    assertEquals(AppDbLifecycleManager.State.SHUTDOWN, manager.getState());
  }

  @Test
  void testPartialStartupFailuresCleanUpCorrectlyAtEveryStage() {
    // 1. Pool initialize() fails -> pool closed once, store NOT reset, FAILED
    AppDbPool initFailPool = mock(AppDbPool.class);
    doThrow(new AppDbException("Pool init failed [SQLState=08001]"))
        .when(initFailPool)
        .initialize();
    AtomicInteger resets1 = new AtomicInteger();
    AppDbLifecycleManager m1 =
        AppDbLifecycleManagerFactory.create(
            AppDbLifecycleManagerTest::validDbConfig,
            cfg -> initFailPool,
            pool -> mock(AppDbSchemaManager.class),
            pool -> mock(IHopUserRepository.class),
            repo -> null,
            resets1::incrementAndGet,
            () -> {});
    assertThrows(AppDbException.class, m1::start);
    assertEquals(AppDbLifecycleManager.State.FAILED, m1.getState());
    assertEquals(0, resets1.get());
    verify(initFailPool, times(1)).close();
    m1.stopQuietly();
    verify(initFailPool, times(1)).close();

    // 2. Schema initialization fails -> pool closed once, store NOT initialized/reset
    AppDbPool schemaFailPool = mock(AppDbPool.class);
    AppDbSchemaManager badSchema = mock(AppDbSchemaManager.class);
    when(badSchema.ensureSchemaInitialized()).thenThrow(new AppDbException("Schema mismatch"));
    AtomicInteger resets2 = new AtomicInteger();
    AppDbLifecycleManager m2 =
        AppDbLifecycleManagerFactory.create(
            AppDbLifecycleManagerTest::validDbConfig,
            cfg -> schemaFailPool,
            pool -> badSchema,
            pool -> mock(IHopUserRepository.class),
            repo -> null,
            resets2::incrementAndGet,
            () -> {});
    assertThrows(AppDbException.class, m2::start);
    assertEquals(AppDbLifecycleManager.State.FAILED, m2.getState());
    assertEquals(0, resets2.get());
    verify(schemaFailPool, times(1)).close();

    // 3. Repository reload inside initializeWithRepository() fails -> pool closed once, store NOT
    // reset
    AppDbPool repoFailPool = mock(AppDbPool.class);
    AtomicInteger resets3 = new AtomicInteger();
    AppDbLifecycleManager m3 =
        AppDbLifecycleManagerFactory.create(
            AppDbLifecycleManagerTest::validDbConfig,
            cfg -> repoFailPool,
            pool -> mock(AppDbSchemaManager.class),
            pool -> mock(IHopUserRepository.class),
            repo -> {
              throw new AppDbException("Repo reload failed [SQLState=42P01]");
            },
            resets3::incrementAndGet,
            () -> {});
    assertThrows(AppDbException.class, m3::start);
    assertEquals(AppDbLifecycleManager.State.FAILED, m3.getState());
    assertEquals(0, resets3.get());
    verify(repoFailPool, times(1)).close();

    // 4. Failure during strict bootstrap AFTER user store switch -> resets store AND closes pool
    // once
    AppDbPool bootFailPool = mock(AppDbPool.class);
    AtomicInteger resets4 = new AtomicInteger();
    AppDbLifecycleManager m4 =
        AppDbLifecycleManagerFactory.create(
            AppDbLifecycleManagerTest::validDbConfig,
            cfg -> bootFailPool,
            pool -> mock(AppDbSchemaManager.class),
            pool -> mock(IHopUserRepository.class),
            repo -> null,
            resets4::incrementAndGet,
            () -> {
              throw new AppDbException("Bootstrap query failed [SQLState=08006]");
            });
    AppDbException bootEx = assertThrows(AppDbException.class, m4::start);
    assertTrue(bootEx.getMessage().contains("08006"));
    assertEquals(AppDbLifecycleManager.State.FAILED, m4.getState());
    assertEquals(1, resets4.get());
    verify(bootFailPool, times(1)).close();
    m4.stopQuietly();
    assertEquals(1, resets4.get());
    verify(bootFailPool, times(1)).close();
  }

  @Test
  void testUnexpectedRuntimeFailureSanitizedWithoutLeakingCredentials() {
    AppDbPool failPool = mock(AppDbPool.class);
    doThrow(new IllegalStateException("Leak: " + SENSITIVE_URL)).when(failPool).initialize();

    AppDbLifecycleManager manager =
        AppDbLifecycleManagerFactory.create(
            AppDbLifecycleManagerTest::validDbConfig,
            cfg -> failPool,
            pool -> mock(AppDbSchemaManager.class),
            pool -> mock(IHopUserRepository.class),
            repo -> null,
            () -> {},
            () -> {});

    AppDbException ex = assertThrows(AppDbException.class, manager::start);
    assertFalse(ex.getMessage().contains(SENSITIVE_URL));
    assertFalse(ex.getMessage().contains(SENSITIVE_PASS));
    verify(failPool, times(1)).close();
  }

  @Test
  void testHopWebServletContextListenerDatabaseVsFileHopInitFailureAndPostStartCleanup() {
    ServletContextEvent event = mock(ServletContextEvent.class);

    // 1. DATABASE mode: HopEnvironment HopException aborts startup cleanly without printing or pool
    // creation
    AtomicBoolean poolCreatedDb = new AtomicBoolean(false);
    AppDbLifecycleManager dbFailEnvManager =
        AppDbLifecycleManagerFactory.create(
            AppDbLifecycleManagerTest::validDbConfig,
            cfg -> {
              poolCreatedDb.set(true);
              return mock(AppDbPool.class);
            },
            pool -> mock(AppDbSchemaManager.class),
            pool -> mock(IHopUserRepository.class),
            repo -> null,
            () -> {},
            () -> {});

    HopException dbHopEnvEx = new HopException("Sensitive path " + SENSITIVE_URL);
    HopWebServletContextListener dbListener =
        new HopWebServletContextListener(
            dbFailEnvManager,
            () -> {
              throw dbHopEnvEx;
            },
            e -> {});

    AppDbException aborted =
        assertThrows(AppDbException.class, () -> dbListener.contextInitialized(event));
    assertFalse(aborted.getMessage().contains(SENSITIVE_URL));
    assertFalse(poolCreatedDb.get());
    assertEquals(AppDbLifecycleManager.State.FAILED, dbFailEnvManager.getState());

    // 2. FILE mode: HopException preserves legacy non-fatal behavior and skips DB
    AppDbLifecycleManager fileManager =
        AppDbLifecycleManagerFactory.create(
            () -> AppDbConfig.fromMap(Map.of(AppDbConfig.ENV_USER_STORE_MODE, "FILE")),
            cfg -> mock(AppDbPool.class),
            pool -> mock(AppDbSchemaManager.class),
            pool -> mock(IHopUserRepository.class),
            repo -> null,
            () -> {},
            () -> {});
    AtomicBoolean rwtCalledInFile = new AtomicBoolean(false);
    HopWebServletContextListener fileListener =
        new HopWebServletContextListener(
            fileManager,
            () -> {
              throw new HopException("non-fatal legacy file test");
            },
            e -> rwtCalledInFile.set(true));

    fileListener.contextInitialized(event);
    assertTrue(rwtCalledInFile.get());
    assertEquals(AppDbLifecycleManager.State.ACTIVE_FILE, fileManager.getState());

    // 3. DATABASE mode: post-start listener failure triggers stopQuietly() (store reset + pool
    // close once)
    AppDbPool startedPool = mock(AppDbPool.class);
    AtomicInteger storeResets = new AtomicInteger();
    AppDbLifecycleManager postFailManager =
        AppDbLifecycleManagerFactory.create(
            AppDbLifecycleManagerTest::validDbConfig,
            cfg -> startedPool,
            pool -> mock(AppDbSchemaManager.class),
            pool -> mock(IHopUserRepository.class),
            repo -> null,
            storeResets::incrementAndGet,
            () -> {});

    HopWebServletContextListener postFailListener =
        new HopWebServletContextListener(
            postFailManager,
            () -> {},
            e -> {
              throw new IllegalStateException("Simulated RWT init failure");
            });

    assertThrows(IllegalStateException.class, () -> postFailListener.contextInitialized(event));
    assertEquals(AppDbLifecycleManager.State.SHUTDOWN, postFailManager.getState());
    assertEquals(1, storeResets.get());
    verify(startedPool, times(1)).close();
  }

  private static AppDbConfig validDbConfig() {
    return AppDbConfig.fromMap(
        Map.of(
            AppDbConfig.ENV_USER_STORE_MODE,
            "DATABASE",
            AppDbConfig.ENV_AUTH_DB_URL,
            SENSITIVE_URL,
            AppDbConfig.ENV_AUTH_DB_USER,
            "hop_user",
            AppDbConfig.ENV_AUTH_DB_PASSWORD,
            SENSITIVE_PASS));
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  /** Helper subclass delegating lifecycle calls to a mock AppDbPool while recording order. */
  private static final class RecordingPoolWrapper extends AppDbPool {
    private final AppDbPool delegate;
    private final List<String> events;

    RecordingPoolWrapper(AppDbPool delegate, List<String> events) {
      super(validDbConfig());
      this.delegate = delegate;
      this.events = events;
    }

    @Override
    public void initialize() {
      events.add("initPool");
      delegate.initialize();
    }

    @Override
    public void close() {
      events.add("closePool");
      delegate.close();
      super.close();
    }
  }

  private static final class AppDbLifecycleManagerFactory {
    static AppDbLifecycleManager create(
        java.util.function.Supplier<AppDbConfig> configSupplier,
        java.util.function.Function<AppDbConfig, AppDbPool> poolFactory,
        java.util.function.Function<AppDbPool, AppDbSchemaManager> schemaManagerFactory,
        java.util.function.Function<AppDbPool, IHopUserRepository> repositoryFactory,
        java.util.function.Function<IHopUserRepository, HopUserStore> userStoreInitializer,
        Runnable userStoreResetter,
        Runnable strictBootstrapRunner) {
      return new AppDbLifecycleManager(
          configSupplier,
          poolFactory,
          schemaManagerFactory,
          repositoryFactory,
          userStoreInitializer,
          userStoreResetter,
          strictBootstrapRunner);
    }
  }
}
