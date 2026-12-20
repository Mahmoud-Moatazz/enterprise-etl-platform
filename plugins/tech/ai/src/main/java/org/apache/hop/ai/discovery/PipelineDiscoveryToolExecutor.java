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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.apache.hop.ai.engine.IAiToolExecutor;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.util.Utils;

/**
 * Exposes dynamic, read-only Hop transform discovery operations as LangChain4j tools for {@code
 * PipelineAiAdvisor}.
 */
public class PipelineDiscoveryToolExecutor implements IAiToolExecutor {

  public static final String TOOL_LIST_CATEGORIES = "list_transform_categories";
  public static final String TOOL_SEARCH_TRANSFORMS = "search_transforms";
  public static final String TOOL_INSPECT_TRANSFORM = "inspect_transform";

  private static final List<ToolSpecification> SPECIFICATIONS =
      List.of(
          ToolSpecification.builder()
              .name(TOOL_LIST_CATEGORIES)
              .description(
                  "Lists transform categories and counts currently installed in this Apache Hop runtime.")
              .parameters(JsonObjectSchema.builder().build())
              .build(),
          ToolSpecification.builder()
              .name(TOOL_SEARCH_TRANSFORMS)
              .description(
                  "Dynamically searches installed Apache Hop transform plugins by functional requirement, ETL capability, plugin ID, or transform name.")
              .parameters(
                  JsonObjectSchema.builder()
                      .addStringProperty(
                          "query",
                          "Functional requirement or transform name/ID, e.g. 'read PostgreSQL table', 'remove duplicate rows', or 'TableInput'.")
                      .addIntegerProperty(
                          "maxResults",
                          "Maximum number of candidate transforms to return (default 10, max 25).")
                      .required("query")
                      .build())
              .build(),
          ToolSpecification.builder()
              .name(TOOL_INSPECT_TRANSFORM)
              .description(
                  "Inspects an installed Hop transform plugin ID to retrieve its description, I/O stream capabilities, error-handling support, configuration fields, types, defaults, enum choices, and any inspection limitations.")
              .parameters(
                  JsonObjectSchema.builder()
                      .addStringProperty(
                          "pluginId",
                          "Exact Hop transform plugin ID (for example 'TableInput', 'Unique', 'FilterRows').")
                      .required("pluginId")
                      .build())
              .build());

  private final TransformDiscoveryService discoveryService;
  private final ObjectMapper mapper = HopJson.newMapper();

  public PipelineDiscoveryToolExecutor() {
    this(TransformDiscoveryService.getDefault());
  }

  public PipelineDiscoveryToolExecutor(TransformDiscoveryService discoveryService) {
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
        case TOOL_LIST_CATEGORIES -> executeListCategories();
        case TOOL_SEARCH_TRANSFORMS -> executeSearch(args);
        case TOOL_INSPECT_TRANSFORM -> executeInspect(args);
        default -> errorJson("Unsupported tool: " + request.name());
      };
    } catch (Exception e) {
      return errorJson("Tool execution failed: " + e.getMessage());
    }
  }

  private String executeListCategories() throws Exception {
    Map<String, Integer> categories = discoveryService.listCategories();
    int total = 0;
    for (int count : categories.values()) {
      total += count;
    }
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("totalInstalledTransforms", total);
    payload.put("categories", categories);
    return mapper.writeValueAsString(payload);
  }

  private String executeSearch(JsonNode args) {
    String query = textArg(args, "query");
    if (Utils.isEmpty(query)) {
      return errorJson("Missing required parameter 'query'.");
    }
    int maxResults = intArg(args, "maxResults", 10);
    List<TransformSearchMatch> matches = discoveryService.discoverForPrompt(query, maxResults);
    return discoveryService.toSearchResultsJson(matches);
  }

  private String executeInspect(JsonNode args) {
    String pluginId = textArg(args, "pluginId");
    if (Utils.isEmpty(pluginId)) {
      return errorJson("Missing required parameter 'pluginId'.");
    }
    TransformInspectionResult inspection = discoveryService.inspect(pluginId);
    return discoveryService.toInspectionJson(inspection);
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

  private static int intArg(JsonNode args, String field, int defaultVal) {
    if (args == null || !args.has(field) || args.get(field).isNull()) {
      return defaultVal;
    }
    int val = args.get(field).asInt(defaultVal);
    return val <= 0 ? defaultVal : Math.min(val, 25);
  }

  private String errorJson(String message) {
    try {
      return mapper.writeValueAsString(
          Map.of("error", message == null ? "Unknown error" : message));
    } catch (Exception ignored) {
      return "{\"error\":\"Tool error\"}";
    }
  }
}
