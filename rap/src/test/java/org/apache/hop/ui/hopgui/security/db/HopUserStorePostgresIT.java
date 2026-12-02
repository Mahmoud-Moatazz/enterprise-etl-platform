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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import org.apache.hop.core.security.HopRole;
import org.apache.hop.core.security.HopSecurityBootstrapTestSupport;
import org.apache.hop.core.security.HopSecurityConfig;
import org.apache.hop.core.security.HopSecurityContext;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.HopUserStore;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.DuplicateUserException;
import org.apache.hop.core.security.repository.IHopUserRepository;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.PostgresBackend;
import org.apache.hop.ui.hopgui.security.db.PostgresIntegrationSupport.SchemaScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

/** End-to-end integration tests for {@link HopUserStore} backed by PostgreSQL. */
@Isolated
class HopUserStorePostgresIT {

  private static PostgresBackend backend;

  @TempDir Path tempDir;

  private String previousConfigFolder;

  @BeforeAll
  static void initBackend() {
    backend = PostgresIntegrationSupport.acquireBackend();
  }

  @BeforeEach
  void setupIsolatedGlobalState() {
    previousConfigFolder = System.getProperty("HOP_CONFIG_FOLDER");
    System.setProperty("HOP_CONFIG_FOLDER", tempDir.toAbsolutePath().toString());
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
    HopSecurityBootstrapTestSupport.resetBootstrap();
  }

  @AfterEach
  void restoreGlobalState() {
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
    HopSecurityBootstrapTestSupport.resetBootstrap();
    if (previousConfigFolder == null) {
      System.clearProperty("HOP_CONFIG_FOLDER");
    } else {
      System.setProperty("HOP_CONFIG_FOLDER", previousConfigFolder);
    }
  }

  @Test
  void testHopUserStoreEndToEndLifecycleAuthenticationRolesAndReload() throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema()) {
      AppDbPool pool1 = scope.newInitializedPool();
      HopUserStore store = HopUserStore.getInstance();
      IHopUserRepository defaultRepo = store.getRepository();

      // 1. Repository switch fails safely when schema has not been initialized yet
      JdbcHopUserRepository uninitializedRepo = new JdbcHopUserRepository(pool1);
      AppDbException uninitEx =
          assertThrows(AppDbException.class, () -> store.setRepository(uninitializedRepo));
      PostgresIntegrationSupport.assertThrowableGraphSanitized(uninitEx, backend);
      assertSame(defaultRepo, store.getRepository());

      // 2. Initialize PostgreSQL schema and switch HopUserStore to JdbcHopUserRepository
      assertEquals(1, new AppDbSchemaManager(pool1).ensureSchemaInitialized());
      JdbcHopUserRepository jdbcRepo = new JdbcHopUserRepository(pool1);
      store.setRepository(jdbcRepo);
      assertSame(jdbcRepo, store.getRepository());
      assertTrue(store.isEmpty());

      // 3. upsertUser hashes clear password via HopUserStore (PasswordHasher) & normalizes roles
      HopUser created =
          store.upsertUser("Alice", "S3cretPass!", List.of("hop-admin", "invalid-ignored"));
      assertEquals("Alice", created.getUsername());
      assertNotEquals("S3cretPass!", created.getPasswordHash());
      assertTrue(created.getPasswordHash().startsWith("pbkdf2$"));
      assertEquals(List.of(HopRole.ADMIN.getId()), created.getRoles());
      assertTrue(created.isEnabled());

      // 4. Case-insensitive authentication & lookup
      assertTrue(store.authenticate("Alice", "S3cretPass!").isPresent());
      assertTrue(store.authenticate("ALICE", "S3cretPass!").isPresent());
      assertTrue(store.authenticate("alice", "WrongPass").isEmpty());
      assertTrue(store.findUser("  aLiCe  ").isPresent());

      // 5. Disabled user cannot authenticate
      HopUser disabled =
          new HopUser("DisabledUser", created.getPasswordHash(), List.of("readonly"));
      disabled.setEnabled(false);
      jdbcRepo.saveUser(disabled);
      assertTrue(store.authenticate("DisabledUser", "S3cretPass!").isEmpty());

      // 6. Recreate store & repository cleanly against same PostgreSQL schema and verify reload
      HopUserStore.reset();
      AppDbPool pool2 = scope.newInitializedPool();
      HopUserStore reloadedStore = HopUserStore.getInstance();
      reloadedStore.setRepository(new JdbcHopUserRepository(pool2));

      HopUser reloadedAlice = reloadedStore.authenticate("alice", "S3cretPass!").orElseThrow();
      assertEquals("Alice", reloadedAlice.getUsername());
      assertEquals(List.of(HopRole.ADMIN.getId()), reloadedAlice.getRoles());
      assertTrue(reloadedStore.authenticate("disableduser", "S3cretPass!").isEmpty());

      // 7. Unchanged security context & container role expansion behavior
      HopSecurityContext ctx = HopUserStore.toSecurityContext(reloadedAlice);
      assertEquals("Alice", ctx.getUsername());
      assertFalse(ctx.isUnrestricted());
      assertTrue(ctx.getRoleIds().contains(HopRole.ADMIN.getId()));
      Set<String> expanded = HopUserStore.expandContainerRoleNames(reloadedAlice.getRoles());
      assertTrue(expanded.contains("admin"));
      assertTrue(expanded.contains("hop-admin"));

      // 8. replaceAllUsers through HopUserStore persists cleanly
      reloadedStore.replaceAllUsers(
          List.of(new HopUser("FreshAdmin", reloadedAlice.getPasswordHash(), List.of("operator"))));
      assertEquals(1, reloadedStore.listUsers().size());
      assertTrue(reloadedStore.authenticate("freshadmin", "S3cretPass!").isPresent());
      assertTrue(reloadedStore.authenticate("Alice", "S3cretPass!").isEmpty());
    }
  }

  @Test
  void testRegisterUserNormalizesEnforcesUserRoleRejectsDuplicatesAndAuthenticates()
      throws Exception {
    try (SchemaScope scope = backend.createIsolatedSchema();
        AppDbPool pool = scope.newInitializedPool()) {
      new AppDbSchemaManager(pool).ensureSchemaInitialized();
      IHopUserRepository repo = new JdbcHopUserRepository(pool);
      HopUserStore store = HopUserStore.getInstance();
      store.setRepository(repo);
      store.upsertUser("Admin", "AdminPass9", List.of(HopRole.ADMIN.getId()));

      HopUser registered = store.registerUser("  New.User@Team ", "PassWord6");
      assertEquals("new.user@team", registered.getUsername());
      assertEquals(List.of(HopRole.USER.getId()), registered.getRoles());
      assertTrue(registered.isEnabled());

      // Login succeeds across casings via existing HopUserStore authentication
      assertTrue(store.authenticate("NEW.USER@TEAM", "PassWord6").isPresent());
      assertTrue(store.authenticate("new.user@team", "PassWord6").isPresent());
      assertTrue(store.authenticate("new.user@team", "WrongPass").isEmpty());

      // Duplicate registration against registered user and bootstrap Admin fails without overwrite
      assertThrows(
          DuplicateUserException.class, () -> store.registerUser("NEW.USER@TEAM", "OtherPass9"));
      assertTrue(store.authenticate("new.user@team", "PassWord6").isPresent());

      assertThrows(
          DuplicateUserException.class, () -> store.registerUser("admin", "NotAdminPass9"));
      HopUser admin = store.findUser("Admin").orElseThrow();
      assertEquals("Admin", admin.getUsername());
      assertEquals(List.of(HopRole.ADMIN.getId()), admin.getRoles());
      assertTrue(store.authenticate("Admin", "AdminPass9").isPresent());

      // Real SQL failure does not get masked as DuplicateUserException or leak credentials
      try (Connection conn = scope.openSchemaConnection();
          Statement st = conn.createStatement()) {
        st.execute("DROP TABLE " + scope.qualifiedUsersTable());
      }
      AppDbException ex =
          assertThrows(AppDbException.class, () -> store.registerUser("anotheruser", "secret123"));
      assertFalse(ex instanceof DuplicateUserException);
      PostgresIntegrationSupport.assertThrowableGraphSanitized(ex, backend);
    }
  }
}
