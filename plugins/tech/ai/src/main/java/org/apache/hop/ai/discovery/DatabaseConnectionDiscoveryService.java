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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.JDBCType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.apache.hop.ai.engine.AiTextUtil;
import org.apache.hop.core.Const;
import org.apache.hop.core.database.Database;
import org.apache.hop.core.database.DatabaseMeta;
import org.apache.hop.core.database.DatabasePluginType;
import org.apache.hop.core.exception.HopDatabaseException;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.logging.ILoggingObject;
import org.apache.hop.core.logging.LoggingObjectType;
import org.apache.hop.core.logging.SimpleLoggingObject;
import org.apache.hop.core.plugins.IPlugin;
import org.apache.hop.core.plugins.PluginRegistry;
import org.apache.hop.core.util.Utils;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.api.IHopMetadataSerializer;

/**
 * Strictly read-only discovery service for existing Apache Hop {@link DatabaseMeta} connections.
 *
 * <p>All inspections use existing Hop metadata and JDBC {@link DatabaseMetaData} APIs only. Never
 * creates or modifies database connections, executes arbitrary SQL, writes database state, or
 * exposes passwords, usernames, tokens, or credential-bearing URLs.
 */
public class DatabaseConnectionDiscoveryService {

  /**
   * Read-only metadata session seam enabling isolated tests alongside live Hop {@link Database}.
   */
  public interface MetadataSession extends AutoCloseable {
    DatabaseMetaData getDatabaseMetaData() throws HopDatabaseException;

    String[] getTableTypes();

    @Override
    void close();
  }

  /** Factory opening short-lived read-only metadata sessions for a {@link DatabaseMeta}. */
  @FunctionalInterface
  public interface SessionOpener {
    MetadataSession open(DatabaseMeta databaseMeta, IVariables variables) throws HopException;
  }

  private static final int DEFAULT_MAX_TABLES = 50;
  private static final int MAX_ALLOWED_TABLES = 100;
  private static final int MAX_FALLBACK_TABLE_SCAN = 2000;
  private static final ILoggingObject DISCOVERY_LOGGING_OBJECT =
      new SimpleLoggingObject("AI Database Discovery", LoggingObjectType.GENERAL, null);

  private static final Pattern JDBC_URI_USERINFO = Pattern.compile("(://)[^/@\\s]+@");
  private static final Pattern KV_SECRET =
      Pattern.compile(
          "(?i)\\b(password|passwd|pwd|secret|token|apikey|api_key)\\s*=\\s*[^;\\s,&]+");

  private final IHopMetadataProvider metadataProvider;
  private final IVariables variables;
  private final SessionOpener sessionOpener;
  private final DatabaseMetadataCache metadataCache;
  private final ObjectMapper mapper = HopJson.newMapper();

  public DatabaseConnectionDiscoveryService(
      IHopMetadataProvider metadataProvider, IVariables variables) {
    this(
        metadataProvider,
        variables,
        DatabaseConnectionDiscoveryService::openHopSession,
        new DatabaseMetadataCache());
  }

  public DatabaseConnectionDiscoveryService(
      IHopMetadataProvider metadataProvider,
      IVariables variables,
      DatabaseMetadataCache metadataCache) {
    this(
        metadataProvider,
        variables,
        DatabaseConnectionDiscoveryService::openHopSession,
        metadataCache);
  }

  public DatabaseConnectionDiscoveryService(
      IHopMetadataProvider metadataProvider, IVariables variables, SessionOpener sessionOpener) {
    this(metadataProvider, variables, sessionOpener, new DatabaseMetadataCache());
  }

  public DatabaseConnectionDiscoveryService(
      IHopMetadataProvider metadataProvider,
      IVariables variables,
      SessionOpener sessionOpener,
      DatabaseMetadataCache metadataCache) {
    this.metadataProvider = metadataProvider;
    this.variables = variables != null ? variables : new Variables();
    this.sessionOpener = Objects.requireNonNull(sessionOpener, "sessionOpener");
    this.metadataCache = metadataCache != null ? metadataCache : new DatabaseMetadataCache();
  }

  /** Lists credential-free metadata for all existing Hop database connections. */
  public DatabaseDiscoveryResult listConnections() {
    if (metadataProvider == null) {
      return DatabaseDiscoveryResult.builder()
          .success(false)
          .status(DatabaseDiscoveryResult.STATUS_NO_METADATA_PROVIDER)
          .message(
              "No Hop metadata provider is available in this session; cannot list database connections.")
          .connections(List.of())
          .limitations(List.of("No IHopMetadataProvider was bound to the current request."))
          .build();
    }

    List<DatabaseConnectionInfo> connections = new ArrayList<>();
    List<String> limitations = new ArrayList<>();
    try {
      IHopMetadataSerializer<DatabaseMeta> serializer =
          metadataProvider.getSerializer(DatabaseMeta.class);
      List<String> names = new ArrayList<>(serializer.listObjectNames());
      names.sort(String.CASE_INSENSITIVE_ORDER);
      for (String name : names) {
        if (Utils.isEmpty(name)) {
          continue;
        }
        try {
          DatabaseMeta meta = serializer.load(name);
          if (meta != null) {
            connections.add(toSafeConnectionInfo(meta, null, null));
          }
        } catch (Exception e) {
          limitations.add(
              "Skipped connection '"
                  + name
                  + "' because its metadata failed to load: "
                  + sanitizeError(e, null));
        }
      }
    } catch (Exception e) {
      return DatabaseDiscoveryResult.builder()
          .success(false)
          .status(DatabaseDiscoveryResult.STATUS_UNSUPPORTED)
          .message("Failed to list database connections: " + sanitizeError(e, null))
          .connections(List.of())
          .limitations(List.of(sanitizeError(e, null)))
          .build();
    }

    String msg =
        connections.isEmpty()
            ? "No database connections are configured in Hop metadata. Ask the user to create one first."
            : "Found " + connections.size() + " configured Hop database connection(s).";
    return DatabaseDiscoveryResult.builder()
        .success(true)
        .status(DatabaseDiscoveryResult.STATUS_OK)
        .message(msg)
        .connections(List.copyOf(connections))
        .limitations(List.copyOf(limitations))
        .build();
  }

  /**
   * Inspects a single existing database connection's availability, product info, and
   * schemas/tables.
   */
  public DatabaseDiscoveryResult inspectConnection(
      String connectionName,
      boolean includeSchemas,
      boolean includeTables,
      String schemaFilter,
      String tablePattern,
      int maxTables) {
    return inspectConnection(
        connectionName,
        includeSchemas,
        includeTables,
        schemaFilter,
        tablePattern,
        maxTables,
        false);
  }

  public DatabaseDiscoveryResult inspectConnection(
      String connectionName,
      boolean includeSchemas,
      boolean includeTables,
      String schemaFilter,
      String tablePattern,
      int maxTables,
      boolean bypassCache) {
    ConnectionLookup lookup = resolveConnection(connectionName);
    if (!lookup.found()) {
      return lookup.errorResult();
    }
    DatabaseMeta meta = lookup.meta();
    int limit = clampLimit(maxTables, DEFAULT_MAX_TABLES, MAX_ALLOWED_TABLES);
    DatabaseMetadataCache.CacheKey cacheKey =
        buildConnectionCacheKey(
            meta, includeSchemas, includeTables, schemaFilter, tablePattern, limit);
    return metadataCache.getOrCompute(
        cacheKey,
        bypassCache,
        () ->
            inspectConnectionUncached(
                meta, includeSchemas, includeTables, schemaFilter, tablePattern, limit));
  }

  private DatabaseDiscoveryResult inspectConnectionUncached(
      DatabaseMeta meta,
      boolean includeSchemas,
      boolean includeTables,
      String schemaFilter,
      String tablePattern,
      int limit) {
    List<String> limitations = new ArrayList<>();

    try (MetadataSession session = sessionOpener.open(meta, variables)) {
      DatabaseMetaData dbmd = session.getDatabaseMetaData();
      if (dbmd == null) {
        return DatabaseDiscoveryResult.builder()
            .success(false)
            .status(DatabaseDiscoveryResult.STATUS_CONNECTION_FAILED)
            .message(
                "Connection '" + meta.getName() + "' opened without JDBC DatabaseMetaData support.")
            .connection(toSafeConnectionInfo(meta, false, "JDBC DatabaseMetaData unavailable"))
            .limitations(List.of("JDBC driver returned null DatabaseMetaData."))
            .build();
      }

      String productName = safeMetaString(dbmd::getDatabaseProductName, "");
      String productVersion = safeMetaString(dbmd::getDatabaseProductVersion, "");
      List<String> catalogs = readCatalogs(dbmd, meta, limitations);
      List<DatabaseSchemaInfo> schemas =
          includeSchemas ? readSchemas(dbmd, meta, limitations) : List.of();

      List<DatabaseTableInfo> tables = List.of();
      boolean truncated = false;
      boolean shouldListTables =
          includeTables || !Utils.isEmpty(schemaFilter) || !Utils.isEmpty(tablePattern);
      if (shouldListTables) {
        TableScanResult scan =
            scanTables(
                dbmd, session.getTableTypes(), schemaFilter, tablePattern, limit, limitations);
        tables = scan.tables();
        truncated = scan.truncated();
      }

      String status =
          limitations.isEmpty()
              ? DatabaseDiscoveryResult.STATUS_OK
              : DatabaseDiscoveryResult.STATUS_PARTIAL_METADATA;
      DatabaseConnectionInfo connInfo =
          toSafeConnectionInfo(
              meta,
              true,
              Utils.isEmpty(productName)
                  ? "Connected read-only"
                  : productName + (Utils.isEmpty(productVersion) ? "" : " " + productVersion));

      return DatabaseDiscoveryResult.builder()
          .success(true)
          .status(status)
          .message(
              "Connection '"
                  + meta.getName()
                  + "' is available ("
                  + schemas.size()
                  + " schema(s)"
                  + (shouldListTables ? ", " + tables.size() + " table(s) listed" : "")
                  + ").")
          .connection(connInfo)
          .databaseProductName(productName)
          .databaseProductVersion(productVersion)
          .catalogs(catalogs)
          .schemas(schemas)
          .tables(tables)
          .tablesTruncated(truncated)
          .limitations(List.copyOf(limitations))
          .build();
    } catch (Exception e) {
      String cleanError = sanitizeError(e, meta);
      return DatabaseDiscoveryResult.builder()
          .success(false)
          .status(DatabaseDiscoveryResult.STATUS_CONNECTION_FAILED)
          .message("Unable to inspect database connection '" + meta.getName() + "': " + cleanError)
          .connection(toSafeConnectionInfo(meta, false, cleanError))
          .limitations(List.of(cleanError))
          .build();
    }
  }

  /**
   * Validates and inspects a named table/view using an existing Hop database connection, returning
   * its columns and primary-key metadata or reporting ambiguity/missing object clearly.
   */
  public DatabaseDiscoveryResult inspectTable(
      String connectionName, String rawTableName, String explicitSchema) {
    return inspectTable(connectionName, rawTableName, explicitSchema, false);
  }

  public DatabaseDiscoveryResult inspectTable(
      String connectionName, String rawTableName, String explicitSchema, boolean bypassCache) {
    ConnectionLookup lookup = resolveConnection(connectionName);
    if (!lookup.found()) {
      return lookup.errorResult();
    }
    DatabaseMeta meta = lookup.meta();
    ParsedTableTarget target = parseTableTarget(rawTableName, explicitSchema);
    if (Utils.isEmpty(target.tableName())) {
      return DatabaseDiscoveryResult.builder()
          .success(false)
          .status(DatabaseDiscoveryResult.STATUS_TABLE_NOT_FOUND)
          .message("Table name is required.")
          .connection(toSafeConnectionInfo(meta, null, null))
          .limitations(List.of("Empty table name provided."))
          .build();
    }

    DatabaseMetadataCache.CacheKey cacheKey = buildTableCacheKey(meta, target);
    return metadataCache.getOrCompute(
        cacheKey, bypassCache, () -> inspectTableUncached(meta, target));
  }

  private DatabaseDiscoveryResult inspectTableUncached(
      DatabaseMeta meta, ParsedTableTarget target) {
    List<String> limitations = new ArrayList<>();
    try (MetadataSession session = sessionOpener.open(meta, variables)) {
      DatabaseMetaData dbmd = session.getDatabaseMetaData();
      if (dbmd == null) {
        return DatabaseDiscoveryResult.builder()
            .success(false)
            .status(DatabaseDiscoveryResult.STATUS_CONNECTION_FAILED)
            .message(
                "Connection '" + meta.getName() + "' opened without JDBC DatabaseMetaData support.")
            .connection(toSafeConnectionInfo(meta, false, "JDBC DatabaseMetaData unavailable"))
            .limitations(List.of("JDBC driver returned null DatabaseMetaData."))
            .build();
      }

      List<TableCandidate> matches =
          findMatchingTables(dbmd, session.getTableTypes(), target, limitations);
      if (matches.isEmpty()) {
        String missingDesc =
            Utils.isEmpty(target.schemaName())
                ? target.tableName()
                : target.schemaName() + "." + target.tableName();
        return DatabaseDiscoveryResult.builder()
            .success(false)
            .status(DatabaseDiscoveryResult.STATUS_TABLE_NOT_FOUND)
            .message(
                "Table '" + missingDesc + "' was not found on connection '" + meta.getName() + "'.")
            .connection(toSafeConnectionInfo(meta, true, "Connected read-only"))
            .tables(List.of())
            .limitations(List.copyOf(limitations))
            .build();
      }

      if (matches.size() > 1) {
        List<DatabaseTableInfo> candidates = new ArrayList<>(matches.size());
        List<String> names = new ArrayList<>(matches.size());
        for (TableCandidate m : matches) {
          candidates.add(
              DatabaseTableInfo.builder()
                  .catalog(m.catalog())
                  .schema(m.schema())
                  .tableName(m.tableName())
                  .qualifiedName(qualifyName(m.schema(), m.tableName()))
                  .tableType(m.tableType())
                  .remarks(m.remarks())
                  .columns(List.of())
                  .primaryKeyMetadataAvailable(false)
                  .build());
          names.add(qualifyName(m.schema(), m.tableName()));
        }
        return DatabaseDiscoveryResult.builder()
            .success(false)
            .status(DatabaseDiscoveryResult.STATUS_AMBIGUOUS_TABLE)
            .message(
                "Table '"
                    + target.tableName()
                    + "' exists in multiple schemas on connection '"
                    + meta.getName()
                    + "': "
                    + String.join(", ", names)
                    + ". Ask the user which schema-qualified table to use.")
            .connection(toSafeConnectionInfo(meta, true, "Connected read-only"))
            .tables(List.copyOf(candidates))
            .limitations(List.of("Multiple matching schema-qualified tables found."))
            .build();
      }

      TableCandidate resolved = matches.get(0);
      PrimaryKeyLookup pkLookup = readPrimaryKeys(dbmd, resolved, limitations);
      List<DatabaseColumnInfo> columns = readColumns(dbmd, resolved, pkLookup, limitations);
      if (columns.isEmpty()) {
        limitations.add(
            "No column metadata was returned by the JDBC driver for '"
                + qualifyName(resolved.schema(), resolved.tableName())
                + "'.");
      }

      DatabaseTableInfo tableInfo =
          DatabaseTableInfo.builder()
              .catalog(resolved.catalog())
              .schema(resolved.schema())
              .tableName(resolved.tableName())
              .qualifiedName(qualifyName(resolved.schema(), resolved.tableName()))
              .tableType(resolved.tableType())
              .remarks(resolved.remarks())
              .columns(columns)
              .primaryKeyMetadataAvailable(pkLookup.available())
              .build();

      String status =
          limitations.isEmpty()
              ? DatabaseDiscoveryResult.STATUS_OK
              : DatabaseDiscoveryResult.STATUS_PARTIAL_METADATA;

      return DatabaseDiscoveryResult.builder()
          .success(true)
          .status(status)
          .message(
              "Inspected '"
                  + tableInfo.getQualifiedName()
                  + "' on connection '"
                  + meta.getName()
                  + "' ("
                  + columns.size()
                  + " column(s)).")
          .connection(toSafeConnectionInfo(meta, true, "Connected read-only"))
          .table(tableInfo)
          .limitations(List.copyOf(limitations))
          .build();
    } catch (Exception e) {
      String cleanError = sanitizeError(e, meta);
      return DatabaseDiscoveryResult.builder()
          .success(false)
          .status(DatabaseDiscoveryResult.STATUS_CONNECTION_FAILED)
          .message(
              "Failed to inspect table '"
                  + target.tableName()
                  + "' on connection '"
                  + meta.getName()
                  + "': "
                  + cleanError)
          .connection(toSafeConnectionInfo(meta, false, cleanError))
          .limitations(List.of(cleanError))
          .build();
    }
  }

  public String toJson(DatabaseDiscoveryResult result) {
    try {
      return AiTextUtil.redactSecrets(mapper.writeValueAsString(result));
    } catch (JsonProcessingException e) {
      return "{\"success\":false,\"status\":\"ERROR\",\"message\":\""
          + sanitizeError(e, null).replace("\"", "'")
          + "\"}";
    }
  }

  /**
   * Returns a lightweight JSON summary of configured database connection names/types without
   * opening JDBC connections or exposing credentials.
   */
  public String toConnectionNamesSummaryJson() {
    return toConnectionNamesSummaryJson(listConnections());
  }

  /**
   * Formats a previously loaded {@link DatabaseDiscoveryResult} into the compact JSON summary
   * without re-querying Hop metadata or opening JDBC connections.
   */
  public String toConnectionNamesSummaryJson(DatabaseDiscoveryResult listed) {
    Map<String, Object> root = new LinkedHashMap<>();
    List<DatabaseConnectionInfo> connections =
        listed == null || listed.getConnections() == null ? List.of() : listed.getConnections();
    root.put("count", connections.size());
    List<Map<String, Object>> items = new ArrayList<>();
    for (DatabaseConnectionInfo info : connections) {
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("name", info.getName());
      entry.put("databaseType", info.getDatabaseType());
      if (!Utils.isEmpty(info.getDatabaseName())) {
        entry.put("databaseName", info.getDatabaseName());
      }
      if (!Utils.isEmpty(info.getPreferredSchema())) {
        entry.put("preferredSchema", info.getPreferredSchema());
      }
      items.add(entry);
    }
    root.put("connections", items);
    try {
      return AiTextUtil.redactSecrets(mapper.writeValueAsString(root));
    } catch (JsonProcessingException e) {
      return "{\"count\":0,\"connections\":[]}";
    }
  }

  private ConnectionLookup resolveConnection(String connectionName) {
    String requested = connectionName == null ? "" : connectionName.trim();
    if (Utils.isEmpty(requested)) {
      return ConnectionLookup.missing(
          DatabaseDiscoveryResult.builder()
              .success(false)
              .status(DatabaseDiscoveryResult.STATUS_CONNECTION_NOT_FOUND)
              .message("Connection name is required.")
              .limitations(List.of("Empty connection name provided."))
              .build());
    }
    if (metadataProvider == null) {
      return ConnectionLookup.missing(
          DatabaseDiscoveryResult.builder()
              .success(false)
              .status(DatabaseDiscoveryResult.STATUS_NO_METADATA_PROVIDER)
              .message(
                  "No Hop metadata provider is available in this session; cannot verify connection '"
                      + requested
                      + "'.")
              .limitations(List.of("No IHopMetadataProvider was bound to the current request."))
              .build());
    }
    try {
      IHopMetadataSerializer<DatabaseMeta> serializer =
          metadataProvider.getSerializer(DatabaseMeta.class);
      if (serializer.exists(requested)) {
        DatabaseMeta exact = serializer.load(requested);
        if (exact != null) {
          return ConnectionLookup.of(exact);
        }
      }
      List<String> caseMatches = new ArrayList<>();
      for (String candidate : serializer.listObjectNames()) {
        if (candidate != null && candidate.equalsIgnoreCase(requested)) {
          caseMatches.add(candidate);
        }
      }
      if (caseMatches.size() == 1) {
        DatabaseMeta matched = serializer.load(caseMatches.get(0));
        if (matched != null) {
          return ConnectionLookup.of(matched);
        }
      }
      return ConnectionLookup.missing(
          DatabaseDiscoveryResult.builder()
              .success(false)
              .status(DatabaseDiscoveryResult.STATUS_CONNECTION_NOT_FOUND)
              .message(
                  "Database connection '"
                      + requested
                      + "' does not exist in Hop metadata. Ask the user to create and configure it first.")
              .limitations(List.of("No Hop database connection named '" + requested + "' exists."))
              .build());
    } catch (Exception e) {
      String clean = sanitizeError(e, null);
      return ConnectionLookup.missing(
          DatabaseDiscoveryResult.builder()
              .success(false)
              .status(DatabaseDiscoveryResult.STATUS_UNSUPPORTED)
              .message("Unable to load connection '" + requested + "': " + clean)
              .limitations(List.of(clean))
              .build());
    }
  }

  private DatabaseConnectionInfo toSafeConnectionInfo(
      DatabaseMeta meta, Boolean available, String availabilityNote) {
    String pluginId = Const.NVL(meta.getPluginId(), "");
    String pluginName = resolvePluginName(meta, pluginId);
    return DatabaseConnectionInfo.builder()
        .name(Const.NVL(meta.getName(), ""))
        .databaseType(pluginId)
        .databaseTypeName(pluginName)
        .accessType(Const.NVL(meta.getAccessTypeDesc(), ""))
        .hostname(safeResolve(meta.getHostname()))
        .port(safeResolve(meta.getPort()))
        .databaseName(safeResolve(meta.getDatabaseName()))
        .preferredSchema(safeResolve(meta.getPreferredSchemaName()))
        .supportsSchemas(safeBoolean(meta::supportsSchemas))
        .supportsCatalogs(safeBoolean(meta::supportsCatalogs))
        .supportsViews(safeBoolean(meta::supportsViews))
        .available(available)
        .availabilityNote(availabilityNote)
        .build();
  }

  private static String resolvePluginName(DatabaseMeta meta, String pluginId) {
    try {
      String name = meta.getPluginName();
      if (!Utils.isEmpty(name)) {
        return name;
      }
    } catch (Exception ignored) {
      // Fallback to registry lookup below.
    }
    if (!Utils.isEmpty(pluginId)) {
      try {
        IPlugin plugin =
            PluginRegistry.getInstance().findPluginWithId(DatabasePluginType.class, pluginId);
        if (plugin != null && !Utils.isEmpty(plugin.getName())) {
          return plugin.getName();
        }
      } catch (Exception ignored) {
        // Registry may be uninitialized in isolated unit tests.
      }
    }
    return pluginId;
  }

  private List<String> readCatalogs(
      DatabaseMetaData dbmd, DatabaseMeta meta, List<String> limitations) {
    if (!safeBoolean(meta::supportsCatalogs)) {
      return List.of();
    }
    List<String> catalogs = new ArrayList<>();
    try (ResultSet rs = dbmd.getCatalogs()) {
      while (rs != null && rs.next()) {
        String cat = trimToNull(rs.getString(1));
        if (cat != null && !catalogs.contains(cat)) {
          catalogs.add(cat);
        }
      }
      catalogs.sort(String.CASE_INSENSITIVE_ORDER);
    } catch (SQLFeatureNotSupportedException e) {
      limitations.add("Catalog listing is not supported by this JDBC driver.");
    } catch (Exception e) {
      limitations.add("Catalog metadata could not be retrieved: " + sanitizeError(e, meta));
    }
    return List.copyOf(catalogs);
  }

  private List<DatabaseSchemaInfo> readSchemas(
      DatabaseMetaData dbmd, DatabaseMeta meta, List<String> limitations) {
    if (!safeBoolean(meta::supportsSchemas)) {
      return List.of();
    }
    Map<String, DatabaseSchemaInfo> unique = new LinkedHashMap<>();
    try (ResultSet rs = dbmd.getSchemas()) {
      while (rs != null && rs.next()) {
        String schema = trimToNull(safeColumnString(rs, "TABLE_SCHEM", 1));
        String catalog = trimToEmpty(safeColumnString(rs, "TABLE_CATALOG", 2));
        if (schema != null) {
          unique.putIfAbsent(
              (catalog + "." + schema).toLowerCase(Locale.ROOT),
              DatabaseSchemaInfo.builder().name(schema).catalog(catalog).build());
        }
      }
    } catch (SQLFeatureNotSupportedException e) {
      limitations.add("Schema listing is not supported by this JDBC driver.");
    } catch (Exception e) {
      limitations.add("Schema metadata could not be retrieved: " + sanitizeError(e, meta));
    }
    List<DatabaseSchemaInfo> result = new ArrayList<>(unique.values());
    result.sort(
        Comparator.comparing(DatabaseSchemaInfo::getName, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(DatabaseSchemaInfo::getCatalog, String.CASE_INSENSITIVE_ORDER));
    return List.copyOf(result);
  }

  private TableScanResult scanTables(
      DatabaseMetaData dbmd,
      String[] tableTypes,
      String schemaFilter,
      String tablePattern,
      int limit,
      List<String> limitations) {
    String cleanSchema = trimToNull(stripQuotes(schemaFilter));
    String cleanPattern = trimToNull(stripQuotes(tablePattern));
    List<DatabaseTableInfo> tables = new ArrayList<>();
    boolean truncated = false;
    try (ResultSet rs = dbmd.getTables(null, cleanSchema, cleanPattern, tableTypes)) {
      while (rs != null && rs.next()) {
        String tableName = trimToNull(safeColumnString(rs, "TABLE_NAME", 3));
        if (tableName == null) {
          continue;
        }
        String cat = trimToEmpty(safeColumnString(rs, "TABLE_CAT", 1));
        String schema = trimToEmpty(safeColumnString(rs, "TABLE_SCHEM", 2));
        String type = trimToEmpty(safeColumnString(rs, "TABLE_TYPE", 4));
        String remarks = trimToEmpty(safeColumnString(rs, "REMARKS", 5));
        if (tables.size() >= limit) {
          truncated = true;
          break;
        }
        tables.add(
            DatabaseTableInfo.builder()
                .catalog(cat)
                .schema(schema)
                .tableName(tableName)
                .qualifiedName(qualifyName(schema, tableName))
                .tableType(type)
                .remarks(remarks)
                .columns(List.of())
                .primaryKeyMetadataAvailable(false)
                .build());
      }
    } catch (SQLFeatureNotSupportedException e) {
      limitations.add("Table listing is not supported by this JDBC driver.");
    } catch (Exception e) {
      limitations.add("Table metadata could not be retrieved: " + sanitizeError(e, null));
    }
    tables.sort(
        Comparator.comparing(DatabaseTableInfo::getQualifiedName, String.CASE_INSENSITIVE_ORDER));
    return new TableScanResult(List.copyOf(tables), truncated);
  }

  private List<TableCandidate> findMatchingTables(
      DatabaseMetaData dbmd,
      String[] tableTypes,
      ParsedTableTarget target,
      List<String> limitations)
      throws SQLException {
    Map<String, TableCandidate> byIdentity = new LinkedHashMap<>();
    String catalogArg = trimToNull(target.catalogName());

    List<String> namePatterns = new ArrayList<>();
    namePatterns.add(target.tableName());
    String upper = target.tableName().toUpperCase(Locale.ROOT);
    if (!namePatterns.contains(upper)) {
      namePatterns.add(upper);
    }
    String lower = target.tableName().toLowerCase(Locale.ROOT);
    if (!namePatterns.contains(lower)) {
      namePatterns.add(lower);
    }

    List<String> schemaPatterns = new ArrayList<>();
    if (!Utils.isEmpty(target.schemaName())) {
      schemaPatterns.add(target.schemaName());
      String upSchema = target.schemaName().toUpperCase(Locale.ROOT);
      if (!schemaPatterns.contains(upSchema)) {
        schemaPatterns.add(upSchema);
      }
      String loSchema = target.schemaName().toLowerCase(Locale.ROOT);
      if (!schemaPatterns.contains(loSchema)) {
        schemaPatterns.add(loSchema);
      }
    } else {
      schemaPatterns.add(null);
    }

    collectMatchingPatterns(
        dbmd, catalogArg, schemaPatterns, namePatterns, tableTypes, target, byIdentity);

    // Some drivers (e.g. PostgreSQL) compare the catalog argument case-sensitively; retry with
    // null catalog while collectMatchingTables continues enforcing the explicit catalog filter.
    if (byIdentity.isEmpty() && catalogArg != null) {
      collectMatchingPatterns(
          dbmd, null, schemaPatterns, namePatterns, tableTypes, target, byIdentity);
    }

    if (byIdentity.isEmpty()) {
      collectMatchingTables(
          dbmd, catalogArg, null, null, tableTypes, target, byIdentity, MAX_FALLBACK_TABLE_SCAN);
    }

    if (byIdentity.isEmpty() && catalogArg != null) {
      collectMatchingTables(
          dbmd, null, null, null, tableTypes, target, byIdentity, MAX_FALLBACK_TABLE_SCAN);
    }

    if (byIdentity.size() > 1) {
      List<TableCandidate> exactMatches = new ArrayList<>();
      for (TableCandidate candidate : byIdentity.values()) {
        boolean tableExact = candidate.tableName().equals(target.tableName());
        boolean schemaExact =
            Utils.isEmpty(target.schemaName()) || candidate.schema().equals(target.schemaName());
        boolean catalogExact =
            Utils.isEmpty(target.catalogName()) || candidate.catalog().equals(target.catalogName());
        if (tableExact && schemaExact && catalogExact) {
          exactMatches.add(candidate);
        }
      }
      if (exactMatches.size() == 1) {
        return exactMatches;
      }
      if (exactMatches.size() > 1) {
        return exactMatches;
      }
    }
    return new ArrayList<>(byIdentity.values());
  }

  private void collectMatchingPatterns(
      DatabaseMetaData dbmd,
      String catalogArg,
      List<String> schemaPatterns,
      List<String> namePatterns,
      String[] tableTypes,
      ParsedTableTarget target,
      Map<String, TableCandidate> byIdentity)
      throws SQLException {
    for (String schemaPattern : schemaPatterns) {
      for (String tablePattern : namePatterns) {
        collectMatchingTables(
            dbmd,
            catalogArg,
            schemaPattern,
            tablePattern,
            tableTypes,
            target,
            byIdentity,
            Integer.MAX_VALUE);
      }
    }
  }

  private void collectMatchingTables(
      DatabaseMetaData dbmd,
      String catalogArg,
      String schemaPattern,
      String tablePattern,
      String[] tableTypes,
      ParsedTableTarget target,
      Map<String, TableCandidate> byIdentity,
      int maxScanRows)
      throws SQLException {
    int scanned = 0;
    try (ResultSet rs = dbmd.getTables(catalogArg, schemaPattern, tablePattern, tableTypes)) {
      while (rs != null && rs.next() && scanned < maxScanRows) {
        scanned++;
        String tableName = trimToNull(safeColumnString(rs, "TABLE_NAME", 3));
        if (tableName == null || !tableName.equalsIgnoreCase(target.tableName())) {
          continue;
        }
        String catalog = trimToEmpty(safeColumnString(rs, "TABLE_CAT", 1));
        String schema = trimToEmpty(safeColumnString(rs, "TABLE_SCHEM", 2));
        if (!Utils.isEmpty(target.schemaName()) && !schema.equalsIgnoreCase(target.schemaName())) {
          continue;
        }
        if (!Utils.isEmpty(target.catalogName())
            && !catalog.equalsIgnoreCase(target.catalogName())) {
          continue;
        }
        String type = trimToEmpty(safeColumnString(rs, "TABLE_TYPE", 4));
        String remarks = trimToEmpty(safeColumnString(rs, "REMARKS", 5));
        String identityKey = catalog + "|" + schema + "|" + tableName;
        byIdentity.putIfAbsent(
            identityKey, new TableCandidate(catalog, schema, tableName, type, remarks));
      }
    }
  }

  private PrimaryKeyLookup readPrimaryKeys(
      DatabaseMetaData dbmd, TableCandidate table, List<String> limitations) {
    Map<String, PrimaryKeyEntry> entries = new HashMap<>();
    try (ResultSet rs =
        dbmd.getPrimaryKeys(
            trimToNull(table.catalog()), trimToNull(table.schema()), table.tableName())) {
      while (rs != null && rs.next()) {
        String colName = trimToNull(safeColumnString(rs, "COLUMN_NAME", 4));
        if (colName == null) {
          continue;
        }
        Integer keySeq = safeColumnInt(rs, "KEY_SEQ", 5);
        String pkName = trimToEmpty(safeColumnString(rs, "PK_NAME", 6));
        entries.put(colName.toLowerCase(Locale.ROOT), new PrimaryKeyEntry(keySeq, pkName));
      }
      return new PrimaryKeyLookup(true, entries);
    } catch (SQLFeatureNotSupportedException e) {
      limitations.add("Primary-key metadata is not supported by this JDBC driver.");
      return new PrimaryKeyLookup(false, Map.of());
    } catch (Exception e) {
      limitations.add(
          "Primary-key metadata could not be retrieved for '"
              + qualifyName(table.schema(), table.tableName())
              + "': "
              + sanitizeError(e, null));
      return new PrimaryKeyLookup(false, Map.of());
    }
  }

  private List<DatabaseColumnInfo> readColumns(
      DatabaseMetaData dbmd,
      TableCandidate table,
      PrimaryKeyLookup pkLookup,
      List<String> limitations)
      throws SQLException {
    List<DatabaseColumnInfo> columns = new ArrayList<>();
    try (ResultSet rs =
        dbmd.getColumns(
            trimToNull(table.catalog()), trimToNull(table.schema()), table.tableName(), null)) {
      while (rs != null && rs.next()) {
        String colName = trimToNull(safeColumnString(rs, "COLUMN_NAME", 4));
        if (colName == null) {
          continue;
        }
        Integer jdbcTypeCode = safeColumnInt(rs, "DATA_TYPE", 5);
        String jdbcTypeName = resolveJdbcTypeName(jdbcTypeCode);
        String dbTypeName = trimToEmpty(safeColumnString(rs, "TYPE_NAME", 6));
        Integer size = safeColumnInt(rs, "COLUMN_SIZE", 7);
        Integer decimalDigits = safeColumnInt(rs, "DECIMAL_DIGITS", 9);
        Integer nullableCode = safeColumnInt(rs, "NULLABLE", 11);
        Boolean nullable = decodeNullable(nullableCode);
        String nullableStatus = decodeNullableStatus(nullableCode);
        Integer ordinal = safeColumnInt(rs, "ORDINAL_POSITION", 17);
        Boolean autoGenerated = resolveAutoGenerated(rs);

        Boolean primaryKey = null;
        Integer pkSeq = null;
        String pkName = "";
        if (pkLookup.available()) {
          PrimaryKeyEntry pkEntry = pkLookup.entries().get(colName.toLowerCase(Locale.ROOT));
          primaryKey = pkEntry != null;
          if (pkEntry != null) {
            pkSeq = pkEntry.keySeq();
            pkName = pkEntry.pkName();
          }
        }

        columns.add(
            DatabaseColumnInfo.builder()
                .name(colName)
                .jdbcTypeCode(jdbcTypeCode)
                .jdbcTypeName(jdbcTypeName)
                .databaseTypeName(dbTypeName)
                .columnSize(size)
                .decimalDigits(decimalDigits)
                .nullable(nullable)
                .nullableStatus(nullableStatus)
                .primaryKey(primaryKey)
                .primaryKeySequence(pkSeq)
                .primaryKeyName(pkName)
                .ordinalPosition(ordinal)
                .autoGenerated(autoGenerated)
                .build());
      }
    } catch (SQLFeatureNotSupportedException e) {
      limitations.add("Column metadata is not supported by this JDBC driver.");
    }

    columns.sort(
        Comparator.comparing(
                DatabaseColumnInfo::getOrdinalPosition, Comparator.nullsLast(Integer::compareTo))
            .thenComparing(DatabaseColumnInfo::getName, String.CASE_INSENSITIVE_ORDER));
    return List.copyOf(columns);
  }

  private static String resolveJdbcTypeName(Integer code) {
    if (code == null) {
      return "UNKNOWN";
    }
    try {
      return JDBCType.valueOf(code).getName();
    } catch (IllegalArgumentException e) {
      return "SQL_TYPE_" + code;
    }
  }

  private static Boolean decodeNullable(Integer nullableCode) {
    if (nullableCode == null) {
      return null;
    }
    if (nullableCode == DatabaseMetaData.columnNullable) {
      return Boolean.TRUE;
    }
    if (nullableCode == DatabaseMetaData.columnNoNulls) {
      return Boolean.FALSE;
    }
    return null;
  }

  private static String decodeNullableStatus(Integer nullableCode) {
    if (nullableCode == null || nullableCode == DatabaseMetaData.columnNullableUnknown) {
      return "UNKNOWN";
    }
    return nullableCode == DatabaseMetaData.columnNullable ? "NULLABLE" : "NOT_NULL";
  }

  private static Boolean resolveAutoGenerated(ResultSet rs) {
    Boolean autoInc = parseYesNo(safeColumnString(rs, "IS_AUTOINCREMENT", 23));
    if (autoInc != null) {
      return autoInc;
    }
    return parseYesNo(safeColumnString(rs, "IS_GENERATEDCOLUMN", 24));
  }

  private static Boolean parseYesNo(String value) {
    String trimmed = trimToNull(value);
    if (trimmed == null) {
      return null;
    }
    if ("YES".equalsIgnoreCase(trimmed) || "Y".equalsIgnoreCase(trimmed)) {
      return Boolean.TRUE;
    }
    if ("NO".equalsIgnoreCase(trimmed) || "N".equalsIgnoreCase(trimmed)) {
      return Boolean.FALSE;
    }
    return null;
  }

  private static String safeColumnString(ResultSet rs, String colName, int fallbackIndex) {
    try {
      return rs.getString(colName);
    } catch (SQLException e) {
      try {
        return rs.getString(fallbackIndex);
      } catch (SQLException ignored) {
        return null;
      }
    }
  }

  private static Integer safeColumnInt(ResultSet rs, String colName, int fallbackIndex) {
    try {
      int val = rs.getInt(colName);
      return rs.wasNull() ? null : val;
    } catch (SQLException e) {
      try {
        int val = rs.getInt(fallbackIndex);
        return rs.wasNull() ? null : val;
      } catch (SQLException ignored) {
        return null;
      }
    }
  }

  private String sanitizeError(Throwable t, DatabaseMeta meta) {
    if (t == null) {
      return "Unknown error";
    }
    Throwable root = t;
    while (root.getCause() != null && root.getCause() != root && Utils.isEmpty(root.getMessage())) {
      root = root.getCause();
    }
    String msg = Const.NVL(root.getMessage(), root.getClass().getSimpleName());
    if (root instanceof SQLTimeoutException) {
      msg = "Database metadata operation timed out: " + msg;
    }
    if (meta != null) {
      String resolvedPass = safeResolve(meta.getPassword());
      if (resolvedPass.length() >= 2) {
        msg = msg.replace(resolvedPass, "****");
      }
      String rawPass = Const.NVL(meta.getPassword(), "");
      if (rawPass.length() >= 2) {
        msg = msg.replace(rawPass, "****");
      }
      String resolvedUser = safeResolve(meta.getUsername());
      if (resolvedUser.length() >= 2) {
        msg = msg.replace(resolvedUser, "***");
      }
    }
    msg = JDBC_URI_USERINFO.matcher(msg).replaceAll("$1***@");
    msg = KV_SECRET.matcher(msg).replaceAll("$1=****");
    msg = AiTextUtil.redactSecrets(msg);
    int newline = msg.indexOf('\n');
    if (newline > 0) {
      msg = msg.substring(0, newline).trim();
    }
    return msg;
  }

  private String safeResolve(String value) {
    if (Utils.isEmpty(value)) {
      return "";
    }
    try {
      return Const.NVL(variables.resolve(value), "").trim();
    } catch (Exception e) {
      return "";
    }
  }

  private static boolean safeBoolean(BooleanSupplierWithException supplier) {
    try {
      return supplier.get();
    } catch (Exception ignored) {
      return false;
    }
  }

  private static String safeMetaString(StringSupplierWithSqlException supplier, String fallback) {
    try {
      return Const.NVL(supplier.get(), fallback).trim();
    } catch (Exception | AbstractMethodError ignored) {
      return fallback;
    }
  }

  static ParsedTableTarget parseTableTarget(String rawTableName, String explicitSchema) {
    String cleanSchema = trimToEmpty(stripQuotes(explicitSchema));
    String cleanRaw = trimToEmpty(rawTableName);
    if (cleanRaw.isEmpty()) {
      return new ParsedTableTarget("", cleanSchema, "");
    }
    List<String> parts = splitQualifiedIdentifier(cleanRaw);
    if (parts.size() >= 3) {
      String catalog = parts.get(0);
      String schema = !cleanSchema.isEmpty() ? cleanSchema : parts.get(1);
      String table = parts.get(parts.size() - 1);
      return new ParsedTableTarget(catalog, schema, table);
    }
    if (parts.size() == 2) {
      String schema = !cleanSchema.isEmpty() ? cleanSchema : parts.get(0);
      return new ParsedTableTarget("", schema, parts.get(1));
    }
    return new ParsedTableTarget("", cleanSchema, stripQuotes(cleanRaw));
  }

  private static List<String> splitQualifiedIdentifier(String raw) {
    List<String> parts = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    char quoteChar = 0;
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (quoteChar == 0 && (c == '"' || c == '`' || c == '[')) {
        quoteChar = c == '[' ? ']' : c;
      } else if (quoteChar != 0 && c == quoteChar) {
        quoteChar = 0;
      } else if (quoteChar == 0 && c == '.') {
        String part = trimToNull(current.toString());
        if (part != null) {
          parts.add(part);
        }
        current.setLength(0);
      } else {
        current.append(c);
      }
    }
    String tail = trimToNull(current.toString());
    if (tail != null) {
      parts.add(tail);
    }
    return parts;
  }

  private static String stripQuotes(String value) {
    if (value == null) {
      return "";
    }
    String trimmed = value.trim();
    if (trimmed.length() >= 2) {
      char first = trimmed.charAt(0);
      char last = trimmed.charAt(trimmed.length() - 1);
      if ((first == '"' && last == '"')
          || (first == '`' && last == '`')
          || (first == '[' && last == ']')) {
        return trimmed.substring(1, trimmed.length() - 1).trim();
      }
    }
    return trimmed;
  }

  private static String qualifyName(String schema, String tableName) {
    return Utils.isEmpty(schema)
        ? Const.NVL(tableName, "")
        : schema + "." + Const.NVL(tableName, "");
  }

  private static String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  private static String trimToEmpty(String value) {
    return value == null ? "" : value.trim();
  }

  private static int clampLimit(int requested, int defaultVal, int maxVal) {
    if (requested <= 0) {
      return defaultVal;
    }
    return Math.min(requested, maxVal);
  }

  DatabaseMetadataCache.CacheKey buildConnectionCacheKey(
      DatabaseMeta meta,
      boolean includeSchemas,
      boolean includeTables,
      String schemaFilter,
      String tablePattern,
      int clampedLimit) {
    String normalizedArgs =
        "schemas="
            + includeSchemas
            + "|tables="
            + includeTables
            + "|schema="
            + trimToEmpty(stripQuotes(schemaFilter)).toLowerCase(Locale.ROOT)
            + "|pattern="
            + trimToEmpty(stripQuotes(tablePattern)).toLowerCase(Locale.ROOT)
            + "|max="
            + clampedLimit;
    return new DatabaseMetadataCache.CacheKey(
        metadataCache.getSessionScope(),
        providerDescription(),
        Const.NVL(meta.getName(), "").trim().toLowerCase(Locale.ROOT),
        computeConnectionFingerprint(meta, variables),
        "INSPECT_CONNECTION",
        normalizedArgs);
  }

  DatabaseMetadataCache.CacheKey buildTableCacheKey(DatabaseMeta meta, ParsedTableTarget target) {
    String normalizedArgs =
        "cat="
            + trimToEmpty(target.catalogName()).toLowerCase(Locale.ROOT)
            + "|schema="
            + trimToEmpty(target.schemaName()).toLowerCase(Locale.ROOT)
            + "|table="
            + trimToEmpty(target.tableName()).toLowerCase(Locale.ROOT);
    return new DatabaseMetadataCache.CacheKey(
        metadataCache.getSessionScope(),
        providerDescription(),
        Const.NVL(meta.getName(), "").trim().toLowerCase(Locale.ROOT),
        computeConnectionFingerprint(meta, variables),
        "INSPECT_TABLE",
        normalizedArgs);
  }

  private String providerDescription() {
    if (metadataProvider == null) {
      return "";
    }
    try {
      return Const.NVL(metadataProvider.getDescription(), "").trim();
    } catch (Exception ignored) {
      return "";
    }
  }

  /**
   * Computes an opaque SHA-256 hex digest over the effective resolved configuration used when
   * opening a JDBC session. Never returns or logs the canonical input string.
   */
  static String computeConnectionFingerprint(DatabaseMeta meta, IVariables variables) {
    StringBuilder canonical = new StringBuilder(256);
    appendField(canonical, "pluginId", meta.getPluginId());
    appendField(canonical, "accessType", meta.getAccessTypeDesc());
    appendField(canonical, "hostname", safeResolveWith(variables, meta.getHostname()));
    appendField(canonical, "port", safeResolveWith(variables, meta.getPort()));
    appendField(canonical, "databaseName", safeResolveWith(variables, meta.getDatabaseName()));
    appendField(
        canonical, "preferredSchema", safeResolveWith(variables, meta.getPreferredSchemaName()));
    // DatabaseMeta.getURL(variables) returns manualUrl unresolved; resolve it explicitly here.
    appendField(canonical, "manualUrl", safeResolveWith(variables, meta.getManualUrl()));
    appendField(canonical, "url", safeUrl(meta, variables));
    appendField(canonical, "username", safeResolveWith(variables, meta.getUsername()));
    // Include resolved password inside the one-way hash input only so credential rotation
    // invalidates cached visibility without storing plaintext credentials in keys or logs.
    appendField(canonical, "password", safeResolveWith(variables, meta.getPassword()));

    String[] tableTypes = meta.getTableTypes();
    if (tableTypes != null) {
      List<String> sortedTypes = new ArrayList<>(tableTypes.length);
      for (String type : tableTypes) {
        sortedTypes.add(trimToEmpty(type));
      }
      sortedTypes.sort(String.CASE_INSENSITIVE_ORDER);
      appendField(canonical, "tableTypes", String.join(",", sortedTypes));
    }

    Map<String, String> extraOptions = null;
    try {
      extraOptions = meta.getExtraOptions();
    } catch (Exception ignored) {
      // Some mocks/drivers may throw when extra options are unavailable.
    }
    if (extraOptions != null && !extraOptions.isEmpty()) {
      TreeMap<String, String> sortedOptions = new TreeMap<>();
      for (Map.Entry<String, String> entry : extraOptions.entrySet()) {
        String key = Const.NVL(entry.getKey(), "");
        String resolvedValue = safeResolveWith(variables, entry.getValue());
        sortedOptions.put(key, resolvedValue);
      }
      for (Map.Entry<String, String> entry : sortedOptions.entrySet()) {
        appendField(canonical, "opt:" + entry.getKey(), entry.getValue());
      }
    }

    return sha256Hex(canonical.toString());
  }

  private static void appendField(StringBuilder target, String name, String value) {
    String safe = Const.NVL(value, "");
    target.append(name).append('=').append(safe.length()).append(':').append(safe).append('\n');
  }

  private static String safeUrl(DatabaseMeta meta, IVariables variables) {
    try {
      return Const.NVL(meta.getURL(variables), "");
    } catch (Exception ignored) {
      return "";
    }
  }

  private static String safeResolveWith(IVariables variables, String value) {
    if (Utils.isEmpty(value)) {
      return "";
    }
    if (variables == null) {
      return value.trim();
    }
    try {
      return Const.NVL(variables.resolve(value), "").trim();
    } catch (Exception ignored) {
      return "";
    }
  }

  private static String sha256Hex(String input) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 algorithm unavailable", e);
    }
  }

  private static MetadataSession openHopSession(DatabaseMeta databaseMeta, IVariables variables)
      throws HopException {
    Database db = new Database(DISCOVERY_LOGGING_OBJECT, variables, databaseMeta);
    try {
      db.connect();
      Connection conn = db.getConnection();
      if (conn != null) {
        try {
          conn.setReadOnly(true);
        } catch (SQLException ignored) {
          // Some JDBC drivers reject setReadOnly(true); only metadata calls are made below.
        }
      }
      return new HopDatabaseMetadataSession(db, databaseMeta);
    } catch (Exception e) {
      try {
        db.disconnect();
      } catch (Exception ignored) {
        // Ignore cleanup failure after connect failure.
      }
      if (e instanceof HopException hopException) {
        throw hopException;
      }
      throw new HopDatabaseException("Unable to connect: " + e.getMessage(), e);
    }
  }

  private static final class HopDatabaseMetadataSession implements MetadataSession {
    private final Database database;
    private final DatabaseMeta databaseMeta;

    private HopDatabaseMetadataSession(Database database, DatabaseMeta databaseMeta) {
      this.database = database;
      this.databaseMeta = databaseMeta;
    }

    @Override
    public DatabaseMetaData getDatabaseMetaData() throws HopDatabaseException {
      return database.getDatabaseMetaData();
    }

    @Override
    public String[] getTableTypes() {
      return databaseMeta.getTableTypes();
    }

    @Override
    public void close() {
      try {
        database.disconnect();
      } catch (Exception ignored) {
        // Best-effort cleanup of JDBC resources.
      }
    }
  }

  @FunctionalInterface
  private interface BooleanSupplierWithException {
    boolean get() throws Exception;
  }

  @FunctionalInterface
  private interface StringSupplierWithSqlException {
    String get() throws SQLException;
  }

  record ParsedTableTarget(String catalogName, String schemaName, String tableName) {}

  private record TableCandidate(
      String catalog, String schema, String tableName, String tableType, String remarks) {}

  private record TableScanResult(List<DatabaseTableInfo> tables, boolean truncated) {}

  private record PrimaryKeyEntry(Integer keySeq, String pkName) {}

  private record PrimaryKeyLookup(boolean available, Map<String, PrimaryKeyEntry> entries) {}

  private record ConnectionLookup(DatabaseMeta meta, DatabaseDiscoveryResult errorResult) {
    private boolean found() {
      return meta != null;
    }

    private static ConnectionLookup of(DatabaseMeta meta) {
      return new ConnectionLookup(meta, null);
    }

    private static ConnectionLookup missing(DatabaseDiscoveryResult errorResult) {
      return new ConnectionLookup(null, errorResult);
    }
  }
}
