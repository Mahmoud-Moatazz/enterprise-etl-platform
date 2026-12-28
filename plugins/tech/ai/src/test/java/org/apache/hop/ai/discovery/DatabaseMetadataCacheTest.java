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

package org.apache.hop.ai.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.core.database.DatabaseMeta;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.ui.hopgui.HopGui;
import org.junit.jupiter.api.Test;

class DatabaseMetadataCacheTest {

  @Test
  void cacheHitAndTtlExpirationWithFakeClock() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DatabaseMetadataCache cache = new DatabaseMetadataCache(10, Duration.ofMinutes(3), clock);
    DatabaseMetadataCache.CacheKey key = sampleKey(cache.getSessionScope(), "proj-a", "crm", "fp1");
    AtomicInteger calls = new AtomicInteger();

    DatabaseDiscoveryResult r1 = cache.getOrCompute(key, false, () -> okResult(calls));
    clock.advance(Duration.ofMinutes(2).plusSeconds(59));
    DatabaseDiscoveryResult r2 = cache.getOrCompute(key, false, () -> okResult(calls));

    assertEquals(1, calls.get());
    assertSame(r1, r2);

    clock.advance(Duration.ofSeconds(1));
    DatabaseDiscoveryResult r3 = cache.getOrCompute(key, false, () -> okResult(calls));
    assertEquals(2, calls.get());
    assertNotEquals(r1, r3);
  }

  @Test
  void boundedLruEvictsLeastRecentlyUsedEntry() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DatabaseMetadataCache cache = new DatabaseMetadataCache(2, Duration.ofMinutes(3), clock);
    DatabaseMetadataCache.CacheKey k1 = sampleKey(cache.getSessionScope(), "p", "c1", "fp1");
    DatabaseMetadataCache.CacheKey k2 = sampleKey(cache.getSessionScope(), "p", "c2", "fp2");
    DatabaseMetadataCache.CacheKey k3 = sampleKey(cache.getSessionScope(), "p", "c3", "fp3");
    AtomicInteger calls = new AtomicInteger();

    cache.getOrCompute(k1, false, () -> okResult(calls));
    cache.getOrCompute(k2, false, () -> okResult(calls));
    // Touch k1 so k2 becomes least recently used.
    cache.getOrCompute(k1, false, () -> okResult(calls));
    cache.getOrCompute(k3, false, () -> okResult(calls));

    assertEquals(2, cache.size());
    assertEquals(3, calls.get());

    // k1 still cached; k2 was evicted.
    cache.getOrCompute(k1, false, () -> okResult(calls));
    assertEquals(3, calls.get());
    cache.getOrCompute(k2, false, () -> okResult(calls));
    assertEquals(4, calls.get());
  }

  @Test
  void nonSuccessStatusesAreNotCached() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DatabaseMetadataCache cache = new DatabaseMetadataCache(10, Duration.ofMinutes(3), clock);
    DatabaseMetadataCache.CacheKey key = sampleKey(cache.getSessionScope(), "p", "c", "fp");
    List<String> statuses =
        List.of(
            DatabaseDiscoveryResult.STATUS_CONNECTION_FAILED,
            DatabaseDiscoveryResult.STATUS_TABLE_NOT_FOUND,
            DatabaseDiscoveryResult.STATUS_NO_METADATA_PROVIDER,
            DatabaseDiscoveryResult.STATUS_CONNECTION_NOT_FOUND);

    for (String status : statuses) {
      cache.getOrCompute(
          key,
          false,
          () -> DatabaseDiscoveryResult.builder().success(false).status(status).build());
      assertEquals(0, cache.size(), "Status must not be cached: " + status);
    }
  }

  @Test
  void separateSessionCachesDoNotShareResults() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DatabaseMetadataCache sessionA = new DatabaseMetadataCache(10, Duration.ofMinutes(3), clock);
    DatabaseMetadataCache sessionB = new DatabaseMetadataCache(10, Duration.ofMinutes(3), clock);
    AtomicInteger calls = new AtomicInteger();

    DatabaseMetadataCache.CacheKey keyA =
        sampleKey(sessionA.getSessionScope(), "same-proj", "same-db", "same-fp");
    DatabaseMetadataCache.CacheKey keyB =
        sampleKey(
            sessionB.getSessionScope(),
            "same-proj",
            "same-proj".equals("") ? "" : "same-db",
            "same-fp");

    sessionA.getOrCompute(keyA, false, () -> okResult(calls));
    sessionB.getOrCompute(keyB, false, () -> okResult(calls));

    assertEquals(2, calls.get());
    assertNotEquals(keyA, keyB);
  }

  @Test
  void bypassAndInvalidationAndProjectExtensionPointWork() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DatabaseMetadataCache cache = new DatabaseMetadataCache(10, Duration.ofMinutes(3), clock);
    AtomicInteger calls = new AtomicInteger();
    DatabaseMetadataCache.CacheKey crmKey =
        sampleKey(cache.getSessionScope(), "proj-a", "crm", "f1");
    DatabaseMetadataCache.CacheKey erpKey =
        sampleKey(cache.getSessionScope(), "proj-b", "erp", "f2");

    cache.getOrCompute(crmKey, false, () -> okResult(calls));
    cache.getOrCompute(erpKey, false, () -> okResult(calls));
    assertEquals(2, calls.get());

    // Bypass forces fresh computation and refreshes cached entry.
    cache.getOrCompute(crmKey, true, () -> okResult(calls));
    assertEquals(3, calls.get());

    // Metadata update invalidates matching connection only.
    DatabaseMeta crmMeta = mock(DatabaseMeta.class);
    when(crmMeta.getName()).thenReturn("CRM");
    DatabaseMetadataCacheInvalidationExtensionPoint.invalidateForMetadataObject(cache, crmMeta);
    assertEquals(1, cache.size());

    // Provider invalidation clears matching provider.
    cache.invalidateProvider("proj-b");
    assertEquals(0, cache.size());

    // Project switch clears all.
    cache.getOrCompute(crmKey, false, () -> okResult(calls));
    assertEquals(1, cache.size());
    DatabaseMetadataCacheInvalidationExtensionPoint.invalidateForProjectChange(cache);
    assertEquals(0, cache.size());
  }

  @Test
  void fingerprintChangesOnConfigVariablesUsernameAndSecretsWithoutExposingPlaintext() {
    Variables vars = new Variables();
    vars.setVariable("DB_HOST", "host-1");
    vars.setVariable("DB_PASS", "super-secret-password");
    DatabaseMeta base =
        mockDbMeta("${DB_HOST}", "5432", "sales", "alice", "${DB_PASS}", "jdbc:pg://a");
    String fpBase = DatabaseConnectionDiscoveryService.computeConnectionFingerprint(base, vars);

    // Variable change alters fingerprint.
    vars.setVariable("DB_HOST", "host-2");
    String fpVarChanged =
        DatabaseConnectionDiscoveryService.computeConnectionFingerprint(base, vars);
    assertNotEquals(fpBase, fpVarChanged);

    // Username change alters fingerprint.
    DatabaseMeta otherUser =
        mockDbMeta("${DB_HOST}", "5432", "sales", "bob", "${DB_PASS}", "jdbc:pg://a");
    String fpOtherUser =
        DatabaseConnectionDiscoveryService.computeConnectionFingerprint(otherUser, vars);
    assertNotEquals(fpVarChanged, fpOtherUser);

    // Password change alters fingerprint.
    vars.setVariable("DB_PASS", "rotated-secret-password");
    String fpRotatedPass =
        DatabaseConnectionDiscoveryService.computeConnectionFingerprint(base, vars);
    assertNotEquals(fpVarChanged, fpRotatedPass);

    // Manual URL variable change alters fingerprint.
    vars.setVariable("MANUAL_URL", "jdbc:pg://manual-1");
    DatabaseMeta manual = mockDbMeta("h", "5432", "sales", "alice", "pw", "${MANUAL_URL}");
    String fpManual1 =
        DatabaseConnectionDiscoveryService.computeConnectionFingerprint(manual, vars);
    vars.setVariable("MANUAL_URL", "jdbc:pg://manual-2");
    String fpManual2 =
        DatabaseConnectionDiscoveryService.computeConnectionFingerprint(manual, vars);
    assertNotEquals(fpManual1, fpManual2);

    // No plaintext secrets in fingerprint or CacheKey.toString().
    assertFalse(fpBase.contains("super-secret-password"));
    assertFalse(fpBase.contains("alice"));
    assertFalse(fpBase.contains("jdbc:pg"));
    DatabaseMetadataCache.CacheKey key = sampleKey("s", "p", "crm", fpBase);
    assertFalse(key.toString().contains("super-secret-password"));
    assertFalse(key.toString().contains("alice"));
    assertFalse(key.toString().contains("jdbc:pg"));
  }

  @Test
  void concurrentIdenticalMissesExecuteSingleFlightComputationOnce() throws Exception {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DatabaseMetadataCache cache = new DatabaseMetadataCache(10, Duration.ofMinutes(3), clock);
    DatabaseMetadataCache.CacheKey key = sampleKey(cache.getSessionScope(), "p", "crm", "fp");
    AtomicInteger calls = new AtomicInteger();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);

    int threads = 6;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<DatabaseDiscoveryResult>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () ->
                    cache.getOrCompute(
                        key,
                        false,
                        () -> {
                          calls.incrementAndGet();
                          entered.countDown();
                          try {
                            release.await();
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                          return okResult(new AtomicInteger(1));
                        })));
      }
      entered.await();
      release.countDown();
      DatabaseDiscoveryResult first = futures.get(0).get();
      for (Future<DatabaseDiscoveryResult> f : futures) {
        assertSame(first, f.get());
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, calls.get());
    assertEquals(0, cache.inFlightCount());
    assertEquals(1, cache.size());
  }

  @Test
  void failedSingleFlightComputationReleasesInFlightEntry() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DatabaseMetadataCache cache = new DatabaseMetadataCache(10, Duration.ofMinutes(3), clock);
    DatabaseMetadataCache.CacheKey key = sampleKey(cache.getSessionScope(), "p", "crm", "fp");
    AtomicInteger calls = new AtomicInteger();

    assertThrows(
        IllegalStateException.class,
        () ->
            cache.getOrCompute(
                key,
                false,
                () -> {
                  calls.incrementAndGet();
                  throw new IllegalStateException("boom");
                }));
    assertEquals(0, cache.inFlightCount());
    assertEquals(0, cache.size());

    DatabaseDiscoveryResult recovered = cache.getOrCompute(key, false, () -> okResult(calls));
    assertTrue(recovered.isSuccess());
    assertEquals(2, calls.get());
    assertEquals(1, cache.size());
  }

  @Test
  void forHopGuiIsSafeOnBackgroundThreadWithoutTouchingShellAndIsolatesSessions() throws Exception {
    HopGui sessionA = mock(HopGui.class);
    HopGui sessionB = mock(HopGui.class);

    assertTrue(DatabaseMetadataCache.findExisting(sessionA) == null);
    assertTrue(DatabaseMetadataCache.findExisting(sessionB) == null);

    ExecutorService bg = Executors.newSingleThreadExecutor();
    try {
      DatabaseMetadataCache a1 = bg.submit(() -> DatabaseMetadataCache.forHopGui(sessionA)).get();
      DatabaseMetadataCache a2 = bg.submit(() -> DatabaseMetadataCache.forHopGui(sessionA)).get();
      DatabaseMetadataCache b1 = bg.submit(() -> DatabaseMetadataCache.forHopGui(sessionB)).get();

      assertSame(a1, a2);
      assertNotEquals(a1.getSessionScope(), b1.getSessionScope());
      assertSame(a1, DatabaseMetadataCache.findExisting(sessionA));
      assertSame(b1, DatabaseMetadataCache.findExisting(sessionB));

      // Populate sessionA and verify removeForHopGui clears and removes only sessionA.
      DatabaseMetadataCache.CacheKey keyA = sampleKey(a1.getSessionScope(), "proj", "crm", "fp");
      a1.getOrCompute(keyA, false, () -> okResult(new AtomicInteger()));
      assertEquals(1, a1.size());
      DatabaseMetadataCache.removeForHopGui(sessionA);
      assertEquals(0, a1.size());
      assertTrue(DatabaseMetadataCache.findExisting(sessionA) == null);
      assertSame(b1, DatabaseMetadataCache.findExisting(sessionB));

      // Neither background access nor findExisting touched SWT Shell.
      verify(sessionA, never()).getShell();
      verify(sessionB, never()).getShell();
    } finally {
      bg.shutdownNow();
      DatabaseMetadataCache.removeForHopGui(sessionB);
    }
  }

  @Test
  void invalidationExtensionPointsSafelyNoOpWhenNoHopGuiExists() {
    DatabaseMeta dbMeta = mock(DatabaseMeta.class);
    when(dbMeta.getName()).thenReturn("CRM_DB");
    // Must use HopGui.peekInstance() and never throw or construct a HopGui in headless tests.
    DatabaseMetadataCacheInvalidationExtensionPoint.invalidateForMetadataObject(dbMeta);
    DatabaseMetadataCacheInvalidationExtensionPoint.invalidateForProjectChange();
    assertTrue(HopGui.peekInstance() == null);
  }

  private static DatabaseDiscoveryResult okResult(AtomicInteger counter) {
    return DatabaseDiscoveryResult.builder()
        .success(true)
        .status(DatabaseDiscoveryResult.STATUS_OK)
        .message("ok-" + counter.incrementAndGet())
        .build();
  }

  private static DatabaseMetadataCache.CacheKey sampleKey(
      String sessionScope, String providerDesc, String connName, String fingerprint) {
    return new DatabaseMetadataCache.CacheKey(
        sessionScope,
        providerDesc,
        connName,
        fingerprint,
        "INSPECT_TABLE",
        "cat=|schema=s|table=t");
  }

  private static DatabaseMeta mockDbMeta(
      String host, String port, String dbName, String user, String password, String manualUrl) {
    DatabaseMeta meta = mock(DatabaseMeta.class);
    when(meta.getName()).thenReturn("CRM_DB");
    when(meta.getPluginId()).thenReturn("POSTGRESQL");
    when(meta.getAccessTypeDesc()).thenReturn("Native");
    when(meta.getHostname()).thenReturn(host);
    when(meta.getPort()).thenReturn(port);
    when(meta.getDatabaseName()).thenReturn(dbName);
    when(meta.getPreferredSchemaName()).thenReturn("public");
    when(meta.getUsername()).thenReturn(user);
    when(meta.getPassword()).thenReturn(password);
    when(meta.getManualUrl()).thenReturn(manualUrl);
    when(meta.getTableTypes()).thenReturn(new String[] {"TABLE", "VIEW"});
    when(meta.getExtraOptions()).thenReturn(Map.of("POSTGRESQL.sslmode", "require"));
    return meta;
  }

  private static final class MutableClock extends Clock {
    private Instant current;

    private MutableClock(Instant initial) {
      this.current = initial;
    }

    private void advance(Duration duration) {
      this.current = this.current.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current;
    }
  }
}
