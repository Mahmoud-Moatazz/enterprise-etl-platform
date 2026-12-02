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

package org.apache.hop.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.vfs2.FileObject;
import org.apache.hop.core.logging.HopLogStore;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.IHopUserRepository;
import org.apache.hop.core.vfs.HopVfs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated
class HopSecurityBootstrapTest {

  @BeforeAll
  static void initLogStore() {
    HopLogStore.init();
  }

  @TempDir Path tempDir;

  private String previousConfigFolder;
  private String previousMode;
  private String previousAllowDefaultAdmin;
  private String previousSeedDemo;
  private String previousAdminUser;
  private String previousAdminPass;

  @BeforeEach
  void setup() {
    previousConfigFolder = System.getProperty("HOP_CONFIG_FOLDER");
    previousMode = System.getProperty(HopSecurityBootstrap.ENV_SECURITY_MODE);
    previousAllowDefaultAdmin = System.getProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN);
    previousSeedDemo = System.getProperty(HopSecurityBootstrap.ENV_SEED_DEMO_USERS);
    previousAdminUser = System.getProperty(HopUserStore.ENV_ADMIN_USER);
    previousAdminPass = System.getProperty(HopUserStore.ENV_ADMIN_PASSWORD);

    System.setProperty("HOP_CONFIG_FOLDER", tempDir.toAbsolutePath().toString());
    System.clearProperty(HopSecurityBootstrap.ENV_SECURITY_MODE);
    System.clearProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN);
    System.clearProperty(HopSecurityBootstrap.ENV_SEED_DEMO_USERS);
    System.clearProperty(HopUserStore.ENV_ADMIN_USER);
    System.clearProperty(HopUserStore.ENV_ADMIN_PASSWORD);

    HopSecurityBootstrap.reset();
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
  }

  @AfterEach
  void cleanup() {
    HopSecurityBootstrap.reset();
    HopUserStore.reset();
    HopSecurityConfig.clearCache();

    restoreProperty("HOP_CONFIG_FOLDER", previousConfigFolder);
    restoreProperty(HopSecurityBootstrap.ENV_SECURITY_MODE, previousMode);
    restoreProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN, previousAllowDefaultAdmin);
    restoreProperty(HopSecurityBootstrap.ENV_SEED_DEMO_USERS, previousSeedDemo);
    restoreProperty(HopUserStore.ENV_ADMIN_USER, previousAdminUser);
    restoreProperty(HopUserStore.ENV_ADMIN_PASSWORD, previousAdminPass);
  }

  @Test
  void testLegacyRunOncePreservesOneAttemptLatchAndStrictRunOnceStillExecutesAndRetries()
      throws Exception {
    System.setProperty(HopSecurityBootstrap.ENV_SECURITY_MODE, "BASIC");
    System.setProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN, "true");

    // 1. Corrupt users.json causes non-strict runOnce() to fail silently and set legacyAttempted
    String usersJsonPath = HopUserStore.getUsersFilePath();
    FileObject fileObject = HopVfs.getFileObject(usersJsonPath);
    if (fileObject.getParent() != null) {
      fileObject.getParent().createFolder();
    }
    try (OutputStream out = HopVfs.getOutputStream(usersJsonPath, false)) {
      out.write("{corrupt".getBytes(StandardCharsets.UTF_8));
    }

    // Legacy non-strict invocation must NOT throw
    HopSecurityBootstrap.runOnce();

    // Even after fixing users.json, legacy non-strict runOnce() remains latched (does not retry)
    try (OutputStream out = HopVfs.getOutputStream(usersJsonPath, false)) {
      out.write("{\"users\":[]}".getBytes(StandardCharsets.UTF_8));
    }
    HopSecurityBootstrap.runOnce();
    assertTrue(
        HopUserStore.getInstance().isEmpty(), "Legacy latch must prevent retrying runOnce()");

    // 2. Strict runOnce(true) MUST NOT be blocked by the prior failed legacy attempt
    AtomicInteger saveCount = new AtomicInteger();
    IHopUserRepository failingBootstrapRepo =
        new IHopUserRepository() {
          @Override
          public void reload() {}

          @Override
          public List<HopUser> listUsers() {
            return List.of();
          }

          @Override
          public boolean isEmpty() {
            throw new AppDbException("Database offline during bootstrap [SQLState=08006]");
          }

          @Override
          public Optional<HopUser> findByUsername(String username) {
            return Optional.empty();
          }

          @Override
          public HopUser saveUser(HopUser user) {
            return user;
          }

          @Override
          public void replaceAllUsers(List<HopUser> users) {}

          @Override
          public boolean deleteUser(String username) {
            return false;
          }
        };
    HopUserStore.reset();
    HopUserStore.initializeWithRepository(failingBootstrapRepo);

    AppDbException ex =
        assertThrows(AppDbException.class, () -> HopSecurityBootstrap.runOnce(true));
    assertTrue(ex.getMessage().contains("08006"));

    // 3. After failure, succeeded remains false so retry against healthy repository works cleanly
    List<HopUser> healthyUsers = new CopyOnWriteArrayList<>();
    IHopUserRepository healthyRepo =
        new IHopUserRepository() {
          @Override
          public void reload() {}

          @Override
          public List<HopUser> listUsers() {
            return List.copyOf(healthyUsers);
          }

          @Override
          public boolean isEmpty() {
            return healthyUsers.isEmpty();
          }

          @Override
          public Optional<HopUser> findByUsername(String username) {
            return healthyUsers.stream()
                .filter(u -> u.getUsername().equalsIgnoreCase(username.trim()))
                .findFirst();
          }

          @Override
          public HopUser saveUser(HopUser user) {
            saveCount.incrementAndGet();
            healthyUsers.add(user);
            return user;
          }

          @Override
          public void replaceAllUsers(List<HopUser> users) {}

          @Override
          public boolean deleteUser(String username) {
            return false;
          }
        };

    HopUserStore.reset();
    HopUserStore.initializeWithRepository(healthyRepo);
    HopSecurityBootstrap.runOnce(true);

    assertEquals(1, saveCount.get());
    assertTrue(HopUserStore.getInstance().authenticate("admin", "admin").isPresent());

    // 4. Once succeeded=true, neither runOnce() nor runOnce(true) repeats bootstrap
    HopSecurityBootstrap.runOnce();
    HopSecurityBootstrap.runOnce(true);
    assertEquals(1, saveCount.get());
  }

  @Test
  void testStrictRunOnceWrapsUnexpectedRuntimeFailureSanitized() {
    System.setProperty(HopSecurityBootstrap.ENV_SECURITY_MODE, "BASIC");
    HopUserStore.reset();
    HopUserStore.initializeWithRepository(
        new IHopUserRepository() {
          @Override
          public void reload() {}

          @Override
          public List<HopUser> listUsers() {
            return List.of();
          }

          @Override
          public boolean isEmpty() {
            throw new IllegalStateException("SENSITIVE_INTERNAL_DETAIL");
          }

          @Override
          public Optional<HopUser> findByUsername(String username) {
            return Optional.empty();
          }

          @Override
          public HopUser saveUser(HopUser user) {
            return user;
          }

          @Override
          public void replaceAllUsers(List<HopUser> users) {}

          @Override
          public boolean deleteUser(String username) {
            return false;
          }
        });

    AppDbException ex =
        assertThrows(AppDbException.class, () -> HopSecurityBootstrap.runOnce(true));
    assertFalse(ex.getMessage().contains("SENSITIVE_INTERNAL_DETAIL"));
    assertNull(ex.getCause());
  }

  @Test
  void testLegacySuccessPreventsRepeatingInStrictCall() {
    System.setProperty(HopSecurityBootstrap.ENV_SECURITY_MODE, "BASIC");
    System.setProperty(HopSecurityBootstrap.ENV_ALLOW_DEFAULT_ADMIN, "true");

    HopSecurityBootstrap.runOnce();
    assertTrue(HopUserStore.getInstance().authenticate("admin", "admin").isPresent());

    // Subsequent strict call must see succeeded=true and remain a no-op
    AtomicInteger isEmptyCallsAfter = new AtomicInteger();
    HopUserStore.reset();
    HopUserStore.initializeWithRepository(
        new IHopUserRepository() {
          @Override
          public void reload() {}

          @Override
          public List<HopUser> listUsers() {
            return List.of();
          }

          @Override
          public boolean isEmpty() {
            isEmptyCallsAfter.incrementAndGet();
            return true;
          }

          @Override
          public Optional<HopUser> findByUsername(String username) {
            return Optional.empty();
          }

          @Override
          public HopUser saveUser(HopUser user) {
            return user;
          }

          @Override
          public void replaceAllUsers(List<HopUser> users) {}

          @Override
          public boolean deleteUser(String username) {
            return false;
          }
        });

    HopSecurityBootstrap.runOnce(true);
    assertEquals(0, isEmptyCallsAfter.get());
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }
}
