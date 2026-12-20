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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.apache.hop.core.HopEnvironment;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PipelineDiscoveryToolExecutorTest {

  @BeforeAll
  static void initHop() throws Exception {
    HopEnvironment.init();
  }

  @Test
  void executesCategorySearchAndInspectToolsReadOnly() {
    PipelineDiscoveryToolExecutor executor = new PipelineDiscoveryToolExecutor();
    assertEquals(3, executor.specifications().size());

    String categoriesJson =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("call-1")
                .name(PipelineDiscoveryToolExecutor.TOOL_LIST_CATEGORIES)
                .arguments("{}")
                .build());
    assertTrue(categoriesJson.contains("totalInstalledTransforms"));
    assertTrue(categoriesJson.contains("categories"));

    String searchJson =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("call-2")
                .name(PipelineDiscoveryToolExecutor.TOOL_SEARCH_TRANSFORMS)
                .arguments("{\"query\":\"Dummy\",\"maxResults\":5}")
                .build());
    assertTrue(searchJson.contains("\"id\":\"Dummy\""));

    String inspectJson =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("call-3")
                .name(PipelineDiscoveryToolExecutor.TOOL_INSPECT_TRANSFORM)
                .arguments("{\"pluginId\":\"Dummy\"}")
                .build());
    assertTrue(inspectJson.contains("\"found\":true"));
    assertTrue(inspectJson.contains("\"pluginId\":\"Dummy\""));
  }

  @Test
  void handlesInvalidToolRequestsGracefully() {
    PipelineDiscoveryToolExecutor executor = new PipelineDiscoveryToolExecutor();

    String unknownTool =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("call-bad")
                .name("modify_pipeline")
                .arguments("{}")
                .build());
    assertTrue(unknownTool.contains("Unsupported tool"));

    String badJson =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("call-bad-json")
                .name(PipelineDiscoveryToolExecutor.TOOL_SEARCH_TRANSFORMS)
                .arguments("{not-json")
                .build());
    assertTrue(badJson.contains("Missing required parameter 'query'"));
  }
}
