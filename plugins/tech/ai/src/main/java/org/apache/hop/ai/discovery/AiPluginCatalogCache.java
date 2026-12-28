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

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.apache.hop.core.database.DatabasePluginType;
import org.apache.hop.core.plugins.ActionPluginType;
import org.apache.hop.core.plugins.IPluginTypeListener;
import org.apache.hop.core.plugins.PluginRegistry;
import org.apache.hop.core.plugins.TransformPluginType;

/**
 * Thread-safe JVM-level cache for static, immutable Hop plugin discovery metadata.
 *
 * <p>Stores only derived, credential-free metadata describing installed plugins (never mutable
 * {@code ITransformMeta} instances, user data, database metadata, resolved variables, or {@code
 * IHopMetadataProvider} references).
 *
 * <p>Registers {@link IPluginTypeListener}s on {@link PluginRegistry} for transform, action, and
 * database plugin types so dynamic plugin changes invalidate the corresponding cached entries. If
 * {@link PluginRegistry#reset()} is called externally (for example in tests), callers should also
 * call {@link #clear()} because {@code PluginRegistry.reset()} removes registered listeners.
 */
public final class AiPluginCatalogCache {

  private static final TransformCache GLOBAL_TRANSFORM_CACHE = new TransformCache();
  private static final ConcurrentHashMap<Integer, String> ACTION_CATALOG_JSON_BY_LIMIT =
      new ConcurrentHashMap<>();
  private static volatile String databaseCatalogJson;
  private static final ConcurrentHashMap<TypeKeysCacheKey, String> TYPE_KEYS_JSON_BY_SIGNATURE =
      new ConcurrentHashMap<>();
  private static final AtomicBoolean LISTENERS_REGISTERED = new AtomicBoolean(false);
  private static final Object DATABASE_CATALOG_LOCK = new Object();

  static final IPluginTypeListener TRANSFORM_LISTENER =
      invalidatingListener(AiPluginCatalogCache::clearTransforms);
  static final IPluginTypeListener ACTION_LISTENER =
      invalidatingListener(AiPluginCatalogCache::clearActions);
  static final IPluginTypeListener DATABASE_LISTENER =
      invalidatingListener(AiPluginCatalogCache::clearDatabases);

  private AiPluginCatalogCache() {}

  /** Shared JVM-global cache backing the default {@link TransformDiscoveryService}. */
  static TransformCache globalTransformCache() {
    ensureListenersRegistered();
    return GLOBAL_TRANSFORM_CACHE;
  }

  /** Returns cached action plugin catalog JSON for the given item limit, computing lazily once. */
  public static String getOrComputeActionCatalogJson(int maxEntries, Supplier<String> supplier) {
    ensureListenersRegistered();
    return ACTION_CATALOG_JSON_BY_LIMIT.computeIfAbsent(maxEntries, k -> supplier.get());
  }

  /** Returns cached database plugin catalog JSON, computing lazily once. */
  public static String getOrComputeDatabaseCatalogJson(Supplier<String> supplier) {
    ensureListenersRegistered();
    String cached = databaseCatalogJson;
    if (cached != null) {
      return cached;
    }
    synchronized (DATABASE_CATALOG_LOCK) {
      if (databaseCatalogJson == null) {
        databaseCatalogJson = supplier.get();
      }
      return databaseCatalogJson;
    }
  }

  /**
   * Returns cached metadata type-key catalog JSON keyed only by locale and sorted JVM class names
   * (no reference to any {@code IHopMetadataProvider} or project state is retained).
   */
  public static String getOrComputeTypeKeysJson(
      String localeTag, List<String> sortedClassNames, Supplier<String> supplier) {
    TypeKeysCacheKey key =
        new TypeKeysCacheKey(
            localeTag == null ? "" : localeTag,
            sortedClassNames == null ? List.of() : List.copyOf(sortedClassNames));
    return TYPE_KEYS_JSON_BY_SIGNATURE.computeIfAbsent(key, k -> supplier.get());
  }

  /** Clears all cached static plugin catalogs and resets listener registration state. */
  public static void clear() {
    GLOBAL_TRANSFORM_CACHE.clear();
    ACTION_CATALOG_JSON_BY_LIMIT.clear();
    synchronized (DATABASE_CATALOG_LOCK) {
      databaseCatalogJson = null;
    }
    TYPE_KEYS_JSON_BY_SIGNATURE.clear();
    LISTENERS_REGISTERED.set(false);
  }

  static void clearTransforms() {
    GLOBAL_TRANSFORM_CACHE.clear();
  }

  static void clearActions() {
    ACTION_CATALOG_JSON_BY_LIMIT.clear();
  }

  static void clearDatabases() {
    synchronized (DATABASE_CATALOG_LOCK) {
      databaseCatalogJson = null;
    }
  }

  private static void ensureListenersRegistered() {
    if (LISTENERS_REGISTERED.compareAndSet(false, true)) {
      try {
        registerListeners(PluginRegistry.getInstance());
      } catch (Exception ignored) {
        // PluginRegistry may not be fully initialized in isolated unit tests.
        LISTENERS_REGISTERED.set(false);
      }
    }
  }

  private static void registerListeners(PluginRegistry registry) {
    registry.addPluginListener(TransformPluginType.class, TRANSFORM_LISTENER);
    registry.addPluginListener(ActionPluginType.class, ACTION_LISTENER);
    registry.addPluginListener(DatabasePluginType.class, DATABASE_LISTENER);
  }

  private static IPluginTypeListener invalidatingListener(Runnable invalidator) {
    return new IPluginTypeListener() {
      @Override
      public void pluginAdded(Object serviceObject) {
        invalidator.run();
      }

      @Override
      public void pluginRemoved(Object serviceObject) {
        invalidator.run();
      }

      @Override
      public void pluginChanged(Object serviceObject) {
        invalidator.run();
      }
    };
  }

  private record TypeKeysCacheKey(String localeTag, List<String> sortedClassNames) {}

  /** Immutable snapshot of the sorted transform catalog and category counts. */
  record TransformCatalogSnapshot(
      List<TransformCatalogEntry> entries, Map<String, Integer> categories) {}

  /**
   * Thread-safe cache for transform catalog entries, category counts, summary JSON, and successful
   * transform inspection results.
   */
  static final class TransformCache {
    private volatile TransformCatalogSnapshot catalogSnapshot;
    private final Object catalogLock = new Object();
    private final ConcurrentHashMap<Integer, String> catalogSummaryJsonByLimit =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TransformInspectionResult> inspectionsById =
        new ConcurrentHashMap<>();

    TransformCatalogSnapshot getOrComputeCatalog(Supplier<TransformCatalogSnapshot> supplier) {
      TransformCatalogSnapshot current = catalogSnapshot;
      if (current != null) {
        return current;
      }
      synchronized (catalogLock) {
        if (catalogSnapshot == null) {
          catalogSnapshot = supplier.get();
        }
        return catalogSnapshot;
      }
    }

    String getOrComputeCatalogSummaryJson(int limit, Supplier<String> supplier) {
      return catalogSummaryJsonByLimit.computeIfAbsent(limit, k -> supplier.get());
    }

    TransformInspectionResult getInspection(String normalizedPluginId) {
      return inspectionsById.get(normalizedPluginId);
    }

    void putInspection(TransformInspectionResult result) {
      if (result == null
          || !result.isFound()
          || TransformInspectionResult.STATUS_LOAD_FAILED.equals(result.getInspectionStatus())
          || result.getEntry() == null) {
        return;
      }
      String primaryKey = normalize(result.getEntry().getPluginId());
      if (!primaryKey.isEmpty()) {
        inspectionsById.put(primaryKey, result);
      }
      for (String alias : result.getEntry().getAllPluginIds()) {
        String aliasKey = normalize(alias);
        if (!aliasKey.isEmpty()) {
          inspectionsById.putIfAbsent(aliasKey, result);
        }
      }
      String requestedKey = normalize(result.getRequestedPluginId());
      if (!requestedKey.isEmpty()) {
        inspectionsById.putIfAbsent(requestedKey, result);
      }
    }

    void clear() {
      synchronized (catalogLock) {
        catalogSnapshot = null;
      }
      catalogSummaryJsonByLimit.clear();
      inspectionsById.clear();
    }

    static String normalize(String pluginId) {
      return pluginId == null ? "" : pluginId.trim().toLowerCase(Locale.ROOT);
    }
  }
}
