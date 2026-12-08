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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.apache.commons.vfs2.FileObject;
import org.apache.hop.core.security.repository.AppDbException;
import org.apache.hop.core.security.repository.DuplicateUserException;
import org.apache.hop.core.security.repository.IHopUserRepository;
import org.apache.hop.core.security.repository.JsonFileHopUserRepository;
import org.apache.hop.core.vfs.HopVfs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HopUserStoreTest {

  @TempDir Path tempDir;

  private String previousConfigFolder;

  private void deleteStoreFileSilently() {
    try {
      String path = HopUserStore.getUsersFilePath();
      if (HopVfs.fileExists(path)) {
        FileObject file = HopVfs.getFileObject(path);
        file.delete();
      }
    } catch (Exception ignored) {
      // Ignored for tests
    }
  }

  @BeforeEach
  void setConfigFolder() {
    previousConfigFolder = System.getProperty("HOP_CONFIG_FOLDER");
    System.setProperty("HOP_CONFIG_FOLDER", tempDir.toAbsolutePath().toString());
    deleteStoreFileSilently();
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
    HopSecurityBootstrap.reset();
  }

  @AfterEach
  void restore() {
    deleteStoreFileSilently();
    HopUserStore.reset();
    HopSecurityConfig.clearCache();
    HopSecurityBootstrap.reset();
    if (previousConfigFolder == null) {
      System.clearProperty("HOP_CONFIG_FOLDER");
    } else {
      System.setProperty("HOP_CONFIG_FOLDER", previousConfigFolder);
    }
  }

  @Test
  void authenticateAndRoles() {
    HopUserStore store = HopUserStore.getInstance();
    store.upsertUser("alice", "pw", List.of("operator"));
    assertTrue(store.authenticate("alice", "pw").isPresent());
    assertTrue(store.authenticate("alice", "wrong").isEmpty());
    assertTrue(store.authenticate("nobody", "pw").isEmpty());

    HopUser user = store.findUser("alice").orElseThrow();
    HopSecurityContext ctx = HopUserStore.toSecurityContext(user);
    assertEquals("alice", ctx.getUsername());
    assertTrue(ctx.allows(Permission.RUN_EXECUTE));
    assertFalse(ctx.allows(Permission.FILE_SAVE));

    Set<String> expanded = HopUserStore.expandContainerRoleNames(user.getRoles());
    assertTrue(expanded.contains("operator") || expanded.contains("hop-operator"));
  }

  @Test
  void seedDemoUsers() {
    HopUserStore store = HopUserStore.getInstance();
    store.seedDemoUsersIfEmpty();
    if (store.findUser("viewer").isEmpty()) {
      store.upsertUser("viewer", "viewer", List.of("readonly"));
    }
    assertTrue(store.authenticate("viewer", "viewer").isPresent());
    HopSecurityContext ctx = HopUserStore.toSecurityContext(store.findUser("viewer").orElseThrow());
    assertFalse(ctx.allows(Permission.RUN_EXECUTE));
    assertTrue(ctx.allows(Permission.FILE_VIEW));
  }

  @Test
  void passwordHasherRoundTripFileFormat() throws Exception {
    String hash = PasswordHasher.hash("demo");
    Path file = tempDir.resolve("hash.txt");
    Files.writeString(file, hash);
    String loaded = Files.readString(file).trim();
    assertTrue(PasswordHasher.verify("demo", loaded));
  }

  @Test
  void testDefaultRepositoryIsJsonFileHopUserRepository() {
    HopUserStore store = HopUserStore.getInstance();
    assertNotNull(store.getRepository());
    assertTrue(store.getRepository() instanceof JsonFileHopUserRepository);
  }

  @Test
  void testCustomRepositoryInjection() {
    HopUserStore store = HopUserStore.getInstance();

    // In-memory dummy repository to verify delegation
    List<HopUser> memUsers = new ArrayList<>();
    IHopUserRepository customRepo =
        new IHopUserRepository() {
          @Override
          public void reload() {}

          @Override
          public List<HopUser> listUsers() {
            return List.copyOf(memUsers);
          }

          @Override
          public boolean isEmpty() {
            return memUsers.isEmpty();
          }

          @Override
          public Optional<HopUser> findByUsername(String username) {
            return memUsers.stream()
                .filter(u -> u.getUsername().equalsIgnoreCase(username))
                .findFirst();
          }

          @Override
          public HopUser saveUser(HopUser user) {
            memUsers.removeIf(u -> u.getUsername().equalsIgnoreCase(user.getUsername()));
            memUsers.add(user);
            return user;
          }

          @Override
          public void replaceAllUsers(List<HopUser> users) {
            memUsers.clear();
            if (users != null) {
              memUsers.addAll(users);
            }
          }

          @Override
          public boolean deleteUser(String username) {
            return memUsers.removeIf(u -> u.getUsername().equalsIgnoreCase(username));
          }
        };

    store.setRepository(customRepo);
    assertEquals(customRepo, store.getRepository());
    assertTrue(store.isEmpty());

    store.upsertUser("customUser", "secret123", List.of("admin"));
    assertFalse(store.isEmpty());
    assertEquals(1, store.listUsers().size());
    assertTrue(store.authenticate("customUser", "secret123").isPresent());

    assertThrows(IllegalArgumentException.class, () -> store.setRepository(null));
  }

  @Test
  void testDisabledUserCannotAuthenticate() {
    HopUserStore store = HopUserStore.getInstance();
    store.upsertUser("disabledUser", "pass", List.of("user"));
    assertTrue(store.authenticate("disabledUser", "pass").isPresent());

    // Disable the user
    HopUser user = store.findUser("disabledUser").orElseThrow();
    user.setEnabled(false);
    store.replaceAllUsers(List.of(user));

    // Must fail authentication even with the correct password
    assertTrue(store.authenticate("disabledUser", "pass").isEmpty());
  }

  @Test
  void testBootstrapAdminBehavior() {
    HopUserStore store = HopUserStore.getInstance();
    assertTrue(store.isEmpty());

    // With allowDefaultAdmin = false and env unset, bootstrap returns false
    boolean createdNoDefault = store.bootstrapAdminIfEmpty(false);
    assertFalse(createdNoDefault);
    assertTrue(store.isEmpty());

    // With allowDefaultAdmin = true, bootstraps admin/admin
    boolean createdDefault = store.bootstrapAdminIfEmpty(true);
    assertTrue(createdDefault);
    assertFalse(store.isEmpty());
    assertTrue(store.authenticate("admin", "admin").isPresent());

    // Subsequent call returns false because store is no longer empty
    assertFalse(store.bootstrapAdminIfEmpty(true));
  }

  @Test
  void testRoleNormalizationAndSecurityContext() {
    HopUserStore store = HopUserStore.getInstance();
    // Test with mixed alias roles and null roles
    HopUser user =
        store.upsertUser("multiRole", "pass", List.of("admin", "hop-operator", "unknownRole"));
    assertEquals("multiRole", user.getUsername());
    assertTrue(user.getRoles().contains("admin"));

    HopSecurityContext ctx = HopUserStore.toSecurityContext(user);
    assertTrue(ctx.allows(Permission.FILE_SAVE));
    assertTrue(ctx.allows(Permission.RUN_EXECUTE));

    // Unrestricted context for null user
    HopSecurityContext unrestricted = HopUserStore.toSecurityContext(null);
    assertTrue(unrestricted.allows(Permission.FILE_SAVE));
  }

  @Test
  void testReplaceAllUsersAndReload() {
    HopUserStore store = HopUserStore.getInstance();
    store.upsertUser("initial", "pass", List.of("user"));
    assertEquals(1, store.listUsers().size());

    String hash1 = PasswordHasher.hash("p1");
    String hash2 = PasswordHasher.hash("p2");
    List<HopUser> batch =
        List.of(
            new HopUser("batch1", hash1, List.of("admin")),
            new HopUser("batch2", hash2, List.of("readonly")));

    store.replaceAllUsers(batch);
    assertEquals(2, store.listUsers().size());
    assertTrue(store.authenticate("batch1", "p1").isPresent());
    assertTrue(store.authenticate("batch2", "p2").isPresent());
    assertTrue(store.findUser("initial").isEmpty());

    // Reload from repository/disk recovers exact users
    store.reload();
    assertEquals(2, store.listUsers().size());
    assertTrue(store.authenticate("batch1", "p1").isPresent());
  }

  @Test
  void testReadExistingUsersJsonFixture() throws Exception {
    String usersJsonPath = HopUserStore.getUsersFilePath();
    FileObject fileObject = HopVfs.getFileObject(usersJsonPath);
    FileObject parentFolder = fileObject.getParent();
    if (parentFolder != null && !parentFolder.exists()) {
      parentFolder.createFolder();
    }

    String fixture =
        """
        {
          "users" : [ {
            "username" : "fixtureAdmin",
            "passwordHash" : "%s",
            "roles" : [ "admin" ],
            "enabled" : true
          } ]
        }
        """
            .formatted(PasswordHasher.hash("fixturePass"));

    try (OutputStream out = HopVfs.getOutputStream(usersJsonPath, false)) {
      out.write(fixture.getBytes(StandardCharsets.UTF_8));
    }

    HopUserStore store = HopUserStore.getInstance();
    store.reload();

    assertFalse(store.isEmpty());
    Optional<HopUser> found = store.findUser("fixtureAdmin");
    assertTrue(found.isPresent());
    assertTrue(store.authenticate("fixtureAdmin", "fixturePass").isPresent());
    assertTrue(store.authenticate("fixtureAdmin", "wrongPass").isEmpty());
  }

  @Test
  void testInjectedRepositoryReloadFailureDoesNotSwitchReference() {
    HopUserStore store = HopUserStore.getInstance();
    IHopUserRepository initialRepo = store.getRepository();
    assertNotNull(initialRepo);

    IHopUserRepository brokenRepo =
        new IHopUserRepository() {
          @Override
          public void reload() {
            throw new org.apache.hop.core.security.repository.AppDbException(
                "Database connection severed");
          }

          @Override
          public List<HopUser> listUsers() {
            return List.of();
          }

          @Override
          public boolean isEmpty() {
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
        };

    assertThrows(
        org.apache.hop.core.security.repository.AppDbException.class,
        () -> store.setRepository(brokenRepo));

    // Verify repository reference was NOT switched to brokenRepo
    assertEquals(initialRepo, store.getRepository());
  }

  @Test
  void testCorruptedSecurityFilePreventsBootstrapAdminAndDataLoss() throws Exception {
    String usersJsonPath = HopUserStore.getUsersFilePath();
    FileObject fileObject = HopVfs.getFileObject(usersJsonPath);
    FileObject parentFolder = fileObject.getParent();
    if (parentFolder != null && !parentFolder.exists()) {
      parentFolder.createFolder();
    }

    String corruptedContent = "{ corrupted json content without closing braces";
    try (OutputStream out = HopVfs.getOutputStream(usersJsonPath, false)) {
      out.write(corruptedContent.getBytes(StandardCharsets.UTF_8));
    }

    // 1. Initializing HopUserStore on a corrupted file must fail fast with AppDbException
    assertThrows(
        org.apache.hop.core.security.repository.AppDbException.class,
        () -> HopUserStore.getInstance());

    // 2. Verify that an already-instantiated store also fails fast on reload when file is corrupted
    // First initialize a clean store instance
    try (OutputStream out = HopVfs.getOutputStream(usersJsonPath, false)) {
      out.write("{\"users\":[]}".getBytes(StandardCharsets.UTF_8));
    }
    HopUserStore store = HopUserStore.getInstance();

    // Now corrupt the file on disk
    try (OutputStream out = HopVfs.getOutputStream(usersJsonPath, false)) {
      out.write(corruptedContent.getBytes(StandardCharsets.UTF_8));
    }

    // Reloading the corrupted file must fail fast with AppDbException
    assertThrows(
        org.apache.hop.core.security.repository.AppDbException.class, () -> store.reload());

    // 3. Verify the file was NOT overwritten and retains its original bytes
    String remainingContent;
    try (var in = HopVfs.getInputStream(usersJsonPath)) {
      remainingContent = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    assertEquals(corruptedContent, remainingContent);
  }

  @Test
  void testInitializeWithRepositoryIgnoresMissingCorruptAndZeroByteUsersJson() throws Exception {
    for (String scenario : List.of("missing", "corrupt", "zero-byte")) {
      HopUserStore.reset();
      deleteStoreFileSilently();
      String usersJsonPath = HopUserStore.getUsersFilePath();
      FileObject fileObject = HopVfs.getFileObject(usersJsonPath);
      if ("corrupt".equals(scenario) || "zero-byte".equals(scenario)) {
        FileObject parent = fileObject.getParent();
        if (parent != null && !parent.exists()) {
          parent.createFolder();
        }
        try (OutputStream out = HopVfs.getOutputStream(usersJsonPath, false)) {
          if ("corrupt".equals(scenario)) {
            out.write("{not valid json".getBytes(StandardCharsets.UTF_8));
          }
        }
      }

      java.util.concurrent.atomic.AtomicInteger reloadCount =
          new java.util.concurrent.atomic.AtomicInteger();
      IHopUserRepository customRepo =
          simpleInMemoryRepo(reloadCount, new HopUser("dbadmin", "hash", List.of("admin")));

      HopUserStore store = HopUserStore.initializeWithRepository(customRepo);
      assertEquals(1, reloadCount.get(), "Scenario " + scenario + " must reload strictly once");
      assertEquals(customRepo, store.getRepository());
      assertTrue(store.findUser("dbadmin").isPresent());
    }
  }

  @Test
  void testInitializeWithRepositoryReloadFailureDoesNotPublishOrCorruptExistingStore()
      throws Exception {
    assertThrows(IllegalArgumentException.class, () -> HopUserStore.initializeWithRepository(null));

    IHopUserRepository brokenRepo =
        new IHopUserRepository() {
          @Override
          public void reload() {
            throw new org.apache.hop.core.security.repository.AppDbException("DB unavailable");
          }

          @Override
          public List<HopUser> listUsers() {
            return List.of();
          }

          @Override
          public boolean isEmpty() {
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
        };

    // 1. When instance is null, reload failure leaves singleton uninitialized
    assertThrows(
        org.apache.hop.core.security.repository.AppDbException.class,
        () -> HopUserStore.initializeWithRepository(brokenRepo));
    // Verify singleton was not published by creating a clean FILE store afterward
    HopUserStore fileStore = HopUserStore.getInstance();
    IHopUserRepository fileRepo = fileStore.getRepository();
    fileStore.upsertUser("fileadmin", "Secret123!", List.of("admin"));

    // 2. When FILE store already exists, failed switch preserves existing FILE repository
    assertThrows(
        org.apache.hop.core.security.repository.AppDbException.class,
        () -> HopUserStore.initializeWithRepository(brokenRepo));
    assertEquals(fileRepo, fileStore.getRepository());
    assertTrue(fileStore.authenticate("fileadmin", "Secret123!").isPresent());
  }

  @Test
  void testConcurrentGetInstanceAndInitializeWithRepository() throws Exception {
    java.util.concurrent.atomic.AtomicInteger reloadCount =
        new java.util.concurrent.atomic.AtomicInteger();
    IHopUserRepository dbRepo =
        simpleInMemoryRepo(reloadCount, new HopUser("dbuser", "hash", List.of("user")));

    java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.ExecutorService executor =
        java.util.concurrent.Executors.newFixedThreadPool(4);
    try {
      List<java.util.concurrent.Future<HopUserStore>> futures = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        futures.add(
            executor.submit(
                () -> {
                  startGate.await();
                  return HopUserStore.getInstance();
                }));
      }
      futures.add(
          executor.submit(
              () -> {
                startGate.await();
                return HopUserStore.initializeWithRepository(dbRepo);
              }));

      startGate.countDown();
      HopUserStore reference = futures.get(0).get(10, java.util.concurrent.TimeUnit.SECONDS);
      for (var future : futures) {
        assertEquals(reference, future.get(10, java.util.concurrent.TimeUnit.SECONDS));
      }
      assertEquals(dbRepo, reference.getRepository());
      assertEquals(1, reloadCount.get());
    } finally {
      executor.shutdownNow();
      executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
    }
  }

  @Test
  void testDefaultCreateUserIfAbsentFailsClosed() {
    IHopUserRepository minimalRepo =
        new IHopUserRepository() {
          @Override
          public void reload() {}

          @Override
          public List<HopUser> listUsers() {
            return List.of();
          }

          @Override
          public boolean isEmpty() {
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
        };

    assertThrows(
        UnsupportedOperationException.class,
        () -> minimalRepo.createUserIfAbsent(new HopUser("alice", "hash", List.of("user"))));
  }

  @Test
  void testRegisterUserNormalizesUsernameValidatesRulesAndAssignsUserRole() {
    HopUserStore store = HopUserStore.getInstance();

    // Preserves raw password boundaries while trimming + lowercasing username
    String rawPasswordWithSpaces = "  p s1  ";
    HopUser created = store.registerUser("  Alice.Dev_1@corp  ", rawPasswordWithSpaces);
    assertEquals("alice.dev_1@corp", created.getUsername());
    assertEquals(List.of(HopRole.USER.getId()), created.getRoles());
    assertTrue(created.isEnabled());
    assertTrue(store.authenticate("ALICE.DEV_1@CORP", rawPasswordWithSpaces).isPresent());
    assertTrue(store.authenticate("alice.dev_1@corp", "p s1").isEmpty());

    // Exact regex allowance (including consecutive dots allowed by ^[a-z0-9][a-z0-9._@-]*$)
    HopUser dotted = store.registerUser("a..b", "abcdef");
    assertEquals("a..b", dotted.getUsername());

    // 128-char boundaries
    String maxUser = "u" + "a".repeat(127);
    String maxPass = "p".repeat(128);
    HopUser boundary = store.registerUser(maxUser, maxPass);
    assertEquals(maxUser, boundary.getUsername());
    assertTrue(store.authenticate(maxUser, maxPass).isPresent());

    // Invalid usernames
    for (String badUser :
        List.of("", "   ", "ab", "u" + "a".repeat(128), "_bad", ".bad", "bad name", "bad/name")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> store.registerUser(badUser, "validPass"),
          "Expected rejection for username: " + badUser);
    }
    assertThrows(IllegalArgumentException.class, () -> store.registerUser(null, "validPass"));

    // Invalid passwords (null, empty, whitespace, NUL, <6, >128)
    for (String badPass : List.of("", "      ", "12345", "p".repeat(129), "pass\0word")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> store.registerUser("validuser", badPass),
          "Expected rejection for password");
    }
    assertThrows(IllegalArgumentException.class, () -> store.registerUser("validuser", null));
  }

  @Test
  void testRegisterUserPreservesExistingAndBootstrapAdminAndNeverFallsBackOnDbFailure() {
    // 1. Seed mixed-case admin via unchanged bootstrap / upsertUser
    HopUserStore store = HopUserStore.getInstance();
    store.upsertUser("BootAdmin", "AdminPass1!", List.of(HopRole.ADMIN.getId()));

    // Registering case variants collides and never overwrites admin password or role
    assertThrows(
        DuplicateUserException.class, () -> store.registerUser(" bootadmin ", "Hijack123"));
    HopUser adminStillIntact = store.authenticate("BOOTADMIN", "AdminPass1!").orElseThrow();
    assertEquals("BootAdmin", adminStillIntact.getUsername());
    assertEquals(List.of(HopRole.ADMIN.getId()), adminStillIntact.getRoles());
    assertTrue(store.authenticate("bootadmin", "Hijack123").isEmpty());

    // 2. Delegating via injected repository in DATABASE-like mode propagates AppDbException with no
    // fallback
    IHopUserRepository failingDbRepo =
        new IHopUserRepository() {
          @Override
          public void reload() {}

          @Override
          public List<HopUser> listUsers() {
            return List.of();
          }

          @Override
          public boolean isEmpty() {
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
          public HopUser createUserIfAbsent(HopUser user) {
            throw new AppDbException("Simulated DB down");
          }

          @Override
          public void replaceAllUsers(List<HopUser> users) {}

          @Override
          public boolean deleteUser(String username) {
            return false;
          }
        };
    HopUserStore dbStore = HopUserStore.initializeWithRepository(failingDbRepo);
    assertThrows(AppDbException.class, () -> dbStore.registerUser("dbuser1", "secret12"));
    assertEquals(failingDbRepo, dbStore.getRepository());
  }

  @Test
  void testReloadPreservesInitializedRepositoryAndAuthentication() {
    java.util.concurrent.atomic.AtomicInteger reloadCount =
        new java.util.concurrent.atomic.AtomicInteger();
    HopUser admin =
        new HopUser("admin", PasswordHasher.hash("AdminSecret!"), List.of(HopRole.ADMIN.getId()));
    IHopUserRepository customRepo = simpleInMemoryRepo(reloadCount, admin);

    HopUserStore store = HopUserStore.initializeWithRepository(customRepo);
    assertSame(customRepo, store.getRepository());
    assertEquals(1, reloadCount.get());
    assertTrue(store.authenticate("admin", "AdminSecret!").isPresent());

    HopUserStore.getInstance().reload();

    assertSame(customRepo, HopUserStore.getInstance().getRepository());
    assertFalse(HopUserStore.getInstance().getRepository() instanceof JsonFileHopUserRepository);
    assertEquals(2, reloadCount.get());
    assertTrue(HopUserStore.getInstance().authenticate("admin", "AdminSecret!").isPresent());
  }

  private static IHopUserRepository simpleInMemoryRepo(
      java.util.concurrent.atomic.AtomicInteger reloadCount, HopUser initialUser) {
    List<HopUser> users = new java.util.concurrent.CopyOnWriteArrayList<>();
    if (initialUser != null) {
      users.add(initialUser);
    }
    return new IHopUserRepository() {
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
        users.removeIf(u -> u.getUsername().equalsIgnoreCase(user.getUsername()));
        users.add(user);
        return user;
      }

      @Override
      public synchronized HopUser createUserIfAbsent(HopUser user) {
        for (HopUser existing : users) {
          if (existing.getUsername().equalsIgnoreCase(user.getUsername().trim())) {
            throw new DuplicateUserException("Username already exists.");
          }
        }
        users.add(user);
        return user;
      }

      @Override
      public void replaceAllUsers(List<HopUser> newUsers) {
        users.clear();
        if (newUsers != null) {
          users.addAll(newUsers);
        }
      }

      @Override
      public boolean deleteUser(String username) {
        return username != null
            && users.removeIf(u -> u.getUsername().equalsIgnoreCase(username.trim()));
      }
    };
  }
}
