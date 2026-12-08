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

package org.apache.hop.ui.hopgui.perspective.configuration.tabs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.core.security.HopRole;
import org.apache.hop.core.security.HopSecurityConfig;
import org.apache.hop.core.security.HopUser;
import org.apache.hop.core.security.HopUserStore;
import org.apache.hop.core.security.PasswordHasher;
import org.apache.hop.core.security.repository.IHopUserRepository;
import org.apache.hop.core.security.repository.JsonFileHopUserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Regression tests for {@link ConfigSecurityTab} preserving active user repositories on reload. */
class ConfigSecurityTabTest {

  @TempDir Path tempDir;

  private String previousConfigFolder;

  @BeforeEach
  void setUp() {
    previousConfigFolder = System.getProperty("HOP_CONFIG_FOLDER");
    System.setProperty("HOP_CONFIG_FOLDER", tempDir.toAbsolutePath().toString());
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
  }

  @AfterEach
  void tearDown() {
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
    if (previousConfigFolder == null) {
      System.clearProperty("HOP_CONFIG_FOLDER");
    } else {
      System.setProperty("HOP_CONFIG_FOLDER", previousConfigFolder);
    }
  }

  @Test
  void testReloadFromDiskPreservesInjectedRepositoryAndAuthentication() {
    AtomicInteger reloadCount = new AtomicInteger();
    List<HopUser> users =
        new CopyOnWriteArrayList<>(
            List.of(
                new HopUser(
                    "admin", PasswordHasher.hash("AdminSecret!"), List.of(HopRole.ADMIN.getId()))));

    IHopUserRepository dbBackedRepo =
        new IHopUserRepository() {
          @Override
          public void reload() {
            reloadCount.incrementAndGet();
          }

          @Override
          public List<HopUser> listUsers() {
            return List.copyOf(users);
          }

          @Override
          public boolean isEmpty() {
            return users.isEmpty();
          }

          @Override
          public Optional<HopUser> findByUsername(String username) {
            if (username == null) {
              return Optional.empty();
            }
            return users.stream()
                .filter(u -> u.getUsername().equalsIgnoreCase(username.trim()))
                .findFirst();
          }

          @Override
          public HopUser saveUser(HopUser user) {
            users.add(user);
            return user;
          }

          @Override
          public void replaceAllUsers(List<HopUser> newUsers) {
            users.clear();
            users.addAll(newUsers);
          }

          @Override
          public boolean deleteUser(String username) {
            return users.removeIf(u -> u.getUsername().equalsIgnoreCase(username.trim()));
          }
        };

    HopUserStore.initializeWithRepository(dbBackedRepo);
    assertTrue(HopUserStore.getInstance().authenticate("admin", "AdminSecret!").isPresent());

    ConfigSecurityTab tab = new ConfigSecurityTab();
    tab.reloadFromDisk();

    assertSame(dbBackedRepo, HopUserStore.getInstance().getRepository());
    assertFalse(HopUserStore.getInstance().getRepository() instanceof JsonFileHopUserRepository);
    assertEquals(2, reloadCount.get());
    assertTrue(HopUserStore.getInstance().authenticate("admin", "AdminSecret!").isPresent());
  }
}
