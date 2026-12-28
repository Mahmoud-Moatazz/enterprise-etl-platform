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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.database.DatabaseMeta;
import org.apache.hop.core.database.NoneDatabaseMeta;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.metadata.serializer.memory.MemoryMetadataProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PipelineDatabaseDiscoveryToolExecutorTest {

  @BeforeAll
  static void initHop() throws Exception {
    HopEnvironment.init();
  }

  @Test
  void exposesSafeDatabaseDiscoveryToolsAndHandlesInvalidRequests() throws Exception {
    MemoryMetadataProvider provider = new MemoryMetadataProvider();
    NoneDatabaseMeta backend = new NoneDatabaseMeta();
    backend.setPluginId("POSTGRESQL");
    backend.setPluginName("PostgreSQL");
    backend.setHostname("crm-host");
    backend.setPort("5432");
    backend.setDatabaseName("crm");
    backend.setUsername("crm_user");
    backend.setPassword("secret_value_123");
    DatabaseMeta meta = new DatabaseMeta();
    meta.setIDatabase(backend);
    meta.setName("CRM_DB");
    provider.getSerializer(DatabaseMeta.class).save(meta);

    PipelineDatabaseDiscoveryToolExecutor executor =
        new PipelineDatabaseDiscoveryToolExecutor(provider, new Variables());
    assertEquals(3, executor.specifications().size());

    String listed =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("db-1")
                .name(PipelineDatabaseDiscoveryToolExecutor.TOOL_LIST_CONNECTIONS)
                .arguments("{}")
                .build());
    assertTrue(listed.contains("\"name\":\"CRM_DB\""));
    assertFalse(listed.contains("secret_value_123"));
    assertFalse(listed.contains("crm_user"));

    String missingConnection =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("db-2")
                .name(PipelineDatabaseDiscoveryToolExecutor.TOOL_INSPECT_CONNECTION)
                .arguments("{\"connectionName\":\"UNKNOWN_DB\"}")
                .build());
    assertTrue(missingConnection.contains("\"status\":\"CONNECTION_NOT_FOUND\""));

    String missingTableParam =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("db-3")
                .name(PipelineDatabaseDiscoveryToolExecutor.TOOL_INSPECT_TABLE)
                .arguments("{\"connectionName\":\"CRM_DB\"}")
                .build());
    assertTrue(missingTableParam.contains("Missing required parameter 'tableName'"));

    String badJson =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("db-4")
                .name(PipelineDatabaseDiscoveryToolExecutor.TOOL_INSPECT_CONNECTION)
                .arguments("{malformed")
                .build());
    assertTrue(badJson.contains("Missing required parameter 'connectionName'"));

    String unknownTool =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("db-5")
                .name("execute_sql")
                .arguments("{\"sql\":\"DROP TABLE customers\"}")
                .build());
    assertTrue(unknownTool.contains("Unsupported tool"));
  }

  @Test
  void acceptsInjectedSessionCacheAndDoesNotCacheErrors() throws Exception {
    MemoryMetadataProvider provider = new MemoryMetadataProvider();
    DatabaseMetadataCache cache = new DatabaseMetadataCache();
    PipelineDatabaseDiscoveryToolExecutor executor =
        new PipelineDatabaseDiscoveryToolExecutor(provider, new Variables(), cache);

    String missing =
        executor.execute(
            ToolExecutionRequest.builder()
                .id("db-c1")
                .name(PipelineDatabaseDiscoveryToolExecutor.TOOL_INSPECT_CONNECTION)
                .arguments("{\"connectionName\":\"MISSING\"}")
                .build());
    assertTrue(missing.contains("\"status\":\"CONNECTION_NOT_FOUND\""));
    assertEquals(0, cache.size());
  }
}
