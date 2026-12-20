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

package org.apache.hop.ai.advisors.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.ai.advisor.AiProposalBatchValidation;
import org.apache.hop.ai.advisor.AiProposalValidation;
import org.apache.hop.ai.engine.AiProposalXmlSupportTest;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.gui.Point;
import org.apache.hop.pipeline.PipelineHopMeta;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.pipeline.transform.TransformMeta;
import org.apache.hop.pipeline.transforms.constant.ConstantMeta;
import org.apache.hop.pipeline.transforms.dummy.DummyMeta;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PipelineAiProposalValidatorTest {

  @BeforeAll
  static void initHop() throws Exception {
    HopEnvironment.init();
  }

  @Test
  void validatesAddTransformAndHop() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    TransformMeta input = new TransformMeta("TableInput", "Input", null);
    TransformMeta output = new TransformMeta("TableOutput", "Output", null);
    input.setLocation(100, 100);
    output.setLocation(300, 100);
    pipelineMeta.addTransform(input);
    pipelineMeta.addTransform(output);
    pipelineMeta.addPipelineHop(new PipelineHopMeta(input, output));

    AiProposal addTransform =
        proposal(
            "ADD_TRANSFORM",
            Map.of(
                "transformPluginId", "Dummy",
                "name", "Check",
                "locationX", "200",
                "locationY", "100"));
    AiProposal addHop =
        proposal("ADD_PIPELINE_HOP", Map.of("fromTransform", "Input", "toTransform", "Check"));
    AiProposal duplicateName =
        proposal(
            "ADD_TRANSFORM",
            Map.of(
                "transformPluginId", "Dummy",
                "name", "Input",
                "locationX", "50",
                "locationY", "50"));

    List<AiProposalValidation> results =
        PipelineAiProposalValidator.validate(
            pipelineMeta, List.of(addTransform, addHop, duplicateName));

    assertFalse(results.get(0).isBlocked());
    assertFalse(results.get(1).isBlocked());
    assertTrue(results.get(2).isBlocked());
  }

  @Test
  void configureTransformRequiresExistingNameAndFields() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    TransformMeta input = new TransformMeta("TableInput", "Read current customers", null);
    pipelineMeta.addTransform(input);

    AiProposal configure =
        proposal(
            "CONFIGURE_TRANSFORM",
            Map.of(
                "transformName",
                "Read current customers",
                "sql",
                "SELECT customer_id FROM d_customer",
                "connection",
                "test_edw"));
    AiProposal missing =
        proposal("CONFIGURE_TRANSFORM", Map.of("transformName", "Read current customers"));
    AiProposal unknown =
        proposal("CONFIGURE_TRANSFORM", Map.of("transformName", "Missing", "sql", "SELECT 1"));

    java.util.List<AiProposalValidation> results =
        PipelineAiProposalValidator.validate(pipelineMeta, List.of(configure, missing, unknown));
    assertFalse(results.get(0).isBlocked());
    assertTrue(results.get(1).isBlocked());
    assertTrue(results.get(2).isBlocked());
  }

  @Test
  void validatesClipboardAndReplaceTransform() throws Exception {
    PipelineMeta pipelineMeta = new PipelineMeta();
    DummyMeta dummy = new DummyMeta();
    dummy.setDefault();
    TransformMeta existing = new TransformMeta("Dummy", "Check", dummy);
    existing.setTransformPluginId("Dummy");
    existing.setLocation(new Point(50, 60));
    pipelineMeta.addTransform(existing);
    String xml = AiProposalXmlSupportTest.dummyTransformXml("Other");

    AiProposal clipboard = proposal("CLIPBOARD_TRANSFORMS", Map.of("xml", xml));
    AiProposal replace =
        proposal("REPLACE_TRANSFORM", Map.of("transformName", "Check", "xml", xml));
    AiProposal missing =
        proposal("REPLACE_TRANSFORM", Map.of("transformName", "Missing", "xml", xml));
    AiProposal mismatch =
        proposal(
            "REPLACE_TRANSFORM",
            Map.of(
                "transformName",
                "Check",
                "xml",
                "<transform><name>Check</name><type>Injector</type></transform>"));

    List<AiProposalValidation> results =
        PipelineAiProposalValidator.validate(
            pipelineMeta, List.of(clipboard, replace, missing, mismatch));
    assertFalse(results.get(0).isBlocked(), results.get(0).getReason());
    assertFalse(results.get(1).isBlocked(), results.get(1).getReason());
    assertTrue(results.get(2).isBlocked(), results.get(2).getReason());
    assertTrue(results.get(3).isBlocked(), results.get(3).getReason());
    assertTrue(results.get(3).getReason().contains("does not match"), results.get(3).getReason());
  }

  @Test
  void validatesNestedArrayConfigAndBlocksInvalidNestedValuesWithoutMutatingTransform() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    ConstantMeta constantMeta = new ConstantMeta();
    TransformMeta existing = new TransformMeta("Constant", "AddConstants", constantMeta);
    pipelineMeta.addTransform(existing);

    AiProposal arrayOnlyConfigure =
        proposal(
            "CONFIGURE_TRANSFORM",
            Map.of(
                "transformName",
                "AddConstants",
                "config",
                "{\"fields\":[{\"name\":\"loaded_at\",\"type\":\"Timestamp\",\"value\":\"now\"}]}"));
    AiProposal invalidNestedLength =
        proposal(
            "CONFIGURE_TRANSFORM",
            Map.of(
                "transformName",
                "AddConstants",
                "config",
                "{\"fields\":[{\"name\":\"loaded_at\",\"length\":\"bad_int\"}]}"));
    AiProposal emptyConfig =
        proposal("CONFIGURE_TRANSFORM", Map.of("transformName", "AddConstants", "config", " {} "));
    AiProposal malformedConfig =
        proposal(
            "CONFIGURE_TRANSFORM", Map.of("transformName", "AddConstants", "config", "{bad-json"));

    List<AiProposalValidation> results =
        PipelineAiProposalValidator.validate(
            pipelineMeta,
            List.of(arrayOnlyConfigure, invalidNestedLength, emptyConfig, malformedConfig));

    assertFalse(results.get(0).isBlocked(), results.get(0).getReason());
    assertTrue(results.get(1).isBlocked());
    assertTrue(results.get(1).getReason().contains("fields[0].length"));
    assertTrue(results.get(1).getReason().contains("int"));
    assertTrue(results.get(2).isBlocked());
    assertTrue(results.get(2).getReason().contains("No configuration parameters"));
    assertTrue(results.get(3).isBlocked());
    assertTrue(results.get(3).getReason().contains("Invalid config JSON"));
    assertTrue(constantMeta.getFields().isEmpty());
  }

  @Test
  void blocksMissingSixthTransformAndDetectsDanglingHops() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    List<AiProposal> proposals =
        List.of(
            addDummy("ReadInput", 100, 100),
            addDummy("SortRows", 250, 100),
            addDummy("StandardizePhone", 550, 100),
            addDummy("AddConstants", 700, 100),
            addDummy("WriteOutput", 850, 100),
            hop("ReadInput", "SortRows"),
            hop("SortRows", "Deduplicate Customers"),
            hop("Deduplicate Customers", "StandardizePhone"),
            hop("StandardizePhone", "AddConstants"),
            hop("AddConstants", "WriteOutput"));

    AiProposalBatchValidation batch =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, proposals);

    assertTrue(batch.isApplyBlocked());
    assertTrue(batch.hasBlockedItems());
    assertFalse(batch.getBatchErrors().isEmpty());
    assertFalse(batch.getItemValidations().get(0).isBlocked());
    assertTrue(batch.getItemValidations().get(6).isBlocked());
    assertTrue(batch.getItemValidations().get(6).getReason().contains("Deduplicate Customers"));
    assertTrue(batch.getItemValidations().get(7).isBlocked());
    assertTrue(batch.getItemValidations().get(7).getReason().contains("Deduplicate Customers"));
    assertTrue(batch.getBatchErrors().stream().anyMatch(e -> e.contains("Deduplicate Customers")));
  }

  @Test
  void resolvesTransformsAndRenamesBeforeHopsRegardlessOfOrder() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    List<AiProposal> proposals =
        List.of(
            hop("StepOne", "StepTwo"),
            hop("StepTwo", "StepThreeFinal"),
            addDummy("StepOne", 100, 100),
            addDummy("StepTwo", 250, 100),
            addDummy("StepThree", 400, 100),
            proposal(
                "RENAME_TRANSFORM",
                Map.of("transformName", "StepThree", "newName", "StepThreeFinal")));

    AiProposalBatchValidation batch =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, proposals);

    assertFalse(batch.isApplyBlocked(), String.valueOf(batch.getBatchErrors()));
    assertFalse(batch.hasBlockedItems());
    assertTrue(batch.getBatchErrors().isEmpty());
    assertTrue(batch.getBatchWarnings().isEmpty());
    for (AiProposalValidation item : batch.getItemValidations()) {
      assertFalse(item.isBlocked(), item.getReason());
      assertNull(item.getWarning(), item.getWarning());
    }
  }

  @Test
  void blocksDuplicateProposedTransformNamesCaseInsensitively() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    List<AiProposal> proposals =
        List.of(
            addDummy("SortRows", 100, 100),
            addDummy("sortrows", 250, 100),
            addDummy("Target", 400, 100),
            proposal("RENAME_TRANSFORM", Map.of("transformName", "Target", "newName", "SortRows")));

    AiProposalBatchValidation batch =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, proposals);

    assertTrue(batch.isApplyBlocked());
    assertTrue(batch.getItemValidations().get(1).isBlocked());
    assertTrue(
        batch
            .getItemValidations()
            .get(1)
            .getReason()
            .contains("Duplicate proposed transform name"));
    assertTrue(batch.getItemValidations().get(3).isBlocked());
    assertTrue(
        batch.getBatchErrors().stream().anyMatch(e -> e.contains("Duplicate transform name")));
  }

  @Test
  void validatesCompleteSixTransformProposalWithZeroErrorsOrWarnings() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    List<AiProposal> proposals =
        List.of(
            addTransform("RowGenerator", "TableInputStep", 100, 100),
            addDummy("SortRowsStep", 250, 100),
            addDummy("UniqueStep", 400, 100),
            addDummy("PhoneStep", 550, 100),
            addTransform("Constant", "ConstantStep", 700, 100),
            addDummy("TableOutputStep", 850, 100),
            hop("TableInputStep", "SortRowsStep"),
            hop("SortRowsStep", "UniqueStep"),
            hop("UniqueStep", "PhoneStep"),
            hop("PhoneStep", "ConstantStep"),
            hop("ConstantStep", "TableOutputStep"));

    AiProposalBatchValidation batch =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, proposals);

    assertFalse(batch.isApplyBlocked());
    assertTrue(batch.getBatchErrors().isEmpty());
    assertTrue(batch.getBatchWarnings().isEmpty());
    assertEquals(11, batch.getItemValidations().size());
    for (AiProposalValidation item : batch.getItemValidations()) {
      assertFalse(item.isBlocked());
      assertNull(item.getWarning());
    }
  }

  @Test
  void detectsDisconnectedProposedTransformsAndSplitComponents() {
    PipelineMeta pipelineMeta = new PipelineMeta();

    // Isolated proposed transform in a batch that already defines hops -> error + item warning.
    List<AiProposal> isolatedInHoppedBatch =
        List.of(
            addDummy("ReadInput", 100, 100),
            addDummy("SortRows", 250, 100),
            addDummy("OrphanTransform", 400, 250),
            hop("ReadInput", "SortRows"));
    AiProposalBatchValidation isolatedResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, isolatedInHoppedBatch);
    assertTrue(isolatedResult.isApplyBlocked());
    assertTrue(
        isolatedResult.getBatchErrors().stream().anyMatch(e -> e.contains("OrphanTransform")));
    assertTrue(isolatedResult.getItemValidations().get(2).getWarning().contains("disconnected"));

    // Two independent wired branches in one batch -> allowed with non-blocking warning.
    List<AiProposal> splitComponents =
        List.of(
            addDummy("A", 100, 100),
            addDummy("B", 250, 100),
            addDummy("C", 100, 300),
            addDummy("D", 250, 300),
            hop("A", "B"),
            hop("C", "D"));
    AiProposalBatchValidation splitResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, splitComponents);
    assertFalse(splitResult.isApplyBlocked(), String.valueOf(splitResult.getBatchErrors()));
    assertTrue(splitResult.getBatchErrors().isEmpty());
    assertTrue(
        splitResult.getBatchWarnings().stream()
            .anyMatch(w -> w.contains("2 independent pipeline branches")));

    // Hop-less batch remains a non-blocking warning so standalone additions remain permitted.
    List<AiProposal> hoplessBatch =
        List.of(addDummy("GenRows", 100, 100), addDummy("AddConstants", 300, 100));
    AiProposalBatchValidation hoplessResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, hoplessBatch);
    assertFalse(hoplessResult.isApplyBlocked());
    assertFalse(hoplessResult.getBatchWarnings().isEmpty());
    assertTrue(hoplessResult.getItemValidations().get(0).getWarning().contains("no pipeline hops"));
  }

  @Test
  void accountsForExistingPipelineTopologyWhenCheckingConnectivity() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    TransformMeta input = new TransformMeta("Dummy", "ExistingInput", null);
    TransformMeta middle = new TransformMeta("Dummy", "ExistingMiddle", null);
    TransformMeta output = new TransformMeta("Dummy", "ExistingOutput", null);
    pipelineMeta.addTransform(input);
    pipelineMeta.addTransform(middle);
    pipelineMeta.addTransform(output);
    pipelineMeta.addPipelineHop(new PipelineHopMeta(input, middle));
    pipelineMeta.addPipelineHop(new PipelineHopMeta(middle, output));

    // PreStep and PostStep connect to opposite ends of the existing pipeline, bridged by existing
    // hops into a single connected component.
    List<AiProposal> bridgedBatch =
        List.of(
            addDummy("PreStep", 50, 100),
            addDummy("PostStep", 450, 100),
            hop("PreStep", "ExistingInput"),
            hop("ExistingOutput", "PostStep"));

    AiProposalBatchValidation bridgedResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, bridgedBatch);
    assertFalse(bridgedResult.isApplyBlocked());
    assertTrue(bridgedResult.getBatchErrors().isEmpty());
    assertTrue(bridgedResult.getBatchWarnings().isEmpty());

    // An independent coherent branch alongside existing topology warns rather than blocking.
    List<AiProposal> independentBranch =
        List.of(
            addDummy("BranchStart", 100, 300),
            addDummy("BranchEnd", 300, 300),
            hop("BranchStart", "BranchEnd"));
    AiProposalBatchValidation branchResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, independentBranch);
    assertFalse(branchResult.isApplyBlocked());
    assertFalse(branchResult.getBatchWarnings().isEmpty());

    // Multiple independent valid branches alongside existing pipeline topology also remain allowed.
    List<AiProposal> multipleBranches =
        List.of(
            addDummy("B1Start", 100, 300),
            addDummy("B1End", 300, 300),
            addDummy("B2Start", 100, 450),
            addDummy("B2End", 300, 450),
            hop("B1Start", "B1End"),
            hop("B2Start", "B2End"));
    AiProposalBatchValidation multiBranchResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, multipleBranches);
    assertFalse(
        multiBranchResult.isApplyBlocked(), String.valueOf(multiBranchResult.getBatchErrors()));
    assertTrue(multiBranchResult.getBatchErrors().isEmpty());
    assertFalse(multiBranchResult.getBatchWarnings().isEmpty());
  }

  @Test
  void rejectsHopsReferencingRenamedAwayOrDeletedTransforms() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    TransformMeta existing = new TransformMeta("Dummy", "Existing", null);
    TransformMeta other = new TransformMeta("Dummy", "Other", null);
    pipelineMeta.addTransform(existing);
    pipelineMeta.addTransform(other);

    // Scenario B: hop uses old name "Existing" after RENAME_TRANSFORM("Existing" -> "NewName").
    List<AiProposal> staleOldName =
        List.of(
            proposal("RENAME_TRANSFORM", Map.of("transformName", "Existing", "newName", "NewName")),
            hop("Existing", "Other"));
    AiProposalBatchValidation staleResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, staleOldName);
    assertTrue(staleResult.isApplyBlocked());
    assertTrue(staleResult.getItemValidations().get(1).isBlocked());
    assertTrue(staleResult.getItemValidations().get(1).getReason().contains("NewName"));

    // Hop using old added name when same-batch ADD_TRANSFORM("Temp") is renamed to "FinalName".
    List<AiProposal> staleAddedOldName =
        List.of(
            addDummy("Temp", 100, 100),
            hop("Temp", "Other"),
            proposal("RENAME_TRANSFORM", Map.of("transformName", "Temp", "newName", "FinalName")));
    AiProposalBatchValidation staleAddedResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, staleAddedOldName);
    assertTrue(staleAddedResult.isApplyBlocked());
    assertTrue(staleAddedResult.getItemValidations().get(1).isBlocked());
    assertTrue(staleAddedResult.getItemValidations().get(1).getReason().contains("FinalName"));

    // Hop referencing deleted transform without re-adding it is blocked.
    List<AiProposal> deletedRef =
        List.of(
            proposal("DELETE_TRANSFORM", Map.of("transformName", "Existing")),
            hop("Existing", "Other"));
    AiProposalBatchValidation deletedResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, deletedRef);
    assertTrue(deletedResult.isApplyBlocked());
    assertTrue(deletedResult.getItemValidations().get(1).isBlocked());
    assertTrue(deletedResult.getItemValidations().get(1).getReason().contains("deleted"));
  }

  @Test
  void resolvesAddedAndRenamedTransformsForConfigureLocationAndReplace() throws Exception {
    PipelineMeta pipelineMeta = new PipelineMeta();
    DummyMeta dummy = new DummyMeta();
    dummy.setDefault();
    TransformMeta existing = new TransformMeta("Dummy", "ExistingDummy", dummy);
    existing.setTransformPluginId("Dummy");
    pipelineMeta.addTransform(existing);

    String dummyXml = AiProposalXmlSupportTest.dummyTransformXml("Replaced");
    // Out-of-order: configure, set location, and replace BEFORE add & rename complete!
    List<AiProposal> proposals =
        List.of(
            proposal("CONFIGURE_TRANSFORM", Map.of("transformName", "FinalGen", "limit", "5")),
            proposal(
                "SET_TRANSFORM_LOCATION",
                Map.of("transformName", "FinalGen", "locationX", "220", "locationY", "180")),
            proposal("CONFIGURE_TRANSFORM", Map.of("transformName", "GenRows", "limit", "7")),
            proposal(
                "SET_TRANSFORM_LOCATION",
                Map.of("transformName", "GenRows", "locationX", "40", "locationY", "80")),
            proposal("REPLACE_TRANSFORM", Map.of("transformName", "RenamedDummy", "xml", dummyXml)),
            addTransform("RowGenerator", "TempGen", 100, 100),
            addTransform("RowGenerator", "GenRows", 10, 10),
            proposal("RENAME_TRANSFORM", Map.of("transformName", "TempGen", "newName", "FinalGen")),
            proposal(
                "RENAME_TRANSFORM",
                Map.of("transformName", "ExistingDummy", "newName", "RenamedDummy")),
            hop("GenRows", "FinalGen"),
            hop("FinalGen", "RenamedDummy"));

    AiProposalBatchValidation batch =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, proposals);
    assertFalse(batch.isApplyBlocked(), String.valueOf(batch.getBatchErrors()));
    assertTrue(batch.getBatchErrors().isEmpty());
    for (AiProposalValidation item : batch.getItemValidations()) {
      assertFalse(item.isBlocked(), item.getReason());
    }

    // Referencing renamed-away or deleted transform from CONFIGURE/SET_LOCATION/REPLACE is
    // rejected.
    List<AiProposal> invalidRefs =
        List.of(
            proposal(
                "RENAME_TRANSFORM",
                Map.of("transformName", "ExistingDummy", "newName", "NewDummy")),
            proposal(
                "SET_TRANSFORM_LOCATION",
                Map.of("transformName", "ExistingDummy", "locationX", "10", "locationY", "10")),
            proposal("CONFIGURE_TRANSFORM", Map.of("transformName", "ExistingDummy", "limit", "1")),
            proposal(
                "REPLACE_TRANSFORM", Map.of("transformName", "ExistingDummy", "xml", dummyXml)));
    AiProposalBatchValidation invalidResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, invalidRefs);
    assertTrue(invalidResult.isApplyBlocked());
    assertTrue(invalidResult.getItemValidations().get(1).isBlocked());
    assertTrue(invalidResult.getItemValidations().get(2).isBlocked());
    assertTrue(invalidResult.getItemValidations().get(3).isBlocked());
  }

  @Test
  void supportsValidSameBatchNameReuseAndRejectsCollisions() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    pipelineMeta.addTransform(new TransformMeta("Dummy", "Stage", null));
    pipelineMeta.addTransform(new TransformMeta("Dummy", "Sink", null));

    // Delete + re-add with freed name -> allowed.
    List<AiProposal> deleteThenAdd =
        List.of(
            proposal("DELETE_TRANSFORM", Map.of("transformName", "Stage")),
            addDummy("Stage", 150, 100),
            hop("Stage", "Sink"));
    AiProposalBatchValidation deleteReuseResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, deleteThenAdd);
    assertFalse(
        deleteReuseResult.isApplyBlocked(), String.valueOf(deleteReuseResult.getBatchErrors()));

    // Rename existing Stage -> Archive, then add new Stage -> allowed.
    List<AiProposal> renameThenAdd =
        List.of(
            addDummy("Stage", 100, 100),
            proposal("RENAME_TRANSFORM", Map.of("transformName", "Stage", "newName", "Archive")),
            hop("Archive", "Stage"),
            hop("Stage", "Sink"));
    AiProposalBatchValidation renameReuseResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, renameThenAdd);
    assertFalse(
        renameReuseResult.isApplyBlocked(), String.valueOf(renameReuseResult.getBatchErrors()));

    // Invalid collision: rename to existing untouched name + add freed name.
    List<AiProposal> renameCollision =
        List.of(
            proposal("RENAME_TRANSFORM", Map.of("transformName", "Stage", "newName", "Sink")),
            addDummy("Stage", 100, 100));
    AiProposalBatchValidation collisionResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, renameCollision);
    assertTrue(collisionResult.isApplyBlocked());
    assertTrue(collisionResult.getItemValidations().get(0).isBlocked());
    assertTrue(collisionResult.getItemValidations().get(1).isBlocked());

    // Invalid collision: delete + two adds of the same freed name.
    List<AiProposal> duplicateReuse =
        List.of(
            proposal("DELETE_TRANSFORM", Map.of("transformName", "Stage")),
            addDummy("Stage", 100, 100),
            addDummy("stage", 200, 100));
    AiProposalBatchValidation dupResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, duplicateReuse);
    assertTrue(dupResult.isApplyBlocked());
    assertTrue(dupResult.getItemValidations().get(2).isBlocked());
  }

  @Test
  void resolvesDeletePipelineHopsAcrossBatchOrderAndRenames() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    TransformMeta a = new TransformMeta("Dummy", "A", null);
    TransformMeta b = new TransformMeta("Dummy", "B", null);
    pipelineMeta.addTransform(a);
    pipelineMeta.addTransform(b);
    pipelineMeta.addPipelineHop(new PipelineHopMeta(a, b));

    // 1. ADD then DELETE of the same existing hop -> no spurious "Hop already exists" warning.
    List<AiProposal> addThenDelete =
        List.of(
            hop("A", "B"),
            proposal("DELETE_PIPELINE_HOP", Map.of("fromTransform", "A", "toTransform", "B")));
    AiProposalBatchValidation addDelResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, addThenDelete);
    assertFalse(addDelResult.isApplyBlocked(), String.valueOf(addDelResult.getBatchErrors()));
    assertNull(addDelResult.getItemValidations().get(0).getWarning());

    // 2. DELETE then ADD of the same existing hop -> no spurious warning.
    List<AiProposal> deleteThenAdd =
        List.of(
            proposal("DELETE_PIPELINE_HOP", Map.of("fromTransform", "A", "toTransform", "B")),
            hop("A", "B"));
    AiProposalBatchValidation delAddResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, deleteThenAdd);
    assertFalse(delAddResult.isApplyBlocked(), String.valueOf(delAddResult.getBatchErrors()));
    assertNull(delAddResult.getItemValidations().get(1).getWarning());

    // 3. Hop deletion involving a transform renamed in the same batch (using final name).
    List<AiProposal> deleteWithRename =
        List.of(
            proposal("DELETE_PIPELINE_HOP", Map.of("fromTransform", "A2", "toTransform", "B")),
            proposal("RENAME_TRANSFORM", Map.of("transformName", "A", "newName", "A2")));
    AiProposalBatchValidation delRenameResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, deleteWithRename);
    assertFalse(delRenameResult.isApplyBlocked(), String.valueOf(delRenameResult.getBatchErrors()));

    // 4. Invalid references / stale pre-rename name in DELETE_PIPELINE_HOP -> blocked.
    List<AiProposal> invalidDeleteHop =
        List.of(
            proposal("RENAME_TRANSFORM", Map.of("transformName", "A", "newName", "A2")),
            proposal("DELETE_PIPELINE_HOP", Map.of("fromTransform", "A", "toTransform", "B")),
            proposal(
                "DELETE_PIPELINE_HOP", Map.of("fromTransform", "Missing", "toTransform", "B")));
    AiProposalBatchValidation invalidResult =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, invalidDeleteHop);
    assertTrue(invalidResult.isApplyBlocked());
    assertTrue(invalidResult.getItemValidations().get(1).isBlocked());
    assertTrue(invalidResult.getItemValidations().get(2).isBlocked());
  }

  private static AiProposal addDummy(String name, int x, int y) {
    return addTransform("Dummy", name, x, y);
  }

  private static AiProposal addTransform(String pluginId, String name, int x, int y) {
    return proposal(
        "ADD_TRANSFORM",
        Map.of(
            "transformPluginId",
            pluginId,
            "name",
            name,
            "locationX",
            String.valueOf(x),
            "locationY",
            String.valueOf(y)));
  }

  private static AiProposal hop(String from, String to) {
    return proposal("ADD_PIPELINE_HOP", Map.of("fromTransform", from, "toTransform", to));
  }

  private static AiProposal proposal(String type, Map<String, String> parameters) {
    AiProposal proposal = new AiProposal();
    proposal.setType(type);
    proposal.setDescription(type);
    proposal.setParameters(parameters);
    return proposal;
  }
}
