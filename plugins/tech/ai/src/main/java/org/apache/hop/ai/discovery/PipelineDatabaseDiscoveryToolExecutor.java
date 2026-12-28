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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.apache.hop.ai.engine.IAiToolExecutor;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.util.Utils;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.metadata.api.IHopMetadataProvider;

/**
 * Exposes read-only discovery tools for existing Hop database connections, schemas, tables, and
 * columns over LangChain4j function calling.
 */
public class PipelineDatabaseDiscoveryToolExecutor implements IAiToolExecutor {

  public static final String TOOL_LIST_CONNECTIONS = "list_database_connections";
  public static final String TOOL_INSPECT_CONNECTION = "inspect_database_connection";
  public static final String TOOL_INSPECT_TABLE = "inspect_database_table";

  private static final List<ToolSpecification> SPECIFICATIONS =
      List.of(
          ToolSpecification.builder()
              .name(TOOL_LIST_CONNECTIONS)
              .description(
                  "Lists credential-free metadata for database connections already configured in the current Apache Hop environment. "
                      + "Use this first when the user has not confirmed the exact connection name or to verify existing Hop connections. "
                      + "Never creates connections and never returns passwords or credentials.")
              .parameters(JsonObjectSchema.builder().build())
              .build(),
          ToolSpecification.builder()
              .name(TOOL_INSPECT_CONNECTION)
              .description(
                  "Inspects a single existing Apache Hop database connection by exact name to verify read-only availability, database type/version, catalogs, schemas, and optionally a bounded list of tables/views. "
                      + "Requires 'connectionName'. Use this when you need to verify connectivity or discover available schemas/tables before inspecting or planning against a table.")
              .parameters(
                  JsonObjectSchema.builder()
                      .addStringProperty(
                          "connectionName",
                          "Exact name of the existing Hop database connection (for example 'CRM_DB').")
                      .addBooleanProperty(
                          "includeSchemas",
                          "Whether to retrieve available database schemas (default true).")
                      .addBooleanProperty(
                          "includeTables",
                          "Whether to include a bounded table/view listing (default false unless schemaName or tablePattern is given).")
                      .addStringProperty(
                          "schemaName", "Optional schema filter when listing tables.")
                      .addStringProperty(
                          "tablePattern",
                          "Optional JDBC LIKE table pattern filter such as 'cust%' or '%customer%'.")
                      .addIntegerProperty(
                          "maxTables", "Maximum tables to list (default 50, max 100).")
                      .required("connectionName")
                      .build())
              .build(),
          ToolSpecification.builder()
              .name(TOOL_INSPECT_TABLE)
              .description(
                  "Inspects an existing table or view on a configured Apache Hop database connection (read-only) to retrieve its schema, table type, columns, JDBC/database types, sizes, nullability, auto-generated flags, and primary-key metadata. "
                      + "Requires 'connectionName' and 'tableName' (supports 'table' or 'schema.table'). Reports ambiguous multi-schema matches or missing tables cleanly without guessing.")
              .parameters(
                  JsonObjectSchema.builder()
                      .addStringProperty(
                          "connectionName",
                          "Exact name of the existing Hop database connection (for example 'CRM_DB').")
                      .addStringProperty(
                          "tableName",
                          "Target or source table name, optionally schema-qualified such as 'customers' or 'public.customers'.")
                      .addStringProperty(
                          "schemaName",
                          "Optional schema name if not already included as a qualifier in tableName.")
                      .required("connectionName", "tableName")
                      .build())
              .build());

  private final DatabaseConnectionDiscoveryService discoveryService;
  private final ObjectMapper mapper = HopJson.newMapper();

  public PipelineDatabaseDiscoveryToolExecutor(
      IHopMetadataProvider metadataProvider, IVariables variables) {
    this(new DatabaseConnectionDiscoveryService(metadataProvider, variables));
  }

  public PipelineDatabaseDiscoveryToolExecutor(
      IHopMetadataProvider metadataProvider,
      IVariables variables,
      DatabaseMetadataCache metadataCache) {
    this(new DatabaseConnectionDiscoveryService(metadataProvider, variables, metadataCache));
  }

  public PipelineDatabaseDiscoveryToolExecutor(
      DatabaseConnectionDiscoveryService discoveryService) {
    this.discoveryService = Objects.requireNonNull(discoveryService, "discoveryService");
  }

  @Override
  public List<ToolSpecification> specifications() {
    return SPECIFICATIONS;
  }

  @Override
  public String execute(ToolExecutionRequest request) {
    if (request == null || Utils.isEmpty(request.name())) {
      return errorJson("Missing tool name.");
    }
    try {
      JsonNode args = parseArgs(request.arguments());
      return switch (request.name().trim()) {
        case TOOL_LIST_CONNECTIONS -> executeListConnections();
        case TOOL_INSPECT_CONNECTION -> executeInspectConnection(args);
        case TOOL_INSPECT_TABLE -> executeInspectTable(args);
        default -> errorJson("Unsupported tool: " + request.name());
      };
    } catch (Exception e) {
      return errorJson("Database discovery tool failed: " + e.getMessage());
    }
  }

  private String executeListConnections() {
    return discoveryService.toJson(discoveryService.listConnections());
  }

  private String executeInspectConnection(JsonNode args) {
    String connectionName = textArg(args, "connectionName");
    if (Utils.isEmpty(connectionName)) {
      return errorJson("Missing required parameter 'connectionName'.");
    }
    boolean includeSchemas = boolArg(args, "includeSchemas", true);
    boolean includeTables = boolArg(args, "includeTables", false);
    String schemaName = textArg(args, "schemaName");
    String tablePattern = textArg(args, "tablePattern");
    int maxTables = intArg(args, "maxTables", 50);

    DatabaseDiscoveryResult result =
        discoveryService.inspectConnection(
            connectionName, includeSchemas, includeTables, schemaName, tablePattern, maxTables);
    return discoveryService.toJson(result);
  }

  private String executeInspectTable(JsonNode args) {
    String connectionName = textArg(args, "connectionName");
    if (Utils.isEmpty(connectionName)) {
      return errorJson("Missing required parameter 'connectionName'.");
    }
    String tableName = textArg(args, "tableName");
    if (Utils.isEmpty(tableName)) {
      return errorJson("Missing required parameter 'tableName'.");
    }
    String schemaName = textArg(args, "schemaName");
    DatabaseDiscoveryResult result =
        discoveryService.inspectTable(connectionName, tableName, schemaName);
    return discoveryService.toJson(result);
  }

  private JsonNode parseArgs(String rawArgs) {
    if (Utils.isEmpty(rawArgs)) {
      return mapper.createObjectNode();
    }
    try {
      return mapper.readTree(rawArgs);
    } catch (Exception e) {
      return mapper.createObjectNode();
    }
  }

  private static String textArg(JsonNode args, String field) {
    if (args == null || !args.has(field) || args.get(field).isNull()) {
      return "";
    }
    return args.get(field).asText("").trim();
  }

  private static boolean boolArg(JsonNode args, String field, boolean defaultVal) {
    if (args == null || !args.has(field) || args.get(field).isNull()) {
      return defaultVal;
    }
    return args.get(field).asBoolean(defaultVal);
  }

  private static int intArg(JsonNode args, String field, int defaultVal) {
    if (args == null || !args.has(field) || args.get(field).isNull()) {
      return defaultVal;
    }
    int val = args.get(field).asInt(defaultVal);
    return val <= 0 ? defaultVal : Math.min(val, 100);
  }

  private String errorJson(String message) {
    try {
      return mapper.writeValueAsString(
          Map.of(
              "success",
              false,
              "status",
              "INVALID_TOOL_REQUEST",
              "message",
              message == null ? "Unknown error" : message));
    } catch (Exception ignored) {
      return "{\"success\":false,\"status\":\"INVALID_TOOL_REQUEST\",\"message\":\"Tool error\"}";
    }
  }
}
