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

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.apache.hop.core.security.HopSecurityBootstrap;
import org.apache.hop.core.security.HopUserStore;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.IHopUserRepository;

/**
 * Coordinates Hop Web's application database startup and shutdown lifecycle.
 *
 * <p>In {@link AppDbConfig.UserStoreMode#FILE} mode, avoids pool initialization and database access
 * so legacy JSON-file behavior remains untouched. In {@link AppDbConfig.UserStoreMode#DATABASE}
 * mode, validates configuration, verifies Hop environment initialization, initializes {@link
 * AppDbPool}, ensures schema initialization via {@link AppDbSchemaManager}, switches {@link
 * HopUserStore} directly via {@link HopUserStore#initializeWithRepository(IHopUserRepository)}, and
 * runs strict {@link HopSecurityBootstrap#runOnce(boolean)}, cleaning up cleanly on any partial
 * failure and never falling back to FILE mode.
 */
public class AppDbLifecycleManager {

  public enum State {
    STOPPED,
    ACTIVE_FILE,
    STARTING_DATABASE,
    ACTIVE_DATABASE,
    FAILED,
    SHUTDOWN
  }

  private static final Logger LOG = Logger.getLogger(AppDbLifecycleManager.class.getName());

  private final Object lifecycleLock = new Object();
  private final Supplier<AppDbConfig> configSupplier;
  private final Function<AppDbConfig, AppDbPool> poolFactory;
  private final Function<AppDbPool, AppDbSchemaManager> schemaManagerFactory;
  private final Function<AppDbPool, IHopUserRepository> repositoryFactory;
  private final Function<IHopUserRepository, HopUserStore> userStoreInitializer;
  private final Runnable userStoreResetter;
  private final Runnable strictBootstrapRunner;

  private State state = State.STOPPED;
  private AppDbConfig.UserStoreMode activeMode;
  private AppDbPool activePool;

  /** Creates a lifecycle coordinator wired to production environment/pool/store components. */
  public AppDbLifecycleManager() {
    this(
        AppDbConfig::fromEnvironment,
        AppDbPool::new,
        AppDbSchemaManager::new,
        JdbcHopUserRepository::new,
        HopUserStore::initializeWithRepository,
        HopUserStore::reset,
        () -> HopSecurityBootstrap.runOnce(true));
  }

  /** Package-private constructor providing injectable seams for deterministic unit tests. */
  AppDbLifecycleManager(
      Supplier<AppDbConfig> configSupplier,
      Function<AppDbConfig, AppDbPool> poolFactory,
      Function<AppDbPool, AppDbSchemaManager> schemaManagerFactory,
      Function<AppDbPool, IHopUserRepository> repositoryFactory,
      Function<IHopUserRepository, HopUserStore> userStoreInitializer,
      Runnable userStoreResetter,
      Runnable strictBootstrapRunner) {
    this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
    this.poolFactory = Objects.requireNonNull(poolFactory, "poolFactory");
    this.schemaManagerFactory =
        Objects.requireNonNull(schemaManagerFactory, "schemaManagerFactory");
    this.repositoryFactory = Objects.requireNonNull(repositoryFactory, "repositoryFactory");
    this.userStoreInitializer =
        Objects.requireNonNull(userStoreInitializer, "userStoreInitializer");
    this.userStoreResetter = Objects.requireNonNull(userStoreResetter, "userStoreResetter");
    this.strictBootstrapRunner =
        Objects.requireNonNull(strictBootstrapRunner, "strictBootstrapRunner");
  }

  /** Starts the lifecycle assuming Hop environment initialization succeeded. */
  public void start() {
    start(true);
  }

  /**
   * Executes application database startup according to {@link AppDbConfig}.
   *
   * @param hopEnvironmentInitialized whether {@code HopEnvironment.init()} and {@code
   *     HopGuiEnvironment.init()} succeeded
   * @throws AppDbException if DATABASE configuration, Hop environment, database connectivity,
   *     schema validation, repository reload, or strict security bootstrap fails
   */
  public void start(boolean hopEnvironmentInitialized) {
    synchronized (lifecycleLock) {
      if (state == State.ACTIVE_FILE || state == State.ACTIVE_DATABASE) {
        return;
      }
      if (state == State.FAILED) {
        throw new AppDbException(
            "Application database lifecycle previously failed; refusing fallback startup.");
      }
      if (state == State.SHUTDOWN) {
        throw new AppDbException(
            "Application database lifecycle has been shut down and cannot be restarted.");
      }

      AppDbConfig config;
      try {
        config = configSupplier.get();
        if (config == null) {
          throw new AppDbException("Application database configuration cannot be null.");
        }
      } catch (AppDbException e) {
        state = State.FAILED;
        throw e;
      } catch (RuntimeException e) {
        state = State.FAILED;
        LOG.severe("Unexpected failure while loading application database configuration.");
        throw new AppDbException("Failed to load application database configuration.");
      }

      if (config.isFileMode()) {
        this.activeMode = AppDbConfig.UserStoreMode.FILE;
        this.state = State.ACTIVE_FILE;
        LOG.info("Hop Web user store mode: FILE (database pool initialization skipped).");
        return;
      }

      if (!hopEnvironmentInitialized) {
        this.state = State.FAILED;
        LOG.severe("Hop environment initialization failed in DATABASE mode; aborting startup.");
        throw new AppDbException(
            "Hop environment initialization failed; refusing to start in DATABASE mode.");
      }

      this.state = State.STARTING_DATABASE;
      AppDbPool localPool = null;
      boolean userStoreInitialized = false;

      try {
        localPool = poolFactory.apply(config);
        if (localPool == null) {
          throw new AppDbException("Application database pool factory returned null.");
        }
        localPool.initialize();

        AppDbSchemaManager schemaManager = schemaManagerFactory.apply(localPool);
        if (schemaManager == null) {
          throw new AppDbException("Application database schema manager cannot be null.");
        }
        schemaManager.ensureSchemaInitialized();

        IHopUserRepository repository = repositoryFactory.apply(localPool);
        if (repository == null) {
          throw new AppDbException("Application database user repository cannot be null.");
        }

        userStoreInitializer.apply(repository);
        userStoreInitialized = true;

        strictBootstrapRunner.run();

        this.activePool = localPool;
        this.activeMode = AppDbConfig.UserStoreMode.DATABASE;
        this.state = State.ACTIVE_DATABASE;
        LOG.info("Hop Web user store initialized in DATABASE mode.");
      } catch (AppDbException e) {
        cleanupPartialStartup(localPool, userStoreInitialized);
        throw e;
      } catch (RuntimeException e) {
        cleanupPartialStartup(localPool, userStoreInitialized);
        LOG.severe("Unexpected runtime failure during DATABASE mode startup.");
        throw new AppDbException("Failed to initialize application database user store.");
      } catch (Error e) {
        cleanupPartialStartup(localPool, userStoreInitialized);
        throw e;
      }
    }
  }

  /**
   * Idempotently shuts down owned DATABASE lifecycle resources (resetting {@link HopUserStore} if
   * initialized by this manager and closing {@link AppDbPool} once). No-op in FILE mode.
   */
  public void stopQuietly() {
    synchronized (lifecycleLock) {
      if (state == State.SHUTDOWN) {
        return;
      }
      State previousState = this.state;
      AppDbPool poolToClose = this.activePool;
      AppDbConfig.UserStoreMode modeToStop = this.activeMode;

      this.activePool = null;
      this.activeMode = null;
      this.state = State.SHUTDOWN;

      if (modeToStop == AppDbConfig.UserStoreMode.DATABASE
          || previousState == State.ACTIVE_DATABASE) {
        resetUserStoreQuietly();
      }
      if (poolToClose != null) {
        closePoolQuietly(poolToClose);
      }
    }
  }

  public State getState() {
    synchronized (lifecycleLock) {
      return state;
    }
  }

  public boolean isDatabaseMode() {
    synchronized (lifecycleLock) {
      return state == State.ACTIVE_DATABASE && activeMode == AppDbConfig.UserStoreMode.DATABASE;
    }
  }

  private void cleanupPartialStartup(AppDbPool localPool, boolean userStoreInitialized) {
    if (userStoreInitialized) {
      resetUserStoreQuietly();
    }
    if (localPool != null) {
      closePoolQuietly(localPool);
    }
    this.activePool = null;
    this.activeMode = null;
    this.state = State.FAILED;
  }

  private void resetUserStoreQuietly() {
    try {
      userStoreResetter.run();
    } catch (RuntimeException ignored) {
      LOG.warning("Failed to reset HopUserStore during DATABASE lifecycle cleanup.");
    }
  }

  private static void closePoolQuietly(AppDbPool pool) {
    try {
      pool.close();
    } catch (RuntimeException ignored) {
      LOG.warning("Failed to close AppDbPool cleanly during lifecycle cleanup.");
    }
  }
}
