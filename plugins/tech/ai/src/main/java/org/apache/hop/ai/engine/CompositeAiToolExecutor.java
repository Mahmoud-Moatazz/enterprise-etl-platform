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

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Combines multiple {@link IAiToolExecutor} providers and routes tool calls by tool name. */
public class CompositeAiToolExecutor implements IAiToolExecutor {

  private final List<ToolSpecification> allSpecifications;
  private final Map<String, IAiToolExecutor> routes;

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
    IAiToolExecutor target = routes.get(request.name().trim());
    if (target == null) {
      return "{\"error\":\"Unsupported tool: " + request.name().replace("\"", "'") + "\"}";
    }
    return target.execute(request);
  }
}
