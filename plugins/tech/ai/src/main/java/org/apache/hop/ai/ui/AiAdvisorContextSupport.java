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

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.apache.commons.io.FilenameUtils;
import org.apache.hop.ai.advisor.AiAdvisorLocations;
import org.apache.hop.ai.advisor.AiAdvisorOpenRequest;
import org.apache.hop.ai.advisors.pipeline.PipelineAiAdvisor;
import org.apache.hop.ai.advisors.workflow.WorkflowAiAdvisor;
import org.apache.hop.ai.session.AiAdvisorSession;
import org.apache.hop.ai.session.AiAdvisorSessionStore;
import org.apache.hop.base.AbstractMeta;
import org.apache.hop.core.Const;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.listeners.IFilenameChangedListener;
import org.apache.hop.core.listeners.INameChangedListener;
import org.apache.hop.core.util.Utils;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.ui.hopgui.HopGui;
import org.apache.hop.ui.hopgui.file.IHopFileTypeHandler;
import org.apache.hop.ui.hopgui.file.pipeline.HopGuiPipelineGraph;
import org.apache.hop.ui.hopgui.file.pipeline.HopPipelineFileType;
import org.apache.hop.ui.hopgui.file.workflow.HopGuiWorkflowGraph;
import org.apache.hop.ui.hopgui.perspective.TabItemHandler;
import org.apache.hop.ui.hopgui.perspective.explorer.ExplorerPerspective;
import org.apache.hop.workflow.WorkflowMeta;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.events.DisposeListener;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;

/**
 * Shared helper for resolving, binding, tracking lifecycle events on, and creating native Hop
 * artifacts for AI Advisor sessions without coupling UI widgets to global state.
 */
public final class AiAdvisorContextSupport {

  private static final Class<?> PKG = AiAdvisorPerspective.class;
  private static final String GRAPH_LIFECYCLE_KEY = "hop.ai.sessionLifecycleTracker";
  private static final String TAB_LIFECYCLE_KEY = "hop.ai.tabLifecycleTracker";

  private AiAdvisorContextSupport() {}

  /** Resolves the session-scoped {@link ExplorerPerspective} for {@code hopGui}. */
  public static ExplorerPerspective resolveExplorerPerspective(HopGui hopGui) {
    if (hopGui == null) {
      return null;
    }
    if (hopGui.getPerspectiveManager() != null) {
      ExplorerPerspective explorer =
          hopGui.getPerspectiveManager().findPerspective(ExplorerPerspective.class);
      if (explorer != null) {
        return explorer;
      }
    }
    return HopGui.getExplorerPerspective();
  }

  /**
   * Resolves the currently active pipeline graph even when another perspective (such as the AI
   * perspective) is active in front of {@link ExplorerPerspective}.
   */
  public static HopGuiPipelineGraph resolveActivePipelineGraph(HopGui hopGui) {
    if (hopGui == null) {
      return null;
    }
    ExplorerPerspective explorer = resolveExplorerPerspective(hopGui);
    if (explorer != null) {
      IHopFileTypeHandler handler = explorer.getActiveFileTypeHandler();
      if (handler instanceof HopGuiPipelineGraph graph && !graph.isDisposed()) {
        return graph;
      }
      // If the active tab in Explorer is something else (workflow, markdown, empty), do not pick
      // a background pipeline tab by mistake.
      if (handler != null) {
        return null;
      }
    }
    HopGuiPipelineGraph direct = HopGui.getActivePipelineGraph();
    return direct != null && !direct.isDisposed() ? direct : null;
  }

  /**
   * Resolves the currently active workflow graph even when another perspective is in front of
   * {@link ExplorerPerspective}.
   */
  public static HopGuiWorkflowGraph resolveActiveWorkflowGraph(HopGui hopGui) {
    if (hopGui == null) {
      return null;
    }
    ExplorerPerspective explorer = resolveExplorerPerspective(hopGui);
    if (explorer != null) {
      IHopFileTypeHandler handler = explorer.getActiveFileTypeHandler();
      if (handler instanceof HopGuiWorkflowGraph graph && !graph.isDisposed()) {
        return graph;
      }
      if (handler != null) {
        return null;
      }
    }
    HopGuiWorkflowGraph direct = HopGui.getActiveWorkflowGraph();
    return direct != null && !direct.isDisposed() ? direct : null;
  }

  /** Returns {@code true} if an active pipeline or workflow tab is available in {@code hopGui}. */
  public static boolean hasActiveBindableArtifact(HopGui hopGui) {
    HopGuiPipelineGraph pipelineGraph = resolveActivePipelineGraph(hopGui);
    if (pipelineGraph != null && pipelineGraph.getPipelineMeta() != null) {
      return true;
    }
    HopGuiWorkflowGraph workflowGraph = resolveActiveWorkflowGraph(hopGui);
    return workflowGraph != null && workflowGraph.getWorkflowMeta() != null;
  }

  /** Builds a bound {@link AiAdvisorOpenRequest} for the active pipeline or workflow if open. */
  public static AiAdvisorOpenRequest buildActiveOpenRequest(
      HopGui hopGui, Boolean preferFloatingWindow) {
    HopGuiPipelineGraph pipelineGraph = resolveActivePipelineGraph(hopGui);
    if (pipelineGraph != null && pipelineGraph.getPipelineMeta() != null) {
      AiAdvisorOpenRequest request = buildPipelineOpenRequest(pipelineGraph, null);
      if (preferFloatingWindow != null) {
        request.setPreferFloatingWindow(preferFloatingWindow);
      }
      attachPipelineLifecycle(hopGui, pipelineGraph, pipelineGraph.getPipelineMeta());
      return request;
    }
    HopGuiWorkflowGraph workflowGraph = resolveActiveWorkflowGraph(hopGui);
    if (workflowGraph != null && workflowGraph.getWorkflowMeta() != null) {
      AiAdvisorOpenRequest request = buildWorkflowOpenRequest(workflowGraph, null);
      if (preferFloatingWindow != null) {
        request.setPreferFloatingWindow(preferFloatingWindow);
      }
      attachWorkflowLifecycle(hopGui, workflowGraph, workflowGraph.getWorkflowMeta());
      return request;
    }
    return null;
  }

  public static AiAdvisorOpenRequest buildPipelineOpenRequest(
      HopGuiPipelineGraph pipelineGraph, String focusTransformName) {
    PipelineMeta pipelineMeta = pipelineGraph.getPipelineMeta();
    String displayName = resolvePipelineDisplayName(pipelineMeta, pipelineMeta.getFilename());
    AiAdvisorOpenRequest request = new AiAdvisorOpenRequest();
    request.setAdvisorPluginId(PipelineAiAdvisor.ID);
    request.setLocation(AiAdvisorLocations.PIPELINE_GRAPH);
    request.setAreaLabel(
        BaseMessages.getString(PipelineAiGuiPlugin.class, "PipelineAiGuiPlugin.Area.Label"));
    request.setPreferFloatingWindow(true);
    request.setArtifact(pipelineMeta);
    request.setArtifactName(displayName);
    request.setArtifactKind("pipeline");
    request.setTitle(displayName);
    request.setFocusNodeName(focusTransformName);
    request.setLogSupplier(() -> AiAdvisorLogSupport.readPipelineLog(pipelineGraph));
    return request;
  }

  public static AiAdvisorOpenRequest buildWorkflowOpenRequest(
      HopGuiWorkflowGraph workflowGraph, String focusActionName) {
    WorkflowMeta workflowMeta = workflowGraph.getWorkflowMeta();
    String displayName = resolveWorkflowDisplayName(workflowMeta, workflowMeta.getFilename());
    AiAdvisorOpenRequest request = new AiAdvisorOpenRequest();
    request.setAdvisorPluginId(WorkflowAiAdvisor.ID);
    request.setLocation(AiAdvisorLocations.WORKFLOW_GRAPH);
    request.setAreaLabel(
        BaseMessages.getString(WorkflowAiGuiPlugin.class, "WorkflowAiGuiPlugin.Area.Label"));
    request.setPreferFloatingWindow(true);
    request.setArtifact(workflowMeta);
    request.setArtifactName(displayName);
    request.setArtifactKind("workflow");
    request.setTitle(displayName);
    request.setFocusNodeName(focusActionName);
    request.setLogSupplier(() -> AiAdvisorLogSupport.readWorkflowLog(workflowGraph));
    return request;
  }

  /**
   * Opens or reuses an AI session bound to the currently active pipeline/workflow when available.
   * Returns {@code null} if no open pipeline/workflow is active.
   */
  public static AiAdvisorSession openActiveSession(
      HopGui hopGui, AiAdvisorSessionStore store, Boolean preferFloatingWindow) {
    if (hopGui == null || store == null) {
      return null;
    }
    AiAdvisorOpenRequest request = buildActiveOpenRequest(hopGui, preferFloatingWindow);
    if (request == null) {
      return null;
    }
    AiAdvisorSession session = store.open(request);
    attachLifecycleForSession(hopGui, session);
    return session;
  }

  /**
   * Binds an existing unbound session (or opens a bound session) to the currently active pipeline
   * or workflow in {@code hopGui}.
   */
  public static AiAdvisorSession bindToActiveArtifact(
      HopGui hopGui, AiAdvisorSessionStore store, AiAdvisorSession targetSession) {
    if (hopGui == null || store == null) {
      return null;
    }
    HopGuiPipelineGraph pipelineGraph = resolveActivePipelineGraph(hopGui);
    if (pipelineGraph != null && pipelineGraph.getPipelineMeta() != null) {
      attachPipelineLifecycle(hopGui, pipelineGraph, pipelineGraph.getPipelineMeta());
      return bindOrOpen(
          hopGui, store, targetSession, buildPipelineOpenRequest(pipelineGraph, null));
    }
    HopGuiWorkflowGraph workflowGraph = resolveActiveWorkflowGraph(hopGui);
    if (workflowGraph != null && workflowGraph.getWorkflowMeta() != null) {
      attachWorkflowLifecycle(hopGui, workflowGraph, workflowGraph.getWorkflowMeta());
      return bindOrOpen(
          hopGui, store, targetSession, buildWorkflowOpenRequest(workflowGraph, null));
    }
    return null;
  }

  /**
   * Creates a new blank Hop Pipeline using native {@link HopPipelineFileType} APIs and binds an AI
   * session to it without writing any files automatically.
   */
  public static AiAdvisorSession createNewPipelineAndBind(
      HopGui hopGui, AiAdvisorSessionStore store, AiAdvisorSession targetSession)
      throws HopException {
    if (hopGui == null || store == null) {
      return null;
    }
    HopPipelineFileType<PipelineMeta> fileType = new HopPipelineFileType<>();
    IHopFileTypeHandler handler = fileType.newFile(hopGui, hopGui.getVariables());
    if (!(handler instanceof HopGuiPipelineGraph pipelineGraph) || pipelineGraph.isDisposed()) {
      throw new HopException("Failed to open a new pipeline editor tab.");
    }
    attachPipelineLifecycle(hopGui, pipelineGraph, pipelineGraph.getPipelineMeta());
    return bindOrOpen(hopGui, store, targetSession, buildPipelineOpenRequest(pipelineGraph, null));
  }

  private static AiAdvisorSession bindOrOpen(
      HopGui hopGui,
      AiAdvisorSessionStore store,
      AiAdvisorSession targetSession,
      AiAdvisorOpenRequest request) {
    AiAdvisorSession result;
    if (canRebindInPlace(targetSession, request.getArtifact())) {
      clearDefaultUntitled(targetSession);
      store.bindArtifact(
          targetSession,
          request.getAdvisorPluginId(),
          request.getLocation(),
          request.getAreaLabel(),
          request.getArtifact(),
          request.getArtifactKind(),
          request.getArtifactName(),
          request.getTitle(),
          request.getLogSupplier());
      result = targetSession;
    } else {
      result = store.open(request);
    }
    attachLifecycleForSession(hopGui, result);
    return result;
  }

  private static void clearDefaultUntitled(AiAdvisorSession session) {
    if (session != null
        && BaseMessages.getString(PKG, "AiAdvisor.Session.Untitled").equals(session.getTitle())) {
      session.setTitle("");
    }
  }

  private static boolean canRebindInPlace(AiAdvisorSession session, Object newArtifact) {
    if (session == null || newArtifact == null) {
      return false;
    }
    if (session.hasLiveArtifact()) {
      return session.getArtifact() == newArtifact;
    }
    // Preserve transcript separation if the session previously belonged to a closed artifact with
    // conversation history; empty sessions or fresh unbound sessions bind in place.
    return !session.isArtifactClosed() || session.getTurns().isEmpty();
  }

  /** Attaches dispose/rename/filename hooks for whatever graph owns {@code session}'s artifact. */
  public static void attachLifecycleForSession(HopGui hopGui, AiAdvisorSession session) {
    if (hopGui == null || session == null || !session.hasLiveArtifact()) {
      return;
    }
    Object artifact = session.getArtifact();
    if (artifact instanceof PipelineMeta meta) {
      HopGuiPipelineGraph graph = findPipelineGraph(hopGui, meta);
      if (graph != null) {
        attachPipelineLifecycle(hopGui, graph, meta);
        session.setArtifactAliveCheck(createAliveCheck(hopGui, graph));
      }
    } else if (artifact instanceof WorkflowMeta meta) {
      HopGuiWorkflowGraph graph = findWorkflowGraph(hopGui, meta);
      if (graph != null) {
        attachWorkflowLifecycle(hopGui, graph, meta);
        session.setArtifactAliveCheck(createAliveCheck(hopGui, graph));
      }
    }
  }

  public static void attachPipelineLifecycle(
      HopGui hopGui, HopGuiPipelineGraph graph, PipelineMeta meta) {
    if (hopGui == null || graph == null || graph.isDisposed() || meta == null) {
      return;
    }
    AiAdvisorSessionStore store = AiAdvisorSessionStore.get(hopGui);
    attachMetaListeners(
        hopGui,
        graph,
        meta,
        store,
        newName -> {
          String displayName = resolvePipelineDisplayName(meta, meta.getFilename());
          store.syncArtifactRename(meta, displayName);
        },
        newFilename -> {
          String displayName = resolvePipelineDisplayName(meta, newFilename);
          store.syncArtifactRename(meta, displayName);
        });
  }

  public static void attachWorkflowLifecycle(
      HopGui hopGui, HopGuiWorkflowGraph graph, WorkflowMeta meta) {
    if (hopGui == null || graph == null || graph.isDisposed() || meta == null) {
      return;
    }
    AiAdvisorSessionStore store = AiAdvisorSessionStore.get(hopGui);
    attachMetaListeners(
        hopGui,
        graph,
        meta,
        store,
        newName -> {
          String displayName = resolveWorkflowDisplayName(meta, meta.getFilename());
          store.syncArtifactRename(meta, displayName);
        },
        newFilename -> {
          String displayName = resolveWorkflowDisplayName(meta, newFilename);
          store.syncArtifactRename(meta, displayName);
        });
  }

  private static void attachMetaListeners(
      HopGui hopGui,
      Control graphControl,
      AbstractMeta meta,
      AiAdvisorSessionStore store,
      Consumer<String> onNameChange,
      Consumer<String> onFilenameChange) {
    Object marker = graphControl.getData(GRAPH_LIFECYCLE_KEY);
    if (marker instanceof LifecycleTracker existing
        && existing.store == store
        && !existing.cleaned.get()) {
      existing.hookCurrentTabItem();
      return;
    }

    INameChangedListener nameListener = (subject, oldName, newName) -> onNameChange.accept(newName);
    IFilenameChangedListener filenameListener =
        (subject, oldFilename, newFilename) -> onFilenameChange.accept(newFilename);
    meta.addNameChangedListener(nameListener);
    meta.addFilenameChangedListener(filenameListener);

    LifecycleTracker tracker =
        new LifecycleTracker(hopGui, graphControl, meta, store, nameListener, filenameListener);
    graphControl.setData(GRAPH_LIFECYCLE_KEY, tracker);

    DisposeListener graphDisposeListener = event -> tracker.cleanupAndInvalidate();
    graphControl.addDisposeListener(graphDisposeListener);
    tracker.hookCurrentTabItem();
  }

  /** Finds the open {@link HopGuiPipelineGraph} tab backing {@code pipelineMeta}, if alive. */
  public static HopGuiPipelineGraph findPipelineGraph(HopGui hopGui, PipelineMeta pipelineMeta) {
    if (hopGui == null || pipelineMeta == null || isShellDisposed(hopGui)) {
      return null;
    }
    ExplorerPerspective explorer = resolveExplorerPerspective(hopGui);
    if (explorer != null) {
      if (isExplorerDisposed(explorer)) {
        return null;
      }
      List<TabItemHandler> items = explorer.getItems();
      if (items != null) {
        for (TabItemHandler item : items) {
          if (item.getTypeHandler() instanceof HopGuiPipelineGraph graph
              && !graph.isDisposed()
              && graph.getPipelineMeta() == pipelineMeta) {
            return graph;
          }
        }
      }
      IHopFileTypeHandler activeHandler = explorer.getActiveFileTypeHandler();
      if (activeHandler instanceof HopGuiPipelineGraph graph
          && !graph.isDisposed()
          && graph.getPipelineMeta() == pipelineMeta) {
        return graph;
      }
      return null;
    }
    HopGuiPipelineGraph active = HopGui.getActivePipelineGraph();
    if (active != null && !active.isDisposed() && active.getPipelineMeta() == pipelineMeta) {
      return active;
    }
    return null;
  }

  /** Finds the open {@link HopGuiWorkflowGraph} tab backing {@code workflowMeta}, if alive. */
  public static HopGuiWorkflowGraph findWorkflowGraph(HopGui hopGui, WorkflowMeta workflowMeta) {
    if (hopGui == null || workflowMeta == null || isShellDisposed(hopGui)) {
      return null;
    }
    ExplorerPerspective explorer = resolveExplorerPerspective(hopGui);
    if (explorer != null) {
      if (isExplorerDisposed(explorer)) {
        return null;
      }
      List<TabItemHandler> items = explorer.getItems();
      if (items != null) {
        for (TabItemHandler item : items) {
          if (item.getTypeHandler() instanceof HopGuiWorkflowGraph graph
              && !graph.isDisposed()
              && graph.getWorkflowMeta() == workflowMeta) {
            return graph;
          }
        }
      }
      IHopFileTypeHandler activeHandler = explorer.getActiveFileTypeHandler();
      if (activeHandler instanceof HopGuiWorkflowGraph graph
          && !graph.isDisposed()
          && graph.getWorkflowMeta() == workflowMeta) {
        return graph;
      }
      return null;
    }
    HopGuiWorkflowGraph active = HopGui.getActiveWorkflowGraph();
    if (active != null && !active.isDisposed() && active.getWorkflowMeta() == workflowMeta) {
      return active;
    }
    return null;
  }

  /**
   * Verifies that {@code session} is still bound to the exact expected live artifact before
   * validating or applying proposals.
   */
  public static boolean canApplyProposals(
      HopGui hopGui, AiAdvisorSession session, String advisorPluginId, Object expectedArtifact) {
    if (session == null || session.isArtifactClosed()) {
      return false;
    }
    boolean requiresArtifact = advisorRequiresArtifact(advisorPluginId);
    if (requiresArtifact && expectedArtifact != null && expectedArtifact != session.getArtifact()) {
      return false;
    }
    if (!requiresArtifact) {
      return true;
    }
    return session.hasLiveArtifact() && isArtifactGraphAlive(hopGui, session);
  }

  public static boolean isArtifactGraphAlive(HopGui hopGui, AiAdvisorSession session) {
    if (session == null || !session.hasLiveArtifact()) {
      return false;
    }
    if (hopGui == null) {
      return true;
    }
    if (isShellDisposed(hopGui)) {
      return false;
    }
    Object artifact = session.getArtifact();
    if (artifact instanceof PipelineMeta meta) {
      HopGuiPipelineGraph graph = findPipelineGraph(hopGui, meta);
      return graph != null && !graph.isDisposed();
    }
    if (artifact instanceof WorkflowMeta meta) {
      HopGuiWorkflowGraph graph = findWorkflowGraph(hopGui, meta);
      return graph != null && !graph.isDisposed();
    }
    return true;
  }

  private static BooleanSupplier createAliveCheck(HopGui hopGui, Control graphControl) {
    return () -> {
      if (graphControl == null || graphControl.isDisposed() || isShellDisposed(hopGui)) {
        return false;
      }
      ExplorerPerspective explorer = resolveExplorerPerspective(hopGui);
      if (explorer == null) {
        return true;
      }
      if (isExplorerDisposed(explorer)) {
        return false;
      }
      return isGraphPresentInExplorer(explorer, graphControl);
    };
  }

  private static boolean isShellDisposed(HopGui hopGui) {
    return hopGui != null && hopGui.getShell() != null && hopGui.getShell().isDisposed();
  }

  private static boolean isExplorerDisposed(ExplorerPerspective explorer) {
    return explorer.getControl() != null && explorer.getControl().isDisposed();
  }

  private static boolean isGraphPresentInExplorer(
      ExplorerPerspective explorer, Control graphControl) {
    if (explorer == null || graphControl == null || isExplorerDisposed(explorer)) {
      return false;
    }
    List<TabItemHandler> items = explorer.getItems();
    if (items != null) {
      for (TabItemHandler item : items) {
        if (item.getTypeHandler() == graphControl) {
          return true;
        }
      }
    }
    return explorer.getActiveFileTypeHandler() == graphControl;
  }

  private static CTabItem findTabItemForGraph(ExplorerPerspective explorer, Control graphControl) {
    if (explorer == null || graphControl == null) {
      return null;
    }
    List<TabItemHandler> items = explorer.getItems();
    if (items == null) {
      return null;
    }
    for (TabItemHandler item : items) {
      if (item.getTypeHandler() == graphControl) {
        CTabItem tabItem = item.getTabItem();
        return tabItem != null && !tabItem.isDisposed() ? tabItem : null;
      }
    }
    return null;
  }

  private static final class LifecycleTracker {
    private final HopGui hopGui;
    private final Control graphControl;
    private final AbstractMeta meta;
    private final AiAdvisorSessionStore store;
    private final INameChangedListener nameListener;
    private final IFilenameChangedListener filenameListener;
    private final AtomicBoolean cleaned = new AtomicBoolean(false);

    private LifecycleTracker(
        HopGui hopGui,
        Control graphControl,
        AbstractMeta meta,
        AiAdvisorSessionStore store,
        INameChangedListener nameListener,
        IFilenameChangedListener filenameListener) {
      this.hopGui = hopGui;
      this.graphControl = graphControl;
      this.meta = meta;
      this.store = store;
      this.nameListener = nameListener;
      this.filenameListener = filenameListener;
    }

    private void hookCurrentTabItem() {
      if (cleaned.get() || graphControl.isDisposed()) {
        return;
      }
      ExplorerPerspective explorer = resolveExplorerPerspective(hopGui);
      CTabItem tabItem = findTabItemForGraph(explorer, graphControl);
      if (tabItem == null || tabItem.isDisposed()) {
        return;
      }
      if (tabItem.getData(TAB_LIFECYCLE_KEY) == this) {
        return;
      }
      tabItem.setData(TAB_LIFECYCLE_KEY, this);
      tabItem.addDisposeListener(e -> onTabItemDisposed());
    }

    private void onTabItemDisposed() {
      if (cleaned.get()) {
        return;
      }
      ExplorerPerspective explorer = resolveExplorerPerspective(hopGui);
      if (graphControl.isDisposed()
          || (explorer != null && !isGraphPresentInExplorer(explorer, graphControl))) {
        cleanupAndInvalidate();
        return;
      }
      // A tab move / split / detach disposes the old CTabItem while keeping the TabItemHandler in
      // ExplorerPerspective.getItems(). Defer to the next UI tick to see whether the tab moved to
      // a new CTabItem or the shell is tearing down.
      Display display =
          !graphControl.isDisposed()
              ? graphControl.getDisplay()
              : (hopGui != null ? hopGui.getDisplay() : null);
      if (display != null && !display.isDisposed()) {
        display.asyncExec(
            () -> {
              if (cleaned.get()) {
                return;
              }
              ExplorerPerspective currentExplorer = resolveExplorerPerspective(hopGui);
              if (graphControl.isDisposed()
                  || isShellDisposed(hopGui)
                  || (currentExplorer != null
                      && !isGraphPresentInExplorer(currentExplorer, graphControl))) {
                cleanupAndInvalidate();
              } else {
                hookCurrentTabItem();
              }
            });
      }
    }

    private void cleanupAndInvalidate() {
      if (!cleaned.compareAndSet(false, true)) {
        return;
      }
      meta.removeNameChangedListener(nameListener);
      meta.removeFilenameChangedListener(filenameListener);
      if (!graphControl.isDisposed() && graphControl.getData(GRAPH_LIFECYCLE_KEY) == this) {
        graphControl.setData(GRAPH_LIFECYCLE_KEY, null);
      }
      store.invalidateArtifact(meta);
    }
  }

  public static String resolvePipelineDisplayName(PipelineMeta meta, String filename) {
    return resolveMetaDisplayName(meta, filename);
  }

  public static String resolveWorkflowDisplayName(WorkflowMeta meta, String filename) {
    return resolveMetaDisplayName(meta, filename);
  }

  private static String resolveMetaDisplayName(
      org.apache.hop.base.AbstractMeta meta, String filename) {
    if (meta == null) {
      return "";
    }
    String name = Const.NVL(meta.getName(), "");
    if (!Utils.isEmpty(name)) {
      return name;
    }
    if (!Utils.isEmpty(filename)) {
      String base = FilenameUtils.getBaseName(filename);
      if (!Utils.isEmpty(base)) {
        return base;
      }
      return filename;
    }
    return "";
  }

  /**
   * Returns {@code true} if the given advisor plugin requires a bound Hop graph/artifact before a
   * prompt can succeed or proposals can be applied.
   */
  public static boolean advisorRequiresArtifact(String advisorPluginId) {
    return PipelineAiAdvisor.ID.equals(advisorPluginId)
        || WorkflowAiAdvisor.ID.equals(advisorPluginId);
  }
}
