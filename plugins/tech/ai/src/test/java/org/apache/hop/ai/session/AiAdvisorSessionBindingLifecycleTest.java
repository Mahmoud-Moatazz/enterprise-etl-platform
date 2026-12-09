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

package org.apache.hop.ai.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.hop.ai.advisor.AiAdvisorLocations;
import org.apache.hop.ai.advisor.AiAdvisorOpenRequest;
import org.apache.hop.ai.advisor.AiAdvisorRequest;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.ai.advisor.AiProposalValidation;
import org.apache.hop.ai.advisors.pipeline.PipelineAiAdvisor;
import org.apache.hop.ai.advisors.workflow.WorkflowAiAdvisor;
import org.apache.hop.ai.ui.AiAdvisorContextSupport;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.workflow.WorkflowMeta;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AiAdvisorSessionBindingLifecycleTest {

  @BeforeAll
  static void initHop() throws Exception {
    HopEnvironment.init();
  }

  private static AiAdvisorOpenRequest pipelineRequest(PipelineMeta meta) {
    AiAdvisorOpenRequest request = new AiAdvisorOpenRequest();
    request.setAdvisorPluginId(PipelineAiAdvisor.ID);
    request.setLocation(AiAdvisorLocations.PIPELINE_GRAPH);
    request.setArtifactKind("pipeline");
    request.setArtifact(meta);
    request.setArtifactName(meta.getName());
    request.setTitle(meta.getName());
    return request;
  }

  private static AiAdvisorOpenRequest workflowRequest(WorkflowMeta meta) {
    AiAdvisorOpenRequest request = new AiAdvisorOpenRequest();
    request.setAdvisorPluginId(WorkflowAiAdvisor.ID);
    request.setLocation(AiAdvisorLocations.WORKFLOW_GRAPH);
    request.setArtifactKind("workflow");
    request.setArtifact(meta);
    request.setArtifactName(meta.getName());
    request.setTitle(meta.getName());
    return request;
  }

  @Test
  void twoUnsavedPipelinesWithSameNameKeepSeparateSessions() {
    AiAdvisorSessionStore store = new AiAdvisorSessionStore();

    PipelineMeta first = new PipelineMeta();
    first.setName("New pipeline");
    PipelineMeta second = new PipelineMeta();
    second.setName("New pipeline");

    AiAdvisorSession firstSession = store.open(pipelineRequest(first));
    AiAdvisorTurn firstTurn = new AiAdvisorTurn();
    firstTurn.setUserPrompt("Build CSV reader");
    firstSession.addTurn(firstTurn);

    AiAdvisorSession secondSession = store.open(pipelineRequest(second));
    AiAdvisorTurn secondTurn = new AiAdvisorTurn();
    secondTurn.setUserPrompt("Build table output");
    secondSession.addTurn(secondTurn);

    assertNotEquals(firstSession.getId(), secondSession.getId());
    assertEquals(2, store.getSessions().size());
    assertSame(first, firstSession.getArtifact());
    assertSame(second, secondSession.getArtifact());

    // Re-opening each pipeline reuses its exact bound session without cross-contamination.
    AiAdvisorSession reusedFirst = store.open(pipelineRequest(first));
    assertSame(firstSession, reusedFirst);
    assertEquals(1, reusedFirst.getTurns().size());
    assertEquals("Build CSV reader", reusedFirst.getTurns().get(0).getUserPrompt());

    AiAdvisorSession reusedSecond = store.open(pipelineRequest(second));
    assertSame(secondSession, reusedSecond);
    assertEquals(1, reusedSecond.getTurns().size());
    assertEquals("Build table output", reusedSecond.getTurns().get(0).getUserPrompt());
  }

  @Test
  void savingOrRenamingPipelineUpdatesSessionWithoutOrphaning() {
    AiAdvisorSessionStore store = new AiAdvisorSessionStore();

    PipelineMeta pipelineMeta = new PipelineMeta();
    pipelineMeta.setName("New pipeline");

    AiAdvisorSession session = store.open(pipelineRequest(pipelineMeta));
    AiAdvisorTurn turn = new AiAdvisorTurn();
    turn.setUserPrompt("Normalize email addresses");
    session.addTurn(turn);

    pipelineMeta.setName("customer-clean");
    store.syncArtifactRename(pipelineMeta, "customer-clean");

    assertEquals("customer-clean", session.getArtifactName());
    assertEquals("customer-clean", session.displayTitle());

    AiAdvisorSession reopened = store.open(pipelineRequest(pipelineMeta));
    assertSame(session, reopened);
    assertEquals(1, store.getSessions().size());
    assertEquals(1, reopened.getTurns().size());
  }

  @Test
  void closingPipelineInvalidatesSessionAndPreventsSameNameResurrection() {
    AiAdvisorSessionStore store = new AiAdvisorSessionStore();

    PipelineMeta closedPipeline = new PipelineMeta();
    closedPipeline.setName("orders");

    AiAdvisorSession session = store.open(pipelineRequest(closedPipeline));
    assertTrue(session.hasLiveArtifact());
    assertFalse(session.isArtifactClosed());

    store.invalidateArtifact(closedPipeline);

    assertTrue(session.isArtifactClosed());
    assertFalse(session.hasLiveArtifact());
    assertNull(session.getArtifact());
    assertEquals("orders", session.getClosedArtifactName());

    // Opening a brand-new pipeline that happens to share the name must not reuse the closed
    // session.
    PipelineMeta newSameNamePipeline = new PipelineMeta();
    newSameNamePipeline.setName("orders");
    AiAdvisorSession freshSession = store.open(pipelineRequest(newSameNamePipeline));

    assertNotEquals(session.getId(), freshSession.getId());
    assertEquals(2, store.getSessions().size());
    assertSame(newSameNamePipeline, freshSession.getArtifact());
    assertTrue(session.isArtifactClosed());
    assertTrue(freshSession.hasLiveArtifact());

    // Advisor context building against the invalidated session must fail safely.
    AiAdvisorRequest invalidatedRequest = new AiAdvisorRequest();
    invalidatedRequest.setArtifact(session.getArtifact());
    invalidatedRequest.setScenarioId("pipeline-general");
    invalidatedRequest.setUserPrompt("Add Dummy");
    invalidatedRequest.setVariables(new Variables());
    assertThrows(HopException.class, () -> new PipelineAiAdvisor().buildPrompt(invalidatedRequest));
  }

  @Test
  void unboundAndClosedSessionsRequireArtifactBeforeApplyingProposals(@TempDir Path tempDir)
      throws Exception {
    AiAdvisorSessionStore store = new AiAdvisorSessionStore();

    // Unbound session has no live artifact and no false closed state.
    AiAdvisorOpenRequest unboundReq = new AiAdvisorOpenRequest();
    unboundReq.setReuseExisting(false);
    unboundReq.setTitle("New session");
    AiAdvisorSession unbound = store.open(unboundReq);

    assertFalse(unbound.hasLiveArtifact());
    assertFalse(unbound.isArtifactClosed());
    assertNull(unbound.getArtifact());
    assertTrue(AiAdvisorContextSupport.advisorRequiresArtifact(PipelineAiAdvisor.ID));
    assertTrue(AiAdvisorContextSupport.advisorRequiresArtifact(WorkflowAiAdvisor.ID));
    assertFalse(AiAdvisorContextSupport.advisorRequiresArtifact("general-advisor"));

    // Proposals cannot validate/apply when artifact is null.
    AiProposal addDummy = new AiProposal();
    addDummy.setType("ADD_TRANSFORM");
    addDummy.setParameters(
        Map.of(
            "name", "Stage",
            "transformPluginId", "Dummy",
            "locationX", "200",
            "locationY", "100"));
    AiAdvisorRequest nullReq = new AiAdvisorRequest();
    nullReq.setVariables(new Variables());
    List<AiProposalValidation> blocked =
        new PipelineAiAdvisor().validateProposals(nullReq, List.of(addDummy));
    assertEquals(1, blocked.size());
    assertTrue(blocked.get(0).isBlocked());

    // Binding the unbound session to a newly created blank pipeline enables valid proposal apply
    // without touching disk (no automatic .hpl creation).
    PipelineMeta newBlankPipeline = new PipelineMeta();
    newBlankPipeline.setName("New pipeline");
    store.bindArtifact(
        unbound,
        PipelineAiAdvisor.ID,
        AiAdvisorLocations.PIPELINE_GRAPH,
        "Pipeline",
        newBlankPipeline,
        "pipeline",
        newBlankPipeline.getName(),
        newBlankPipeline.getName(),
        null);

    assertTrue(unbound.hasLiveArtifact());
    assertSame(newBlankPipeline, unbound.getArtifact());
    assertNull(newBlankPipeline.getFilename());
    assertEquals(0, tempDir.toFile().listFiles().length);

    AiAdvisorRequest boundReq = new AiAdvisorRequest();
    boundReq.setArtifact(unbound.getArtifact());
    boundReq.setVariables(new Variables());
    PipelineAiAdvisor advisor = new PipelineAiAdvisor();
    List<AiProposalValidation> valid = advisor.validateProposals(boundReq, List.of(addDummy));
    assertEquals(1, valid.size());
    assertFalse(valid.get(0).isBlocked());

    advisor.applyProposals(boundReq, List.of(addDummy));
    assertNotNull(newBlankPipeline.findTransform("Stage"));
    assertNull(newBlankPipeline.getFilename());
  }

  @Test
  void workflowSessionsKeepSymmetricIdentityAndCloseLifecycle() {
    AiAdvisorSessionStore store = new AiAdvisorSessionStore();

    WorkflowMeta wf1 = new WorkflowMeta();
    wf1.setName("New workflow");
    WorkflowMeta wf2 = new WorkflowMeta();
    wf2.setName("New workflow");

    AiAdvisorSession s1 = store.open(workflowRequest(wf1));
    AiAdvisorSession s2 = store.open(workflowRequest(wf2));
    assertNotEquals(s1.getId(), s2.getId());

    wf1.setName("nightly-load");
    store.syncArtifactRename(wf1, "nightly-load");
    assertEquals("nightly-load", s1.getArtifactName());
    assertSame(s1, store.open(workflowRequest(wf1)));

    store.invalidateArtifact(wf1);
    assertTrue(s1.isArtifactClosed());
    assertFalse(s1.hasLiveArtifact());
    assertTrue(s2.hasLiveArtifact());
  }
}
