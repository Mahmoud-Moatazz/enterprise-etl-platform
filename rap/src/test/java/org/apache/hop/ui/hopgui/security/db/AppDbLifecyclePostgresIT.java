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

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.vfs2.FileObject;
import org.apache.hop.core.logging.HopLogStore;
import org.apache.hop.core.security.HopSecurityBootstrap;
import org.apache.hop.core.security.HopSecurityBootstrapTestSupport;
import org.apache.hop.core.security.HopSecurityConfig;
import org.apache.hop.core.security.HopUserStore;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.vfs.HopVfs;
import org.apache.hop.ui.hopgui.security.HopAuthenticatedRequest;
import org.apache.hop.ui.hopgui.security.HopBasicAuthFilter;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.PostgresBackend;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.SchemaScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

/** End-to-end PostgreSQL integration tests for {@link AppDbLifecycleManager}. */
@Isolated
class AppDbLifecyclePostgresIT {

  private static PostgresBackend backend;

  @TempDir Path tempDir;

  private String previousConfigFolder;
  private String previousSecurityMode;
  private String previousAllowDefaultAdmin;

  @BeforeAll
  static void initBackend() {
    HopLogStore.init();
    backend = PostgresIntegrationSupport.acquireBackend();
  }

  @BeforeEach
  void setupGlobalState() {
    previousConfigFolder = System.getProperty("HOP_CONFIG_FOLDER");
    previousSecurityMode = System.getProperty(HopSecurityBootstrap.ENV_SECURITY_MODE);
    previousAllowDefaultAdmin = System.getProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN);

    System.setProperty("HOP_CONFIG_FOLDER", tempDir.toAbsolutePath().toString());
    System.setProperty(HopSecurityBootstrap.ENV_SECURITY_MODE, "BASIC");
    System.setProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN, "true");

    HopSecurityBootstrapTestSupport.resetBootstrap();
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
  }

  @AfterEach
  void restoreGlobalState() {
    HopSecurityBootstrapTestSupport.resetBootstrap();
    HopUserStore.reset();
    HopSecurityConfig.clearCache();

    restoreProperty("HOP_CONFIG_FOLDER", previousConfigFolder);
    restoreProperty(HopSecurityBootstrap.ENV_SECURITY_MODE, previousSecurityMode);
    restoreProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN, previousAllowDefaultAdmin);
  }

  @Test
  void testDatabaseStartupWithMissingCorruptAndZeroByteUsersJsonAndBasicAuthFilter()
      throws Exception {
    String usersJsonPath = HopUserStore.getUsersFilePath();
    FileObject initialUsersFile = HopVfs.getFileObject(usersJsonPath);
    boolean hadOriginalUsersFile = initialUsersFile.exists();
    byte[] originalUsersFileBytes = null;
    if (hadOriginalUsersFile) {
      try (var in = HopVfs.getInputStream(usersJsonPath)) {
        originalUsersFileBytes = in.readAllBytes();
      }
    }

    try {
      for (String fileMode : List.of("missing", "corrupt", "zero-byte")) {
        HopSecurityBootstrapTestSupport.resetBootstrap();
        HopUserStore.reset();
        HopSecurityConfig.clearCache();

        FileObject usersFile = HopVfs.getFileObject(usersJsonPath);
        if (usersFile.exists()) {
          usersFile.delete();
        }
        if ("corrupt".equals(fileMode) || "zero-byte".equals(fileMode)) {
          if (usersFile.getParent() != null) {
            usersFile.getParent().createFolder();
          }
          try (OutputStream out = HopVfs.getOutputStream(usersJsonPath, false)) {
            if ("corrupt".equals(fileMode)) {
              out.write("{corrupt users json".getBytes(StandardCharsets.UTF_8));
            }
          }
        }

        try (SchemaScope scope = backend.createIsolatedSchema()) {
          AtomicReference<AppDbPool> createdPool = new AtomicReference<>();
          AppDbLifecycleManager manager =
              new AppDbLifecycleManager(
                  scope::appDbConfig,
                  cfg -> {
                    AppDbPool pool = new AppDbPool(cfg);
                    createdPool.set(pool);
                    return pool;
                  },
                  AppDbSchemaManager::new,
                  JdbcHopUserRepository::new,
                  HopUserStore::initializeWithRepository,
                  HopUserStore::reset,
                  () -> HopSecurityBootstrap.runOnce(true));

          try {
            manager.start();
            assertEquals(AppDbLifecycleManager.State.ACTIVE_DATABASE, manager.getState());
            assertTrue(manager.isDatabaseMode());

            // Admin user must have been bootstrapped directly in PostgreSQL
            HopUserStore store = HopUserStore.getInstance();
            assertTrue(store.getRepository() instanceof JdbcHopUserRepository);
            assertTrue(store.authenticate("admin", "admin").isPresent());

            // Verify real HopBasicAuthFilter authenticates HTTP Basic header against PostgreSQL
            HopBasicAuthFilter filter = new HopBasicAuthFilter();
            HttpServletRequest request = org.mockito.Mockito.mock(HttpServletRequest.class);
            HttpServletResponse response = org.mockito.Mockito.mock(HttpServletResponse.class);
            HttpSession session = org.mockito.Mockito.mock(HttpSession.class);
            org.mockito.Mockito.when(request.getContextPath()).thenReturn("");
            org.mockito.Mockito.when(request.getRequestURI()).thenReturn("/hop/status/");
            org.mockito.Mockito.when(request.getMethod()).thenReturn("GET");
            org.mockito.Mockito.when(request.getSession(false)).thenReturn(null);
            org.mockito.Mockito.when(request.getSession(true)).thenReturn(session);
            String basicAuth =
                "Basic "
                    + Base64.getEncoder()
                        .encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8));
            org.mockito.Mockito.when(request.getHeader("Authorization")).thenReturn(basicAuth);
            org.mockito.Mockito.when(response.getWriter())
                .thenReturn(new PrintWriter(new StringWriter()));

            AtomicReference<ServletRequest> passedRequest = new AtomicReference<>();
            FilterChain chain = (req, res) -> passedRequest.set(req);
            filter.doFilter(request, response, chain);

            assertTrue(passedRequest.get() instanceof HopAuthenticatedRequest);
            HopAuthenticatedRequest authed = (HopAuthenticatedRequest) passedRequest.get();
            assertEquals("admin", authed.getUserPrincipal().getName());

            // Shut down cleanly -> pool closed and HopUserStore detached
            manager.stopQuietly();
            assertEquals(AppDbLifecycleManager.State.SHUTDOWN, manager.getState());
            assertTrue(createdPool.get().isClosed());
          } finally {
            manager.stopQuietly();
          }
        }
      }
    } finally {
      FileObject cleanupFile = HopVfs.getFileObject(usersJsonPath);
      if (hadOriginalUsersFile) {
        if (cleanupFile.getParent() != null) {
          cleanupFile.getParent().createFolder();
        }
        try (OutputStream out = HopVfs.getOutputStream(usersJsonPath, false)) {
          out.write(originalUsersFileBytes);
        }
      } else if (cleanupFile.exists()) {
        cleanupFile.delete();
      }
    }
  }

  @Test
  void testStrictBootstrapFailureResetsSingletonClosesPoolAndAllowsRecoveryRetry()
      throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AtomicReference<AppDbPool> failingPool = new AtomicReference<>();

      AppDbLifecycleManager failingManager =
          new AppDbLifecycleManager(
              scope::appDbConfig,
              cfg -> {
                AppDbPool pool = new AppDbPool(cfg);
                failingPool.set(pool);
                return pool;
              },
              AppDbSchemaManager::new,
              JdbcHopUserRepository::new,
              repo -> {
                HopUserStore store = HopUserStore.initializeWithRepository(repo);
                // Drop hop_users AFTER initializeWithRepository succeeded so strict bootstrap hits
                // real PG 42P01
                try (Connection conn = scope.openSchemaConnection();
                    Statement stmt = conn.createStatement()) {
                  stmt.execute("DROP TABLE " + scope.qualifiedUsersTable());
                } catch (Exception e) {
                  throw new IllegalStateException("Test table drop failed", e);
                }
                return store;
              },
              HopUserStore::reset,
              () -> HopSecurityBootstrap.runOnce(true));

      AppDbException ex = assertThrows(AppDbException.class, failingManager::start);
      assertTrue(ex.getMessage().contains("42P01"));
      PostgresIntegrationSupport.assertThrowableGraphSanitized(ex, backend);

      assertEquals(AppDbLifecycleManager.State.FAILED, failingManager.getState());
      assertFalse(failingManager.isDatabaseMode());
      assertTrue(failingPool.get().isClosed());

      // Retry with a fresh manager after failure must still run strict bootstrap (succeeded was
      // false)
      // First clean partial table hop_schema_version in schema so schema manager initializes
      // cleanly
      try (Connection conn = scope.openSchemaConnection();
          Statement stmt = conn.createStatement()) {
        stmt.execute("DROP TABLE IF EXISTS " + scope.qualifiedVersionTable());
      }

      AppDbLifecycleManager recoveryManager =
          new AppDbLifecycleManager(
              scope::appDbConfig,
              AppDbPool::new,
              AppDbSchemaManager::new,
              JdbcHopUserRepository::new,
              HopUserStore::initializeWithRepository,
              HopUserStore::reset,
              () -> HopSecurityBootstrap.runOnce(true));
      try {
        recoveryManager.start();
        assertEquals(AppDbLifecycleManager.State.ACTIVE_DATABASE, recoveryManager.getState());
        assertTrue(HopUserStore.getInstance().authenticate("admin", "admin").isPresent());
      } finally {
        recoveryManager.stopQuietly();
      }
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }
}
