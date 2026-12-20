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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.output.FinishReason;
import java.util.List;
import org.apache.hop.ai.advisor.AiAdvisorRequest;
import org.apache.hop.ai.advisor.AiAdvisorResponse;
import org.apache.hop.ai.advisors.pipeline.PipelineAiAdvisor;
import org.apache.hop.ai.session.AiAdvisorSession;
import org.apache.hop.ai.session.AiAdvisorTurn;
import org.apache.hop.core.exception.HopException;
import org.junit.jupiter.api.Test;

class AiAdvisorEngineTest {

  @Test
  void historySkipsFailedTurnsSoRolesAlternate() {
    AiAdvisorSession session = new AiAdvisorSession();
    AiAdvisorTurn failed = new AiAdvisorTurn();
    failed.setUserPrompt("first");
    failed.setErrorMessage("timeout");
    session.addTurn(failed);
    AiAdvisorTurn ok = new AiAdvisorTurn();
    ok.setUserPrompt("retry");
    ok.setAssistantAdvice("here is the answer");
    session.addTurn(ok);
    AiAdvisorTurn current = new AiAdvisorTurn();
    current.setUserPrompt("follow up");
    session.addTurn(current);

    List<ChatMessage> history = AiAdvisorEngine.historyFrom(session);
    assertEquals(2, history.size());
    assertTrue(history.get(0) instanceof UserMessage);
    assertTrue(history.get(1) instanceof AiMessage);
    assertTrue(AiAdvisorEngine.hasSuccessfulPriorTurn(session));
  }

  @Test
  void followUpIsFalseWhenNoPriorAdvice() {
    AiAdvisorSession session = new AiAdvisorSession();
    AiAdvisorTurn failed = new AiAdvisorTurn();
    failed.setUserPrompt("first");
    failed.setErrorMessage("timeout");
    session.addTurn(failed);
    AiAdvisorTurn current = new AiAdvisorTurn();
    current.setUserPrompt("retry");
    session.addTurn(current);
    assertFalse(AiAdvisorEngine.hasSuccessfulPriorTurn(session));
    assertTrue(AiAdvisorEngine.historyFrom(session).isEmpty());
  }

  @Test
  void toRequestCopiesSessionAttributesAndInclusionSelections() {
    AiAdvisorSession session = new AiAdvisorSession();
    session.setLocation("data-vault-graph");
    session.getAttributes().put("modelId", "sales");
    session.getInclusionSelections().put("catalog", List.of("SRC_ORDERS", "SRC_CUSTOMER"));
    session.getInclusions().put("catalog", true);
    AiAdvisorTurn turn = new AiAdvisorTurn();
    turn.setUserPrompt("hub grain?");
    session.addTurn(turn);

    AiAdvisorRequest request = AiAdvisorEngine.toRequest(session, null, null, "log");
    assertEquals("data-vault-graph", request.getLocation());
    assertEquals("sales", request.getAttributes().get("modelId"));
    assertEquals(List.of("SRC_ORDERS", "SRC_CUSTOMER"), request.selectedInclusionIds("catalog"));
    assertTrue(request.inclusionEnabled("catalog"));
    assertEquals("log", request.getLogExcerpt());
    assertEquals("hub grain?", request.getUserPrompt());
    request.getAttributes().put("mutated", true);
    request.getInclusionSelections().get("catalog").add("SRC_EXTRA");
    assertFalse(session.getAttributes().containsKey("mutated"));
    assertEquals(
        List.of("SRC_ORDERS", "SRC_CUSTOMER"), session.getInclusionSelections().get("catalog"));
  }

  @Test
  void assessmentAcceptsConversationAndClarificationQuestionsWithoutContinuation() {
    PipelineAiAdvisor advisor = new PipelineAiAdvisor();
    AiAdvisorRequest request = new AiAdvisorRequest();

    AiChatResult explanation =
        new AiChatResult(
            "This pipeline reads rows from customers_raw via TableInput and writes cleaned records.",
            10,
            15,
            50L,
            FinishReason.STOP,
            false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.COMPLETE,
        AiAdvisorEngine.assessResult(request, advisor, explanation, 0, 2).getStatus());

    AiChatResult question =
        new AiChatResult(
            "Which database connection contains customers_raw?",
            10,
            12,
            40L,
            FinishReason.STOP,
            false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.COMPLETE,
        AiAdvisorEngine.assessResult(request, advisor, question, 0, 2).getStatus());

    AiChatResult conditionalOffer =
        new AiChatResult(
            "Here is the summary. Let me know if you want me to create the pipeline proposal.",
            10,
            14,
            45L,
            FinishReason.STOP,
            false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.COMPLETE,
        AiAdvisorEngine.assessResult(request, advisor, conditionalOffer, 0, 2).getStatus());
  }

  @Test
  void assessmentDetectsPlanningNarrationAndHandlesTruncationAndEmptyResults() throws Exception {
    PipelineAiAdvisor advisor = new PipelineAiAdvisor();
    AiAdvisorRequest request = new AiAdvisorRequest();

    AiChatResult planningOnly =
        new AiChatResult(
            "Now I have a clear picture of the transforms needed. "
                + "Let me create the complete pipeline proposal.",
            20,
            16,
            80L,
            FinishReason.STOP,
            false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.NEEDS_CONTINUATION,
        AiAdvisorEngine.assessResult(request, advisor, planningOnly, 0, 2).getStatus());
    assertEquals(
        AiToolChatExecutor.ResponseStatus.FAILED,
        AiAdvisorEngine.assessResult(request, advisor, planningOnly, 2, 2).getStatus());

    AiChatResult truncatedPartial =
        new AiChatResult(
            "```hop_proposals\n{\"proposals\":[{\"type\":\"ADD_TRANSFORM\"",
            20,
            500,
            100L,
            FinishReason.LENGTH,
            false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.NEEDS_CONTINUATION,
        AiAdvisorEngine.assessResult(request, advisor, truncatedPartial, 0, 2).getStatus());
    assertEquals(
        AiToolChatExecutor.ResponseStatus.FAILED,
        AiAdvisorEngine.assessResult(request, advisor, truncatedPartial, 2, 2).getStatus());

    AiChatResult truncatedTrailingProse =
        new AiChatResult(
            "```hop_proposals\n"
                + "{\"proposals\":[{\"type\":\"ADD_TRANSFORM\",\"parameters\":{\"transformPluginId\":\"Dummy\",\"name\":\"Stage\"}}]}\n"
                + "```\nThis pipeline writes rows to",
            20,
            120,
            90L,
            FinishReason.LENGTH,
            false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.COMPLETE,
        AiAdvisorEngine.assessResult(request, advisor, truncatedTrailingProse, 0, 2).getStatus());
    AiAdvisorResponse finalizedTruncated =
        AiAdvisorEngine.finalizeResponse("req-trunc", request, advisor, truncatedTrailingProse);
    assertEquals(1, finalizedTruncated.getProposals().size());
    assertEquals("LENGTH", finalizedTruncated.getFinishReason());
    assertTrue(finalizedTruncated.getMarkdownAdvice().contains("truncated"));

    AiChatResult contentFiltered =
        new AiChatResult("", 10, 0, 30L, FinishReason.CONTENT_FILTER, false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.FAILED,
        AiAdvisorEngine.assessResult(request, advisor, contentFiltered, 0, 2).getStatus());
    HopException filterEx =
        org.junit.jupiter.api.Assertions.assertThrows(
            HopException.class,
            () ->
                AiAdvisorEngine.finalizeResponse("req-filter", request, advisor, contentFiltered));
    assertTrue(filterEx.getMessage().contains("CONTENT_FILTER"));

    AiChatResult thinkingOnly = new AiChatResult("", 15, 25, 40L, FinishReason.STOP, true);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.NEEDS_CONTINUATION,
        AiAdvisorEngine.assessResult(request, advisor, thinkingOnly, 0, 2).getStatus());
    assertEquals(
        AiToolChatExecutor.ResponseStatus.FAILED,
        AiAdvisorEngine.assessResult(request, advisor, thinkingOnly, 2, 2).getStatus());
    HopException thinkingEx =
        org.junit.jupiter.api.Assertions.assertThrows(
            HopException.class,
            () -> AiAdvisorEngine.finalizeResponse("req-think", request, advisor, thinkingOnly));
    assertTrue(thinkingEx.getMessage().contains("internal reasoning only"));
  }

  @Test
  void narrationHeuristicHandlesSqlPlaceholdersUrlParamsAndRhetoricalQuestions() {
    PipelineAiAdvisor advisor = new PipelineAiAdvisor();
    AiAdvisorRequest request = new AiAdvisorRequest();

    String rhetoricalPrefix = "Ready? Let me create the complete pipeline proposal.";
    assertFalse(AiAdvisorEngine.isClarificationQuestion(rhetoricalPrefix));
    assertTrue(AiAdvisorEngine.isPlanningOnlyNarration(request, rhetoricalPrefix));
    assertEquals(
        AiToolChatExecutor.ResponseStatus.NEEDS_CONTINUATION,
        AiAdvisorEngine.assessResult(
                request,
                advisor,
                new AiChatResult(rhetoricalPrefix, 10, 10, 20L, FinishReason.STOP, false),
                0,
                2)
            .getStatus());

    String sqlInstruction = "Use WHERE customer_id = ? and then create the pipeline proposal.";
    assertFalse(AiAdvisorEngine.isClarificationQuestion(sqlInstruction));
    assertFalse(AiAdvisorEngine.isPlanningOnlyNarration(request, sqlInstruction));
    assertEquals(
        AiToolChatExecutor.ResponseStatus.COMPLETE,
        AiAdvisorEngine.assessResult(
                request,
                advisor,
                new AiChatResult(sqlInstruction, 10, 10, 20L, FinishReason.STOP, false),
                0,
                2)
            .getStatus());

    String sqlWithDeferredPlan =
        "I checked WHERE customer_id = ?. Let me create the complete pipeline proposal.";
    assertFalse(AiAdvisorEngine.isClarificationQuestion(sqlWithDeferredPlan));
    assertTrue(AiAdvisorEngine.isPlanningOnlyNarration(request, sqlWithDeferredPlan));

    String urlWithDeferredPlan =
        "Connect using jdbc:postgresql://host/db?ssl=true. Let me create the pipeline.";
    assertFalse(AiAdvisorEngine.isClarificationQuestion(urlWithDeferredPlan));
    assertTrue(AiAdvisorEngine.isPlanningOnlyNarration(request, urlWithDeferredPlan));
    assertEquals(
        AiToolChatExecutor.ResponseStatus.NEEDS_CONTINUATION,
        AiAdvisorEngine.assessResult(
                request,
                advisor,
                new AiChatResult(urlWithDeferredPlan, 10, 10, 20L, FinishReason.STOP, false),
                0,
                2)
            .getStatus());

    String genuineQuestion = "Which database schema contains the customers_raw table?";
    assertTrue(AiAdvisorEngine.isClarificationQuestion(genuineQuestion));
    assertFalse(AiAdvisorEngine.isPlanningOnlyNarration(request, genuineQuestion));

    String normalExplanation =
        "TableInput reads rows from customers_raw and forwards them to SortRows.";
    assertFalse(AiAdvisorEngine.isClarificationQuestion(normalExplanation));
    assertFalse(AiAdvisorEngine.isPlanningOnlyNarration(request, normalExplanation));

    String conditionalOffer = "Let me know if you want me to add another step.";
    assertFalse(AiAdvisorEngine.isPlanningOnlyNarration(request, conditionalOffer));
    assertEquals(
        AiToolChatExecutor.ResponseStatus.COMPLETE,
        AiAdvisorEngine.assessResult(
                request,
                advisor,
                new AiChatResult(conditionalOffer, 10, 10, 20L, FinishReason.STOP, false),
                0,
                2)
            .getStatus());
  }

  @Test
  void truncationDetectionIgnoresExamplesAndRejectsIncompleteBlocksOnStopAndLength()
      throws Exception {
    PipelineAiAdvisor advisor = new PipelineAiAdvisor();
    AiAdvisorRequest request = new AiAdvisorRequest();

    assertTrue(
        AiAdvisorEngine.hasUnclosedProposalBlock(
            "<hop_proposals>\n{\"proposals\":[{\"type\":\"ADD_TRANSFORM\""));
    assertTrue(
        AiAdvisorEngine.hasUnclosedProposalBlock(
            "```hop_proposals\n{\"proposals\":[{\"type\":\"ADD_TRANSFORM\""));
    assertFalse(
        AiAdvisorEngine.hasUnclosedProposalBlock(
            "```xml\n<hop_proposals>\n```\nUse `<hop_proposals>` tags or `hop_proposals` JSON.\n> <hop_proposals>"));

    String completeWithText =
        "Here is the stage.\n\n```hop_proposals\n"
            + "{\"proposals\":[{\"type\":\"ADD_TRANSFORM\",\"parameters\":{\"transformPluginId\":\"Dummy\",\"name\":\"Stage\"}}]}\n"
            + "```\nReview the proposed stage above.";
    assertFalse(AiAdvisorEngine.hasUnclosedProposalBlock(completeWithText));
    assertEquals(
        AiToolChatExecutor.ResponseStatus.COMPLETE,
        AiAdvisorEngine.assessResult(
                request,
                advisor,
                new AiChatResult(completeWithText, 10, 30, 50L, FinishReason.STOP, false),
                0,
                2)
            .getStatus());

    AiChatResult incompleteOnStop =
        new AiChatResult(
            "<hop_proposals>\n{\"proposals\":[{\"type\":\"ADD_TRANSFORM\"",
            10,
            20,
            30L,
            FinishReason.STOP,
            false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.NEEDS_CONTINUATION,
        AiAdvisorEngine.assessResult(request, advisor, incompleteOnStop, 0, 2).getStatus());
    assertEquals(
        AiToolChatExecutor.ResponseStatus.FAILED,
        AiAdvisorEngine.assessResult(request, advisor, incompleteOnStop, 2, 2).getStatus());
    org.junit.jupiter.api.Assertions.assertThrows(
        HopException.class,
        () -> AiAdvisorEngine.finalizeResponse("req-inc-stop", request, advisor, incompleteOnStop));

    AiChatResult incompleteOnLength =
        new AiChatResult(
            "```hop_proposals\n{\"proposals\":[{\"type\":\"ADD_TRANSFORM\"",
            10,
            20,
            30L,
            FinishReason.LENGTH,
            false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.NEEDS_CONTINUATION,
        AiAdvisorEngine.assessResult(request, advisor, incompleteOnLength, 0, 2).getStatus());
    assertEquals(
        AiToolChatExecutor.ResponseStatus.FAILED,
        AiAdvisorEngine.assessResult(request, advisor, incompleteOnLength, 2, 2).getStatus());
    org.junit.jupiter.api.Assertions.assertThrows(
        HopException.class,
        () ->
            AiAdvisorEngine.finalizeResponse("req-inc-len", request, advisor, incompleteOnLength));

    AiChatResult completeOnLength =
        new AiChatResult(
            completeWithText + "\nAdditional truncated", 10, 40, 50L, FinishReason.LENGTH, false);
    assertEquals(
        AiToolChatExecutor.ResponseStatus.COMPLETE,
        AiAdvisorEngine.assessResult(request, advisor, completeOnLength, 0, 2).getStatus());
    AiAdvisorResponse okTruncated =
        AiAdvisorEngine.finalizeResponse("req-ok-len", request, advisor, completeOnLength);
    assertEquals(1, okTruncated.getProposals().size());
    assertEquals("LENGTH", okTruncated.getFinishReason());
    assertTrue(okTruncated.getMarkdownAdvice().contains("truncated"));
  }
}
