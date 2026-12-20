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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.apache.hop.ai.advisor.AiAdvisorResponse;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.ai.advisor.AiProposalParser;
import org.apache.hop.ai.advisor.AiProposalValidation;
import org.apache.hop.ai.engine.AiProposalXmlSupportTest;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.gui.Point;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.pipeline.transform.TransformMeta;
import org.apache.hop.pipeline.transforms.constant.ConstantMeta;
import org.apache.hop.pipeline.transforms.dummy.DummyMeta;
import org.apache.hop.pipeline.transforms.rowgenerator.RowGeneratorMeta;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PipelineAiProposalApplierTest {

  @BeforeAll
  static void initHop() throws Exception {
    HopEnvironment.init();
  }

  @Test
  void appliesAddTransformRenameAndHop() throws Exception {
    PipelineMeta pipelineMeta = new PipelineMeta();
    TransformMeta input = new TransformMeta("TableInput", "Input", null);
    input.setLocation(100, 100);
    pipelineMeta.addTransform(input);

    AiProposal add =
        proposal(
            "ADD_TRANSFORM",
            Map.of(
                "transformPluginId", "Dummy",
                "name", "Check",
                "locationX", "250",
                "locationY", "100"));
    AiProposal hop =
        proposal("ADD_PIPELINE_HOP", Map.of("fromTransform", "Input", "toTransform", "Validated"));
    AiProposal rename =
        proposal("RENAME_TRANSFORM", Map.of("transformName", "Check", "newName", "Validated"));

    PipelineAiProposalApplier.apply(pipelineMeta, List.of(add, hop, rename));

    TransformMeta renamed = pipelineMeta.findTransform("Validated");
    assertNotNull(renamed);
    assertEquals("Dummy", renamed.getTransformPluginId());
    assertEquals(1, pipelineMeta.nrPipelineHops());
    assertEquals("Validated", pipelineMeta.getPipelineHop(0).getToTransform().getName());
  }

  @Test
  void addHopWithoutEndpointThrows() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    TransformMeta input = new TransformMeta("TableInput", "Input", null);
    pipelineMeta.addTransform(input);
    AiProposal hop =
        proposal("ADD_PIPELINE_HOP", Map.of("fromTransform", "Input", "toTransform", "Missing"));
    assertThrows(
        Exception.class, () -> PipelineAiProposalApplier.apply(pipelineMeta, List.of(hop)));
  }

  @Test
  void replaceKeepsNameAndLocationAndSkipsClipboard() throws Exception {
    PipelineMeta pipelineMeta = new PipelineMeta();
    DummyMeta dummy = new DummyMeta();
    dummy.setDefault();
    TransformMeta existing = new TransformMeta("Dummy", "Check", dummy);
    existing.setLocation(new Point(50, 60));
    pipelineMeta.addTransform(existing);

    String xml = AiProposalXmlSupportTest.dummyTransformXml("Other");
    AiProposal replace =
        proposal("REPLACE_TRANSFORM", Map.of("transformName", "Check", "xml", xml));
    AiProposal clipboard = proposal("CLIPBOARD_TRANSFORMS", Map.of("xml", xml));

    PipelineAiProposalApplier.apply(pipelineMeta, List.of(clipboard, replace));

    assertEquals(1, pipelineMeta.getTransforms().size());
    TransformMeta updated = pipelineMeta.findTransform("Check");
    assertNotNull(updated);
    assertEquals(50, updated.getLocation().x);
    assertEquals(60, updated.getLocation().y);
    assertEquals("Dummy", updated.getTransformPluginId());
  }

  @Test
  void parsesValidatesAndAppliesRowGeneratorAndConstantIncludingConfigureTransform()
      throws Exception {
    String llmResponse =
        """
        Adding RowGenerator and Constant transforms.

        ```hop_proposals
        {
          "proposals": [
            {
              "type": "ADD_TRANSFORM",
              "description": "Add RowGenerator",
              "parameters": {
                "transformPluginId": "RowGenerator",
                "name": "GenRows",
                "locationX": 100,
                "locationY": 100,
                "limit": 3,
                "never_ending": "N",
                "fields": [
                  {"name": "id", "type": "Integer", "value": "1", "length": 9, "precision": 0},
                  {"name": "phone", "type": "String", "value": "+1-555-0100", "length": 20, "precision": -1}
                ]
              }
            },
            {
              "type": "ADD_TRANSFORM",
              "description": "Add Constant",
              "parameters": {
                "transformPluginId": "Constant",
                "name": "AddConstants",
                "locationX": 300,
                "locationY": 100,
                "fields": [
                  {"name": "loaded_at", "type": "Timestamp", "value": "2026-12-10 00:00:00.000", "format": "yyyy-MM-dd HH:mm:ss.SSS"}
                ]
              }
            }
          ]
        }
        ```
        """;

    AiAdvisorResponse parsed = AiProposalParser.parse(llmResponse);
    assertEquals(2, parsed.getProposals().size());

    PipelineMeta pipelineMeta = new PipelineMeta();
    List<AiProposalValidation> validations =
        PipelineAiProposalValidator.validate(pipelineMeta, parsed.getProposals());
    assertTrue(validations.stream().noneMatch(AiProposalValidation::isBlocked));

    PipelineAiProposalApplier.apply(pipelineMeta, parsed.getProposals());

    RowGeneratorMeta rowGen =
        (RowGeneratorMeta) pipelineMeta.findTransform("GenRows").getTransform();
    assertEquals("3", rowGen.getRowLimit());
    assertFalse(rowGen.isNeverEnding());
    assertEquals(2, rowGen.getFields().size());
    assertEquals("id", rowGen.getFields().get(0).getName());
    assertEquals("1", rowGen.getFields().get(0).getValue());
    assertEquals(9, rowGen.getFields().get(0).getLength());
    assertEquals(0, rowGen.getFields().get(0).getPrecision());
    assertEquals("phone", rowGen.getFields().get(1).getName());

    ConstantMeta constantMeta =
        (ConstantMeta) pipelineMeta.findTransform("AddConstants").getTransform();
    assertEquals(1, constantMeta.getFields().size());
    assertEquals("loaded_at", constantMeta.getFields().get(0).getFieldName());
    assertEquals("Timestamp", constantMeta.getFields().get(0).getFieldType());
    assertEquals("2026-12-10 00:00:00.000", constantMeta.getFields().get(0).getValue());
    assertEquals("yyyy-MM-dd HH:mm:ss.SSS", constantMeta.getFields().get(0).getFieldFormat());

    AiProposal configureArrayOnly =
        proposal(
            "CONFIGURE_TRANSFORM",
            Map.of(
                "transformName",
                "AddConstants",
                "config",
                "{\"fields\":[{\"name\":\"loaded_at\",\"type\":\"Timestamp\","
                    + "\"value\":\"2026-12-11 12:00:00.000\",\"format\":\"yyyy-MM-dd HH:mm:ss\"}]}"));
    List<AiProposalValidation> cfgValidation =
        PipelineAiProposalValidator.validate(pipelineMeta, List.of(configureArrayOnly));
    assertFalse(cfgValidation.get(0).isBlocked(), cfgValidation.get(0).getReason());

    PipelineAiProposalApplier.apply(pipelineMeta, List.of(configureArrayOnly));
    assertEquals("2026-12-11 12:00:00.000", constantMeta.getFields().get(0).getValue());
    assertEquals("yyyy-MM-dd HH:mm:ss", constantMeta.getFields().get(0).getFieldFormat());
  }

  @Test
  void appliesValidBatchWhenHopAppearsBeforeAddTransform() throws Exception {
    PipelineMeta pipelineMeta = new PipelineMeta();
    AiProposal hopFirst =
        proposal(
            "ADD_PIPELINE_HOP", Map.of("fromTransform", "ReadRows", "toTransform", "WriteOut"));
    AiProposal addRead =
        proposal(
            "ADD_TRANSFORM",
            Map.of(
                "transformPluginId", "RowGenerator",
                "name", "ReadRows",
                "locationX", "100",
                "locationY", "100"));
    AiProposal addWrite =
        proposal(
            "ADD_TRANSFORM",
            Map.of(
                "transformPluginId", "Dummy",
                "name", "WriteOut",
                "locationX", "300",
                "locationY", "100"));

    PipelineAiProposalApplier.apply(pipelineMeta, List.of(hopFirst, addRead, addWrite));

    assertEquals(2, pipelineMeta.nrTransforms());
    assertEquals(1, pipelineMeta.nrPipelineHops());
    assertNotNull(pipelineMeta.findTransform("ReadRows"));
    assertNotNull(pipelineMeta.findTransform("WriteOut"));
  }

  @Test
  void preventsPartialApplicationOfStructurallyInvalidBatch() {
    PipelineMeta pipelineMeta = new PipelineMeta();
    TransformMeta existing = new TransformMeta("Dummy", "ExistingInput", new DummyMeta());
    pipelineMeta.addTransform(existing);

    List<AiProposal> missingSixthTransformBatch =
        List.of(
            addDummy("T1"),
            addDummy("T2"),
            addDummy("T4"),
            addDummy("T5"),
            addDummy("T6"),
            proposal(
                "ADD_PIPELINE_HOP", Map.of("fromTransform", "ExistingInput", "toTransform", "T1")),
            proposal("ADD_PIPELINE_HOP", Map.of("fromTransform", "T1", "toTransform", "T2")),
            proposal(
                "ADD_PIPELINE_HOP",
                Map.of("fromTransform", "T2", "toTransform", "Deduplicate Customers")),
            proposal(
                "ADD_PIPELINE_HOP",
                Map.of("fromTransform", "Deduplicate Customers", "toTransform", "T4")));

    HopException danglingEx =
        assertThrows(
            HopException.class,
            () -> PipelineAiProposalApplier.apply(pipelineMeta, missingSixthTransformBatch));
    assertTrue(danglingEx.getMessage().contains("Deduplicate Customers"));
    assertEquals(1, pipelineMeta.nrTransforms());
    assertEquals(0, pipelineMeta.nrPipelineHops());

    List<AiProposal> duplicateBatch = List.of(addDummy("StepA"), addDummy("stepa"));
    assertThrows(
        HopException.class, () -> PipelineAiProposalApplier.apply(pipelineMeta, duplicateBatch));
    assertEquals(1, pipelineMeta.nrTransforms());

    List<AiProposal> disconnectedHoppedBatch =
        List.of(
            addDummy("NodeA"),
            addDummy("NodeB"),
            addDummy("IsolatedNode"),
            proposal("ADD_PIPELINE_HOP", Map.of("fromTransform", "NodeA", "toTransform", "NodeB")));
    assertThrows(
        HopException.class,
        () -> PipelineAiProposalApplier.apply(pipelineMeta, disconnectedHoppedBatch));
    assertEquals(1, pipelineMeta.nrTransforms());
    assertEquals(0, pipelineMeta.nrPipelineHops());
  }

  @Test
  void validatesAndAppliesSixTransformPipelineAcrossLegacyAndAlternativeFormats() throws Exception {
    String raw =
        """
        Built the full 6-transform pipeline.

        ~~~hop_proposals
        {
          "hop_proposals": {
            "proposals": [
              {"type":"ADD_TRANSFORM","description":"Read","parameters":{"transformPluginId":"RowGenerator","name":"Read","locationX":100,"locationY":100}},
              {"type":"ADD_TRANSFORM","description":"Sort","parameters":{"transformPluginId":"Dummy","name":"Sort","locationX":250,"locationY":100}},
              {"type":"ADD_TRANSFORM","description":"Unique","parameters":{"transformPluginId":"Dummy","name":"Unique","locationX":400,"locationY":100}},
              {"type":"ADD_TRANSFORM","description":"Phone","parameters":{"transformPluginId":"Dummy","name":"Phone","locationX":550,"locationY":100}},
              {"type":"ADD_TRANSFORM","description":"Stamp","parameters":{"transformPluginId":"Constant","name":"Stamp","locationX":700,"locationY":100}},
              {"type":"ADD_TRANSFORM","description":"Write","parameters":{"transformPluginId":"Dummy","name":"Write","locationX":850,"locationY":100}},
              {"type":"ADD_PIPELINE_HOP","description":"Read -> Sort","parameters":{"fromTransform":"Read","toTransform":"Sort"}},
              {"type":"ADD_PIPELINE_HOP","description":"Sort -> Unique","parameters":{"fromTransform":"Sort","toTransform":"Unique"}},
              {"type":"ADD_PIPELINE_HOP","description":"Unique -> Phone","parameters":{"fromTransform":"Unique","toTransform":"Phone"}},
              {"type":"ADD_PIPELINE_HOP","description":"Phone -> Stamp","parameters":{"fromTransform":"Phone","toTransform":"Stamp"}},
              {"type":"ADD_PIPELINE_HOP","description":"Stamp -> Write","parameters":{"fromTransform":"Stamp","toTransform":"Write"}}
            ]
          }
        }
        ~~~
        """;

    AiAdvisorResponse parsed = AiProposalParser.parse(raw);
    assertTrue(parsed.isProposalBlockPresent());
    assertTrue(parsed.getProposalParseErrors().isEmpty());
    assertEquals(11, parsed.getProposals().size());

    PipelineMeta pipelineMeta = new PipelineMeta();
    PipelineAiProposalApplier.apply(pipelineMeta, parsed.getProposals());
    assertEquals(6, pipelineMeta.nrTransforms());
    assertEquals(5, pipelineMeta.nrPipelineHops());
  }

  @Test
  void appliesCriticalRenameAndHopScenariosAtomicallyAndRejectsOldNamesWithoutMutation()
      throws Exception {
    // Scenario A: hop referencing a transform added AND renamed later in the same batch.
    PipelineMeta scenarioAMeta = new PipelineMeta();
    TransformMeta input = new TransformMeta("Dummy", "Input", new DummyMeta());
    input.setLocation(50, 100);
    scenarioAMeta.addTransform(input);

    List<AiProposal> scenarioABatch =
        List.of(
            proposal(
                "ADD_PIPELINE_HOP", Map.of("fromTransform", "Input", "toTransform", "NewName")),
            proposal("CONFIGURE_TRANSFORM", Map.of("transformName", "NewName", "limit", "9")),
            proposal(
                "SET_TRANSFORM_LOCATION",
                Map.of("transformName", "NewName", "locationX", "320", "locationY", "180")),
            proposal(
                "ADD_TRANSFORM",
                Map.of(
                    "transformPluginId", "RowGenerator",
                    "name", "Temp",
                    "locationX", "100",
                    "locationY", "100")),
            proposal("RENAME_TRANSFORM", Map.of("transformName", "Temp", "newName", "NewName")));

    PipelineAiProposalApplier.apply(scenarioAMeta, scenarioABatch);
    TransformMeta addedRenamed = scenarioAMeta.findTransform("NewName");
    assertNotNull(addedRenamed);
    assertEquals(320, addedRenamed.getLocation().x);
    assertEquals(180, addedRenamed.getLocation().y);
    assertEquals("9", ((RowGeneratorMeta) addedRenamed.getTransform()).getRowLimit());
    assertEquals(1, scenarioAMeta.nrPipelineHops());

    // Scenario B: [RENAME_TRANSFORM("Existing" -> "NewName"), ADD_PIPELINE_HOP("Existing" ->
    // "Other")]
    // Must fail without partially renaming "Existing".
    PipelineMeta scenarioBMeta = new PipelineMeta();
    TransformMeta existing = new TransformMeta("Dummy", "Existing", new DummyMeta());
    existing.setLocation(100, 100);
    TransformMeta other = new TransformMeta("Dummy", "Other", new DummyMeta());
    other.setLocation(300, 100);
    scenarioBMeta.addTransform(existing);
    scenarioBMeta.addTransform(other);
    scenarioBMeta.clearChanged();

    List<AiProposal> scenarioBBatch =
        List.of(
            proposal("RENAME_TRANSFORM", Map.of("transformName", "Existing", "newName", "NewName")),
            proposal(
                "ADD_PIPELINE_HOP", Map.of("fromTransform", "Existing", "toTransform", "Other")));

    assertThrows(
        HopException.class, () -> PipelineAiProposalApplier.apply(scenarioBMeta, scenarioBBatch));
    assertNotNull(scenarioBMeta.findTransform("Existing"));
    assertEquals("Existing", existing.getName());
    assertEquals(100, existing.getLocation().x);
    assertEquals(0, scenarioBMeta.nrPipelineHops());
    assertFalse(scenarioBMeta.hasChanged());
  }

  @Test
  void appliesIndependentBranchesNameReuseAndHopDeletionReAddition() throws Exception {
    PipelineMeta pipelineMeta = new PipelineMeta();
    TransformMeta stage = new TransformMeta("Dummy", "Stage", new DummyMeta());
    TransformMeta sink = new TransformMeta("Dummy", "Sink", new DummyMeta());
    pipelineMeta.addTransform(stage);
    pipelineMeta.addTransform(sink);
    pipelineMeta.addPipelineHop(new org.apache.hop.pipeline.PipelineHopMeta(stage, sink));

    List<AiProposal> combinedValidBatch =
        List.of(
            // Rename Stage -> Archive, reuse freed name Stage with RowGenerator, rewire hop.
            addDummy("Stage"),
            proposal("RENAME_TRANSFORM", Map.of("transformName", "Stage", "newName", "Archive")),
            proposal(
                "DELETE_PIPELINE_HOP", Map.of("fromTransform", "Archive", "toTransform", "Sink")),
            proposal("ADD_PIPELINE_HOP", Map.of("fromTransform", "Archive", "toTransform", "Sink")),
            proposal(
                "ADD_PIPELINE_HOP", Map.of("fromTransform", "Archive", "toTransform", "Stage")),
            // Two independent valid branches in same batch.
            addDummy("Branch1A"),
            addDummy("Branch1B"),
            proposal(
                "ADD_PIPELINE_HOP", Map.of("fromTransform", "Branch1A", "toTransform", "Branch1B")),
            addDummy("Branch2A"),
            addDummy("Branch2B"),
            proposal(
                "ADD_PIPELINE_HOP",
                Map.of("fromTransform", "Branch2A", "toTransform", "Branch2B")));

    PipelineAiProposalApplier.apply(pipelineMeta, combinedValidBatch);

    assertNotNull(pipelineMeta.findTransform("Archive"));
    assertNotNull(pipelineMeta.findTransform("Stage"));
    assertNotNull(pipelineMeta.findTransform("Branch1A"));
    assertNotNull(pipelineMeta.findTransform("Branch2B"));
    assertEquals(7, pipelineMeta.nrTransforms());
    assertEquals(4, pipelineMeta.nrPipelineHops());
  }

  @Test
  void rollsBackAllMutationsIfExecutionFailsMidCommit() throws Exception {
    PipelineMeta pipelineMeta = new PipelineMeta();
    DummyMeta dummy = new DummyMeta();
    dummy.setDefault();
    TransformMeta existing = new TransformMeta("Dummy", "Existing", dummy);
    existing.setTransformPluginId("Dummy");
    existing.setLocation(new Point(75, 125));
    TransformMeta neighbor = new TransformMeta("Dummy", "Neighbor", null);
    neighbor.setLocation(new Point(250, 125));
    pipelineMeta.addTransform(existing);
    pipelineMeta.addTransform(neighbor);
    pipelineMeta.addPipelineHop(new org.apache.hop.pipeline.PipelineHopMeta(existing, neighbor));
    pipelineMeta.clearChanged();

    // Valid transform/rename/location proposals paired with CONFIGURE_TRANSFORM on "Neighbor"
    // (renamed to "Moved"), which has null runtime ITransformMeta so it passes syntax validation
    // but fails mid-commit inside configureTransform after earlier mutations have run.
    List<AiProposal> failingAtCommitBatch =
        List.of(
            addDummy("AddedStep"),
            proposal("RENAME_TRANSFORM", Map.of("transformName", "Neighbor", "newName", "Moved")),
            proposal(
                "SET_TRANSFORM_LOCATION",
                Map.of("transformName", "Existing", "locationX", "400", "locationY", "400")),
            proposal(
                "ADD_PIPELINE_HOP", Map.of("fromTransform", "Moved", "toTransform", "AddedStep")),
            proposal("CONFIGURE_TRANSFORM", Map.of("transformName", "Moved", "limit", "5")));

    HopException commitEx =
        assertThrows(
            HopException.class,
            () -> PipelineAiProposalApplier.apply(pipelineMeta, failingAtCommitBatch));
    assertTrue(commitEx.getMessage().contains("Transform has no metadata"));

    assertEquals(2, pipelineMeta.nrTransforms());
    assertEquals(1, pipelineMeta.nrPipelineHops());
    assertNotNull(pipelineMeta.findTransform("Existing"));
    assertNotNull(pipelineMeta.findTransform("Neighbor"));
    assertEquals(75, existing.getLocation().x);
    assertEquals(125, existing.getLocation().y);
    assertFalse(pipelineMeta.hasChanged());
  }

  private static AiProposal addDummy(String name) {
    return proposal(
        "ADD_TRANSFORM",
        Map.of("transformPluginId", "Dummy", "name", name, "locationX", "100", "locationY", "100"));
  }

  private static AiProposal proposal(String type, Map<String, String> parameters) {
    AiProposal proposal = new AiProposal();
    proposal.setType(type);
    proposal.setDescription(type);
    proposal.setParameters(parameters);
    return proposal;
  }
}
