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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.ai.advisor.AiAdvisorOpenRequest;
import org.apache.hop.ai.advisors.pipeline.PipelineAiAdvisor;
import org.apache.hop.ai.advisors.workflow.WorkflowAiAdvisor;
import org.apache.hop.ai.session.AiAdvisorSession;
import org.apache.hop.ai.session.AiAdvisorSessionStore;
import org.apache.hop.core.listeners.IFilenameChangedListener;
import org.apache.hop.core.listeners.INameChangedListener;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.ui.hopgui.HopGui;
import org.apache.hop.ui.hopgui.file.IHopFileTypeHandler;
import org.apache.hop.ui.hopgui.file.pipeline.HopGuiPipelineGraph;
import org.apache.hop.ui.hopgui.file.workflow.HopGuiWorkflowGraph;
import org.apache.hop.ui.hopgui.perspective.HopPerspectiveManager;
import org.apache.hop.ui.hopgui.perspective.TabItemHandler;
import org.apache.hop.ui.hopgui.perspective.explorer.ExplorerPerspective;
import org.apache.hop.workflow.WorkflowMeta;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.events.DisposeEvent;
import org.eclipse.swt.events.DisposeListener;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.junit.jupiter.api.Test;

class AiAdvisorContextSupportTest {

  private static HopGui mockHopGuiWithExplorerHandler(IHopFileTypeHandler activeHandler) {
    HopGui hopGui = mock(HopGui.class);
    HopPerspectiveManager manager = mock(HopPerspectiveManager.class);
    ExplorerPerspective explorer = mock(ExplorerPerspective.class);
    when(hopGui.getPerspectiveManager()).thenReturn(manager);
    when(manager.findPerspective(ExplorerPerspective.class)).thenReturn(explorer);
    when(explorer.getActiveFileTypeHandler()).thenReturn(activeHandler);
    return hopGui;
  }

  @Test
  void resolvesActivePipelineEvenWhenAiPerspectiveIsFrontmost() {
    PipelineMeta meta = new PipelineMeta();
    meta.setName("ingest-customers");
    HopGuiPipelineGraph graph = mock(HopGuiPipelineGraph.class);
    when(graph.isDisposed()).thenReturn(false);
    when(graph.getPipelineMeta()).thenReturn(meta);

    HopGui hopGui = mockHopGuiWithExplorerHandler(graph);

    assertSame(graph, AiAdvisorContextSupport.resolveActivePipelineGraph(hopGui));
    assertTrue(AiAdvisorContextSupport.hasActiveBindableArtifact(hopGui));

    AiAdvisorOpenRequest request = AiAdvisorContextSupport.buildPipelineOpenRequest(graph, "Sort");
    assertEquals(PipelineAiAdvisor.ID, request.getAdvisorPluginId());
    assertSame(meta, request.getArtifact());
    assertEquals("ingest-customers", request.getArtifactName());
    assertEquals("pipeline", request.getArtifactKind());
    assertEquals("Sort", request.getFocusNodeName());
  }

  @Test
  void unrelatedExplorerTabDoesNotBindPipeline() {
    IHopFileTypeHandler otherHandler = mock(IHopFileTypeHandler.class);
    HopGui hopGui = mockHopGuiWithExplorerHandler(otherHandler);

    assertNull(AiAdvisorContextSupport.resolveActivePipelineGraph(hopGui));
    assertNull(AiAdvisorContextSupport.resolveActiveWorkflowGraph(hopGui));
    assertFalse(AiAdvisorContextSupport.hasActiveBindableArtifact(hopGui));
  }

  @Test
  void disposedGraphIsIgnoredAndAliveCheckInvalidatesSession() {
    PipelineMeta meta = new PipelineMeta();
    meta.setName("orders");
    HopGuiPipelineGraph disposedGraph = mock(HopGuiPipelineGraph.class);
    when(disposedGraph.isDisposed()).thenReturn(true);
    when(disposedGraph.getPipelineMeta()).thenReturn(meta);

    HopGui hopGui = mockHopGuiWithExplorerHandler(disposedGraph);
    assertNull(AiAdvisorContextSupport.resolveActivePipelineGraph(hopGui));

    AiAdvisorSessionStore store = new AiAdvisorSessionStore();
    AiAdvisorOpenRequest req = new AiAdvisorOpenRequest();
    req.setAdvisorPluginId(PipelineAiAdvisor.ID);
    req.setArtifact(meta);
    req.setArtifactName("orders");
    req.setArtifactKind("pipeline");
    AiAdvisorSession session = store.open(req);

    AtomicBoolean alive = new AtomicBoolean(true);
    session.setArtifactAliveCheck(alive::get);
    assertTrue(session.hasLiveArtifact());

    alive.set(false);
    assertFalse(session.hasLiveArtifact());
    assertTrue(session.isArtifactClosed());
    assertEquals("orders", session.getClosedArtifactName());
    assertNull(session.getArtifact());
  }

  @Test
  void bindToActiveArtifactBindsUnboundSessionInPlace() {
    WorkflowMeta wf = new WorkflowMeta();
    wf.setName("daily-etl");
    HopGuiWorkflowGraph graph = mock(HopGuiWorkflowGraph.class);
    when(graph.isDisposed()).thenReturn(false);
    when(graph.getWorkflowMeta()).thenReturn(wf);

    HopGui hopGui = mockHopGuiWithExplorerHandler(graph);
    AiAdvisorSessionStore store = new AiAdvisorSessionStore();
    AiAdvisorOpenRequest unboundReq = new AiAdvisorOpenRequest();
    unboundReq.setReuseExisting(false);
    unboundReq.setTitle("New session");
    AiAdvisorSession session = store.open(unboundReq);

    AiAdvisorSession bound = AiAdvisorContextSupport.bindToActiveArtifact(hopGui, store, session);
    assertNotNull(bound);
    assertSame(session, bound);
    assertTrue(bound.hasLiveArtifact());
    assertSame(wf, bound.getArtifact());
    assertEquals("daily-etl", bound.getArtifactName());
    assertEquals("daily-etl", bound.getTitle());
  }

  @Test
  void displayNameFallsBackToFilenameBaseWhenNameEmpty() {
    PipelineMeta unnamedPipeline = new PipelineMeta();
    unnamedPipeline.setName("");
    assertEquals(
        "customers",
        AiAdvisorContextSupport.resolvePipelineDisplayName(
            unnamedPipeline, "vfs:///projects/default/customers.hpl"));

    WorkflowMeta unnamedWorkflow = new WorkflowMeta();
    unnamedWorkflow.setName(null);
    assertEquals(
        "nightly",
        AiAdvisorContextSupport.resolveWorkflowDisplayName(
            unnamedWorkflow, "/opt/hop/nightly.hwf"));
  }

  @Test
  void closingPipelineTabInvalidatesSessionWithoutDisposingGraph() {
    ExplorerHarness harness = new ExplorerHarness();
    PipelineMeta meta = new PipelineMeta();
    meta.setName("orders");
    TabFixture tab = harness.openPipelineTab(meta);

    AiAdvisorSession session =
        AiAdvisorContextSupport.openActiveSession(harness.hopGui, harness.store, false);
    assertNotNull(session);
    assertTrue(session.hasLiveArtifact());
    assertTrue(AiAdvisorContextSupport.isArtifactGraphAlive(harness.hopGui, session));
    assertTrue(
        AiAdvisorContextSupport.canApplyProposals(
            harness.hopGui, session, PipelineAiAdvisor.ID, meta));

    // Model ExplorerPerspective.removeTabItem: remove item from items, dispose CTabItem only, keep
    // graphControl.isDisposed() == false.
    harness.closeTab(tab);

    assertFalse(tab.graphDisposed.get(), "Graph control itself is not disposed by removeTabItem");
    assertTrue(session.isArtifactClosed());
    assertFalse(session.hasLiveArtifact());
    assertNull(session.getArtifact());
    assertEquals("orders", session.getClosedArtifactName());
    assertNull(AiAdvisorContextSupport.findPipelineGraph(harness.hopGui, meta));
    assertFalse(AiAdvisorContextSupport.isArtifactGraphAlive(harness.hopGui, session));
    assertFalse(
        AiAdvisorContextSupport.canApplyProposals(
            harness.hopGui, session, PipelineAiAdvisor.ID, meta));

    // Reopening a fresh pipeline with the same name creates a brand-new session rather than
    // reviving
    // the closed one.
    PipelineMeta reopenedSameName = new PipelineMeta();
    reopenedSameName.setName("orders");
    harness.openPipelineTab(reopenedSameName);
    AiAdvisorSession fresh =
        AiAdvisorContextSupport.openActiveSession(harness.hopGui, harness.store, false);
    assertSame(reopenedSameName, fresh.getArtifact());
    assertFalse(fresh == session);
    assertTrue(session.isArtifactClosed());
    assertFalse(
        AiAdvisorContextSupport.canApplyProposals(
            harness.hopGui, session, PipelineAiAdvisor.ID, meta));
  }

  @Test
  void closingWorkflowTabInvalidatesSessionWithoutDisposingGraph() {
    ExplorerHarness harness = new ExplorerHarness();
    WorkflowMeta wfMeta = new WorkflowMeta();
    wfMeta.setName("nightly-wf");
    TabFixture tab = harness.openWorkflowTab(wfMeta);

    AiAdvisorSession session =
        AiAdvisorContextSupport.openActiveSession(harness.hopGui, harness.store, false);
    assertNotNull(session);
    assertTrue(session.hasLiveArtifact());
    assertTrue(
        AiAdvisorContextSupport.canApplyProposals(
            harness.hopGui, session, WorkflowAiAdvisor.ID, wfMeta));

    harness.closeTab(tab);

    assertFalse(tab.graphDisposed.get());
    assertTrue(session.isArtifactClosed());
    assertFalse(session.hasLiveArtifact());
    assertNull(AiAdvisorContextSupport.findWorkflowGraph(harness.hopGui, wfMeta));
    assertFalse(AiAdvisorContextSupport.isArtifactGraphAlive(harness.hopGui, session));
    assertFalse(
        AiAdvisorContextSupport.canApplyProposals(
            harness.hopGui, session, WorkflowAiAdvisor.ID, wfMeta));
  }

  @Test
  void sameNameTabsCloseIndependentlyAndMissingGraphIsNotAlive() {
    ExplorerHarness harness = new ExplorerHarness();
    PipelineMeta first = new PipelineMeta();
    first.setName("New pipeline");
    TabFixture firstTab = harness.openPipelineTab(first);
    AiAdvisorSession firstSession =
        AiAdvisorContextSupport.openActiveSession(harness.hopGui, harness.store, false);

    PipelineMeta second = new PipelineMeta();
    second.setName("New pipeline");
    TabFixture secondTab = harness.openPipelineTab(second);
    AiAdvisorSession secondSession =
        AiAdvisorContextSupport.openActiveSession(harness.hopGui, harness.store, false);

    assertFalse(firstSession == secondSession);

    harness.closeTab(firstTab);

    assertTrue(firstSession.isArtifactClosed());
    assertFalse(firstSession.hasLiveArtifact());
    assertFalse(secondSession.isArtifactClosed());
    assertTrue(secondSession.hasLiveArtifact());
    assertSame(secondTab.graph, AiAdvisorContextSupport.findPipelineGraph(harness.hopGui, second));
    assertTrue(AiAdvisorContextSupport.isArtifactGraphAlive(harness.hopGui, secondSession));

    // Even if an unbound removal happened without firing the SWT listener, missing from Explorer
    // must immediately make isArtifactGraphAlive / canApplyProposals return false.
    harness.items.remove(secondTab.itemHandler);
    harness.activeHandler = null;
    assertFalse(AiAdvisorContextSupport.isArtifactGraphAlive(harness.hopGui, secondSession));
    assertFalse(
        AiAdvisorContextSupport.canApplyProposals(
            harness.hopGui, secondSession, PipelineAiAdvisor.ID, second));
    assertFalse(secondSession.hasLiveArtifact());
    assertTrue(secondSession.isArtifactClosed());
  }

  @Test
  void movingTabBetweenFoldersPreservesSessionAndHooksReplacementTabItem() {
    ExplorerHarness harness = new ExplorerHarness();
    PipelineMeta meta = new PipelineMeta();
    meta.setName("orders");
    TabFixture tab = harness.openPipelineTab(meta);

    AiAdvisorSession session =
        AiAdvisorContextSupport.openActiveSession(harness.hopGui, harness.store, false);
    assertTrue(session.hasLiveArtifact());

    // Model ExplorerPerspective.moveTabToFolder: TabItemHandler remains in items, old CTabItem is
    // disposed, then new CTabItem is installed, followed by next UI tick.
    CTabItem movedItem = harness.moveTabToNewItem(tab);
    assertTrue(session.hasLiveArtifact(), "Moving a tab must not invalidate the session");
    assertFalse(session.isArtifactClosed());
    assertTrue(AiAdvisorContextSupport.isArtifactGraphAlive(harness.hopGui, session));

    // Closing the moved CTabItem must still invalidate the session.
    harness.closeTab(tab);
    assertSame(movedItem, tab.tabItem);
    assertTrue(session.isArtifactClosed());
    assertFalse(session.hasLiveArtifact());
  }

  @Test
  void identityMismatchBlocksProposalsAndListenersDoNotDuplicateOrLeakOnShutdown() {
    ExplorerHarness harness = new ExplorerHarness();
    PipelineMeta metaA = spy(new PipelineMeta());
    metaA.setName("alpha");
    PipelineMeta metaB = new PipelineMeta();
    metaB.setName("beta");

    TabFixture tabA = harness.openPipelineTab(metaA);
    AiAdvisorSession session =
        AiAdvisorContextSupport.openActiveSession(harness.hopGui, harness.store, false);

    // Attaching repeatedly must not register duplicate listeners or callbacks.
    AiAdvisorContextSupport.openActiveSession(harness.hopGui, harness.store, false);
    AiAdvisorContextSupport.attachLifecycleForSession(harness.hopGui, session);
    assertEquals(1, tabA.graphDisposeListeners.size());
    assertEquals(1, tabA.tabDisposeListeners.size());
    verify(metaA).addNameChangedListener(any(INameChangedListener.class));
    verify(metaA).addFilenameChangedListener(any(IFilenameChangedListener.class));

    // Mismatched expectedArtifact snapshot must block apply even while session is alive.
    assertFalse(
        AiAdvisorContextSupport.canApplyProposals(
            harness.hopGui, session, PipelineAiAdvisor.ID, metaB));
    assertTrue(
        AiAdvisorContextSupport.canApplyProposals(
            harness.hopGui, session, PipelineAiAdvisor.ID, metaA));

    // Simulate shell shutdown: both tabItem and graphControl dispose while store counts changes.
    AtomicInteger storeChanges = new AtomicInteger(0);
    harness.store.addListener(storeChanges::incrementAndGet);
    harness.shutdownShell(tabA);

    assertEquals(1, storeChanges.get(), "Shutdown invalidation should notify store only once");
    assertTrue(session.isArtifactClosed());
    verify(metaA).removeNameChangedListener(any(INameChangedListener.class));
    verify(metaA).removeFilenameChangedListener(any(IFilenameChangedListener.class));
  }

  @Test
  void openPerspectiveResolvesSessionPerspectiveWithoutStaticInstance() {
    HopGui hopGui = mock(HopGui.class);
    HopPerspectiveManager manager = mock(HopPerspectiveManager.class);
    AiAdvisorPerspective perspective = mock(AiAdvisorPerspective.class);
    when(hopGui.getPerspectiveManager()).thenReturn(manager);
    when(manager.findPerspective(AiAdvisorPerspective.class)).thenReturn(perspective);

    AiAdvisorViews.openPerspective(hopGui);

    verify(perspective).activate();
  }

  private static final class ExplorerHarness {
    final HopGui hopGui = mock(HopGui.class);
    final Shell shell = mock(Shell.class);
    final Display display = mock(Display.class);
    final HopPerspectiveManager perspectiveManager = mock(HopPerspectiveManager.class);
    final ExplorerPerspective explorer = mock(ExplorerPerspective.class);
    final List<TabItemHandler> items = new ArrayList<>();
    final Queue<Runnable> asyncQueue = new ArrayDeque<>();
    final AtomicBoolean shellDisposed = new AtomicBoolean(false);
    final AiAdvisorSessionStore store;
    IHopFileTypeHandler activeHandler;

    ExplorerHarness() {
      Map<String, Object> shellData = new HashMap<>();
      when(shell.isDisposed()).thenAnswer(inv -> shellDisposed.get());
      when(shell.getDisplay()).thenReturn(display);
      doAnswer(inv -> shellData.get(inv.getArgument(0, String.class))).when(shell).getData(any());
      doAnswer(
              inv -> {
                shellData.put(inv.getArgument(0, String.class), inv.getArgument(1));
                return null;
              })
          .when(shell)
          .setData(any(), any());

      when(display.isDisposed()).thenAnswer(inv -> shellDisposed.get());
      doAnswer(
              inv -> {
                asyncQueue.add(inv.getArgument(0, Runnable.class));
                return null;
              })
          .when(display)
          .asyncExec(any(Runnable.class));

      when(hopGui.getShell()).thenReturn(shell);
      when(hopGui.getDisplay()).thenReturn(display);
      when(hopGui.getPerspectiveManager()).thenReturn(perspectiveManager);
      when(perspectiveManager.findPerspective(ExplorerPerspective.class)).thenReturn(explorer);
      when(explorer.getItems()).thenReturn(items);
      when(explorer.getActiveFileTypeHandler()).thenAnswer(inv -> activeHandler);
      this.store = AiAdvisorSessionStore.get(hopGui);
    }

    TabFixture openPipelineTab(PipelineMeta meta) {
      HopGuiPipelineGraph graph = mock(HopGuiPipelineGraph.class);
      TabFixture fixture = wireGraphAndTab(graph);
      when(graph.getPipelineMeta()).thenReturn(meta);
      activeHandler = graph;
      return fixture;
    }

    TabFixture openWorkflowTab(WorkflowMeta meta) {
      HopGuiWorkflowGraph graph = mock(HopGuiWorkflowGraph.class);
      TabFixture fixture = wireGraphAndTab(graph);
      when(graph.getWorkflowMeta()).thenReturn(meta);
      activeHandler = graph;
      return fixture;
    }

    private TabFixture wireGraphAndTab(Control graphControl) {
      TabFixture fixture = new TabFixture(graphControl);
      when(graphControl.isDisposed()).thenAnswer(inv -> fixture.graphDisposed.get());
      when(graphControl.getDisplay()).thenReturn(display);
      doAnswer(inv -> fixture.graphData.get(inv.getArgument(0, String.class)))
          .when(graphControl)
          .getData(any());
      doAnswer(
              inv -> {
                fixture.graphData.put(inv.getArgument(0, String.class), inv.getArgument(1));
                return null;
              })
          .when(graphControl)
          .setData(any(), any());
      doAnswer(
              inv -> {
                fixture.graphDisposeListeners.add(inv.getArgument(0, DisposeListener.class));
                return null;
              })
          .when(graphControl)
          .addDisposeListener(any(DisposeListener.class));

      CTabItem tabItem = createMockTabItem(fixture);
      fixture.tabItem = tabItem;
      TabItemHandler handler = new TabItemHandler(tabItem, (IHopFileTypeHandler) graphControl);
      fixture.itemHandler = handler;
      items.add(handler);
      return fixture;
    }

    private CTabItem createMockTabItem(TabFixture fixture) {
      CTabItem tabItem = mock(CTabItem.class);
      AtomicBoolean tabDisposed = new AtomicBoolean(false);
      Map<String, Object> tabData = new HashMap<>();
      when(tabItem.isDisposed()).thenAnswer(inv -> tabDisposed.get());
      doAnswer(inv -> tabData.get(inv.getArgument(0, String.class))).when(tabItem).getData(any());
      doAnswer(
              inv -> {
                tabData.put(inv.getArgument(0, String.class), inv.getArgument(1));
                return null;
              })
          .when(tabItem)
          .setData(any(), any());
      doAnswer(
              inv -> {
                fixture.tabDisposeListeners.add(inv.getArgument(0, DisposeListener.class));
                return null;
              })
          .when(tabItem)
          .addDisposeListener(any(DisposeListener.class));
      fixture.currentTabDisposed = tabDisposed;
      return tabItem;
    }

    void closeTab(TabFixture fixture) {
      items.remove(fixture.itemHandler);
      if (activeHandler == fixture.graph) {
        activeHandler = null;
      }
      fixture.fireTabItemDisposed();
      flushAsync();
    }

    CTabItem moveTabToNewItem(TabFixture fixture) {
      // Keep itemHandler in items, dispose old CTabItem, then install new CTabItem (as
      // ExplorerPerspective.moveTabToFolder / TabItemReorder.moveTabBetweenFolders do).
      fixture.fireTabItemDisposed();
      CTabItem newItem = createMockTabItem(fixture);
      fixture.tabItem = newItem;
      fixture.itemHandler.setTabItem(newItem);
      flushAsync();
      return newItem;
    }

    void shutdownShell(TabFixture fixture) {
      shellDisposed.set(true);
      fixture.fireTabItemDisposed();
      fixture.fireGraphDisposed();
      flushAsync();
    }

    void flushAsync() {
      while (!asyncQueue.isEmpty()) {
        asyncQueue.poll().run();
      }
    }
  }

  private static final class TabFixture {
    final Control graph;
    final Map<String, Object> graphData = new HashMap<>();
    final AtomicBoolean graphDisposed = new AtomicBoolean(false);
    final List<DisposeListener> graphDisposeListeners = new ArrayList<>();
    final List<DisposeListener> tabDisposeListeners = new ArrayList<>();
    CTabItem tabItem;
    TabItemHandler itemHandler;
    AtomicBoolean currentTabDisposed;

    TabFixture(Control graph) {
      this.graph = graph;
    }

    void fireTabItemDisposed() {
      if (currentTabDisposed != null) {
        currentTabDisposed.set(true);
      }
      List<DisposeListener> listeners = new ArrayList<>(tabDisposeListeners);
      tabDisposeListeners.clear();
      for (DisposeListener listener : listeners) {
        listener.widgetDisposed(mock(DisposeEvent.class));
      }
    }

    void fireGraphDisposed() {
      graphDisposed.set(true);
      List<DisposeListener> listeners = new ArrayList<>(graphDisposeListeners);
      graphDisposeListeners.clear();
      for (DisposeListener listener : listeners) {
        listener.widgetDisposed(mock(DisposeEvent.class));
      }
    }
  }
}
