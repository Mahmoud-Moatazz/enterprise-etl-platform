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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.ai.advisor.AiProposalBatchValidation;
import org.apache.hop.ai.advisor.AiProposalValidation;
import org.apache.hop.ai.engine.AiProposalParamSupport;
import org.apache.hop.ai.engine.AiProposalTypes;
import org.apache.hop.ai.engine.AiProposalXmlSupport;
import org.apache.hop.ai.engine.AiTransformConfigSupport;
import org.apache.hop.ai.engine.AiTransformPluginSupport;
import org.apache.hop.core.NotePadMeta;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.gui.Point;
import org.apache.hop.core.util.Utils;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.pipeline.PipelineHopMeta;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.pipeline.transform.ITransformMeta;
import org.apache.hop.pipeline.transform.TransformMeta;
import org.apache.hop.ui.hopgui.HopGui;

/** Previews and atomically applies validated AI proposals to an open pipeline. */
public final class PipelineAiProposalApplier {

  private PipelineAiProposalApplier() {}

  public static void apply(PipelineMeta pipelineMeta, List<AiProposal> proposals)
      throws HopException {
    apply(pipelineMeta, proposals, null);
  }

  public static void apply(PipelineMeta pipelineMeta, List<AiProposal> proposals, HopGui hopGui)
      throws HopException {
    apply(
        pipelineMeta,
        proposals,
        hopGui,
        pipelineMeta != null ? pipelineMeta.getMetadataProvider() : null);
  }

  public static void apply(
      PipelineMeta pipelineMeta,
      List<AiProposal> proposals,
      HopGui hopGui,
      IHopMetadataProvider metadataProvider)
      throws HopException {
    if (pipelineMeta == null) {
      throw new HopException("No pipeline is open");
    }
    if (proposals == null || proposals.isEmpty()) {
      return;
    }
    IHopMetadataProvider provider =
        metadataProvider != null ? metadataProvider : pipelineMeta.getMetadataProvider();
    AiProposalBatchValidation batchValidation =
        PipelineAiProposalValidator.validateBatch(pipelineMeta, proposals, provider);
    if (batchValidation.isApplyBlocked()) {
      throw new HopException(formatBatchValidationError(batchValidation));
    }

    List<AiProposal> ordered = orderForSafeExecution(pipelineMeta, proposals);
    boolean previousChanged = pipelineMeta.hasChanged();
    Deque<Runnable> rollbackActions = new ArrayDeque<>();
    List<Runnable> undoActions = new ArrayList<>();

    try {
      for (int i = 0; i < ordered.size(); i++) {
        boolean chainUndo = hopGui != null && i < ordered.size() - 1;
        applyOne(
            pipelineMeta,
            ordered.get(i),
            hopGui,
            chainUndo,
            provider,
            rollbackActions,
            undoActions);
      }
      if (hopGui != null) {
        for (Runnable undoAction : undoActions) {
          undoAction.run();
        }
      }
    } catch (HopException | RuntimeException ex) {
      rollback(pipelineMeta, rollbackActions, previousChanged);
      if (ex instanceof HopException hopEx) {
        throw hopEx;
      }
      throw new HopException("Failed to apply proposals cleanly: " + ex.getMessage(), ex);
    }
  }

  /**
   * Aligns execution order with {@link PipelineAiProposalValidator}'s final effective graph:
   *
   * <ol>
   *   <li>{@code DELETE_TRANSFORM} (frees deleted transform names first)
   *   <li>{@code RENAME_TRANSFORM} targeting existing surviving transforms (frees old names)
   *   <li>{@code ADD_TRANSFORM} (introduces new transforms into freed/available namespace)
   *   <li>Remaining {@code RENAME_TRANSFORM} (renames newly added transforms)
   *   <li>{@code DELETE_PIPELINE_HOP} (removes existing hops using final effective names)
   *   <li>{@code CONFIGURE_TRANSFORM}, {@code SET_TRANSFORM_LOCATION}, {@code REPLACE_TRANSFORM}
   *   <li>{@code ADD_PIPELINE_HOP}, {@code ADD_PIPELINE_NOTE}, and any remaining proposals
   * </ol>
   */
  private static List<AiProposal> orderForSafeExecution(
      PipelineMeta pipelineMeta, List<AiProposal> proposals) {
    Set<String> existingKeys = new HashSet<>();
    for (TransformMeta existing : pipelineMeta.getTransforms()) {
      if (!Utils.isEmpty(existing.getName())) {
        existingKeys.add(normalizeKey(existing.getName()));
      }
    }
    Set<String> deletedKeys = new HashSet<>();
    for (AiProposal proposal : proposals) {
      if (AiProposalTypes.of(proposal) == AiProposalTypes.DELETE_TRANSFORM) {
        String name = normalizeKey(proposal.parameter("transformName"));
        if (!name.isEmpty()) {
          deletedKeys.add(name);
        }
      }
    }

    List<AiProposal> deleteTransforms = new ArrayList<>();
    List<AiProposal> renameExisting = new ArrayList<>();
    List<AiProposal> addTransforms = new ArrayList<>();
    List<AiProposal> renameAdded = new ArrayList<>();
    List<AiProposal> deleteHops = new ArrayList<>();
    List<AiProposal> modifyTransforms = new ArrayList<>();
    List<AiProposal> remaining = new ArrayList<>();

    for (AiProposal proposal : proposals) {
      AiProposalTypes type = AiProposalTypes.of(proposal);
      if (type == null) {
        remaining.add(proposal);
        continue;
      }
      switch (type) {
        case DELETE_TRANSFORM -> deleteTransforms.add(proposal);
        case RENAME_TRANSFORM -> {
          String oldKey = normalizeKey(proposal.parameter("transformName"));
          if (existingKeys.contains(oldKey) && !deletedKeys.contains(oldKey)) {
            renameExisting.add(proposal);
          } else {
            renameAdded.add(proposal);
          }
        }
        case ADD_TRANSFORM -> addTransforms.add(proposal);
        case DELETE_PIPELINE_HOP -> deleteHops.add(proposal);
        case CONFIGURE_TRANSFORM, SET_TRANSFORM_LOCATION, REPLACE_TRANSFORM ->
            modifyTransforms.add(proposal);
        default -> remaining.add(proposal);
      }
    }

    List<AiProposal> ordered = new ArrayList<>(proposals.size());
    ordered.addAll(deleteTransforms);
    ordered.addAll(renameExisting);
    ordered.addAll(addTransforms);
    ordered.addAll(renameAdded);
    ordered.addAll(deleteHops);
    ordered.addAll(modifyTransforms);
    ordered.addAll(remaining);
    return ordered;
  }

  private static String normalizeKey(String name) {
    return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
  }

  private static String formatBatchValidationError(AiProposalBatchValidation validation) {
    if (validation.getBatchErrors() != null && !validation.getBatchErrors().isEmpty()) {
      return String.join("; ", validation.getBatchErrors());
    }
    if (validation.getItemValidations() != null) {
      for (AiProposalValidation item : validation.getItemValidations()) {
        if (item != null && item.isBlocked() && !Utils.isEmpty(item.getReason())) {
          return item.getReason();
        }
      }
    }
    return "Proposal batch failed structural integrity validation";
  }

  private static void rollback(
      PipelineMeta pipelineMeta, Deque<Runnable> rollbackActions, boolean previousChanged) {
    while (!rollbackActions.isEmpty()) {
      try {
        rollbackActions.pop().run();
      } catch (Exception ignored) {
        // Best-effort restore of earlier steps.
      }
    }
    pipelineMeta.clearCaches();
    pipelineMeta.setChanged(previousChanged);
  }

  private static void applyOne(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      IHopMetadataProvider metadataProvider,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions)
      throws HopException {
    AiProposalTypes type = AiProposalTypes.of(proposal);
    if (type == null || type.isWorkbenchOwned()) {
      return;
    }
    switch (type) {
      case ADD_TRANSFORM ->
          addTransform(pipelineMeta, proposal, hopGui, chainUndo, rollbackActions, undoActions);
      case DELETE_TRANSFORM ->
          deleteTransform(pipelineMeta, proposal, hopGui, chainUndo, rollbackActions, undoActions);
      case RENAME_TRANSFORM ->
          renameTransform(pipelineMeta, proposal, hopGui, chainUndo, rollbackActions, undoActions);
      case ADD_PIPELINE_HOP ->
          addPipelineHop(pipelineMeta, proposal, hopGui, chainUndo, rollbackActions, undoActions);
      case DELETE_PIPELINE_HOP ->
          deletePipelineHop(
              pipelineMeta, proposal, hopGui, chainUndo, rollbackActions, undoActions);
      case SET_TRANSFORM_LOCATION ->
          setTransformLocation(
              pipelineMeta, proposal, hopGui, chainUndo, rollbackActions, undoActions);
      case ADD_PIPELINE_NOTE ->
          addPipelineNote(pipelineMeta, proposal, hopGui, chainUndo, rollbackActions, undoActions);
      case CONFIGURE_TRANSFORM ->
          configureTransform(
              pipelineMeta, proposal, hopGui, chainUndo, rollbackActions, undoActions);
      case REPLACE_TRANSFORM ->
          replaceTransform(
              pipelineMeta,
              proposal,
              hopGui,
              chainUndo,
              metadataProvider,
              rollbackActions,
              undoActions);
      default -> throw new HopException("Unsupported proposal type: " + type);
    }
  }

  private static void addTransform(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions)
      throws HopException {
    String pluginId = proposal.parameter("transformPluginId");
    String name = proposal.parameter("name").trim();
    AiProposalParamSupport.Location location = AiProposalParamSupport.parseLocation(proposal);
    ITransformMeta meta;
    if (!Utils.isEmpty(AiProposalXmlSupport.xmlParam(proposal))) {
      TransformMeta parsed =
          AiProposalXmlSupport.parseFirstTransform(
              AiProposalXmlSupport.requireXml(proposal), pipelineMeta.getMetadataProvider());
      meta = parsed.getTransform();
      if (Utils.isEmpty(pluginId) && parsed.getTransformPluginId() != null) {
        pluginId = parsed.getTransformPluginId();
      }
    } else {
      meta = AiTransformPluginSupport.loadTransformMeta(pluginId);
    }
    AiTransformConfigSupport.apply(meta, proposal);
    TransformMeta transformMeta = AiTransformPluginSupport.newTransformMeta(pluginId, name, meta);
    transformMeta.setLocation(new Point(location.x(), location.y()));
    pipelineMeta.addTransform(transformMeta);
    rollbackActions.push(
        () -> {
          int idx = pipelineMeta.indexOfTransform(transformMeta);
          if (idx >= 0) {
            pipelineMeta.removeTransform(idx);
          }
        });
    if (hopGui != null) {
      int addedIndex = pipelineMeta.indexOfTransform(transformMeta);
      undoActions.add(
          () ->
              hopGui.undoDelegate.addUndoNew(
                  pipelineMeta,
                  new TransformMeta[] {transformMeta},
                  new int[] {addedIndex},
                  chainUndo));
    }
  }

  private static void deleteTransform(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions)
      throws HopException {
    String transformName = proposal.parameter("transformName");
    TransformMeta transform = requireTransform(pipelineMeta, transformName);
    List<PipelineHopMeta> hopsToRemove = new ArrayList<>();
    List<Integer> hopIndices = new ArrayList<>();
    for (int i = 0; i < pipelineMeta.getPipelineHops().size(); i++) {
      PipelineHopMeta hop = pipelineMeta.getPipelineHop(i);
      if ((hop.getFromTransform() != null && hop.getFromTransform().equals(transform))
          || (hop.getToTransform() != null && hop.getToTransform().equals(transform))) {
        hopsToRemove.add(hop);
        hopIndices.add(i);
      }
    }
    for (int i = hopsToRemove.size() - 1; i >= 0; i--) {
      PipelineHopMeta hop = hopsToRemove.get(i);
      int hopIndex = hopIndices.get(i);
      pipelineMeta.removePipelineHop(hop);
      rollbackActions.push(
          () ->
              pipelineMeta.addPipelineHop(Math.min(hopIndex, pipelineMeta.nrPipelineHops()), hop));
      if (hopGui != null) {
        undoActions.add(
            () ->
                hopGui.undoDelegate.addUndoDelete(
                    pipelineMeta, new PipelineHopMeta[] {hop}, new int[] {hopIndex}, chainUndo));
      }
    }
    int transformIndex = pipelineMeta.indexOfTransform(transform);
    pipelineMeta.removeTransform(transformIndex);
    rollbackActions.push(
        () ->
            pipelineMeta.addTransform(
                Math.min(transformIndex, pipelineMeta.nrTransforms()), transform));
    if (hopGui != null) {
      undoActions.add(
          () ->
              hopGui.undoDelegate.addUndoDelete(
                  pipelineMeta,
                  new TransformMeta[] {transform},
                  new int[] {transformIndex},
                  chainUndo));
    }
  }

  private static void renameTransform(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions)
      throws HopException {
    TransformMeta transform = requireTransform(pipelineMeta, proposal.parameter("transformName"));
    String oldName = transform.getName();
    TransformMeta before = (TransformMeta) transform.clone();
    transform.setName(proposal.parameter("newName").trim());
    rollbackActions.push(
        () -> {
          transform.setName(oldName);
          pipelineMeta.clearCaches();
        });
    if (hopGui != null) {
      int index = pipelineMeta.indexOfTransform(transform);
      undoActions.add(
          () ->
              hopGui.undoDelegate.addUndoChange(
                  pipelineMeta,
                  new TransformMeta[] {before},
                  new TransformMeta[] {transform},
                  new int[] {index},
                  chainUndo));
    }
    pipelineMeta.clearCaches();
    pipelineMeta.setChanged();
  }

  private static void addPipelineHop(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions)
      throws HopException {
    TransformMeta from = requireTransform(pipelineMeta, proposal.parameter("fromTransform"));
    TransformMeta to = requireTransform(pipelineMeta, proposal.parameter("toTransform"));
    PipelineHopMeta hop = new PipelineHopMeta(from, to);
    hop.setEnabled(AiProposalParamSupport.parseEnabled(proposal.parameter("enabled")));
    pipelineMeta.addPipelineHop(hop);
    rollbackActions.push(() -> pipelineMeta.removePipelineHop(hop));
    if (hopGui != null) {
      int hopIndex = pipelineMeta.indexOfPipelineHop(hop);
      undoActions.add(
          () ->
              hopGui.undoDelegate.addUndoNew(
                  pipelineMeta, new PipelineHopMeta[] {hop}, new int[] {hopIndex}, chainUndo));
    }
  }

  private static void deletePipelineHop(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions)
      throws HopException {
    TransformMeta from = requireTransform(pipelineMeta, proposal.parameter("fromTransform"));
    TransformMeta to = requireTransform(pipelineMeta, proposal.parameter("toTransform"));
    PipelineHopMeta hop = pipelineMeta.findPipelineHop(from, to);
    if (hop == null) {
      throw new HopException("Hop not found: " + from.getName() + " -> " + to.getName());
    }
    int hopIndex = pipelineMeta.indexOfPipelineHop(hop);
    pipelineMeta.removePipelineHop(hop);
    rollbackActions.push(
        () -> pipelineMeta.addPipelineHop(Math.min(hopIndex, pipelineMeta.nrPipelineHops()), hop));
    if (hopGui != null) {
      undoActions.add(
          () ->
              hopGui.undoDelegate.addUndoDelete(
                  pipelineMeta, new PipelineHopMeta[] {hop}, new int[] {hopIndex}, chainUndo));
    }
  }

  private static void setTransformLocation(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions)
      throws HopException {
    TransformMeta transform = requireTransform(pipelineMeta, proposal.parameter("transformName"));
    AiProposalParamSupport.Location location = AiProposalParamSupport.parseLocation(proposal);
    Point previous =
        transform.getLocation() == null
            ? new Point(0, 0)
            : new Point(transform.getLocation().x, transform.getLocation().y);
    transform.setLocation(new Point(location.x(), location.y()));
    rollbackActions.push(() -> transform.setLocation(previous));
    if (hopGui != null) {
      int index = pipelineMeta.indexOfTransform(transform);
      Point updatedLocation = new Point(transform.getLocation().x, transform.getLocation().y);
      undoActions.add(
          () ->
              hopGui.undoDelegate.addUndoPosition(
                  pipelineMeta,
                  new TransformMeta[] {transform},
                  new int[] {index},
                  new Point[] {previous},
                  new Point[] {updatedLocation},
                  chainUndo));
    }
    pipelineMeta.setChanged();
  }

  private static void configureTransform(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions)
      throws HopException {
    TransformMeta existing = requireTransform(pipelineMeta, proposal.parameter("transformName"));
    if (existing.getTransform() == null) {
      throw new HopException("Transform has no metadata: " + existing.getName());
    }
    TransformMeta before = (TransformMeta) existing.clone();
    String oldName = existing.getName();
    Point oldLocation =
        existing.getLocation() == null
            ? null
            : new Point(existing.getLocation().x, existing.getLocation().y);
    AiTransformConfigSupport.apply(existing.getTransform(), proposal);
    rollbackActions.push(
        () -> {
          existing.replaceMeta(before);
          existing.setName(oldName);
          if (oldLocation != null) {
            existing.setLocation(oldLocation);
          }
          pipelineMeta.clearCaches();
        });
    if (hopGui != null) {
      int index = pipelineMeta.indexOfTransform(existing);
      undoActions.add(
          () ->
              hopGui.undoDelegate.addUndoChange(
                  pipelineMeta,
                  new TransformMeta[] {before},
                  new TransformMeta[] {existing},
                  new int[] {index},
                  chainUndo));
    }
    pipelineMeta.clearCaches();
    pipelineMeta.setChanged();
  }

  private static void replaceTransform(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      IHopMetadataProvider metadataProvider,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions)
      throws HopException {
    TransformMeta existing = requireTransform(pipelineMeta, proposal.parameter("transformName"));
    TransformMeta parsed =
        AiProposalXmlSupport.parseFirstTransform(
            AiProposalXmlSupport.requireXml(proposal), metadataProvider);
    TransformMeta before = (TransformMeta) existing.clone();
    Point location =
        existing.getLocation() == null
            ? null
            : new Point(existing.getLocation().x, existing.getLocation().y);
    String name = existing.getName();
    existing.replaceMeta(parsed);
    existing.setName(name);
    if (location != null) {
      existing.setLocation(location);
    }
    rollbackActions.push(
        () -> {
          existing.replaceMeta(before);
          existing.setName(name);
          if (location != null) {
            existing.setLocation(location);
          }
          pipelineMeta.clearCaches();
        });
    if (hopGui != null) {
      int index = pipelineMeta.indexOfTransform(existing);
      undoActions.add(
          () ->
              hopGui.undoDelegate.addUndoChange(
                  pipelineMeta,
                  new TransformMeta[] {before},
                  new TransformMeta[] {existing},
                  new int[] {index},
                  chainUndo));
    }
    pipelineMeta.clearCaches();
    pipelineMeta.setChanged();
  }

  private static void addPipelineNote(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      HopGui hopGui,
      boolean chainUndo,
      Deque<Runnable> rollbackActions,
      List<Runnable> undoActions) {
    AiProposalParamSupport.Location location = AiProposalParamSupport.parseLocation(proposal);
    NotePadMeta note = new NotePadMeta();
    note.setNote(proposal.parameter("text").trim());
    note.setLocation(new Point(location.x(), location.y()));
    note.setWidth(
        AiProposalParamSupport.parseOptionalSize(proposal.parameter("width"), note.width));
    note.setHeight(
        AiProposalParamSupport.parseOptionalSize(proposal.parameter("height"), note.getHeight()));
    pipelineMeta.addNote(note);
    rollbackActions.push(
        () -> {
          int noteIdx = pipelineMeta.indexOfNote(note);
          if (noteIdx >= 0) {
            pipelineMeta.removeNote(noteIdx);
          }
        });
    if (hopGui != null) {
      int noteIndex = pipelineMeta.indexOfNote(note);
      undoActions.add(
          () ->
              hopGui.undoDelegate.addUndoNew(
                  pipelineMeta, new NotePadMeta[] {note}, new int[] {noteIndex}, chainUndo));
    }
  }

  private static TransformMeta requireTransform(PipelineMeta pipelineMeta, String name)
      throws HopException {
    TransformMeta transform = pipelineMeta.findTransform(name);
    if (transform == null) {
      throw new HopException("Transform not found: " + name);
    }
    return transform;
  }
}
