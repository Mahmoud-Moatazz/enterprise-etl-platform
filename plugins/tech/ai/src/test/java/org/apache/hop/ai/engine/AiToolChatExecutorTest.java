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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.exception.UnresolvedModelServerException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.ai.advisor.AiAdvisorRequest;
import org.apache.hop.ai.advisor.AiAdvisorResponse;
import org.apache.hop.ai.advisors.pipeline.PipelineAiAdvisor;
import org.apache.hop.ai.discovery.PipelineDatabaseDiscoveryToolExecutor;
import org.apache.hop.ai.discovery.PipelineDiscoveryToolExecutor;
import org.apache.hop.ai.metadata.AiProvider;
import org.apache.hop.ai.providers.OpenAiProvider;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.database.DatabaseMeta;
import org.apache.hop.core.database.NoneDatabaseMeta;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.metadata.serializer.memory.MemoryMetadataProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AiToolChatExecutorTest {

  @BeforeAll
  static void initHop() throws Exception {
    HopEnvironment.init();
  }

  @Test
  void executesToolCallLoopAndPreservesHopProposalsCompatibility() throws Exception {
    PipelineDiscoveryToolExecutor toolExecutor = new PipelineDiscoveryToolExecutor();
    List<ChatRequest> capturedRequests = new ArrayList<>();
    AtomicInteger calls = new AtomicInteger();

    ChatModel mockModel =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            capturedRequests.add(request);
            int step = calls.incrementAndGet();
            if (step == 1) {
              return ChatResponse.builder()
                  .aiMessage(
                      AiMessage.from(
                          ToolExecutionRequest.builder()
                              .id("req-1")
                              .name(PipelineDiscoveryToolExecutor.TOOL_SEARCH_TRANSFORMS)
                              .arguments("{\"query\":\"Dummy\",\"maxResults\":5}")
                              .build()))
                  .tokenUsage(new TokenUsage(10, 5))
                  .build();
            }
            if (step == 2) {
              return ChatResponse.builder()
                  .aiMessage(
                      AiMessage.from(
                          ToolExecutionRequest.builder()
                              .id("req-2")
                              .name(PipelineDiscoveryToolExecutor.TOOL_INSPECT_TRANSFORM)
                              .arguments("{\"pluginId\":\"Dummy\"}")
                              .build()))
                  .tokenUsage(new TokenUsage(20, 8))
                  .build();
            }
            String advice =
                "Use `Dummy` to verify the flow.\n\n```hop_proposals\n"
                    + "{\"proposals\":[{\"type\":\"ADD_TRANSFORM\",\"parameters\":{\"transformPluginId\":\"Dummy\",\"name\":\"Check\",\"locationX\":\"200\",\"locationY\":\"100\"}}]}\n"
                    + "```";
            return ChatResponse.builder()
                .aiMessage(AiMessage.from(advice))
                .tokenUsage(new TokenUsage(30, 12))
                .build();
          }
        };

    List<ChatMessage> initial =
        AiToolChatExecutor.buildMessages("sys", "Find a passthrough transform", List.of());
    AiChatResult result =
        AiToolChatExecutor.executeChat(mockModel, initial, toolExecutor, () -> false);

    assertEquals(3, capturedRequests.size());
    assertEquals(3, capturedRequests.get(0).toolSpecifications().size());
    assertTrue(
        capturedRequests.get(1).messages().stream()
            .anyMatch(
                m ->
                    m instanceof ToolExecutionResultMessage tr
                        && tr.text().contains("\"id\":\"Dummy\"")));
    assertTrue(
        capturedRequests.get(2).messages().stream()
            .anyMatch(
                m ->
                    m instanceof ToolExecutionResultMessage tr
                        && tr.text().contains("\"pluginId\":\"Dummy\"")));

    assertEquals(60, result.getInputTokenCount());
    assertEquals(25, result.getOutputTokenCount());

    AiAdvisorResponse parsed = new PipelineAiAdvisor().parseResponse(result.getText());
    assertFalse(parsed.getProposals().isEmpty());
    assertEquals("ADD_TRANSFORM", parsed.getProposals().get(0).getType());
    assertEquals("Dummy", parsed.getProposals().get(0).parameter("transformPluginId"));
  }

  @Test
  void stopsAtMaxRoundsAndRequestsFinalAnswerWithoutTools() throws Exception {
    PipelineDiscoveryToolExecutor toolExecutor = new PipelineDiscoveryToolExecutor();
    List<ChatRequest> requests = new ArrayList<>();

    ChatModel endlessToolModel =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            requests.add(request);
            if (!request.toolSpecifications().isEmpty()) {
              return ChatResponse.builder()
                  .aiMessage(
                      AiMessage.from(
                          ToolExecutionRequest.builder()
                              .id("loop-" + requests.size())
                              .name(PipelineDiscoveryToolExecutor.TOOL_LIST_CATEGORIES)
                              .arguments("{}")
                              .build()))
                  .build();
            }
            return ChatResponse.builder().aiMessage(AiMessage.from("Final summary")).build();
          }
        };

    AiChatResult result =
        AiToolChatExecutor.executeChat(
            endlessToolModel,
            AiToolChatExecutor.buildMessages("sys", "list categories", List.of()),
            toolExecutor,
            () -> false);

    assertEquals(AiToolChatExecutor.MAX_TOOL_ROUNDS + 1, requests.size());
    assertTrue(requests.get(requests.size() - 1).toolSpecifications().isEmpty());
    assertEquals("Final summary", result.getText());
  }

  @Test
  void cancellationInterruptsToolExecutionLoop() {
    PipelineDiscoveryToolExecutor toolExecutor = new PipelineDiscoveryToolExecutor();
    AtomicBoolean cancelled = new AtomicBoolean(false);

    ChatModel cancellingModel =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            cancelled.set(true);
            return ChatResponse.builder()
                .aiMessage(
                    AiMessage.from(
                        ToolExecutionRequest.builder()
                            .id("req-cancel")
                            .name(PipelineDiscoveryToolExecutor.TOOL_LIST_CATEGORIES)
                            .arguments("{}")
                            .build()))
                .build();
          }
        };

    assertThrows(
        HopException.class,
        () ->
            AiToolChatExecutor.executeChat(
                cancellingModel,
                AiToolChatExecutor.buildMessages("sys", "search", List.of()),
                toolExecutor,
                cancelled::get));
  }

  @Test
  void roundZeroProviderRuntimeExceptionPropagatesForFallbackHandling() {
    PipelineDiscoveryToolExecutor toolExecutor = new PipelineDiscoveryToolExecutor();
    ChatModel rejectingModel =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            throw new IllegalStateException("tools parameter unsupported by backend");
          }
        };

    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () ->
                AiToolChatExecutor.executeChat(
                    rejectingModel,
                    AiToolChatExecutor.buildMessages("sys", "search", List.of()),
                    toolExecutor,
                    () -> false));
    assertTrue(ex.getMessage().contains("tools parameter unsupported"));
  }

  @Test
  void combinesTransformAndDatabaseDiscoveryToolsAcrossFollowUpTurns() throws Exception {
    MemoryMetadataProvider metadata = new MemoryMetadataProvider();
    NoneDatabaseMeta backend = new NoneDatabaseMeta();
    backend.setPluginId("POSTGRESQL");
    backend.setPluginName("PostgreSQL");
    backend.setHostname("localhost");
    backend.setPort("5432");
    backend.setDatabaseName("crm");
    backend.setUsername("hidden_u");
    backend.setPassword("hidden_p");
    DatabaseMeta crm = new DatabaseMeta();
    crm.setIDatabase(backend);
    crm.setName("CRM_DB");
    metadata.getSerializer(DatabaseMeta.class).save(crm);

    CompositeAiToolExecutor combined =
        new CompositeAiToolExecutor(
            new PipelineDiscoveryToolExecutor(),
            new PipelineDatabaseDiscoveryToolExecutor(metadata, new Variables()));
    assertEquals(6, combined.specifications().size());

    List<ChatRequest> captured = new ArrayList<>();
    AtomicInteger step = new AtomicInteger();
    ChatModel multiTurnModel =
        new ChatModel() {
          @Override
          public ChatResponse doChat(ChatRequest request) {
            captured.add(request);
            int call = step.incrementAndGet();
            if (call == 1) {
              return ChatResponse.builder()
                  .aiMessage(
                      AiMessage.from(
                          ToolExecutionRequest.builder()
                              .id("db-list-1")
                              .name(PipelineDatabaseDiscoveryToolExecutor.TOOL_LIST_CONNECTIONS)
                              .arguments("{}")
                              .build()))
                  .build();
            }
            if (call == 2) {
              return ChatResponse.builder()
                  .aiMessage(
                      AiMessage.from(
                          ToolExecutionRequest.builder()
                              .id("tr-search-2")
                              .name(PipelineDiscoveryToolExecutor.TOOL_SEARCH_TRANSFORMS)
                              .arguments("{\"query\":\"Dummy\",\"maxResults\":3}")
                              .build()))
                  .build();
            }
            return ChatResponse.builder()
                .aiMessage(
                    AiMessage.from(
                        "Verified CRM_DB.\n\n```hop_proposals\n"
                            + "{\"proposals\":[{\"type\":\"ADD_TRANSFORM\",\"parameters\":{\"transformPluginId\":\"Dummy\",\"name\":\"Stage\",\"locationX\":\"120\",\"locationY\":\"120\"}}]}\n"
                            + "```"))
                .build();
          }
        };

    AiChatResult result =
        AiToolChatExecutor.executeChat(
            multiTurnModel,
            AiToolChatExecutor.buildMessages("sys", "Also check CRM_DB and add Stage", List.of()),
            combined,
            () -> false);

    assertEquals(3, captured.size());
    assertTrue(
        captured.get(1).messages().stream()
            .anyMatch(
                m ->
                    m instanceof ToolExecutionResultMessage tr
                        && tr.text().contains("\"name\":\"CRM_DB\"")
                        && !tr.text().contains("hidden_p")));
    assertTrue(
        captured.get(2).messages().stream()
            .anyMatch(
                m ->
                    m instanceof ToolExecutionResultMessage tr
                        && tr.text().contains("\"id\":\"Dummy\"")));

    AiAdvisorResponse parsed = new PipelineAiAdvisor().parseResponse(result.getText());
    assertEquals(1, parsed.getProposals().size());
    assertEquals("ADD_TRANSFORM", parsed.getProposals().get(0).getType());
  }

  @Test
  void planningNarrationTriggersContinuationAndPreservesToolHistory() throws Exception {
    PipelineAiAdvisor advisor = new PipelineAiAdvisor();
    IAiToolExecutor toolExecutor = new PipelineDiscoveryToolExecutor();
    List<ChatRequest> captured = new ArrayList<>();
    AtomicInteger step = new AtomicInteger();

    ChatModel model =
        fakeModel(
            request -> {
              captured.add(request);
              int call = step.incrementAndGet();
              if (call == 1) {
                return ChatResponse.builder()
                    .finishReason(FinishReason.TOOL_EXECUTION)
                    .aiMessage(
                        AiMessage.from(
                            ToolExecutionRequest.builder()
                                .id("tool-1")
                                .name(PipelineDiscoveryToolExecutor.TOOL_SEARCH_TRANSFORMS)
                                .arguments("{\"query\":\"Dummy\",\"maxResults\":2}")
                                .build()))
                    .tokenUsage(new TokenUsage(20, 10))
                    .build();
              }
              if (call == 2) {
                return ChatResponse.builder()
                    .finishReason(FinishReason.STOP)
                    .aiMessage(
                        AiMessage.from(
                            "Now I have a clear picture of the transforms needed. "
                                + "Let me create the complete pipeline proposal."))
                    .tokenUsage(new TokenUsage(30, 12))
                    .build();
              }
              return ChatResponse.builder()
                  .finishReason(FinishReason.STOP)
                  .aiMessage(
                      AiMessage.from(
                          "```hop_proposals\n"
                              + "{\"proposals\":[{\"type\":\"ADD_TRANSFORM\",\"parameters\":{\"transformPluginId\":\"Dummy\",\"name\":\"Stage\",\"locationX\":\"100\",\"locationY\":\"100\"}}]}\n"
                              + "```"))
                  .tokenUsage(new TokenUsage(40, 18))
                  .build();
            });

    org.apache.hop.ai.advisor.AiAdvisorRequest advisorRequest =
        new org.apache.hop.ai.advisor.AiAdvisorRequest();
    AiChatResult result =
        AiToolChatExecutor.executeChat(
            model,
            AiToolChatExecutor.buildMessages("sys", "Add a Dummy stage transform", List.of()),
            toolExecutor,
            () -> false,
            "req-cont-1",
            (candidate, attempt, max) ->
                AiAdvisorEngine.assessResult(advisorRequest, advisor, candidate, attempt, max));

    assertEquals(3, captured.size());
    assertTrue(captured.get(2).toolSpecifications().isEmpty());
    assertTrue(
        captured.get(2).messages().stream().anyMatch(m -> m instanceof ToolExecutionResultMessage));
    assertEquals(90, result.getInputTokenCount());
    assertEquals(40, result.getOutputTokenCount());
    assertEquals(1, advisor.parseResponse(result.getText()).getProposals().size());
  }

  @Test
  void repeatedPlanningNarrationFailsAfterContinuationBudget() {
    PipelineAiAdvisor advisor = new PipelineAiAdvisor();
    IAiToolExecutor toolExecutor = new PipelineDiscoveryToolExecutor();
    ChatModel loopingNarrationModel =
        fakeModel(
            request ->
                ChatResponse.builder()
                    .finishReason(FinishReason.STOP)
                    .aiMessage(
                        AiMessage.from(
                            "Now I have all the details. Let me create the complete pipeline proposal."))
                    .build());

    org.apache.hop.ai.advisor.AiAdvisorRequest advisorRequest =
        new org.apache.hop.ai.advisor.AiAdvisorRequest();
    HopException ex =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.executeChat(
                    loopingNarrationModel,
                    AiToolChatExecutor.buildMessages("sys", "Build pipeline", List.of()),
                    toolExecutor,
                    () -> false,
                    "req-loop",
                    (candidate, attempt, max) ->
                        AiAdvisorEngine.assessResult(
                            advisorRequest, advisor, candidate, attempt, max)));
    assertTrue(ex.getMessage().contains("without producing a complete proposal"));
  }

  @Test
  void maxToolRoundsAddsFinalInstructionAndFailsWithoutFallbackOnFinalError() throws Exception {
    PipelineAiAdvisor advisor = new PipelineAiAdvisor();
    IAiToolExecutor toolExecutor = new PipelineDiscoveryToolExecutor();
    List<ChatRequest> captured = new ArrayList<>();
    AtomicInteger step = new AtomicInteger();

    ChatModel maxRoundsSuccess =
        fakeModel(
            request -> {
              captured.add(request);
              int call = step.incrementAndGet();
              if (call <= AiToolChatExecutor.MAX_TOOL_ROUNDS) {
                return ChatResponse.builder()
                    .aiMessage(
                        AiMessage.from(
                            ToolExecutionRequest.builder()
                                .id("call-" + call)
                                .name(PipelineDiscoveryToolExecutor.TOOL_SEARCH_TRANSFORMS)
                                .arguments("{\"query\":\"Dummy\",\"maxResults\":1}")
                                .build()))
                    .build();
              }
              return ChatResponse.builder()
                  .finishReason(FinishReason.STOP)
                  .aiMessage(
                      AiMessage.from(
                          "```hop_proposals\n"
                              + "{\"proposals\":[{\"type\":\"ADD_TRANSFORM\",\"parameters\":{\"transformPluginId\":\"Dummy\",\"name\":\"Stage\"}}]}\n"
                              + "```"))
                  .build();
            });

    org.apache.hop.ai.advisor.AiAdvisorRequest advisorRequest =
        new org.apache.hop.ai.advisor.AiAdvisorRequest();
    AiChatResult ok =
        AiToolChatExecutor.executeChat(
            maxRoundsSuccess,
            AiToolChatExecutor.buildMessages("sys", "Add Stage", List.of()),
            toolExecutor,
            () -> false,
            "req-max-ok",
            (candidate, attempt, max) ->
                AiAdvisorEngine.assessResult(advisorRequest, advisor, candidate, attempt, max));
    assertEquals(1, advisor.parseResponse(ok.getText()).getProposals().size());
    ChatRequest finalReq = captured.get(AiToolChatExecutor.MAX_TOOL_ROUNDS);
    assertTrue(finalReq.toolSpecifications().isEmpty());
    assertTrue(
        finalReq.messages().stream()
            .anyMatch(
                m ->
                    m instanceof dev.langchain4j.data.message.UserMessage u
                        && u.singleText().contains("maximum step limit")));

    AtomicInteger failStep = new AtomicInteger();
    ChatModel maxRoundsRateLimited =
        fakeModel(
            request -> {
              int call = failStep.incrementAndGet();
              if (call <= AiToolChatExecutor.MAX_TOOL_ROUNDS) {
                return ChatResponse.builder()
                    .aiMessage(
                        AiMessage.from(
                            ToolExecutionRequest.builder()
                                .id("call-" + call)
                                .name(PipelineDiscoveryToolExecutor.TOOL_SEARCH_TRANSFORMS)
                                .arguments("{\"query\":\"Dummy\",\"maxResults\":1}")
                                .build()))
                    .build();
              }
              throw new RateLimitException("Too many requests");
            });

    HopException ex =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.executeChat(
                    maxRoundsRateLimited,
                    AiToolChatExecutor.buildMessages("sys", "Add Stage", List.of()),
                    toolExecutor,
                    () -> false,
                    "req-max-fail",
                    (candidate, attempt, max) ->
                        AiAdvisorEngine.assessResult(
                            advisorRequest, advisor, candidate, attempt, max)));
    assertTrue(ex.getCause() instanceof RateLimitException);
    assertTrue(ex.getMessage().contains("rate limit"));
  }

  @Test
  void failureClassificationSeparatesToolSchemaRejectionFromTransientAndFatalErrors() {
    assertEquals(
        AiToolChatExecutor.FailureCategory.TOOL_SCHEMA_UNSUPPORTED,
        AiToolChatExecutor.classifyFailure(new UnsupportedFeatureException("tools not supported")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.TOOL_SCHEMA_UNSUPPORTED,
        AiToolChatExecutor.classifyFailure(
            new HttpException(400, "Invalid parameter: tool_choice not supported")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.TOOL_SCHEMA_UNSUPPORTED,
        AiToolChatExecutor.classifyFailure(
            new InvalidRequestException("Model does not support function calling")));

    assertEquals(
        AiToolChatExecutor.FailureCategory.RATE_LIMIT,
        AiToolChatExecutor.classifyFailure(new RateLimitException("429")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.RATE_LIMIT,
        AiToolChatExecutor.classifyFailure(new HttpException(429, "Rate limit for tools")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.TIMEOUT,
        AiToolChatExecutor.classifyFailure(new TimeoutException("Read timed out")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.TIMEOUT,
        AiToolChatExecutor.classifyFailure(new HttpTimeoutException("request timed out")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.TIMEOUT,
        AiToolChatExecutor.classifyFailure(new HttpException(408, "Request Timeout")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.SERVER_ERROR,
        AiToolChatExecutor.classifyFailure(new InternalServerException("502 Bad Gateway")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.SERVER_ERROR,
        AiToolChatExecutor.classifyFailure(new HttpException(503, "Service Unavailable")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.CONNECTION,
        AiToolChatExecutor.classifyFailure(
            new RuntimeException(new IOException("Connection reset"))));
    assertEquals(
        AiToolChatExecutor.FailureCategory.CONNECTION,
        AiToolChatExecutor.classifyFailure(new UnresolvedModelServerException("dns error")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.AUTHENTICATION,
        AiToolChatExecutor.classifyFailure(new AuthenticationException("Invalid API key")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.AUTHENTICATION,
        AiToolChatExecutor.classifyFailure(new HttpException(401, "Unauthorized")));
  }

  @Test
  void nonToolErrorsAndPostRoundZeroErrorsNeverTriggerFallbackRethrow() {
    IAiToolExecutor toolExecutor = new PipelineDiscoveryToolExecutor();

    ChatModel rateLimitModel =
        fakeModel(
            request -> {
              throw new RateLimitException("rate limited at round 0");
            });
    HopException rateEx =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.executeChat(
                    rateLimitModel,
                    AiToolChatExecutor.buildMessages("sys", "search", List.of()),
                    toolExecutor,
                    () -> false));
    assertTrue(rateEx.getCause() instanceof RateLimitException);

    ChatModel timeoutModel =
        fakeModel(
            request -> {
              throw new TimeoutException("timed out");
            });
    HopException timeoutEx =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.executeChat(
                    timeoutModel,
                    AiToolChatExecutor.buildMessages("sys", "search", List.of()),
                    toolExecutor,
                    () -> false));
    assertTrue(timeoutEx.getCause() instanceof TimeoutException);

    ChatModel authModel =
        fakeModel(
            request -> {
              throw new AuthenticationException("unauthorized");
            });
    HopException authEx =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.executeChat(
                    authModel,
                    AiToolChatExecutor.buildMessages("sys", "search", List.of()),
                    toolExecutor,
                    () -> false));
    assertTrue(authEx.getCause() instanceof AuthenticationException);

    AtomicInteger round = new AtomicInteger();
    ChatModel postRoundZeroToolError =
        fakeModel(
            request -> {
              if (round.incrementAndGet() == 1) {
                return ChatResponse.builder()
                    .aiMessage(
                        AiMessage.from(
                            ToolExecutionRequest.builder()
                                .id("t1")
                                .name(PipelineDiscoveryToolExecutor.TOOL_SEARCH_TRANSFORMS)
                                .arguments("{\"query\":\"Dummy\",\"maxResults\":1}")
                                .build()))
                    .build();
              }
              throw new UnsupportedFeatureException("tools rejected on round 1");
            });
    HopException postRoundEx =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.executeChat(
                    postRoundZeroToolError,
                    AiToolChatExecutor.buildMessages("sys", "search", List.of()),
                    toolExecutor,
                    () -> false));
    assertTrue(postRoundEx.getCause() instanceof UnsupportedFeatureException);
  }

  @Test
  void generateResultAppliesContinuationToToolFreeAndRoundZeroFallbackPaths() throws Exception {
    PipelineAiAdvisor advisor = new PipelineAiAdvisor();
    AiAdvisorRequest advisorRequest = new AiAdvisorRequest();
    AiProvider provider = dummyProvider();
    Variables vars = new Variables();

    // 1. Tool-free request: planning narration -> valid proposal
    AtomicInteger toolFreeStep = new AtomicInteger();
    List<ChatRequest> toolFreeRequests = new ArrayList<>();
    ChatModel toolFreePlanningModel =
        fakeModel(
            req -> {
              toolFreeRequests.add(req);
              if (toolFreeStep.incrementAndGet() == 1) {
                return ChatResponse.builder()
                    .finishReason(FinishReason.STOP)
                    .aiMessage(
                        AiMessage.from(
                            "Now I have a clear picture. Let me create the complete workflow proposal."))
                    .build();
              }
              return ChatResponse.builder()
                  .finishReason(FinishReason.STOP)
                  .aiMessage(
                      AiMessage.from(
                          "```hop_proposals\n"
                              + "{\"proposals\":[{\"type\":\"ADD_TRANSFORM\",\"parameters\":{\"transformPluginId\":\"Dummy\",\"name\":\"Stage\"}}]}\n"
                              + "```"))
                  .build();
            });
    AiChatResult toolFreeOk =
        AiToolChatExecutor.generateResult(
            provider,
            vars,
            "sys",
            "Create proposal",
            List.of(),
            null,
            () -> false,
            "req-tf-1",
            (c, a, m) -> AiAdvisorEngine.assessResult(advisorRequest, advisor, c, a, m),
            (p, v) -> toolFreePlanningModel);
    assertEquals(2, toolFreeRequests.size());
    assertEquals(1, advisor.parseResponse(toolFreeOk.getText()).getProposals().size());

    // 2. Tool-free request returning empty fails after continuation budget
    AtomicInteger emptyCalls = new AtomicInteger();
    ChatModel toolFreeEmptyModel =
        fakeModel(
            req -> {
              emptyCalls.incrementAndGet();
              return ChatResponse.builder()
                  .finishReason(FinishReason.STOP)
                  .aiMessage(AiMessage.from(""))
                  .build();
            });
    HopException emptyEx =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.generateResult(
                    provider,
                    vars,
                    "sys",
                    "Hello",
                    List.of(),
                    null,
                    () -> false,
                    "req-tf-empty",
                    (c, a, m) -> AiAdvisorEngine.assessResult(advisorRequest, advisor, c, a, m),
                    (p, v) -> toolFreeEmptyModel));
    assertEquals(1 + AiToolChatExecutor.MAX_COMPLETION_CONTINUATIONS, emptyCalls.get());
    assertTrue(emptyEx.getMessage().contains("empty response"));

    // 3. Tool-free request with truncated proposal recovers via LENGTH continuation
    AtomicInteger lenStep = new AtomicInteger();
    ChatModel toolFreeTruncatedModel =
        fakeModel(
            req -> {
              if (lenStep.incrementAndGet() == 1) {
                return ChatResponse.builder()
                    .finishReason(FinishReason.LENGTH)
                    .aiMessage(
                        AiMessage.from(
                            "```hop_proposals\n{\"proposals\":[{\"type\":\"ADD_TRANSFORM\""))
                    .build();
              }
              return ChatResponse.builder()
                  .finishReason(FinishReason.STOP)
                  .aiMessage(
                      AiMessage.from(
                          "```hop_proposals\n"
                              + "{\"proposals\":[{\"type\":\"ADD_TRANSFORM\",\"parameters\":{\"transformPluginId\":\"Dummy\",\"name\":\"Recovered\"}}]}\n"
                              + "```"))
                  .build();
            });
    AiChatResult lenRecovered =
        AiToolChatExecutor.generateResult(
            provider,
            vars,
            "sys",
            "Recover",
            List.of(),
            null,
            () -> false,
            "req-tf-len",
            (c, a, m) -> AiAdvisorEngine.assessResult(advisorRequest, advisor, c, a, m),
            (p, v) -> toolFreeTruncatedModel);
    assertEquals(1, advisor.parseResponse(lenRecovered.getText()).getProposals().size());

    // 4. Round-0 tool rejection triggers exactly one fallback + continues planning narration
    // cleanly
    IAiToolExecutor tools = new PipelineDiscoveryToolExecutor();
    List<ChatRequest> fallbackRequests = new ArrayList<>();
    ChatModel fallbackAndContinueModel =
        fakeModel(
            req -> {
              fallbackRequests.add(req);
              if (req.toolSpecifications() != null && !req.toolSpecifications().isEmpty()) {
                throw new HttpException(400, "Invalid parameter: tool_choice not supported");
              }
              if (fallbackRequests.size() == 2) {
                return ChatResponse.builder()
                    .finishReason(FinishReason.STOP)
                    .aiMessage(AiMessage.from("Let me build the complete pipeline proposal now."))
                    .build();
              }
              return ChatResponse.builder()
                  .finishReason(FinishReason.STOP)
                  .aiMessage(
                      AiMessage.from(
                          "```hop_proposals\n"
                              + "{\"proposals\":[{\"type\":\"ADD_TRANSFORM\",\"parameters\":{\"transformPluginId\":\"Dummy\",\"name\":\"FallbackStage\"}}]}\n"
                              + "```"))
                  .build();
            });
    AiChatResult fallbackResult =
        AiToolChatExecutor.generateResult(
            provider,
            vars,
            "sys",
            "Add Dummy",
            List.of(),
            tools,
            () -> false,
            "req-fb-1",
            (c, a, m) -> AiAdvisorEngine.assessResult(advisorRequest, advisor, c, a, m),
            (p, v) -> fallbackAndContinueModel);
    assertEquals(3, fallbackRequests.size());
    assertFalse(fallbackRequests.get(0).toolSpecifications().isEmpty());
    assertTrue(fallbackRequests.get(1).toolSpecifications().isEmpty());
    assertTrue(fallbackRequests.get(2).toolSpecifications().isEmpty());
    assertEquals(
        "FallbackStage",
        advisor.parseResponse(fallbackResult.getText()).getProposals().get(0).parameter("name"));
  }

  @Test
  void genericFunctionsErrorAndUnrelatedUnsupportedFeatureNeverTriggerFallback() {
    AiProvider provider = dummyProvider();
    Variables vars = new Variables();
    IAiToolExecutor tools = new PipelineDiscoveryToolExecutor();

    AtomicInteger genericFunctionsCalls = new AtomicInteger();
    ChatModel generic400Model =
        fakeModel(
            req -> {
              genericFunctionsCalls.incrementAndGet();
              throw new HttpException(
                  400, "Your prompt asks about Python functions which failed validation");
            });
    HopException badReqEx =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.generateResult(
                    provider,
                    vars,
                    "sys",
                    "Explain",
                    List.of(),
                    tools,
                    () -> false,
                    "req-generic-400",
                    null,
                    (p, v) -> generic400Model));
    assertEquals(1, genericFunctionsCalls.get());
    assertTrue(badReqEx.getCause() instanceof HttpException);

    AtomicInteger unsupportedFeatureCalls = new AtomicInteger();
    ChatModel nonToolUnsupportedModel =
        fakeModel(
            req -> {
              unsupportedFeatureCalls.incrementAndGet();
              throw new UnsupportedFeatureException("JSON schema response_format is not supported");
            });
    HopException unsupportedEx =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.generateResult(
                    provider,
                    vars,
                    "sys",
                    "Explain",
                    List.of(),
                    tools,
                    () -> false,
                    "req-unsupported",
                    null,
                    (p, v) -> nonToolUnsupportedModel));
    assertEquals(1, unsupportedFeatureCalls.get());
    assertTrue(unsupportedEx.getCause() instanceof UnsupportedFeatureException);

    AtomicInteger rateCalls = new AtomicInteger();
    ChatModel transient429 =
        fakeModel(
            req -> {
              rateCalls.incrementAndGet();
              throw new HttpException(429, "Rate limit exceeded");
            });
    HopException rateEx =
        assertThrows(
            HopException.class,
            () ->
                AiToolChatExecutor.generateResult(
                    provider,
                    vars,
                    "sys",
                    "Explain",
                    List.of(),
                    tools,
                    () -> false,
                    "req-429",
                    null,
                    (p, v) -> transient429));
    assertEquals(1, rateCalls.get());
    assertTrue(rateEx.getCause() instanceof HttpException);
  }

  @Test
  void causeTraversalHandlesCyclesDeepChainsAndPrecedenceSafely() {
    // 1. Self-referential / repeated cause cycle terminates cleanly
    RuntimeException cyclic =
        new RuntimeException("outer cycle") {
          @Override
          public synchronized Throwable getCause() {
            return this;
          }
        };
    assertEquals(
        AiToolChatExecutor.FailureCategory.PROVIDER_ERROR,
        AiToolChatExecutor.classifyFailure(cyclic));
    assertEquals(1, AiToolChatExecutor.collectCauseChain(cyclic).size());

    // 2. Deep cause chain exceeding MAX_CAUSE_DEPTH is bounded cleanly
    Throwable deep = new RateLimitException("too deep");
    for (int i = 0; i < AiToolChatExecutor.MAX_CAUSE_DEPTH + 10; i++) {
      deep = new RuntimeException("wrap-" + i, deep);
    }
    assertEquals(
        AiToolChatExecutor.MAX_CAUSE_DEPTH, AiToolChatExecutor.collectCauseChain(deep).size());
    assertEquals(
        AiToolChatExecutor.FailureCategory.PROVIDER_ERROR,
        AiToolChatExecutor.classifyFailure(deep));

    // 3. Mixed nested precedence: explicit non-fallback failure beats tool-mentioning outer message
    RuntimeException mixed =
        new RuntimeException(
            "Invalid tool parameter", new TimeoutException(new IllegalStateException("tool use")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.TIMEOUT, AiToolChatExecutor.classifyFailure(mixed));
    RuntimeException cancelledMixed =
        new RuntimeException(
            "tool_choice rejected", new RuntimeException(new InterruptedException("aborted")));
    assertEquals(
        AiToolChatExecutor.FailureCategory.CANCELLED,
        AiToolChatExecutor.classifyFailure(cancelledMixed));
  }

  private static AiProvider dummyProvider() {
    AiProvider provider = new AiProvider();
    OpenAiProvider backend = new OpenAiProvider();
    backend.setPluginId("openai");
    provider.setName("test-provider");
    provider.setProvider(backend);
    provider.setApiKey("k");
    provider.setModelName("test-model");
    return provider;
  }

  private static ChatModel fakeModel(
      java.util.function.Function<ChatRequest, ChatResponse> handler) {
    return new ChatModel() {
      @Override
      public ChatResponse doChat(ChatRequest request) {
        return handler.apply(request);
      }
    };
  }
}
