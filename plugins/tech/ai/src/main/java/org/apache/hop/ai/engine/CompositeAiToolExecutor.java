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

package org.apache.hop.ai.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.hop.core.json.HopJson;

/**
 * Combines multiple {@link IAiToolExecutor} providers, routes tool calls by tool name, and memoizes
 * successful read-only discovery responses for the lifetime of a single AI request turn.
 */
public class CompositeAiToolExecutor implements IAiToolExecutor {

  private static final Set<String> MEMOIZABLE_READ_ONLY_TOOLS =
      Set.of(
          "list_transform_categories",
          "search_transforms",
          "inspect_transform",
          "list_database_connections",
          "inspect_database_connection",
          "inspect_database_table");

  private final List<ToolSpecification> allSpecifications;
  private final Map<String, IAiToolExecutor> routes;
  private final ConcurrentHashMap<String, String> turnMemo = new ConcurrentHashMap<>();
  private final ObjectMapper mapper = HopJson.newMapper();

  public CompositeAiToolExecutor(IAiToolExecutor... executors) {
    List<ToolSpecification> specs = new ArrayList<>();
    Map<String, IAiToolExecutor> map = new LinkedHashMap<>();
    if (executors != null) {
      for (IAiToolExecutor executor : executors) {
        if (executor == null || executor.specifications() == null) {
          continue;
        }
        for (ToolSpecification spec : executor.specifications()) {
          if (spec != null && spec.name() != null && !map.containsKey(spec.name())) {
            specs.add(spec);
            map.put(spec.name(), executor);
          }
        }
      }
    }
    this.allSpecifications = List.copyOf(specs);
    this.routes = Map.copyOf(map);
  }

  @Override
  public List<ToolSpecification> specifications() {
    return allSpecifications;
  }

  @Override
  public String execute(ToolExecutionRequest request) {
    if (request == null || request.name() == null) {
      return "{\"error\":\"Missing tool name.\"}";
    }
    String toolName = request.name().trim();
    IAiToolExecutor target = routes.get(toolName);
    if (target == null) {
      return "{\"error\":\"Unsupported tool: " + request.name().replace("\"", "'") + "\"}";
    }
    if (!MEMOIZABLE_READ_ONLY_TOOLS.contains(toolName)) {
      return target.execute(request);
    }
    String memoKey = toolName + "\n" + canonicalizeArgs(request.arguments());
    String cached = turnMemo.get(memoKey);
    if (cached != null) {
      return cached;
    }
    String result = target.execute(request);
    if (isMemoizableSuccess(result)) {
      turnMemo.putIfAbsent(memoKey, result);
    }
    return result;
  }

  String canonicalizeArgs(String rawArgs) {
    if (rawArgs == null || rawArgs.isBlank()) {
      return "{}";
    }
    try {
      JsonNode node = mapper.readTree(rawArgs);
      return mapper.writeValueAsString(sortJsonNode(node));
    } catch (Exception ignored) {
      return rawArgs.trim();
    }
  }

  private JsonNode sortJsonNode(JsonNode node) {
    if (node == null || !node.isContainerNode()) {
      return node;
    }
    if (node.isObject()) {
      TreeMap<String, JsonNode> sorted = new TreeMap<>();
      node.fields().forEachRemaining(e -> sorted.put(e.getKey(), sortJsonNode(e.getValue())));
      ObjectNode result = mapper.createObjectNode();
      sorted.forEach(result::set);
      return result;
    }
    if (node.isArray()) {
      ArrayNode result = mapper.createArrayNode();
      for (JsonNode child : node) {
        result.add(sortJsonNode(child));
      }
      return result;
    }
    return node;
  }

  private boolean isMemoizableSuccess(String resultJson) {
    if (resultJson == null || resultJson.isBlank()) {
      return false;
    }
    try {
      JsonNode root = mapper.readTree(resultJson);
      if (root == null || !root.isObject()) {
        return false;
      }
      if (root.has("error")) {
        return false;
      }
      if (root.has("success") && !root.get("success").asBoolean(false)) {
        return false;
      }
      if (root.has("status")) {
        String status = root.get("status").asText("");
        if ("INVALID_TOOL_REQUEST".equals(status)
            || "CONNECTION_FAILED".equals(status)
            || "NO_METADATA_PROVIDER".equals(status)
            || "CONNECTION_NOT_FOUND".equals(status)
            || "TABLE_NOT_FOUND".equals(status)
            || "UNSUPPORTED".equals(status)) {
          return false;
        }
      }
      return true;
    } catch (Exception ignored) {
      return false;
    }
  }
}
