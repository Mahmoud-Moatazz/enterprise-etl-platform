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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.core.database.DatabasePluginType;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.plugins.ActionPluginType;
import org.apache.hop.core.plugins.IPlugin;
import org.apache.hop.core.plugins.IPluginType;
import org.apache.hop.core.plugins.IPluginTypeListener;
import org.apache.hop.core.plugins.Plugin;
import org.apache.hop.core.plugins.PluginRegistry;
import org.apache.hop.core.plugins.TransformPluginType;
import org.apache.hop.pipeline.transform.ITransformMeta;
import org.apache.hop.pipeline.transforms.dummy.DummyMeta;
import org.junit.jupiter.api.Test;

class AiPluginCatalogCacheTest {

  @Test
  void transformCatalogAndCategoriesAreBuiltOnceAndImmutable() {
    AtomicInteger supplierCalls = new AtomicInteger();
    List<IPlugin> plugins = samplePlugins();
    TransformDiscoveryService service =
        new TransformDiscoveryService(
            () -> {
              supplierCalls.incrementAndGet();
              return plugins;
            },
            p -> null);

    List<TransformCatalogEntry> first = service.listCatalog();
    List<TransformCatalogEntry> second = service.listCatalog();
    Map<String, Integer> categories = service.listCategories();
    String summary1 = service.toCatalogSummaryJson(10);
    String summary2 = service.toCatalogSummaryJson(10);

    assertEquals(1, supplierCalls.get());
    assertSame(first, second);
    assertEquals(summary1, summary2);
    assertEquals(2, categories.size());
    assertThrows(UnsupportedOperationException.class, () -> first.add(first.get(0)));
    assertThrows(UnsupportedOperationException.class, () -> categories.put("New", 1));

    // Clear and verify rebuild works cleanly.
    service.clearCache();
    service.listCatalog();
    assertEquals(2, supplierCalls.get());
  }

  @Test
  void promptRankingVariesPerQueryWhileReusingSingleCachedCatalog() {
    AtomicInteger supplierCalls = new AtomicInteger();
    List<IPlugin> plugins = samplePlugins();
    TransformDiscoveryService service =
        new TransformDiscoveryService(
            () -> {
              supplierCalls.incrementAndGet();
              return plugins;
            },
            p -> null);

    List<TransformSearchMatch> readMatches = service.discoverForPrompt("read database table", 5);
    List<TransformSearchMatch> dedupMatches = service.discoverForPrompt("remove duplicate rows", 5);

    assertEquals(1, supplierCalls.get());
    assertEquals("TableInput", readMatches.get(0).getEntry().getPluginId());
    assertEquals("Unique", dedupMatches.get(0).getEntry().getPluginId());
  }

  @Test
  void transformInspectionIsCachedAndReusedWithoutReloadingMetadata() {
    AtomicInteger supplierCalls = new AtomicInteger();
    AtomicInteger loaderCalls = new AtomicInteger();
    List<IPlugin> plugins = samplePlugins();
    TransformDiscoveryService service =
        new TransformDiscoveryService(
            () -> {
              supplierCalls.incrementAndGet();
              return plugins;
            },
            p -> {
              loaderCalls.incrementAndGet();
              DummyMeta meta = new DummyMeta();
              meta.setDefault();
              return meta;
            });

    TransformInspectionResult first = service.inspect("TableInput");
    TransformInspectionResult second = service.inspect("tableinput");
    TransformInspectionResult alias = service.inspect("table-input-alias");

    assertTrue(first.isFound());
    assertSame(first, second);
    assertSame(first, alias);
    assertEquals(1, supplierCalls.get());
    assertEquals(1, loaderCalls.get());

    service.clearCache();
    service.inspect("TableInput");
    assertEquals(2, loaderCalls.get());
  }

  @Test
  void failedTransformInspectionIsNotCached() {
    AtomicInteger loaderCalls = new AtomicInteger();
    List<IPlugin> plugins = samplePlugins();
    TransformDiscoveryService service =
        new TransformDiscoveryService(
            () -> plugins,
            p -> {
              if (loaderCalls.incrementAndGet() == 1) {
                throw new HopException("transient failure");
              }
              DummyMeta meta = new DummyMeta();
              meta.setDefault();
              return meta;
            });

    TransformInspectionResult failed = service.inspect("TableInput");
    assertEquals(TransformInspectionResult.STATUS_LOAD_FAILED, failed.getInspectionStatus());

    TransformInspectionResult recovered = service.inspect("TableInput");
    assertTrue(recovered.isFound());
    assertEquals(
        TransformInspectionResult.STATUS_IO_ONLY_NO_FIELDS, recovered.getInspectionStatus());
    assertEquals(2, loaderCalls.get());
  }

  @Test
  void concurrentCatalogAccessInitializesOnceSafely() throws Exception {
    AtomicInteger supplierCalls = new AtomicInteger();
    List<IPlugin> plugins = samplePlugins();
    TransformDiscoveryService service =
        new TransformDiscoveryService(
            () -> {
              supplierCalls.incrementAndGet();
              return plugins;
            },
            p -> null);

    int threads = 8;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<List<TransformCatalogEntry>>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return service.listCatalog();
                }));
      }
      start.countDown();
      List<TransformCatalogEntry> first = futures.get(0).get();
      for (Future<List<TransformCatalogEntry>> future : futures) {
        assertSame(first, future.get());
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, supplierCalls.get());
  }

  @Test
  void staticCatalogHelpersCacheAndClearCleanly() {
    AiPluginCatalogCache.clear();
    AtomicInteger actionCalls = new AtomicInteger();
    AtomicInteger dbCalls = new AtomicInteger();
    AtomicInteger typeCalls = new AtomicInteger();

    String a1 =
        AiPluginCatalogCache.getOrComputeActionCatalogJson(
            120, () -> "{\"n\":" + actionCalls.incrementAndGet() + "}");
    String a2 =
        AiPluginCatalogCache.getOrComputeActionCatalogJson(
            120, () -> "{\"n\":" + actionCalls.incrementAndGet() + "}");
    String d1 =
        AiPluginCatalogCache.getOrComputeDatabaseCatalogJson(
            () -> "{\"n\":" + dbCalls.incrementAndGet() + "}");
    String d2 =
        AiPluginCatalogCache.getOrComputeDatabaseCatalogJson(
            () -> "{\"n\":" + dbCalls.incrementAndGet() + "}");
    String t1 =
        AiPluginCatalogCache.getOrComputeTypeKeysJson(
            "en-US", List.of("a.B"), () -> "{\"n\":" + typeCalls.incrementAndGet() + "}");
    String t2 =
        AiPluginCatalogCache.getOrComputeTypeKeysJson(
            "en-US", List.of("a.B"), () -> "{\"n\":" + typeCalls.incrementAndGet() + "}");

    assertEquals(a1, a2);
    assertEquals(d1, d2);
    assertEquals(t1, t2);
    assertEquals(1, actionCalls.get());
    assertEquals(1, dbCalls.get());
    assertEquals(1, typeCalls.get());

    AiPluginCatalogCache.clear();
    AiPluginCatalogCache.getOrComputeActionCatalogJson(
        120, () -> "{\"n\":" + actionCalls.incrementAndGet() + "}");
    AiPluginCatalogCache.getOrComputeDatabaseCatalogJson(
        () -> "{\"n\":" + dbCalls.incrementAndGet() + "}");
    AiPluginCatalogCache.getOrComputeTypeKeysJson(
        "en-US", List.of("a.B"), () -> "{\"n\":" + typeCalls.incrementAndGet() + "}");

    assertEquals(2, actionCalls.get());
    assertEquals(2, dbCalls.get());
    assertEquals(2, typeCalls.get());
    AiPluginCatalogCache.clear();
  }

  @Test
  @SuppressWarnings("unchecked")
  void repeatedClearAndAccessDoesNotAccumulateDuplicateListeners() throws Exception {
    PluginRegistry registry = PluginRegistry.getInstance();
    for (int i = 0; i < 5; i++) {
      AiPluginCatalogCache.clear();
      AiPluginCatalogCache.globalTransformCache();
      AiPluginCatalogCache.getOrComputeActionCatalogJson(120, () -> "{\"actions\":[]}");
      AiPluginCatalogCache.getOrComputeDatabaseCatalogJson(() -> "{\"databases\":[]}");
    }

    Field listenersField = PluginRegistry.class.getDeclaredField("listeners");
    listenersField.setAccessible(true);
    Map<Class<? extends IPluginType<?>>, Set<IPluginTypeListener>> listeners =
        (Map<Class<? extends IPluginType<?>>, Set<IPluginTypeListener>>)
            listenersField.get(registry);

    Set<IPluginTypeListener> transformListeners = listeners.get(TransformPluginType.class);
    Set<IPluginTypeListener> actionListeners = listeners.get(ActionPluginType.class);
    Set<IPluginTypeListener> databaseListeners = listeners.get(DatabasePluginType.class);

    assertTrue(transformListeners.contains(AiPluginCatalogCache.TRANSFORM_LISTENER));
    assertTrue(actionListeners.contains(AiPluginCatalogCache.ACTION_LISTENER));
    assertTrue(databaseListeners.contains(AiPluginCatalogCache.DATABASE_LISTENER));

    assertEquals(
        1,
        transformListeners.stream()
            .filter(l -> l == AiPluginCatalogCache.TRANSFORM_LISTENER)
            .count());
    assertEquals(
        1, actionListeners.stream().filter(l -> l == AiPluginCatalogCache.ACTION_LISTENER).count());
    assertEquals(
        1,
        databaseListeners.stream()
            .filter(l -> l == AiPluginCatalogCache.DATABASE_LISTENER)
            .count());
  }

  @Test
  void singletonListenersInvalidateMatchingCacheSectionsOnAddRemoveAndChange() {
    AiPluginCatalogCache.clear();
    AtomicInteger actionCalls = new AtomicInteger();
    AtomicInteger dbCalls = new AtomicInteger();

    // Action listener invalidates action cache only (add, change, remove)
    AiPluginCatalogCache.getOrComputeActionCatalogJson(
        120, () -> "{\"a\":" + actionCalls.incrementAndGet() + "}");
    AiPluginCatalogCache.getOrComputeDatabaseCatalogJson(
        () -> "{\"d\":" + dbCalls.incrementAndGet() + "}");
    assertEquals(1, actionCalls.get());
    assertEquals(1, dbCalls.get());

    AiPluginCatalogCache.ACTION_LISTENER.pluginAdded(new Object());
    AiPluginCatalogCache.getOrComputeActionCatalogJson(
        120, () -> "{\"a\":" + actionCalls.incrementAndGet() + "}");
    AiPluginCatalogCache.getOrComputeDatabaseCatalogJson(
        () -> "{\"d\":" + dbCalls.incrementAndGet() + "}");
    assertEquals(2, actionCalls.get());
    assertEquals(1, dbCalls.get());

    AiPluginCatalogCache.ACTION_LISTENER.pluginChanged(new Object());
    AiPluginCatalogCache.getOrComputeActionCatalogJson(
        120, () -> "{\"a\":" + actionCalls.incrementAndGet() + "}");
    assertEquals(3, actionCalls.get());

    AiPluginCatalogCache.ACTION_LISTENER.pluginRemoved(new Object());
    AiPluginCatalogCache.getOrComputeActionCatalogJson(
        120, () -> "{\"a\":" + actionCalls.incrementAndGet() + "}");
    assertEquals(4, actionCalls.get());

    // Database listener invalidates database cache only (add, change, remove)
    AiPluginCatalogCache.DATABASE_LISTENER.pluginAdded(new Object());
    AiPluginCatalogCache.getOrComputeDatabaseCatalogJson(
        () -> "{\"d\":" + dbCalls.incrementAndGet() + "}");
    AiPluginCatalogCache.getOrComputeActionCatalogJson(
        120, () -> "{\"a\":" + actionCalls.incrementAndGet() + "}");
    assertEquals(2, dbCalls.get());
    assertEquals(4, actionCalls.get());

    AiPluginCatalogCache.DATABASE_LISTENER.pluginChanged(new Object());
    AiPluginCatalogCache.getOrComputeDatabaseCatalogJson(
        () -> "{\"d\":" + dbCalls.incrementAndGet() + "}");
    assertEquals(3, dbCalls.get());

    AiPluginCatalogCache.DATABASE_LISTENER.pluginRemoved(new Object());
    AiPluginCatalogCache.getOrComputeDatabaseCatalogJson(
        () -> "{\"d\":" + dbCalls.incrementAndGet() + "}");
    assertEquals(4, dbCalls.get());

    // Transform listener invalidates transform catalog snapshot (add, change, remove)
    AtomicInteger transformBuilds = new AtomicInteger();
    AiPluginCatalogCache.TransformCache globalTransforms =
        AiPluginCatalogCache.globalTransformCache();
    globalTransforms.getOrComputeCatalog(
        () -> {
          transformBuilds.incrementAndGet();
          return new AiPluginCatalogCache.TransformCatalogSnapshot(List.of(), Map.of());
        });
    assertEquals(1, transformBuilds.get());

    AiPluginCatalogCache.TRANSFORM_LISTENER.pluginAdded(new Object());
    globalTransforms.getOrComputeCatalog(
        () -> {
          transformBuilds.incrementAndGet();
          return new AiPluginCatalogCache.TransformCatalogSnapshot(List.of(), Map.of());
        });
    assertEquals(2, transformBuilds.get());

    AiPluginCatalogCache.TRANSFORM_LISTENER.pluginChanged(new Object());
    globalTransforms.getOrComputeCatalog(
        () -> {
          transformBuilds.incrementAndGet();
          return new AiPluginCatalogCache.TransformCatalogSnapshot(List.of(), Map.of());
        });
    assertEquals(3, transformBuilds.get());

    AiPluginCatalogCache.TRANSFORM_LISTENER.pluginRemoved(new Object());
    globalTransforms.getOrComputeCatalog(
        () -> {
          transformBuilds.incrementAndGet();
          return new AiPluginCatalogCache.TransformCatalogSnapshot(List.of(), Map.of());
        });
    assertEquals(4, transformBuilds.get());
    AiPluginCatalogCache.clear();
  }

  private static List<IPlugin> samplePlugins() {
    IPlugin tableInput =
        new Plugin(
            new String[] {"TableInput", "table-input-alias"},
            TransformPluginType.class,
            ITransformMeta.class,
            "Input",
            "Table input",
            "Read rows from a relational database table using SQL",
            "",
            false,
            true,
            Map.of(ITransformMeta.class, DummyMeta.class.getName()),
            List.of(),
            null,
            new String[] {"database", "sql", "read", "table"},
            (URL) null,
            false);
    IPlugin unique =
        new Plugin(
            new String[] {"Unique"},
            TransformPluginType.class,
            ITransformMeta.class,
            "Transform",
            "Unique rows",
            "Remove duplicate rows from a sorted stream",
            "",
            false,
            true,
            Map.of(ITransformMeta.class, DummyMeta.class.getName()),
            List.of(),
            null,
            new String[] {"duplicate", "unique", "distinct"},
            (URL) null,
            false);
    return List.of(tableInput, unique);
  }
}
