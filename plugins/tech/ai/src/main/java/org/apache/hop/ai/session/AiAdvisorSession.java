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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import lombok.Getter;
import lombok.Setter;
import org.apache.hop.ai.advisor.AiAdvisorLocations;
import org.apache.hop.ai.advisor.AiAdvisorMetadataSelection;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.ai.advisor.IAiAdvisor;
import org.apache.hop.ai.engine.AiProposalPreview;
import org.apache.hop.core.Const;
import org.apache.hop.core.util.Utils;

/**
 * One advisory conversation. Lives in {@link AiAdvisorSessionStore} so perspective, dialog and dock
 * hosts share the same sessions.
 */
@Getter
@Setter
public class AiAdvisorSession {

  public static final int MAX_HISTORY_TURNS = 6;

  private final String id = UUID.randomUUID().toString();
  private String title = "";
  private String advisorPluginId = "";
  private String scenarioId = "";
  private String providerName = "";
  private String location = AiAdvisorLocations.PERSPECTIVE;
  private String areaLabel = "";
  private String artifactName = "";
  private String artifactKind = "";
  private String focusNodeName = "";
  private Object artifact;
  private Supplier<String> logSupplier;
  private Map<String, Boolean> inclusions = new LinkedHashMap<>();
  private List<AiAdvisorMetadataSelection> metadataSelections = new ArrayList<>();
  private Map<String, Object> attributes = new LinkedHashMap<>();
  private Map<String, List<String>> inclusionSelections = new LinkedHashMap<>();
  private final List<AiAdvisorTurn> turns = new ArrayList<>();
  private final List<String> pendingAppliedSummaries = new ArrayList<>();
  private volatile String statusMessage = "";
  private volatile boolean working;
  private volatile boolean cancelled;
  private volatile Thread workerThread;
  private volatile String activeRequestId;
  private boolean artifactClosed;
  private String closedArtifactName = "";
  private transient BooleanSupplier artifactAliveCheck;

  public boolean hasLiveArtifact() {
    if (artifactClosed || artifact == null) {
      return false;
    }
    if (artifactAliveCheck != null && !artifactAliveCheck.getAsBoolean()) {
      invalidateArtifact();
      return false;
    }
    return true;
  }

  public boolean invalidateArtifact() {
    boolean changed = artifact != null || !artifactClosed || logSupplier != null;
    if (Utils.isEmpty(closedArtifactName) && !Utils.isEmpty(artifactName)) {
      closedArtifactName = artifactName;
    }
    artifact = null;
    logSupplier = null;
    artifactAliveCheck = null;
    artifactClosed = true;
    return changed;
  }

  public void bindArtifact(
      String advisorPluginId,
      String location,
      String areaLabel,
      Object artifact,
      String artifactKind,
      String artifactName,
      String title,
      Supplier<String> logSupplier) {
    String previousArtifactName = this.artifactName;
    this.advisorPluginId = Const.NVL(advisorPluginId, "");
    if (!Utils.isEmpty(location)) {
      this.location = location;
    }
    this.areaLabel = Const.NVL(areaLabel, "");
    this.artifact = artifact;
    this.artifactKind = Const.NVL(artifactKind, "");
    this.artifactName = Const.NVL(artifactName, "");
    this.logSupplier = logSupplier;
    this.artifactClosed = false;
    this.closedArtifactName = "";
    this.artifactAliveCheck = null;
    if (Utils.isEmpty(this.title) || Objects.equals(this.title, previousArtifactName)) {
      this.title = Const.NVL(title, this.artifactName);
    }
  }

  public boolean syncArtifactRename(String newArtifactName) {
    String normalized = Const.NVL(newArtifactName, "");
    boolean changed = false;
    String oldArtifactName = Const.NVL(this.artifactName, "");
    if (!Objects.equals(oldArtifactName, normalized)) {
      this.artifactName = normalized;
      changed = true;
      if (Utils.isEmpty(this.title) || Objects.equals(this.title, oldArtifactName)) {
        this.title = normalized;
      }
    }
    return changed;
  }

  public boolean isEmpty() {
    return turns.isEmpty();
  }

  public void addTurn(AiAdvisorTurn turn) {
    turns.add(turn);
  }

  public synchronized String beginRequest(AiAdvisorTurn turn) {
    String requestId = java.util.UUID.randomUUID().toString();
    beginRequest(requestId, turn);
    return requestId;
  }

  public synchronized void beginRequest(String requestId, AiAdvisorTurn turn) {
    this.activeRequestId = requestId;
    this.cancelled = false;
    this.working = true;
    this.statusMessage = "Sending…";
    if (turn != null) {
      turn.setRequestId(requestId);
      turn.setRequestState(AiAdvisorTurn.RequestState.WORKING);
      turn.setErrorMessage(null);
    }
  }

  public boolean isCancelledFor(String requestId) {
    if (cancelled) {
      return true;
    }
    String current = activeRequestId;
    return requestId != null && current != null && !requestId.equals(current);
  }

  public synchronized boolean completeRequestSuccess(
      String requestId, AiAdvisorTurn turn, org.apache.hop.ai.advisor.AiAdvisorResponse response) {
    return completeRequestSuccess(requestId, turn, response, "");
  }

  public synchronized boolean completeRequestSuccess(
      String requestId,
      AiAdvisorTurn turn,
      org.apache.hop.ai.advisor.AiAdvisorResponse response,
      String statusMessage) {
    if (!matchesActiveOrUnbound(requestId)) {
      return false;
    }
    this.working = false;
    this.workerThread = null;
    this.cancelled = false;
    if (turn != null && response != null) {
      turn.setAssistantAdvice(response.getMarkdownAdvice());
      turn.setProposals(
          response.getProposals() == null
              ? new ArrayList<>()
              : new ArrayList<>(response.getProposals()));
      turn.setProposalParseErrors(
          response.getProposalParseErrors() == null
              ? new ArrayList<>()
              : new ArrayList<>(response.getProposalParseErrors()));
      turn.setProposalBlockPresent(response.isProposalBlockPresent());
      turn.setInputTokenCount(response.getInputTokenCount());
      turn.setOutputTokenCount(response.getOutputTokenCount());
      turn.setDurationMs(response.getDurationMs());
      turn.setFinishReason(response.getFinishReason());
      turn.setErrorMessage(null);
      turn.setRequestState(AiAdvisorTurn.RequestState.SUCCESS);
    }
    this.statusMessage = Const.NVL(statusMessage, "");
    return true;
  }

  public synchronized boolean completeRequestFailure(
      String requestId, AiAdvisorTurn turn, String errorMessage) {
    return completeRequestFailure(requestId, turn, errorMessage, errorMessage);
  }

  public synchronized boolean completeRequestFailure(
      String requestId, AiAdvisorTurn turn, String errorMessage, String statusMessage) {
    if (!matchesActiveOrUnbound(requestId)) {
      return false;
    }
    this.working = false;
    this.workerThread = null;
    this.cancelled = false;
    this.statusMessage = Const.NVL(statusMessage, "");
    if (turn != null) {
      turn.setErrorMessage(errorMessage);
      turn.setRequestState(AiAdvisorTurn.RequestState.FAILED);
    }
    return true;
  }

  public synchronized void attachWorkerThread(String requestId, Thread thread) {
    if (requestId != null && requestId.equals(activeRequestId) && working) {
      this.workerThread = thread;
      if (cancelled && thread != null) {
        thread.interrupt();
      }
    }
  }

  public synchronized boolean completeRequestCancelled(String requestId, AiAdvisorTurn turn) {
    return completeRequestCancelled(requestId, turn, "");
  }

  public synchronized boolean completeRequestCancelled(
      String requestId, AiAdvisorTurn turn, String statusMessage) {
    if (!matchesActiveOrUnbound(requestId)) {
      return false;
    }
    this.working = false;
    this.workerThread = null;
    this.cancelled = false;
    this.statusMessage = Const.NVL(statusMessage, "");
    if (turn != null) {
      turn.setErrorMessage(null);
      turn.setRequestState(AiAdvisorTurn.RequestState.CANCELLED);
    }
    return true;
  }

  private boolean matchesActiveOrUnbound(String requestId) {
    return requestId == null || activeRequestId == null || requestId.equals(activeRequestId);
  }

  public void requestCancel() {
    cancelled = true;
    Thread thread = workerThread;
    if (thread != null) {
      thread.interrupt();
    }
  }

  public void clearTurns() {
    turns.clear();
    pendingAppliedSummaries.clear();
    statusMessage = "";
  }

  public List<String> consumePendingAppliedSummaries() {
    List<String> copy = List.copyOf(pendingAppliedSummaries);
    pendingAppliedSummaries.clear();
    return copy;
  }

  public void recordApplied(AiAdvisorTurn turn, List<AiProposal> applied) {
    recordApplied(turn, applied, null);
  }

  public void recordApplied(AiAdvisorTurn turn, List<AiProposal> applied, IAiAdvisor advisor) {
    if (applied == null || applied.isEmpty()) {
      return;
    }
    List<String> summaries = new ArrayList<>();
    for (AiProposal proposal : applied) {
      summaries.add(
          advisor != null
              ? advisor.summarizeApplied(proposal)
              : AiProposalPreview.appliedSummary(proposal));
    }
    pendingAppliedSummaries.addAll(summaries);
    if (turn != null) {
      turn.getAppliedSummaries().addAll(summaries);
    }
  }

  public String areaLabel() {
    if (areaLabel != null && !areaLabel.isBlank()) {
      return areaLabel;
    }
    return "General";
  }

  public String displayTitle() {
    if (title != null && !title.isBlank()) {
      return title;
    }
    if (artifactName != null && !artifactName.isBlank()) {
      return artifactName;
    }
    return "New session";
  }
}
