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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.apache.hop.ui.hopgui.HopGui;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

/**
 * Bounded, thread-safe, per-RAP-session cache for sanitized {@link DatabaseDiscoveryResult} objects
 * obtained from live JDBC {@code DatabaseMetaData} inspections.
 *
 * <p>Stored in a synchronized {@link WeakHashMap} keyed by the session-scoped {@link HopGui}
 * instance so background threads (such as {@code hop-ai-advisor}) never touch SWT {@link Shell}
 * widgets. When called on the UI thread, a {@link org.eclipse.swt.events.DisposeListener} is also
 * attached to the {@link Shell} for eager cleanup on session disposal. Never caches JDBC
 * connections, {@code DatabaseMeta}, metadata providers, or failures, and never retains strong
 * references to {@link HopGui} or {@link Shell}.
 */
public class DatabaseMetadataCache {

  public static final int DEFAULT_MAX_ENTRIES = 100;
  public static final Duration DEFAULT_POSITIVE_TTL = Duration.ofMinutes(3);
  private static final Map<HopGui, DatabaseMetadataCache> CACHE_BY_HOP_GUI =
      Collections.synchronizedMap(new WeakHashMap<>());

  private final String sessionScope;
  private final int maxEntries;
  private final Duration positiveTtl;
  private final Clock clock;
  private final Object lruLock = new Object();
  private final LinkedHashMap<CacheKey, CacheEntry> entries;
  private final ConcurrentHashMap<CacheKey, CompletableFuture<DatabaseDiscoveryResult>> inFlight =
      new ConcurrentHashMap<>();
  private final AtomicBoolean disposeListenerAttached = new AtomicBoolean(false);

  public DatabaseMetadataCache() {
    this(DEFAULT_MAX_ENTRIES, DEFAULT_POSITIVE_TTL, Clock.systemUTC());
  }

  public DatabaseMetadataCache(int maxEntries, Duration positiveTtl, Clock clock) {
    this(UUID.randomUUID().toString(), maxEntries, positiveTtl, clock);
  }

  public DatabaseMetadataCache(
      String sessionScope, int maxEntries, Duration positiveTtl, Clock clock) {
    if (maxEntries <= 0) {
      throw new IllegalArgumentException("maxEntries must be positive");
    }
    if (positiveTtl == null || positiveTtl.isNegative() || positiveTtl.isZero()) {
      throw new IllegalArgumentException("positiveTtl must be positive");
    }
    this.sessionScope = Objects.requireNonNull(sessionScope, "sessionScope");
    this.maxEntries = maxEntries;
    this.positiveTtl = positiveTtl;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.entries =
        new LinkedHashMap<>(Math.min(maxEntries + 1, 128), 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<CacheKey, CacheEntry> eldest) {
            return size() > DatabaseMetadataCache.this.maxEntries;
          }
        };
  }

  /**
   * Returns the session cache associated with the given {@link HopGui}, creating it lazily. Safe to
   * call from background threads: SWT {@link Shell} APIs are only touched when invoked on the UI
   * thread. Returns a fresh isolated cache if {@code hopGui} is {@code null}.
   */
  public static DatabaseMetadataCache forHopGui(HopGui hopGui) {
    if (hopGui == null) {
      return new DatabaseMetadataCache();
    }
    DatabaseMetadataCache cache;
    synchronized (CACHE_BY_HOP_GUI) {
      cache = CACHE_BY_HOP_GUI.get(hopGui);
      if (cache == null) {
        cache = new DatabaseMetadataCache();
        CACHE_BY_HOP_GUI.put(hopGui, cache);
      }
    }
    attachDisposeCleanupIfOnUiThread(hopGui, cache);
    return cache;
  }

  /**
   * Returns the existing cache for the given {@link HopGui}, or {@code null} if none has been
   * created. Never touches SWT widgets and never creates a cache.
   */
  public static DatabaseMetadataCache findExisting(HopGui hopGui) {
    if (hopGui == null) {
      return null;
    }
    synchronized (CACHE_BY_HOP_GUI) {
      return CACHE_BY_HOP_GUI.get(hopGui);
    }
  }

  /** Removes and clears the cache entry associated with the given {@link HopGui}. */
  public static void removeForHopGui(HopGui hopGui) {
    if (hopGui == null) {
      return;
    }
    DatabaseMetadataCache removed;
    synchronized (CACHE_BY_HOP_GUI) {
      removed = CACHE_BY_HOP_GUI.remove(hopGui);
    }
    if (removed != null) {
      removed.clear();
    }
  }

  private static void attachDisposeCleanupIfOnUiThread(HopGui hopGui, DatabaseMetadataCache cache) {
    if (!cache.disposeListenerAttached.compareAndSet(false, true)) {
      return;
    }
    try {
      Display currentDisplay = Display.getCurrent();
      if (currentDisplay == null || currentDisplay.isDisposed()) {
        // Non-UI thread: skip SWT access; WeakHashMap releases the cache when HopGui is GC'd.
        cache.disposeListenerAttached.set(false);
        return;
      }
      Shell shell = hopGui.getShell();
      if (shell == null || shell.isDisposed() || shell.getDisplay() != currentDisplay) {
        cache.disposeListenerAttached.set(false);
        return;
      }
      shell.addDisposeListener(e -> removeIfSame(hopGui, cache));
    } catch (Throwable ignored) {
      cache.disposeListenerAttached.set(false);
    }
  }

  private static void removeIfSame(HopGui hopGui, DatabaseMetadataCache expected) {
    synchronized (CACHE_BY_HOP_GUI) {
      if (CACHE_BY_HOP_GUI.get(hopGui) == expected) {
        CACHE_BY_HOP_GUI.remove(hopGui);
      }
    }
    expected.clear();
  }

  public String getSessionScope() {
    return sessionScope;
  }

  /**
   * Returns a cached successful result if present and unexpired; otherwise executes {@code
   * supplier} outside the LRU lock with single-flight deduplication across concurrent identical
   * misses.
   */
  public DatabaseDiscoveryResult getOrCompute(
      CacheKey key, boolean bypassCache, Supplier<DatabaseDiscoveryResult> supplier) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(supplier, "supplier");

    if (!bypassCache) {
      DatabaseDiscoveryResult cached = getIfFresh(key);
      if (cached != null) {
        return cached;
      }
    } else {
      return executeAndStoreIfCacheable(key, supplier);
    }

    CompletableFuture<DatabaseDiscoveryResult> ownFuture = new CompletableFuture<>();
    CompletableFuture<DatabaseDiscoveryResult> existingFuture =
        inFlight.putIfAbsent(key, ownFuture);
    if (existingFuture != null) {
      return unwrapJoin(existingFuture);
    }

    try {
      // Re-check cache after winning the in-flight slot in case a concurrent writer just finished.
      DatabaseDiscoveryResult rechecked = getIfFresh(key);
      if (rechecked != null) {
        ownFuture.complete(rechecked);
        return rechecked;
      }
      DatabaseDiscoveryResult computed = executeAndStoreIfCacheable(key, supplier);
      ownFuture.complete(computed);
      return computed;
    } catch (Throwable t) {
      ownFuture.completeExceptionally(t);
      if (t instanceof RuntimeException re) {
        throw re;
      }
      if (t instanceof Error err) {
        throw err;
      }
      throw new IllegalStateException(t);
    } finally {
      inFlight.remove(key, ownFuture);
    }
  }

  private DatabaseDiscoveryResult executeAndStoreIfCacheable(
      CacheKey key, Supplier<DatabaseDiscoveryResult> supplier) {
    DatabaseDiscoveryResult result = supplier.get();
    if (isCacheable(result)) {
      Instant expiresAt = clock.instant().plus(positiveTtl);
      synchronized (lruLock) {
        entries.put(key, new CacheEntry(result, expiresAt));
      }
    }
    return result;
  }

  private DatabaseDiscoveryResult getIfFresh(CacheKey key) {
    Instant now = clock.instant();
    synchronized (lruLock) {
      CacheEntry entry = entries.get(key);
      if (entry == null) {
        return null;
      }
      if (now.isAfter(entry.expiresAt()) || now.equals(entry.expiresAt())) {
        entries.remove(key);
        return null;
      }
      return entry.result();
    }
  }

  static boolean isCacheable(DatabaseDiscoveryResult result) {
    if (result == null || !result.isSuccess()) {
      return false;
    }
    String status = result.getStatus();
    return DatabaseDiscoveryResult.STATUS_OK.equals(status)
        || DatabaseDiscoveryResult.STATUS_PARTIAL_METADATA.equals(status);
  }

  private static DatabaseDiscoveryResult unwrapJoin(
      CompletableFuture<DatabaseDiscoveryResult> future) {
    try {
      return future.join();
    } catch (CompletionException ce) {
      Throwable cause = ce.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw ce;
    }
  }

  /** Clears all cached entries in this session cache. */
  public void clear() {
    synchronized (lruLock) {
      entries.clear();
    }
  }

  /** Removes all cached entries matching the given connection name (case-insensitive). */
  public void invalidateConnection(String connectionName) {
    if (connectionName == null || connectionName.isBlank()) {
      return;
    }
    String normalized = connectionName.trim().toLowerCase(Locale.ROOT);
    synchronized (lruLock) {
      entries.entrySet().removeIf(e -> normalized.equals(e.getKey().connectionName()));
    }
  }

  /** Removes all cached entries matching the given metadata provider description. */
  public void invalidateProvider(String providerDescription) {
    String normalized = providerDescription == null ? "" : providerDescription.trim();
    synchronized (lruLock) {
      entries.entrySet().removeIf(e -> normalized.equals(e.getKey().providerDescription()));
    }
  }

  public int size() {
    synchronized (lruLock) {
      return entries.size();
    }
  }

  int inFlightCount() {
    return inFlight.size();
  }

  private record CacheEntry(DatabaseDiscoveryResult result, Instant expiresAt) {}

  /**
   * Immutable, non-secret cache key. {@code connectionFingerprint} is an opaque SHA-256 hex digest;
   * no plaintext passwords, usernames, tokens, or credential-bearing URLs are stored here.
   */
  public record CacheKey(
      String sessionScope,
      String providerDescription,
      String connectionName,
      String connectionFingerprint,
      String operation,
      String normalizedArgs) {

    @Override
    public String toString() {
      return "CacheKey[operation="
          + operation
          + ", connection="
          + connectionName
          + ", fingerprint="
          + (connectionFingerprint == null || connectionFingerprint.length() < 8
              ? ""
              : connectionFingerprint.substring(0, 8))
          + "]";
    }
  }
}
