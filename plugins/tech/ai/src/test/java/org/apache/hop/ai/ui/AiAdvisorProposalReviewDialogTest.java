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

package org.apache.hop.ai.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.ai.advisor.AiProposalBatchValidation;
import org.apache.hop.ai.advisor.AiProposalValidation;
import org.apache.hop.ai.advisors.pipeline.PipelineAiProposalValidator;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.pipeline.PipelineMeta;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AiAdvisorProposalReviewDialogTest {

  @BeforeAll
  static void initHop() throws Exception {
    HopEnvironment.init();
  }

  @Test
  void distinguishesWarningsBlockedItemsAndBatchStructuralErrors() {
    AiProposal okProposal = proposal("ADD_TRANSFORM", "Add TableInput", "LOW");
    AiProposal warnProposal = proposal("ADD_TRANSFORM", "Add Constant", "LOW");
    AiProposal blockedProposal = proposal("ADD_PIPELINE_HOP", "Hop to Unique", "MEDIUM");

    AiProposalValidation okVal = new AiProposalValidation("1", false, null, null);
    AiProposalValidation warnVal =
        new AiProposalValidation("2", false, null, "Transform 'Constant' has no pipeline hops");
    AiProposalValidation blockedVal =
        new AiProposalValidation("3", true, "To transform not found: Unique", null);

    assertEquals(
        "[LOW] Add TableInput", AiAdvisorProposalReviewDialog.proposalLabel(okProposal, okVal));
    assertTrue(
        AiAdvisorProposalReviewDialog.proposalLabel(warnProposal, warnVal)
            .startsWith("[LOW] [WARNING] "));
    assertTrue(
        AiAdvisorProposalReviewDialog.proposalLabel(blockedProposal, blockedVal)
            .contains("[BLOCKED] Hop to Unique — To transform not found: Unique"));

    AiProposalBatchValidation blockedBatch =
        new AiProposalBatchValidation(
            List.of(okVal, blockedVal),
            List.of("Dangling hop (Sort -> Unique): To transform not found: Unique"),
            List.of("Proposed transforms have no pipeline hops connecting them."));
    assertTrue(AiAdvisorProposalReviewDialog.isBatchApplyBlocked(blockedBatch));
    String formatted = AiAdvisorProposalReviewDialog.formatBatchDiagnostics(blockedBatch);
    assertTrue(formatted.contains("Batch structural errors (Apply disabled):"));
    assertTrue(formatted.contains("To transform not found: Unique"));
    assertTrue(formatted.contains("Warnings:"));

    AiProposalBatchValidation warningOnlyBatch =
        new AiProposalBatchValidation(
            List.of(okVal, warnVal),
            List.of(),
            List.of("Proposed transforms have no pipeline hops connecting them."));
    assertFalse(AiAdvisorProposalReviewDialog.isBatchApplyBlocked(warningOnlyBatch));
    String warnFormatted = AiAdvisorProposalReviewDialog.formatBatchDiagnostics(warningOnlyBatch);
    assertFalse(warnFormatted.contains("Batch structural errors"));
    assertTrue(warnFormatted.contains("Warnings:"));
  }

  @Test
  void formatsParserErrorsForVisibleTranscriptDiagnostics() {
    String summary =
        AiAdvisorTranscriptPanel.formatParseErrorSummary(
            List.of(
                "Proposal element #3 (description='Unique') rejected: 'parameters' must be a JSON object"));
    assertTrue(summary.contains("1 proposal element(s) could not be parsed"));
    assertTrue(summary.contains("Proposal element #3"));
    assertTrue(summary.contains("Unique"));
  }

  @Test
  void blocksPartialUserSelectionWhenDependentTransformIsUnchecked() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    AiProposal addA = new AiProposal();
    addA.setType("ADD_TRANSFORM");
    addA.setDescription("Add A");
    addA.setParameters(
        Map.of(
            "transformPluginId", "Dummy", "name", "StepA", "locationX", "100", "locationY", "100"));
    AiProposal addB = new AiProposal();
    addB.setType("ADD_TRANSFORM");
    addB.setDescription("Add B");
    addB.setParameters(
        Map.of(
            "transformPluginId", "Dummy", "name", "StepB", "locationX", "300", "locationY", "100"));
    AiProposal hop = new AiProposal();
    hop.setType("ADD_PIPELINE_HOP");
    hop.setDescription("A -> B");
    hop.setParameters(Map.of("fromTransform", "StepA", "toTransform", "StepB"));

    List<AiProposal> all = List.of(addA, addB, hop);
    AiProposalBatchValidation initialBatch =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, all);
    assertFalse(AiAdvisorProposalReviewDialog.isBatchApplyBlocked(initialBatch));

    Function<List<AiProposal>, AiProposalBatchValidation> subsetValidator =
        selected -> PipelineAiProposalValidator.validateBatch(pipelineMeta, selected);

    // User unchecks StepA while leaving StepB and hop(StepA -> StepB) checked.
    List<AiProposal> brokenSubset = List.of(addB, hop);
    AiProposalBatchValidation subsetValidation =
        AiAdvisorProposalReviewDialog.evaluateSelectionValidation(
            initialBatch, brokenSubset, subsetValidator);
    assertTrue(subsetValidation.isApplyBlocked());
    assertFalse(
        AiAdvisorProposalReviewDialog.canApplySelection(
            initialBatch, brokenSubset, subsetValidation));
    String diagnostics = AiAdvisorProposalReviewDialog.formatBatchDiagnostics(subsetValidation);
    assertTrue(diagnostics.contains("StepA"), diagnostics);

    // Selecting only StepA with no dependent broken hop remains allowed.
    List<AiProposal> validSubset = List.of(addA);
    AiProposalBatchValidation validSubVal =
        AiAdvisorProposalReviewDialog.evaluateSelectionValidation(
            initialBatch, validSubset, subsetValidator);
    assertFalse(validSubVal.isApplyBlocked());
    assertTrue(
        AiAdvisorProposalReviewDialog.canApplySelection(initialBatch, validSubset, validSubVal));
  }

  private static AiProposal proposal(String type, String description, String risk) {
    AiProposal p = new AiProposal();
    p.setType(type);
    p.setDescription(description);
    p.setRiskLevel(risk);
    return p;
  }
}
