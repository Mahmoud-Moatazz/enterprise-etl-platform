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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.hop.core.annotations.ActionTransformType;
import org.apache.hop.core.annotations.Transform;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.gui.plugin.GuiWidgetElement;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.plugins.IPlugin;
import org.apache.hop.core.plugins.PluginRegistry;
import org.apache.hop.core.plugins.TransformPluginType;
import org.apache.hop.core.util.Utils;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.metadata.api.HopMetadataProperty;
import org.apache.hop.metadata.api.HopMetadataPropertyType;
import org.apache.hop.metadata.api.IEnumHasCode;
import org.apache.hop.metadata.api.IEnumHasCodeAndDescription;
import org.apache.hop.metadata.util.ReflectionUtil;
import org.apache.hop.pipeline.transform.ITransformIOMeta;
import org.apache.hop.pipeline.transform.ITransformMeta;
import org.apache.hop.pipeline.transform.stream.IStream;

/**
 * Dynamic, read-only discovery service over Transform plugins currently registered in Hop.
 *
 * <p>All catalog entries, search results, and configuration specs originate from {@link
 * PluginRegistry} and runtime Java/Hop metadata annotations rather than a hardcoded transform list.
 */
public class TransformDiscoveryService {

  /** Functional interface enabling isolated unit tests without static PluginRegistry mutation. */
  @FunctionalInterface
  public interface TransformMetaLoader {
    ITransformMeta load(IPlugin plugin) throws HopException;
  }

  private static final int MAX_INSPECTION_DEPTH = 2;
  private static final int MAX_LIST_VALUES_PREVIEW = 5;
  private static final Pattern TOKEN_SPLIT = Pattern.compile("[^a-z0-9]+");
  private static final Pattern CLAUSE_SPLIT =
      Pattern.compile("[,;\r\n]+|\\s+(?:and|then|plus)\\s+", Pattern.CASE_INSENSITIVE);

  private static final Set<String> STOP_WORDS =
      Set.of(
          "a",
          "an",
          "and",
          "another",
          "are",
          "as",
          "at",
          "be",
          "build",
          "by",
          "create",
          "data",
          "do",
          "each",
          "for",
          "from",
          "get",
          "have",
          "hop",
          "how",
          "i",
          "in",
          "into",
          "is",
          "it",
          "me",
          "my",
          "need",
          "of",
          "on",
          "or",
          "other",
          "pipeline",
          "please",
          "record",
          "records",
          "row",
          "rows",
          "should",
          "some",
          "step",
          "steps",
          "that",
          "the",
          "them",
          "then",
          "this",
          "to",
          "transform",
          "transforms",
          "use",
          "using",
          "want",
          "we",
          "which",
          "with",
          "would",
          "you");

  /**
   * Domain-neutral ETL vocabulary expansion mapping natural-language verbs/concepts to standard Hop
   * plugin terminology without hardcoding any plugin IDs or plugin names.
   */
  private static final Map<String, List<String>> CONCEPT_EXPANSIONS = createConceptExpansions();

  private final Supplier<Collection<IPlugin>> catalogSupplier;
  private final TransformMetaLoader metaLoader;
  private final AiPluginCatalogCache.TransformCache cache;
  private final ObjectMapper mapper = HopJson.newMapper();

  public TransformDiscoveryService() {
    this(
        () -> PluginRegistry.getInstance().getPlugins(TransformPluginType.class),
        plugin -> {
          ITransformMeta meta =
              PluginRegistry.getInstance()
                  .loadClass(TransformPluginType.class, primaryId(plugin), ITransformMeta.class);
          if (meta != null) {
            meta.setDefault();
          }
          return meta;
        },
        AiPluginCatalogCache.globalTransformCache());
  }

  public TransformDiscoveryService(
      Supplier<Collection<IPlugin>> catalogSupplier, TransformMetaLoader metaLoader) {
    this(catalogSupplier, metaLoader, new AiPluginCatalogCache.TransformCache());
  }

  private TransformDiscoveryService(
      Supplier<Collection<IPlugin>> catalogSupplier,
      TransformMetaLoader metaLoader,
      AiPluginCatalogCache.TransformCache cache) {
    this.catalogSupplier = Objects.requireNonNull(catalogSupplier, "catalogSupplier");
    this.metaLoader = Objects.requireNonNull(metaLoader, "metaLoader");
    this.cache = Objects.requireNonNull(cache, "cache");
  }

  public static TransformDiscoveryService getDefault() {
    return new TransformDiscoveryService();
  }

  /** Clears the backing transform catalog and inspection cache. */
  public void clearCache() {
    cache.clear();
  }

  /** Returns the cached sorted immutable snapshot of all registered transform plugins. */
  public List<TransformCatalogEntry> listCatalog() {
    return loadCatalogSnapshot().entries();
  }

  /** Returns cached installed transform category names mapped to plugin counts. */
  public Map<String, Integer> listCategories() {
    return loadCatalogSnapshot().categories();
  }

  private AiPluginCatalogCache.TransformCatalogSnapshot loadCatalogSnapshot() {
    return cache.getOrComputeCatalog(
        () -> {
          Collection<IPlugin> rawPlugins = catalogSupplier.get();
          if (rawPlugins == null || rawPlugins.isEmpty()) {
            return new AiPluginCatalogCache.TransformCatalogSnapshot(List.of(), Map.of());
          }
          List<TransformCatalogEntry> entries = new ArrayList<>();
          for (IPlugin plugin : rawPlugins) {
            TransformCatalogEntry entry = toEntry(plugin, null);
            if (entry != null) {
              entries.add(entry);
            }
          }
          entries.sort(
              Comparator.comparing(
                      TransformCatalogEntry::getCategory,
                      Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                  .thenComparing(
                      TransformCatalogEntry::getName,
                      Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                  .thenComparing(
                      TransformCatalogEntry::getPluginId,
                      Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
          List<TransformCatalogEntry> immutableEntries = List.copyOf(entries);
          Map<String, Integer> categories =
              Collections.unmodifiableMap(listCategoriesFromEntries(immutableEntries));
          return new AiPluginCatalogCache.TransformCatalogSnapshot(immutableEntries, categories);
        });
  }

  /** Searches registered transform plugins by functional description, name, keywords, or ID. */
  public List<TransformSearchMatch> search(String query, int maxResults) {
    if (Utils.isEmpty(query) || query.trim().isEmpty()) {
      return List.of();
    }
    int limit = clampLimit(maxResults, 10, 50);
    List<TransformCatalogEntry> catalog = listCatalog();
    if (catalog.isEmpty()) {
      return List.of();
    }
    return rankMatches(catalog, query, limit);
  }

  /**
   * Discovers candidate transforms for a potentially multi-step natural-language prompt by
   * combining full-prompt matches and per-clause matches so distinct ETL stages stay represented.
   */
  public List<TransformSearchMatch> discoverForPrompt(String prompt, int maxResults) {
    if (Utils.isEmpty(prompt) || prompt.trim().isEmpty()) {
      return List.of();
    }
    int limit = clampLimit(maxResults, 12, 30);
    List<TransformCatalogEntry> catalog = listCatalog();
    if (catalog.isEmpty()) {
      return List.of();
    }

    Map<String, TransformSearchMatch> merged = new LinkedHashMap<>();
    String[] clauses = CLAUSE_SPLIT.split(prompt.trim());
    if (clauses.length > 1) {
      for (String clause : clauses) {
        if (tokenize(clause).isEmpty()) {
          continue;
        }
        List<TransformSearchMatch> clauseMatches = rankMatches(catalog, clause, 4);
        for (TransformSearchMatch match : clauseMatches) {
          mergeMatch(merged, match);
        }
      }
    }

    for (TransformSearchMatch match : rankMatches(catalog, prompt, limit)) {
      mergeMatch(merged, match);
    }

    List<TransformSearchMatch> sorted = new ArrayList<>(merged.values());
    sorted.sort(
        Comparator.comparingInt(TransformSearchMatch::getScore)
            .reversed()
            .thenComparing(m -> m.getEntry().getName(), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(m -> m.getEntry().getPluginId(), String.CASE_INSENSITIVE_ORDER));
    if (sorted.size() > limit) {
      return List.copyOf(sorted.subList(0, limit));
    }
    return List.copyOf(sorted);
  }

  /** Loads and inspects a single registered transform plugin without mutating any pipeline. */
  public TransformInspectionResult inspect(String pluginId) {
    String requested = pluginId == null ? "" : pluginId.trim();
    if (Utils.isEmpty(requested)) {
      return TransformInspectionResult.builder()
          .found(false)
          .requestedPluginId(requested)
          .fields(List.of())
          .inspectionStatus(TransformInspectionResult.STATUS_NOT_FOUND)
          .limitations(List.of("Plugin ID was empty."))
          .build();
    }

    String normalizedKey = AiPluginCatalogCache.TransformCache.normalize(requested);
    TransformInspectionResult cached = cache.getInspection(normalizedKey);
    if (cached != null) {
      return cached;
    }

    IPlugin matchedPlugin = findPlugin(requested);
    if (matchedPlugin == null) {
      return TransformInspectionResult.builder()
          .found(false)
          .requestedPluginId(requested)
          .fields(List.of())
          .inspectionStatus(TransformInspectionResult.STATUS_NOT_FOUND)
          .limitations(
              List.of(
                  "Transform plugin '"
                      + requested
                      + "' is not registered in the current Hop environment."))
          .build();
    }

    TransformCatalogEntry baseEntry = toEntry(matchedPlugin, null);
    ITransformMeta meta;
    try {
      meta = metaLoader.load(matchedPlugin);
    } catch (Exception e) {
      return TransformInspectionResult.builder()
          .found(true)
          .requestedPluginId(requested)
          .entry(baseEntry)
          .fields(List.of())
          .inspectionStatus(TransformInspectionResult.STATUS_LOAD_FAILED)
          .limitations(
              List.of(
                  "Failed to instantiate metadata class for plugin '"
                      + baseEntry.getPluginId()
                      + "': "
                      + safeMessage(e)))
          .build();
    }

    if (meta == null) {
      return TransformInspectionResult.builder()
          .found(true)
          .requestedPluginId(requested)
          .entry(baseEntry)
          .fields(List.of())
          .inspectionStatus(TransformInspectionResult.STATUS_LOAD_FAILED)
          .limitations(
              List.of(
                  "PluginRegistry returned no ITransformMeta instance for plugin '"
                      + baseEntry.getPluginId()
                      + "'."))
          .build();
    }

    TransformCatalogEntry enrichedEntry = toEntry(matchedPlugin, meta.getClass());
    TransformIoCapability ioCapability = inspectIoCapability(meta);
    List<TransformFieldSpec> fields = inspectFields(meta.getClass(), meta, 0, new HashSet<>());

    List<String> limitations = new ArrayList<>();
    String status;
    if (fields.isEmpty()) {
      status = TransformInspectionResult.STATUS_IO_ONLY_NO_FIELDS;
      limitations.add(
          "No @HopMetadataProperty fields were discovered on "
              + meta.getClass().getSimpleName()
              + "; this plugin may use legacy XML serialization or have no configurable fields.");
    } else {
      status = TransformInspectionResult.STATUS_FULL_METADATA;
      limitations.add(
          "Hop @HopMetadataProperty annotations do not uniformly specify required/optional validation constraints; runtime checks depend on the transform dialog and check() logic.");
    }
    if (ioCapability.isInputDynamic() || ioCapability.isOutputDynamic()) {
      limitations.add(
          "Stream I/O is marked dynamic and may depend on upstream fields or runtime configuration.");
    }

    TransformInspectionResult result =
        TransformInspectionResult.builder()
            .found(true)
            .requestedPluginId(requested)
            .entry(enrichedEntry)
            .io(ioCapability)
            .fields(List.copyOf(fields))
            .inspectionStatus(status)
            .limitations(List.copyOf(limitations))
            .build();
    cache.putInspection(result);
    return result;
  }

  public String toCatalogSummaryJson(int maxPreviewTransforms) {
    int limit = clampLimit(maxPreviewTransforms, 40, 180);
    return cache.getOrComputeCatalogSummaryJson(
        limit,
        () -> {
          AiPluginCatalogCache.TransformCatalogSnapshot snapshot = loadCatalogSnapshot();
          List<TransformCatalogEntry> entries = snapshot.entries();
          Map<String, Object> root = new LinkedHashMap<>();
          root.put("totalInstalledTransforms", entries.size());
          root.put("categories", snapshot.categories());
          List<Map<String, Object>> preview = new ArrayList<>();
          for (int i = 0; i < Math.min(entries.size(), limit); i++) {
            preview.add(compactEntryMap(entries.get(i)));
          }
          root.put("transforms", preview);
          root.put("truncated", entries.size() > limit);
          return writeJson(root);
        });
  }

  public String toSearchResultsJson(List<TransformSearchMatch> matches) {
    Map<String, Object> root = new LinkedHashMap<>();
    List<Map<String, Object>> items = new ArrayList<>();
    if (matches != null) {
      for (TransformSearchMatch match : matches) {
        Map<String, Object> item = new LinkedHashMap<>(compactEntryMap(match.getEntry()));
        item.put("score", match.getScore());
        item.put("matchReasons", match.getMatchReasons());
        items.add(item);
      }
    }
    root.put("count", items.size());
    root.put("matches", items);
    return writeJson(root);
  }

  public String toInspectionJson(TransformInspectionResult result) {
    return writeJson(result);
  }

  private IPlugin findPlugin(String pluginId) {
    Collection<IPlugin> plugins = catalogSupplier.get();
    if (plugins == null) {
      return null;
    }
    for (IPlugin plugin : plugins) {
      if (plugin == null || plugin.getIds() == null) {
        continue;
      }
      for (String id : plugin.getIds()) {
        if (id != null && id.equalsIgnoreCase(pluginId)) {
          return plugin;
        }
      }
    }
    for (IPlugin plugin : plugins) {
      if (plugin != null
          && plugin.getName() != null
          && plugin.getName().trim().equalsIgnoreCase(pluginId)) {
        return plugin;
      }
    }
    return null;
  }

  private TransformCatalogEntry toEntry(IPlugin plugin, Class<?> resolvedMetaClass) {
    if (plugin == null || plugin.getIds() == null || plugin.getIds().length == 0) {
      return null;
    }
    List<String> ids = new ArrayList<>();
    for (String id : plugin.getIds()) {
      if (!Utils.isEmpty(id) && !ids.contains(id.trim())) {
        ids.add(id.trim());
      }
    }
    if (ids.isEmpty()) {
      return null;
    }

    String primaryId = ids.get(0);
    String mainClassName = resolveMainClassName(plugin, resolvedMetaClass);
    String name = safeText(plugin.getName(), primaryId);
    String description = safeText(plugin.getDescription(), "");
    String category = safeText(plugin.getCategory(), "");
    List<String> keywords = collectKeywords(plugin);
    List<String> actionTypes = extractActionTransformTypes(plugin, resolvedMetaClass);
    List<String> supportedEngines = copyArray(plugin.getSupportedEngines());
    List<String> excludedEngines = copyArray(plugin.getExcludedEngines());
    List<String> capabilities =
        deriveCapabilities(plugin, actionTypes, keywords, category, description);

    return TransformCatalogEntry.builder()
        .pluginId(primaryId)
        .allPluginIds(List.copyOf(ids))
        .name(name)
        .description(description)
        .category(category)
        .mainClassName(mainClassName)
        .keywords(List.copyOf(keywords))
        .actionTransformTypes(List.copyOf(actionTypes))
        .includeJdbcDrivers(plugin.isIncludeJdbcDrivers())
        .supportedEngines(List.copyOf(supportedEngines))
        .excludedEngines(List.copyOf(excludedEngines))
        .documentationUrl(safeText(plugin.getDocumentationUrl(), ""))
        .suggestion(safeText(plugin.getSuggestion(), ""))
        .capabilities(List.copyOf(capabilities))
        .build();
  }

  private static String resolveMainClassName(IPlugin plugin, Class<?> resolvedMetaClass) {
    if (resolvedMetaClass != null) {
      return resolvedMetaClass.getName();
    }
    if (plugin.getClassMap() != null) {
      String mapped = plugin.getClassMap().get(ITransformMeta.class);
      if (!Utils.isEmpty(mapped)) {
        return mapped;
      }
    }
    return plugin.getMainType() != null ? plugin.getMainType().getName() : "";
  }

  private static List<String> collectKeywords(IPlugin plugin) {
    Set<String> keywords = new LinkedHashSet<>();
    addKeywords(keywords, plugin.getKeywords());
    addKeywords(keywords, plugin.getEnglishKeywords());
    return new ArrayList<>(keywords);
  }

  private static void addKeywords(Set<String> target, String[] raw) {
    if (raw == null) {
      return;
    }
    for (String item : raw) {
      if (Utils.isEmpty(item)) {
        continue;
      }
      String trimmed = item.trim();
      if (!trimmed.isEmpty() && !trimmed.startsWith("i18n:")) {
        target.add(trimmed);
      }
    }
  }

  private static List<String> extractActionTransformTypes(
      IPlugin plugin, Class<?> resolvedMetaClass) {
    Class<?> candidate = resolvedMetaClass;
    if (candidate == null && plugin.getMainType() != null && !plugin.getMainType().isInterface()) {
      candidate = plugin.getMainType();
    }
    if (candidate == null) {
      return List.of();
    }
    Transform annotation = candidate.getAnnotation(Transform.class);
    if (annotation == null || annotation.actionTransformTypes() == null) {
      return List.of();
    }
    List<String> types = new ArrayList<>();
    for (ActionTransformType type : annotation.actionTransformTypes()) {
      if (type != null) {
        types.add(type.name());
      }
    }
    return types;
  }

  private static List<String> deriveCapabilities(
      IPlugin plugin,
      List<String> actionTypes,
      List<String> keywords,
      String category,
      String description) {
    Set<String> caps = new LinkedHashSet<>();
    for (String type : actionTypes) {
      caps.add("TYPE:" + type);
    }
    if (plugin.isIncludeJdbcDrivers()) {
      caps.add("JDBC_DRIVER_AWARE");
    }
    if (!Utils.isEmpty(category)) {
      caps.add("CATEGORY:" + category);
    }
    if (keywords.isEmpty() && Utils.isEmpty(description)) {
      caps.add("METADATA_LIMITED");
    }
    return new ArrayList<>(caps);
  }

  private TransformIoCapability inspectIoCapability(ITransformMeta meta) {
    ITransformIOMeta io = null;
    try {
      io = meta.getTransformIOMeta();
    } catch (Exception ignored) {
      // Some minimal mock/legacy transforms may return null or throw when not in a pipeline.
    }
    boolean supportsError = false;
    try {
      supportsError = meta.supportsErrorHandling();
    } catch (Exception ignored) {
      // Leave false when unavailable.
    }
    if (io == null) {
      return TransformIoCapability.builder()
          .supportsErrorHandling(supportsError)
          .infoStreams(List.of())
          .targetStreams(List.of())
          .build();
    }
    List<String> infoStreams = new ArrayList<>();
    List<String> targetStreams = new ArrayList<>();
    try {
      if (io.getInfoStreams() != null) {
        for (IStream s : io.getInfoStreams()) {
          if (s != null) {
            infoStreams.add(safeText(s.getDescription(), s.getStreamType() + ""));
          }
        }
      }
      if (io.getTargetStreams() != null) {
        for (IStream s : io.getTargetStreams()) {
          if (s != null) {
            targetStreams.add(safeText(s.getDescription(), s.getStreamType() + ""));
          }
        }
      }
    } catch (Exception ignored) {
      // Ignore defective stream metadata descriptors.
    }
    return TransformIoCapability.builder()
        .inputAcceptor(io.isInputAcceptor())
        .outputProducer(io.isOutputProducer())
        .inputOptional(io.isInputOptional())
        .sortedDataRequired(io.isSortedDataRequired())
        .inputDynamic(io.isInputDynamic())
        .outputDynamic(io.isOutputDynamic())
        .supportsErrorHandling(supportsError)
        .infoStreams(List.copyOf(infoStreams))
        .targetStreams(List.copyOf(targetStreams))
        .build();
  }

  private List<TransformFieldSpec> inspectFields(
      Class<?> ownerClass, Object instance, int depth, Set<Class<?>> visited) {
    if (ownerClass == null || depth > MAX_INSPECTION_DEPTH || !visited.add(ownerClass)) {
      return List.of();
    }
    try {
      List<TransformFieldSpec> specs = new ArrayList<>();
      for (Field field : ReflectionUtil.findAllFields(ownerClass)) {
        HopMetadataProperty prop = field.getAnnotation(HopMetadataProperty.class);
        GuiWidgetElement widget = field.getAnnotation(GuiWidgetElement.class);
        if (prop == null && widget == null) {
          continue;
        }
        if (prop != null && prop.isExcludedFromSerialization() && widget == null) {
          continue;
        }
        String key = resolvePropertyKey(field, prop);
        String injectionKey = prop == null ? "" : safeText(prop.injectionKey(), "");
        Object rawDefault = readDefaultValue(instance, field);
        boolean isPassword = isPasswordField(field, prop, widget);
        String formattedDefault = formatDefaultValue(rawDefault, isPassword);
        List<String> choices = extractChoices(field);
        String description = resolveFieldDescription(ownerClass, prop, widget);
        String propType =
            prop != null && prop.hopMetadataPropertyType() != HopMetadataPropertyType.NONE
                ? prop.hopMetadataPropertyType().name()
                : "";
        String guiType = widget != null && widget.type() != null ? widget.type().name() : "";
        List<TransformFieldSpec> nested =
            inspectNestedFields(field, rawDefault, depth + 1, visited);

        specs.add(
            TransformFieldSpec.builder()
                .key(key)
                .injectionKey(injectionKey)
                .javaFieldName(field.getName())
                .type(describeType(field))
                .defaultValue(formattedDefault)
                .required(null)
                .password(isPassword)
                .propertyType(propType)
                .guiElementType(guiType)
                .choices(List.copyOf(choices))
                .description(description)
                .nestedFields(List.copyOf(nested))
                .build());
      }
      specs.sort(Comparator.comparing(TransformFieldSpec::getKey, String.CASE_INSENSITIVE_ORDER));
      return specs;
    } finally {
      visited.remove(ownerClass);
    }
  }

  private List<TransformFieldSpec> inspectNestedFields(
      Field field, Object rawDefault, int nextDepth, Set<Class<?>> visited) {
    if (nextDepth > MAX_INSPECTION_DEPTH) {
      return List.of();
    }
    Class<?> targetType = resolveNestedType(field);
    if (targetType == null || isScalarLike(targetType)) {
      return List.of();
    }
    Object nestedInstance = null;
    if (rawDefault != null && targetType.isInstance(rawDefault)) {
      nestedInstance = rawDefault;
    } else {
      try {
        nestedInstance = targetType.getDeclaredConstructor().newInstance();
      } catch (Exception ignored) {
        // Inspect structure statically even if default constructor isn't available.
      }
    }
    return inspectFields(targetType, nestedInstance, nextDepth, visited);
  }

  private static Class<?> resolveNestedType(Field field) {
    Class<?> rawType = field.getType();
    if (Collection.class.isAssignableFrom(rawType)) {
      Type generic = field.getGenericType();
      if (generic instanceof ParameterizedType pt && pt.getActualTypeArguments().length > 0) {
        Type arg = pt.getActualTypeArguments()[0];
        if (arg instanceof Class<?> argClass) {
          return argClass;
        }
      }
      return null;
    }
    if (rawType.isArray()) {
      return rawType.getComponentType();
    }
    return rawType;
  }

  private static boolean isScalarLike(Class<?> type) {
    return type.isPrimitive()
        || type.isEnum()
        || String.class.equals(type)
        || Number.class.isAssignableFrom(type)
        || Boolean.class.equals(type)
        || Character.class.equals(type)
        || Map.class.isAssignableFrom(type)
        || type.getName().startsWith("java.");
  }

  private static String describeType(Field field) {
    Class<?> type = field.getType();
    if (Collection.class.isAssignableFrom(type)) {
      Class<?> element = resolveNestedType(field);
      return element == null
          ? type.getSimpleName()
          : type.getSimpleName() + "<" + element.getSimpleName() + ">";
    }
    return type.getSimpleName();
  }

  private static List<String> extractChoices(Field field) {
    Class<?> candidate = field.getType();
    if (!candidate.isEnum()) {
      Class<?> nested = resolveNestedType(field);
      if (nested == null || !nested.isEnum()) {
        return List.of();
      }
      candidate = nested;
    }
    Object[] constants = candidate.getEnumConstants();
    if (constants == null || constants.length == 0) {
      return List.of();
    }
    List<String> choices = new ArrayList<>(constants.length);
    for (Object constant : constants) {
      if (constant instanceof IEnumHasCodeAndDescription both) {
        String code = safeText(both.getCode(), constant.toString());
        String desc = safeText(both.getDescription(), "");
        choices.add(desc.isEmpty() || desc.equals(code) ? code : code + " (" + desc + ")");
      } else if (constant instanceof IEnumHasCode hasCode) {
        choices.add(safeText(hasCode.getCode(), constant.toString()));
      } else {
        choices.add(constant.toString());
      }
    }
    return choices;
  }

  private static String resolvePropertyKey(Field field, HopMetadataProperty prop) {
    if (prop != null && StringUtils.isNotEmpty(prop.key())) {
      return prop.key();
    }
    return field.getName();
  }

  private static Object readDefaultValue(Object instance, Field field) {
    if (instance == null) {
      return null;
    }
    try {
      boolean isBool =
          boolean.class.equals(field.getType()) || Boolean.class.equals(field.getType());
      return ReflectionUtil.getFieldValue(instance, field.getName(), isBool);
    } catch (Exception ignored) {
      try {
        if (field.trySetAccessible()) {
          return field.get(instance);
        }
      } catch (Exception ignoredToo) {
        // Unable to read field default safely.
      }
      return null;
    }
  }

  private static boolean isPasswordField(
      Field field, HopMetadataProperty prop, GuiWidgetElement widget) {
    if ((prop != null && prop.password()) || (widget != null && widget.password())) {
      return true;
    }
    String lower = field.getName().toLowerCase(Locale.ROOT);
    return lower.contains("password") || lower.contains("apikey") || lower.contains("secret");
  }

  private static String formatDefaultValue(Object rawDefault, boolean password) {
    if (rawDefault == null) {
      return null;
    }
    if (password) {
      String text = String.valueOf(rawDefault);
      return text.isEmpty() ? "" : "(redacted)";
    }
    if (rawDefault instanceof IEnumHasCode hasCode) {
      return safeText(hasCode.getCode(), rawDefault.toString());
    }
    if (rawDefault instanceof Collection<?> col) {
      return col.isEmpty() ? "[]" : "[size=" + col.size() + "]";
    }
    if (rawDefault.getClass().isArray()) {
      int len = java.lang.reflect.Array.getLength(rawDefault);
      if (len == 0) {
        return "[]";
      }
      int preview = Math.min(len, MAX_LIST_VALUES_PREVIEW);
      List<String> items = new ArrayList<>(preview);
      for (int i = 0; i < preview; i++) {
        items.add(String.valueOf(java.lang.reflect.Array.get(rawDefault, i)));
      }
      return len > preview ? items + " ..." : items.toString();
    }
    if (rawDefault.getClass().getPackageName().startsWith("org.apache.hop.")
        && !(rawDefault instanceof Enum<?>)
        && !isScalarLike(rawDefault.getClass())) {
      return rawDefault.getClass().getSimpleName();
    }
    return String.valueOf(rawDefault);
  }

  private static String resolveFieldDescription(
      Class<?> ownerClass, HopMetadataProperty prop, GuiWidgetElement widget) {
    List<String> candidates = new ArrayList<>();
    if (widget != null) {
      addIfPresent(candidates, widget.label());
      addIfPresent(candidates, widget.toolTip());
    }
    if (prop != null) {
      addIfPresent(candidates, prop.injectionKeyDescription());
      addIfPresent(candidates, prop.injectionGroupDescription());
    }
    List<String> resolved = new ArrayList<>();
    for (String candidate : candidates) {
      String text = resolveI18nText(ownerClass, candidate);
      if (!Utils.isEmpty(text) && !resolved.contains(text)) {
        resolved.add(text);
      }
    }
    return String.join(" - ", resolved);
  }

  private static String resolveI18nText(Class<?> ownerClass, String key) {
    if (Utils.isEmpty(key)) {
      return "";
    }
    String trimmed = key.trim();
    try {
      if (trimmed.startsWith("i18n:")) {
        String[] parts = trimmed.split(":", 3);
        if (parts.length == 3 && !Utils.isEmpty(parts[2])) {
          String pkg = Utils.isEmpty(parts[1]) ? ownerClass.getPackageName() : parts[1];
          String val = BaseMessages.getString(pkg, parts[2], ownerClass);
          return cleanResolvedTranslation(val, parts[2]);
        }
        return "";
      }
      if (trimmed.contains(" ")) {
        return trimmed;
      }
      String val = BaseMessages.getString(ownerClass, trimmed);
      return cleanResolvedTranslation(val, trimmed);
    } catch (Exception ignored) {
      return trimmed.contains(" ") ? trimmed : "";
    }
  }

  private static String cleanResolvedTranslation(String val, String originalKey) {
    if (Utils.isEmpty(val)) {
      return "";
    }
    if (val.startsWith("!") && val.endsWith("!")) {
      return "";
    }
    if (val.equals(originalKey) && !originalKey.contains(" ")) {
      return "";
    }
    return val.trim();
  }

  private List<TransformSearchMatch> rankMatches(
      List<TransformCatalogEntry> catalog, String rawQuery, int limit) {
    String normalizedQuery = rawQuery.trim().toLowerCase(Locale.ROOT);
    List<String> queryTokens = tokenize(normalizedQuery);
    Set<String> expandedTokens = expandConcepts(queryTokens);

    List<TransformSearchMatch> matches = new ArrayList<>();
    for (TransformCatalogEntry entry : catalog) {
      int score = 0;
      List<String> reasons = new ArrayList<>();

      String idLower = entry.getPluginId().toLowerCase(Locale.ROOT);
      String nameLower = entry.getName().toLowerCase(Locale.ROOT);
      String descLower = entry.getDescription().toLowerCase(Locale.ROOT);
      String catLower = entry.getCategory().toLowerCase(Locale.ROOT);
      String keywordsJoined = String.join(" ", entry.getKeywords()).toLowerCase(Locale.ROOT);
      String typesJoined =
          String.join(" ", entry.getActionTransformTypes()).toLowerCase(Locale.ROOT);

      for (String alias : entry.getAllPluginIds()) {
        String aliasLower = alias.toLowerCase(Locale.ROOT);
        if (aliasLower.equals(normalizedQuery)) {
          score += 120;
          addReason(reasons, "Exact plugin ID match: " + alias);
        } else if (queryTokens.contains(aliasLower)) {
          score += 70;
          addReason(reasons, "Plugin ID token match: " + alias);
        }
      }

      if (nameLower.equals(normalizedQuery)) {
        score += 110;
        addReason(reasons, "Exact display name match");
      } else if (!normalizedQuery.isEmpty() && nameLower.contains(normalizedQuery)) {
        score += 65;
        addReason(reasons, "Display name phrase match");
      }

      if (!normalizedQuery.isEmpty() && descLower.contains(normalizedQuery)) {
        score += 40;
        addReason(reasons, "Description phrase match");
      }

      Set<String> entryTokens = new HashSet<>();
      entryTokens.addAll(tokenize(idLower));
      entryTokens.addAll(tokenize(nameLower));
      entryTokens.addAll(tokenize(descLower));
      entryTokens.addAll(tokenize(catLower));
      entryTokens.addAll(tokenize(keywordsJoined));
      entryTokens.addAll(tokenize(typesJoined));
      for (String alias : entry.getAllPluginIds()) {
        entryTokens.addAll(tokenize(alias));
      }

      int directHits = 0;
      for (String token : queryTokens) {
        if (entryTokens.contains(token)) {
          directHits++;
          if (tokenize(nameLower).contains(token) || idLower.contains(token)) {
            score += 24;
            addReason(reasons, "Name/ID matches '" + token + "'");
          } else if (tokenize(keywordsJoined).contains(token)) {
            score += 18;
            addReason(reasons, "Keyword matches '" + token + "'");
          } else if (tokenize(catLower).contains(token)) {
            score += 14;
            addReason(reasons, "Category matches '" + token + "'");
          } else {
            score += 12;
            addReason(reasons, "Description/metadata matches '" + token + "'");
          }
        } else if (token.length() >= 4 && containsStemmed(entryTokens, token)) {
          score += 8;
          addReason(reasons, "Partial token match for '" + token + "'");
        }
      }

      for (String conceptToken : expandedTokens) {
        if (entryTokens.contains(conceptToken)) {
          if (tokenize(nameLower).contains(conceptToken) || idLower.contains(conceptToken)) {
            score += 14;
            addReason(reasons, "Functional concept name match '" + conceptToken + "'");
          } else if (tokenize(keywordsJoined).contains(conceptToken)
              || tokenize(typesJoined).contains(conceptToken)
              || tokenize(catLower).contains(conceptToken)) {
            score += 11;
            addReason(reasons, "Functional capability match '" + conceptToken + "'");
          } else {
            score += 8;
            addReason(reasons, "Functional description match '" + conceptToken + "'");
          }
        }
      }

      if (directHits > 1) {
        score += directHits * 6;
      }

      if (score > 0) {
        matches.add(
            TransformSearchMatch.builder()
                .entry(entry)
                .score(score)
                .matchReasons(List.copyOf(reasons))
                .build());
      }
    }

    matches.sort(
        Comparator.comparingInt(TransformSearchMatch::getScore)
            .reversed()
            .thenComparing(m -> m.getEntry().getName(), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(m -> m.getEntry().getPluginId(), String.CASE_INSENSITIVE_ORDER));
    if (matches.size() > limit) {
      return List.copyOf(matches.subList(0, limit));
    }
    return List.copyOf(matches);
  }

  private static void mergeMatch(
      Map<String, TransformSearchMatch> merged, TransformSearchMatch match) {
    String key = match.getEntry().getPluginId();
    TransformSearchMatch existing = merged.get(key);
    if (existing == null || match.getScore() > existing.getScore()) {
      merged.put(key, match);
    }
  }

  private static boolean containsStemmed(Set<String> entryTokens, String token) {
    String stem = stemToken(token);
    if (stem.length() < 4) {
      return false;
    }
    for (String entryToken : entryTokens) {
      if (entryToken.startsWith(stem)
          || (entryToken.length() >= 4 && token.startsWith(stemToken(entryToken)))) {
        return true;
      }
    }
    return false;
  }

  private static List<String> tokenize(String text) {
    if (Utils.isEmpty(text)) {
      return List.of();
    }
    String[] raw = TOKEN_SPLIT.split(text.toLowerCase(Locale.ROOT));
    List<String> tokens = new ArrayList<>();
    for (String token : raw) {
      if (token.length() < 2 || STOP_WORDS.contains(token)) {
        continue;
      }
      if (!tokens.contains(token)) {
        tokens.add(token);
      }
      String stemmed = stemToken(token);
      if (stemmed.length() >= 3 && !stemmed.equals(token) && !tokens.contains(stemmed)) {
        tokens.add(stemmed);
      }
    }
    return tokens;
  }

  private static String stemToken(String token) {
    if (token.endsWith("ing") && token.length() > 5) {
      return token.substring(0, token.length() - 3);
    }
    if (token.endsWith("ies") && token.length() > 5) {
      return token.substring(0, token.length() - 3) + "y";
    }
    if (token.endsWith("es") && token.length() > 4) {
      return token.substring(0, token.length() - 2);
    }
    if (token.endsWith("s") && !token.endsWith("ss") && token.length() > 3) {
      return token.substring(0, token.length() - 1);
    }
    return token;
  }

  private static Set<String> expandConcepts(List<String> queryTokens) {
    Set<String> expanded = new LinkedHashSet<>();
    for (String token : queryTokens) {
      List<String> synonyms = CONCEPT_EXPANSIONS.get(token);
      if (synonyms != null) {
        for (String syn : synonyms) {
          if (!queryTokens.contains(syn)) {
            expanded.add(syn);
          }
        }
      }
    }
    return expanded;
  }

  private static Map<String, List<String>> createConceptExpansions() {
    Map<String, List<String>> map = new HashMap<>();
    map.put("extract", List.of("input", "read", "select", "query", "sql", "table"));
    map.put("read", List.of("input", "select", "query"));
    map.put("fetch", List.of("input", "lookup", "http", "rest"));
    map.put("load", List.of("output", "insert", "update", "write", "table"));
    map.put("write", List.of("output", "insert", "update", "save"));
    map.put("store", List.of("output", "write", "insert", "table"));
    map.put("postgres", List.of("database", "rdbms", "sql", "table", "jdbc"));
    map.put("postgresql", List.of("database", "rdbms", "sql", "table", "jdbc"));
    map.put("mysql", List.of("database", "rdbms", "sql", "table", "jdbc"));
    map.put("oracle", List.of("database", "rdbms", "sql", "table", "jdbc"));
    map.put("sqlserver", List.of("database", "rdbms", "sql", "table", "jdbc"));
    map.put("rdbms", List.of("database", "sql", "table", "jdbc"));
    map.put("database", List.of("table", "sql", "rdbms", "jdbc", "db"));
    map.put("deduplicate", List.of("unique", "duplicate", "distinct"));
    map.put("dedup", List.of("unique", "duplicate", "distinct"));
    map.put("distinct", List.of("unique", "duplicate"));
    map.put("cleanse", List.of("string", "trim", "replace", "regex", "operations", "clean"));
    map.put("clean", List.of("string", "trim", "replace", "regex", "operations"));
    map.put("normalize", List.of("string", "trim", "replace", "regex", "operations", "value"));
    map.put("sanitize", List.of("string", "trim", "replace", "regex", "operations"));
    map.put("phone", List.of("string", "replace", "regex", "trim", "operations"));
    map.put("join", List.of("merge", "lookup", "stream"));
    map.put("combine", List.of("merge", "join", "append"));
    map.put("route", List.of("filter", "switch", "case"));
    map.put("condition", List.of("filter", "switch", "case"));
    map.put("aggregate", List.of("group", "sum", "count", "memory"));
    map.put("summarize", List.of("group", "aggregate", "memory"));
    map.put("sort", List.of("order"));
    return Collections.unmodifiableMap(map);
  }

  private static Map<String, Integer> listCategoriesFromEntries(
      List<TransformCatalogEntry> entries) {
    Map<String, Integer> counts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    for (TransformCatalogEntry entry : entries) {
      String category = Utils.isEmpty(entry.getCategory()) ? "Uncategorized" : entry.getCategory();
      counts.merge(category, 1, Integer::sum);
    }
    return counts;
  }

  private static Map<String, Object> compactEntryMap(TransformCatalogEntry entry) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("id", entry.getPluginId());
    if (entry.getAllPluginIds().size() > 1) {
      map.put("aliases", entry.getAllPluginIds());
    }
    map.put("name", entry.getName());
    map.put("category", entry.getCategory());
    if (!Utils.isEmpty(entry.getDescription())) {
      map.put("description", entry.getDescription());
    }
    if (!entry.getKeywords().isEmpty()) {
      map.put("keywords", entry.getKeywords());
    }
    if (!entry.getCapabilities().isEmpty()) {
      map.put("capabilities", entry.getCapabilities());
    }
    return map;
  }

  private String writeJson(Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      return "{\"error\":\"" + safeMessage(e).replace("\"", "'") + "\"}";
    }
  }

  private static void addReason(List<String> reasons, String reason) {
    if (!reasons.contains(reason) && reasons.size() < 6) {
      reasons.add(reason);
    }
  }

  private static void addIfPresent(List<String> target, String value) {
    if (!Utils.isEmpty(value)) {
      target.add(value);
    }
  }

  private static String primaryId(IPlugin plugin) {
    return plugin != null && plugin.getIds() != null && plugin.getIds().length > 0
        ? plugin.getIds()[0]
        : "";
  }

  private static List<String> copyArray(String[] array) {
    if (array == null || array.length == 0) {
      return List.of();
    }
    List<String> list = new ArrayList<>(array.length);
    for (String s : array) {
      if (!Utils.isEmpty(s)) {
        list.add(s.trim());
      }
    }
    return list;
  }

  private static String safeText(String value, String fallback) {
    if (Utils.isEmpty(value)) {
      return fallback;
    }
    return value.trim();
  }

  private static String safeMessage(Throwable t) {
    return t == null || Utils.isEmpty(t.getMessage())
        ? (t == null ? "Unknown error" : t.getClass().getSimpleName())
        : t.getMessage();
  }

  private static int clampLimit(int requested, int defaultVal, int maxVal) {
    if (requested <= 0) {
      return defaultVal;
    }
    return Math.min(requested, maxVal);
  }
}
