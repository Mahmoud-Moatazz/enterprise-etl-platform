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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.hop.ai.advisor.AiAdvisorLocations;
import org.apache.hop.ai.advisor.AiAdvisorOpenRequest;
import org.apache.hop.ai.advisor.AiAdvisorRequest;
import org.apache.hop.ai.advisor.AiAdvisorResponse;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.ai.advisor.AiProposalValidation;
import org.apache.hop.ai.advisors.pipeline.PipelineAiAdvisor;
import org.apache.hop.ai.advisors.workflow.WorkflowAiAdvisor;
import org.apache.hop.ai.ui.AiAdvisorContextSupport;
import org.apache.hop.ai.ui.AiAdvisorSessionPane;
import org.apache.hop.ai.ui.IAiAdvisorWorkbenchHost;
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

  @Test
  void modelCompletionTransitionsSessionEvenWhenUiCallbackIsDropped() {
    AiAdvisorSession session = new AiAdvisorSession();
    AiAdvisorTurn turn = new AiAdvisorTurn();
    turn.setUserPrompt("Add Dummy");
    session.addTurn(turn);

    String requestId = session.beginRequest(turn);
    assertTrue(session.isWorking());
    assertEquals(AiAdvisorTurn.RequestState.WORKING, turn.getRequestState());

    AiAdvisorResponse response = new AiAdvisorResponse();
    response.setMarkdownAdvice("Created proposal.");
    response.setProposalBlockPresent(true);
    response.setFinishReason("STOP");
    AiProposal proposal = new AiProposal();
    proposal.setType("ADD_TRANSFORM");
    response.setProposals(List.of(proposal));

    // Simulate background worker committing terminal state before asyncExec (which gets dropped).
    AiAdvisorSessionPane.completeTurnModel(session, requestId, turn, response, null);
    assertFalse(session.isWorking());
    assertEquals(AiAdvisorTurn.RequestState.SUCCESS, turn.getRequestState());
    assertEquals("Created proposal.", turn.getAssistantAdvice());
    assertEquals(1, turn.getProposals().size());
    assertEquals("STOP", turn.getFinishReason());

    AiAdvisorTurn failedTurn = new AiAdvisorTurn();
    failedTurn.setUserPrompt("Fail case");
    session.addTurn(failedTurn);
    String failReqId = session.beginRequest(failedTurn);
    AiAdvisorSessionPane.completeTurnModel(
        session, failReqId, failedTurn, null, new HopException("Rate limit exceeded"));
    assertFalse(session.isWorking());
    assertEquals(AiAdvisorTurn.RequestState.FAILED, failedTurn.getRequestState());
    assertTrue(failedTurn.getErrorMessage().contains("Rate limit"));
  }

  @Test
  void staleRequestCompletionDoesNotOverwriteNewerActiveTurn() {
    AiAdvisorSession session = new AiAdvisorSession();
    AiAdvisorTurn firstTurn = new AiAdvisorTurn();
    firstTurn.setUserPrompt("first");
    session.addTurn(firstTurn);
    String firstReqId = session.beginRequest(firstTurn);

    AiAdvisorTurn secondTurn = new AiAdvisorTurn();
    secondTurn.setUserPrompt("second");
    session.addTurn(secondTurn);
    String secondReqId = session.beginRequest(secondTurn);

    AiAdvisorResponse lateResponse = new AiAdvisorResponse();
    lateResponse.setMarkdownAdvice("Stale response");
    AiAdvisorSessionPane.completeTurnModel(session, firstReqId, firstTurn, lateResponse, null);

    // Request 2 must still be working and unmodified.
    assertTrue(session.isWorking());
    assertEquals(secondReqId, session.getActiveRequestId());
    assertEquals(AiAdvisorTurn.RequestState.WORKING, secondTurn.getRequestState());
    assertTrue(firstTurn.getAssistantAdvice().isEmpty());

    AiAdvisorResponse activeResponse = new AiAdvisorResponse();
    activeResponse.setMarkdownAdvice("Fresh response");
    AiAdvisorSessionPane.completeTurnModel(session, secondReqId, secondTurn, activeResponse, null);
    assertFalse(session.isWorking());
    assertEquals(AiAdvisorTurn.RequestState.SUCCESS, secondTurn.getRequestState());
    assertEquals("Fresh response", secondTurn.getAssistantAdvice());
  }

  @Test
  void storeRemoveCancelsAndInterruptsActiveSessionWorker() throws Exception {
    AiAdvisorSessionStore store = new AiAdvisorSessionStore();
    AiAdvisorSession session = new AiAdvisorSession();
    AiAdvisorTurn turn = new AiAdvisorTurn();
    turn.setUserPrompt("long running");
    session.addTurn(turn);
    store.add(session);

    String requestId = session.beginRequest(turn);
    CountDownLatch started = new CountDownLatch(1);
    AtomicBoolean interrupted = new AtomicBoolean(false);
    Thread worker =
        new Thread(
            () -> {
              started.countDown();
              try {
                Thread.sleep(5000L);
              } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
              }
            });
    worker.start();
    session.attachWorkerThread(requestId, worker);
    assertTrue(started.await(2, TimeUnit.SECONDS));

    store.remove(session.getId());
    worker.join(2000L);
    assertTrue(interrupted.get());
    assertTrue(session.isCancelledFor(requestId));

    AiAdvisorSessionPane.completeTurnModel(
        session, requestId, turn, null, new HopException("AI request was cancelled"));
    assertFalse(session.isWorking());
    assertEquals(AiAdvisorTurn.RequestState.CANCELLED, turn.getRequestState());
    assertNull(turn.getErrorMessage());
    assertFalse(session.getStatusMessage().isBlank());
  }

  @Test
  void crossViewStoreRefreshRunsWhenFloatingDialogClosesAndIgnoresStaleRequests() {
    AiAdvisorSessionStore store = new AiAdvisorSessionStore();
    AiAdvisorSession session = new AiAdvisorSession();
    AiAdvisorTurn turn = new AiAdvisorTurn();
    turn.setUserPrompt("Build flow");
    session.addTurn(turn);
    store.add(session);

    AtomicBoolean dialogOpen = new AtomicBoolean(true);
    AtomicBoolean dialogWidgetTouched = new AtomicBoolean(false);
    AtomicBoolean survivingViewRefreshed = new AtomicBoolean(false);
    store.addListener(
        () -> {
          if (!session.isWorking()
              && turn.getRequestState() == AiAdvisorTurn.RequestState.SUCCESS) {
            survivingViewRefreshed.set(true);
          }
        });

    IAiAdvisorWorkbenchHost closedDialogHost =
        new IAiAdvisorWorkbenchHost() {
          @Override
          public org.apache.hop.ui.hopgui.HopGui getHopGui() {
            return null;
          }

          @Override
          public org.eclipse.swt.widgets.Shell getShell() {
            return null;
          }

          @Override
          public org.eclipse.swt.widgets.Display getDisplay() {
            return null;
          }

          @Override
          public Variables getVariables() {
            return new Variables();
          }

          @Override
          public org.apache.hop.metadata.api.IHopMetadataProvider getMetadataProvider() {
            return null;
          }

          @Override
          public void activate() {}

          @Override
          public void asyncExec(Runnable runnable) {
            if (dialogOpen.get()) {
              runnable.run();
            }
          }
        };

    String req1 = session.beginRequest(turn);
    dialogOpen.set(false);
    AiAdvisorResponse response = new AiAdvisorResponse();
    response.setMarkdownAdvice("Done.");
    AiAdvisorSessionPane.completeTurnModel(session, req1, turn, response, null);
    AiAdvisorSessionPane.dispatchCompletionUi(
        closedDialogHost, Runnable::run, store, session, req1, () -> dialogWidgetTouched.set(true));

    assertFalse(dialogWidgetTouched.get());
    assertTrue(survivingViewRefreshed.get());
    assertEquals("", session.getStatusMessage());

    // Start req2 and dispatch stale req1 completion; neither store listener nor host refresh fires.
    AiAdvisorTurn turn2 = new AiAdvisorTurn();
    turn2.setUserPrompt("Second request");
    session.addTurn(turn2);
    String req2 = session.beginRequest(turn2);
    assertEquals(AiAdvisorTurn.RequestState.WORKING, turn2.getRequestState());
    survivingViewRefreshed.set(false);
    dialogOpen.set(true);

    AiAdvisorSessionPane.completeTurnModel(session, req1, turn, response, null);
    assertEquals("Sending…", session.getStatusMessage());
    AiAdvisorSessionPane.dispatchCompletionUi(
        closedDialogHost,
        runnable -> {
          if (req2.equals(session.getActiveRequestId())) {
            runnable.run();
          }
        },
        store,
        session,
        req1,
        () -> {
          if (req1.equals(session.getActiveRequestId())) {
            dialogWidgetTouched.set(true);
          }
        });
    assertFalse(survivingViewRefreshed.get());
    assertFalse(dialogWidgetTouched.get());
    assertTrue(session.isWorking());
    assertEquals(AiAdvisorTurn.RequestState.WORKING, turn2.getRequestState());
  }
}
