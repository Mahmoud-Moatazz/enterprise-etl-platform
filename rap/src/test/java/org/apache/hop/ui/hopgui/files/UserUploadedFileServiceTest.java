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

package org.apache.hop.ui.hopgui.files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UserUploadedFileServiceTest {

  @TempDir Path tempDir;

  @Test
  void acceptsAllDefaultAllowedExtensionsCaseInsensitivelyAndPreservesOriginalFilename()
      throws Exception {
    Path uploadRoot = tempDir.resolve("hop_files");
    UserUploadedFileService service =
        new UserUploadedFileService(
            uploadRoot,
            UserUploadedFileService.DEFAULT_MAX_UPLOAD_BYTES,
            Set.copyOf(UserUploadedFileService.DEFAULT_ALLOWED_EXTENSIONS));

    List<String> filenames =
        List.of(
            "Customers-2026.CSV",
            "notes.txt",
            "export.TSV",
            "Quarterly_Report.Xlsx",
            "legacy.xls",
            "payload.JSON",
            "config.XML",
            "records.dat");

    for (String name : filenames) {
      Path source = Files.createTempFile(tempDir, "src-", ".tmp");
      Files.writeString(source, "sample-content-" + name, StandardCharsets.UTF_8);

      UserUploadedFileService.UploadResult result =
          service.storeUploadedFile("Alice", name, source);

      assertEquals(name, result.filename());
      assertEquals("alice", result.userDirectoryName());
      assertEquals(uploadRoot.resolve("alice").resolve(name).toRealPath(), result.storedPath());
      assertTrue(Files.exists(result.storedPath()));
      assertEquals("sample-content-" + name, Files.readString(result.storedPath()));
    }
  }

  @Test
  void rejectsDisallowedExtensionsIncludingExecutablesScriptsArchivesAndHopFiles() {
    UserUploadedFileService service =
        new UserUploadedFileService(
            tempDir.resolve("hop_files"),
            UserUploadedFileService.DEFAULT_MAX_UPLOAD_BYTES,
            UserUploadedFileService.parseAllowedExtensions(null));

    List<String> rejected =
        List.of(
            "run.exe",
            "deploy.sh",
            "script.bat",
            "setup.cmd",
            "tool.ps1",
            "evil.js",
            "plugin.jar",
            "pipeline.hpl",
            "workflow.hwf",
            "bundle.zip",
            "archive.gz",
            "archive.tar",
            "README");

    for (String name : rejected) {
      assertThrows(
          IllegalArgumentException.class,
          () -> service.validateFilename(name),
          "Expected rejection for: " + name);
    }
  }

  @Test
  void rejectsInvalidMisleadingAndTraversalFilenames() {
    UserUploadedFileService service =
        new UserUploadedFileService(
            tempDir.resolve("hop_files"),
            UserUploadedFileService.DEFAULT_MAX_UPLOAD_BYTES,
            UserUploadedFileService.parseAllowedExtensions(null));

    List<String> invalid =
        List.of(
            "",
            "   ",
            ".csv",
            "customers.csv.",
            " customers.csv",
            "customers.csv ",
            "../../etc/passwd.csv",
            "..\\evil.csv",
            "subdir/customers.csv",
            "payload.csv.exe",
            "double..dot.csv",
            "bad\0name.csv",
            "bad\nname.csv",
            "CON.csv",
            "nul.txt");

    for (String name : invalid) {
      assertThrows(
          IllegalArgumentException.class,
          () -> service.validateFilename(name),
          "Expected rejection for invalid filename: " + name);
    }
  }

  @Test
  void rejectsOversizedFileAndDuplicateFilenameWithoutOverwriting() throws Exception {
    Path uploadRoot = tempDir.resolve("hop_files");
    UserUploadedFileService service =
        new UserUploadedFileService(
            uploadRoot, 16L, UserUploadedFileService.parseAllowedExtensions(".csv,.txt"));

    Path tooLarge = Files.createTempFile(tempDir, "large-", ".tmp");
    Files.writeString(tooLarge, "01234567890123456789", StandardCharsets.UTF_8);
    assertThrows(Exception.class, () -> service.storeUploadedFile("alice", "big.csv", tooLarge));

    Path valid = Files.createTempFile(tempDir, "valid-", ".tmp");
    Files.writeString(valid, "id,name\n1,a", StandardCharsets.UTF_8);
    UserUploadedFileService.UploadResult first =
        service.storeUploadedFile("alice", "customers.csv", valid);
    assertTrue(Files.exists(first.storedPath()));

    Path duplicate = Files.createTempFile(tempDir, "dup-", ".tmp");
    Files.writeString(duplicate, "id,name\n2,b", StandardCharsets.UTF_8);
    assertThrows(
        FileAlreadyExistsException.class,
        () -> service.storeUploadedFile("alice", "customers.csv", duplicate));
    assertEquals("id,name\n1,a", Files.readString(first.storedPath()));
  }

  @Test
  void isolatesUsersAndRejectsUnauthenticatedOrTraversalUsernames() throws Exception {
    Path uploadRoot = tempDir.resolve("hop_files");
    UserUploadedFileService service =
        new UserUploadedFileService(
            uploadRoot, 1024L, UserUploadedFileService.parseAllowedExtensions(".csv,.json"));

    assertThrows(
        SecurityException.class, () -> UserUploadedFileService.sanitizeUserDirectory(null));
    assertThrows(
        SecurityException.class, () -> UserUploadedFileService.sanitizeUserDirectory("  "));
    assertThrows(
        SecurityException.class, () -> UserUploadedFileService.sanitizeUserDirectory("anonymous"));
    assertThrows(
        IllegalArgumentException.class,
        () -> UserUploadedFileService.sanitizeUserDirectory("../bob"));
    assertThrows(
        IllegalArgumentException.class,
        () -> UserUploadedFileService.sanitizeUserDirectory("alice/bob"));

    Path sourceA = Files.createTempFile(tempDir, "a-", ".tmp");
    Files.writeString(sourceA, "a", StandardCharsets.UTF_8);
    Path sourceB = Files.createTempFile(tempDir, "b-", ".tmp");
    Files.writeString(sourceB, "b", StandardCharsets.UTF_8);

    UserUploadedFileService.UploadResult resA =
        service.storeUploadedFile("Alice", "data.csv", sourceA);
    UserUploadedFileService.UploadResult resB =
        service.storeUploadedFile("Bob", "data.csv", sourceB);

    assertEquals("alice", resA.userDirectoryName());
    assertEquals("bob", resB.userDirectoryName());
    assertEquals("a", Files.readString(resA.storedPath()));
    assertEquals("b", Files.readString(resB.storedPath()));
  }

  @Test
  void parsesConfiguredExtensionsAndMaxSizeSafely() {
    Set<String> custom =
        UserUploadedFileService.parseAllowedExtensions(" CSV , .parquet , bad!ext ");
    assertEquals(Set.of(".csv", ".parquet"), custom);
    assertEquals(
        Set.copyOf(UserUploadedFileService.DEFAULT_ALLOWED_EXTENSIONS),
        UserUploadedFileService.parseAllowedExtensions("   "));
    assertEquals(
        UserUploadedFileService.DEFAULT_MAX_UPLOAD_BYTES,
        UserUploadedFileService.parseMaxBytes("not-a-number"));
    assertEquals(
        UserUploadedFileService.DEFAULT_MAX_UPLOAD_BYTES,
        UserUploadedFileService.parseMaxBytes("-5"));
    assertEquals(12345L, UserUploadedFileService.parseMaxBytes("12345"));
    assertEquals("50.0 MB", UserUploadedFileService.formatSize(50L * 1024L * 1024L));
  }

  @Test
  void preventsUsernameSanitizationCollisionsAndRejectsNonAlphanumericNames() {
    String plusDir = UserUploadedFileService.sanitizeUserDirectory("alice+1");
    String underscoreDir = UserUploadedFileService.sanitizeUserDirectory("alice_1");
    assertEquals("alice_1", underscoreDir);
    assertNotEquals(underscoreDir, plusDir);
    assertEquals(plusDir, UserUploadedFileService.sanitizeUserDirectory("ALICE+1"));

    String atDir = UserUploadedFileService.sanitizeUserDirectory("alice@corp");
    String corpUnderscoreDir = UserUploadedFileService.sanitizeUserDirectory("alice_corp");
    assertEquals("alice_corp", corpUnderscoreDir);
    assertNotEquals(corpUnderscoreDir, atDir);
    assertEquals(atDir, UserUploadedFileService.sanitizeUserDirectory("alice@corp"));

    assertEquals("alice", UserUploadedFileService.sanitizeUserDirectory("Alice"));
    assertEquals("alice.smith", UserUploadedFileService.sanitizeUserDirectory("alice.smith"));

    for (String bad : List.of("@@", "___", "...", "!!!")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> UserUploadedFileService.sanitizeUserDirectory(bad),
          "Expected rejection for non-alphanumeric username: " + bad);
    }
  }

  @Test
  void concurrentDuplicateUploadsAllowExactlyOneWinnerWithoutOverwrite() throws Exception {
    Path uploadRoot = tempDir.resolve("hop_files_concurrent");
    UserUploadedFileService service =
        new UserUploadedFileService(
            uploadRoot, 1024L, UserUploadedFileService.parseAllowedExtensions(".csv"));

    Path source1 = Files.createTempFile(tempDir, "c1-", ".tmp");
    Path source2 = Files.createTempFile(tempDir, "c2-", ".tmp");
    Files.writeString(source1, "winner=ONE", StandardCharsets.UTF_8);
    Files.writeString(source2, "winner=TWO", StandardCharsets.UTF_8);

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger successes = new AtomicInteger();
    AtomicInteger duplicates = new AtomicInteger();
    AtomicReference<String> winningContent = new AtomicReference<>();

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> f1 =
          executor.submit(
              () -> {
                ready.countDown();
                try {
                  go.await(5, TimeUnit.SECONDS);
                  UserUploadedFileService.UploadResult res =
                      service.storeUploadedFile("alice", "shared.csv", source1);
                  successes.incrementAndGet();
                  winningContent.set("winner=ONE");
                  assertTrue(Files.exists(res.storedPath()));
                } catch (FileAlreadyExistsException e) {
                  duplicates.incrementAndGet();
                } catch (Exception e) {
                  throw new RuntimeException(e);
                }
              });
      Future<?> f2 =
          executor.submit(
              () -> {
                ready.countDown();
                try {
                  go.await(5, TimeUnit.SECONDS);
                  UserUploadedFileService.UploadResult res =
                      service.storeUploadedFile("alice", "shared.csv", source2);
                  successes.incrementAndGet();
                  winningContent.set("winner=TWO");
                  assertTrue(Files.exists(res.storedPath()));
                } catch (FileAlreadyExistsException e) {
                  duplicates.incrementAndGet();
                } catch (Exception e) {
                  throw new RuntimeException(e);
                }
              });

      assertTrue(ready.await(5, TimeUnit.SECONDS));
      go.countDown();
      f1.get(10, TimeUnit.SECONDS);
      f2.get(10, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    assertEquals(1, successes.get());
    assertEquals(1, duplicates.get());
    Path target = uploadRoot.resolve("alice").resolve("shared.csv");
    assertEquals(winningContent.get(), Files.readString(target, StandardCharsets.UTF_8));
    try (Stream<Path> files = Files.list(uploadRoot.resolve("alice"))) {
      assertEquals(1L, files.count());
    }
  }
}
