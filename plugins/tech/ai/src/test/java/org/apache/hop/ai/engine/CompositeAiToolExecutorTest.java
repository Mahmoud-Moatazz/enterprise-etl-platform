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

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CompositeAiToolExecutorTest {

  @Test
  void memoizesEquivalentJsonArgumentsWithinSingleTurnOnly() {
    AtomicInteger calls = new AtomicInteger();
    IAiToolExecutor delegate =
        stubExecutor(
            "inspect_database_table",
            () -> "{\"success\":true,\"status\":\"OK\",\"call\":" + calls.incrementAndGet() + "}");

    CompositeAiToolExecutor turn1 = new CompositeAiToolExecutor(delegate);
    String r1 =
        turn1.execute(
            ToolExecutionRequest.builder()
                .name("inspect_database_table")
                .arguments("{\"connectionName\":\"CRM\",\"tableName\":\"customers\"}")
                .build());
    String r2 =
        turn1.execute(
            ToolExecutionRequest.builder()
                .name("inspect_database_table")
                .arguments("{\"tableName\":\"customers\",\"connectionName\":\"CRM\"}")
                .build());

    assertEquals(r1, r2);
    assertEquals(1, calls.get());

    // A new executor instance represents a new turn and must not reuse turn1's memo map.
    CompositeAiToolExecutor turn2 = new CompositeAiToolExecutor(delegate);
    String r3 =
        turn2.execute(
            ToolExecutionRequest.builder()
                .name("inspect_database_table")
                .arguments("{\"connectionName\":\"CRM\",\"tableName\":\"customers\"}")
                .build());
    assertEquals("{\"success\":true,\"status\":\"OK\",\"call\":2}", r3);
    assertEquals(2, calls.get());
  }

  @Test
  void doesNotMemoizeErrorOrFailureResponses() {
    AtomicInteger calls = new AtomicInteger();
    IAiToolExecutor delegate =
        stubExecutor(
            "inspect_database_table",
            () ->
                calls.incrementAndGet() == 1
                    ? "{\"success\":false,\"status\":\"CONNECTION_FAILED\",\"message\":\"timeout\"}"
                    : "{\"success\":true,\"status\":\"OK\",\"recovered\":true}");

    CompositeAiToolExecutor executor = new CompositeAiToolExecutor(delegate);
    ToolExecutionRequest req =
        ToolExecutionRequest.builder()
            .name("inspect_database_table")
            .arguments("{\"connectionName\":\"CRM\",\"tableName\":\"customers\"}")
            .build();

    String failed = executor.execute(req);
    String recovered = executor.execute(req);

    assertEquals(2, calls.get());
    assertEquals(
        "{\"success\":false,\"status\":\"CONNECTION_FAILED\",\"message\":\"timeout\"}", failed);
    assertEquals("{\"success\":true,\"status\":\"OK\",\"recovered\":true}", recovered);
  }

  private static IAiToolExecutor stubExecutor(
      String toolName, java.util.function.Supplier<String> body) {
    ToolSpecification spec = ToolSpecification.builder().name(toolName).description("stub").build();
    return new IAiToolExecutor() {
      @Override
      public List<ToolSpecification> specifications() {
        return List.of(spec);
      }

      @Override
      public String execute(ToolExecutionRequest request) {
        return body.get();
      }
    };
  }
}
