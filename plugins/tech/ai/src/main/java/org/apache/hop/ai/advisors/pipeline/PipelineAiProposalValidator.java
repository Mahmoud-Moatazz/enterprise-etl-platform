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
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.ai.advisor.AiProposalBatchValidation;
import org.apache.hop.ai.advisor.AiProposalValidation;
import org.apache.hop.ai.engine.AiMetadataProposalSupport;
import org.apache.hop.ai.engine.AiProposalParamSupport;
import org.apache.hop.ai.engine.AiProposalTypes;
import org.apache.hop.ai.engine.AiProposalXmlSupport;
import org.apache.hop.ai.engine.AiTransformConfigSupport;
import org.apache.hop.ai.engine.AiTransformPluginSupport;
import org.apache.hop.core.plugins.PluginRegistry;
import org.apache.hop.core.plugins.TransformPluginType;
import org.apache.hop.core.util.Utils;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.pipeline.PipelineHopMeta;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.pipeline.transform.TransformMeta;

/** Validates AI pipeline proposals and batch graph integrity against the open pipeline. */
public final class PipelineAiProposalValidator {

  private PipelineAiProposalValidator() {}

  public static List<AiProposalValidation> validate(
      PipelineMeta pipelineMeta, List<AiProposal> proposals) {
    return validate(pipelineMeta, proposals, null);
  }

  public static List<AiProposalValidation> validate(
      PipelineMeta pipelineMeta,
      List<AiProposal> proposals,
      IHopMetadataProvider metadataProvider) {
    return validateBatch(pipelineMeta, proposals, metadataProvider).getItemValidations();
  }

  public static AiProposalBatchValidation validateBatch(
      PipelineMeta pipelineMeta, List<AiProposal> proposals) {
    return validateBatch(pipelineMeta, proposals, null);
  }

  public static AiProposalBatchValidation validateBatch(
      PipelineMeta pipelineMeta,
      List<AiProposal> proposals,
      IHopMetadataProvider metadataProvider) {
    AiProposalBatchValidation batch = new AiProposalBatchValidation();
    if (proposals == null || proposals.isEmpty()) {
      return batch;
    }

    int count = proposals.size();
    AiProposalValidation[] results = new AiProposalValidation[count];
    if (pipelineMeta == null) {
      for (int i = 0; i < count; i++) {
        AiProposal proposal = proposals.get(i);
        AiProposalTypes type = AiProposalTypes.of(proposal);
        if (type == null) {
          results[i] = blocked(proposal, "Missing or unknown proposal type");
        } else if (!type.isPipelineType()) {
          results[i] = blocked(proposal, "Not a pipeline proposal type: " + type);
        } else {
          results[i] = blocked(proposal, "No pipeline is open");
        }
      }
      batch.setItemValidations(new ArrayList<>(Arrays.asList(results)));
      batch.getBatchErrors().add("No pipeline is open");
      return batch;
    }

    BatchResolutionState state = new BatchResolutionState(pipelineMeta);
    List<String> batchErrors = new ArrayList<>();
    List<String> batchWarnings = new ArrayList<>();

    // Pass 1: Order-independent resolution of transform additions, deletions, renames, and
    // existing hop deletions so final effective names are known before validating dependents.
    List<Integer> candidateAddIndices = preValidateAddTransforms(proposals, results, state);
    resolveDeleteTransforms(proposals, results, state, batchErrors);
    resolveExistingRenameTransforms(proposals, results, state, batchErrors);
    resolveAddTransformCollisions(proposals, candidateAddIndices, results, state, batchErrors);
    resolveAddedRenameTransforms(proposals, results, state, batchErrors);
    resolveDeletePipelineHops(pipelineMeta, proposals, results, state, batchErrors);

    // Pass 2: Validate hops, configurations, locations, replacements, and other proposals
    // against final effective transform names.
    validateRemainingProposals(
        pipelineMeta, proposals, results, state, metadataProvider, batchErrors);

    // Pass 3: Validate graph connectivity and whole-batch structural integrity.
    validateGraphIntegrity(pipelineMeta, proposals, results, state, batchErrors, batchWarnings);

    int blockedCount = 0;
    for (AiProposalValidation validation : results) {
      if (validation != null && validation.isBlocked()) {
        blockedCount++;
      }
    }
    if (blockedCount > 0 && batchErrors.isEmpty()) {
      batchErrors.add(
          "Proposal batch has "
              + blockedCount
              + " blocked proposal(s) and cannot be partially applied.");
    }

    batch.setItemValidations(new ArrayList<>(Arrays.asList(results)));
    batch.setBatchErrors(deduplicate(batchErrors));
    batch.setBatchWarnings(deduplicate(batchWarnings));
    return batch;
  }

  private static List<Integer> preValidateAddTransforms(
      List<AiProposal> proposals, AiProposalValidation[] results, BatchResolutionState state) {
    List<Integer> candidateIndices = new ArrayList<>();
    for (int i = 0; i < proposals.size(); i++) {
      AiProposal proposal = proposals.get(i);
      if (AiProposalTypes.of(proposal) != AiProposalTypes.ADD_TRANSFORM) {
        continue;
      }
      String name = trim(proposal.parameter("name"));
      String key = key(name);
      AiProposalValidation localValidation = validateAddTransformProperties(proposal, name);
      if (localValidation != null) {
        results[i] = localValidation;
        if (!key.isEmpty()) {
          state.blockedAddedKeys.add(key);
        }
        continue;
      }
      candidateIndices.add(i);
    }
    return candidateIndices;
  }

  private static void resolveDeleteTransforms(
      List<AiProposal> proposals,
      AiProposalValidation[] results,
      BatchResolutionState state,
      List<String> batchErrors) {
    for (int i = 0; i < proposals.size(); i++) {
      AiProposal proposal = proposals.get(i);
      if (AiProposalTypes.of(proposal) != AiProposalTypes.DELETE_TRANSFORM) {
        continue;
      }
      String transformName = trim(proposal.parameter("transformName"));
      if (Utils.isEmpty(transformName)) {
        results[i] = blocked(proposal, "transformName is required");
        continue;
      }
      String k = key(transformName);
      if (!state.existingDisplayNames.containsKey(k)) {
        results[i] = blocked(proposal, "Transform not found: " + transformName);
        continue;
      }
      if (!state.deletedExistingKeys.add(k)) {
        String message = "Duplicate delete for transform: " + transformName;
        results[i] = blocked(proposal, message);
        batchErrors.add(message);
        continue;
      }
      results[i] = ok(proposal);
    }
  }

  private static void resolveExistingRenameTransforms(
      List<AiProposal> proposals,
      AiProposalValidation[] results,
      BatchResolutionState state,
      List<String> batchErrors) {
    for (int i = 0; i < proposals.size(); i++) {
      AiProposal proposal = proposals.get(i);
      if (AiProposalTypes.of(proposal) != AiProposalTypes.RENAME_TRANSFORM) {
        continue;
      }
      String transformName = trim(proposal.parameter("transformName"));
      String newName = trim(proposal.parameter("newName"));
      if (Utils.isEmpty(transformName)) {
        results[i] = blocked(proposal, "transformName is required");
        continue;
      }
      if (Utils.isEmpty(newName)) {
        results[i] = blocked(proposal, "newName is required");
        continue;
      }
      String oldKey = key(transformName);
      String newKey = key(newName);
      if (!state.existingDisplayNames.containsKey(oldKey)
          || state.deletedExistingKeys.contains(oldKey)) {
        // Handled in resolveAddedRenameTransforms (may target an ADD_TRANSFORM or be invalid).
        continue;
      }
      if (state.renamedExistingOldToNew.containsKey(oldKey)
          || state.identityRenamedExistingKeys.contains(oldKey)) {
        String message = "Transform already renamed in this batch: " + transformName;
        results[i] = blocked(proposal, message);
        batchErrors.add(message);
        continue;
      }
      if (oldKey.equals(newKey)) {
        if (state.renameTargetDisplayNames.containsKey(newKey)) {
          String message = "Transform name already exists: " + newName;
          results[i] = blocked(proposal, message);
          batchErrors.add("Duplicate transform name in proposal batch: " + newName);
          continue;
        }
        state.identityRenamedExistingKeys.add(oldKey);
        results[i] = ok(proposal);
        continue;
      }
      boolean collidesOtherSurvivingExisting =
          state.existingDisplayNames.containsKey(newKey)
              && !state.deletedExistingKeys.contains(newKey);
      boolean collidesRenameTarget = state.renameTargetDisplayNames.containsKey(newKey);
      if (collidesOtherSurvivingExisting || collidesRenameTarget) {
        String message = "Transform name already exists: " + newName;
        results[i] = blocked(proposal, message);
        batchErrors.add("Duplicate transform name in proposal batch: " + newName);
        continue;
      }
      state.renamedExistingOldToNew.put(oldKey, newKey);
      state.renameTargetToOriginalExistingKey.put(newKey, oldKey);
      state.renameTargetDisplayNames.put(newKey, newName);
      state.renameOldToTargetDisplayNames.put(oldKey, newName);
      results[i] = ok(proposal);
    }
  }

  private static void resolveAddTransformCollisions(
      List<AiProposal> proposals,
      List<Integer> candidateAddIndices,
      AiProposalValidation[] results,
      BatchResolutionState state,
      List<String> batchErrors) {
    Set<String> survivingUntouchedExisting = state.survivingUntouchedExistingKeys();
    for (int i : candidateAddIndices) {
      AiProposal proposal = proposals.get(i);
      String name = trim(proposal.parameter("name"));
      String key = key(name);
      if (survivingUntouchedExisting.contains(key)) {
        String message = "Transform name already exists: " + name;
        results[i] = blocked(proposal, message);
        state.blockedAddedKeys.add(key);
        batchErrors.add(message);
        continue;
      }
      if (state.renameTargetDisplayNames.containsKey(key)) {
        String message = "Transform name already exists: " + name;
        results[i] = blocked(proposal, message);
        state.blockedAddedKeys.add(key);
        batchErrors.add("Duplicate transform name in proposal batch: " + name);
        continue;
      }
      if (state.validAddedDisplayNames.containsKey(key)) {
        String message = "Duplicate proposed transform name: " + name;
        results[i] = blocked(proposal, message);
        state.blockedAddedKeys.add(key);
        batchErrors.add("Duplicate transform name in proposal batch: " + name);
        continue;
      }
      state.validAddedDisplayNames.put(key, name);
      state.validAddedProposals.put(key, proposal);
      results[i] = ok(proposal);
    }
  }

  private static void resolveAddedRenameTransforms(
      List<AiProposal> proposals,
      AiProposalValidation[] results,
      BatchResolutionState state,
      List<String> batchErrors) {
    Set<String> survivingUntouchedExisting = state.survivingUntouchedExistingKeys();
    for (int i = 0; i < proposals.size(); i++) {
      if (AiProposalTypes.of(proposals.get(i)) != AiProposalTypes.RENAME_TRANSFORM
          || results[i] != null) {
        continue;
      }
      AiProposal proposal = proposals.get(i);
      String transformName = trim(proposal.parameter("transformName"));
      String newName = trim(proposal.parameter("newName"));
      String oldKey = key(transformName);
      String newKey = key(newName);

      if (state.deletedExistingKeys.contains(oldKey)
          && !state.validAddedDisplayNames.containsKey(oldKey)) {
        results[i] = blocked(proposal, "Transform was deleted in this batch: " + transformName);
        continue;
      }
      if (!state.validAddedDisplayNames.containsKey(oldKey)) {
        String reason =
            state.blockedAddedKeys.contains(oldKey)
                ? "Transform failed validation in this batch: " + transformName
                : "Transform not found: " + transformName;
        results[i] = blocked(proposal, reason);
        continue;
      }
      if (state.renamedAddedOldToNew.containsKey(oldKey)
          || state.identityRenamedAddedKeys.contains(oldKey)) {
        String message = "Transform already renamed in this batch: " + transformName;
        results[i] = blocked(proposal, message);
        batchErrors.add(message);
        continue;
      }
      if (oldKey.equals(newKey)) {
        if (state.renameTargetDisplayNames.containsKey(newKey)) {
          String message = "Transform name already exists: " + newName;
          results[i] = blocked(proposal, message);
          batchErrors.add("Duplicate transform name in proposal batch: " + newName);
          continue;
        }
        state.identityRenamedAddedKeys.add(oldKey);
        results[i] = ok(proposal);
        continue;
      }
      boolean collidesExisting = survivingUntouchedExisting.contains(newKey);
      boolean collidesAdded = state.validAddedDisplayNames.containsKey(newKey);
      boolean collidesRenameTarget = state.renameTargetDisplayNames.containsKey(newKey);
      if (collidesExisting || collidesAdded || collidesRenameTarget) {
        String message = "Transform name already exists: " + newName;
        results[i] = blocked(proposal, message);
        batchErrors.add("Duplicate transform name in proposal batch: " + newName);
        continue;
      }
      state.renamedAddedOldToNew.put(oldKey, newKey);
      state.renameTargetToAddedKey.put(newKey, oldKey);
      state.renameTargetDisplayNames.put(newKey, newName);
      state.renameOldToTargetDisplayNames.put(oldKey, newName);
      results[i] = ok(proposal);
    }
  }

  private static void resolveDeletePipelineHops(
      PipelineMeta pipelineMeta,
      List<AiProposal> proposals,
      AiProposalValidation[] results,
      BatchResolutionState state,
      List<String> batchErrors) {
    Set<String> finalKeys = state.finalEffectiveKeys();
    for (int i = 0; i < proposals.size(); i++) {
      AiProposal proposal = proposals.get(i);
      if (AiProposalTypes.of(proposal) != AiProposalTypes.DELETE_PIPELINE_HOP) {
        continue;
      }
      String fromName = trim(proposal.parameter("fromTransform"));
      String toName = trim(proposal.parameter("toTransform"));
      if (Utils.isEmpty(fromName) || Utils.isEmpty(toName)) {
        results[i] = blocked(proposal, "fromTransform and toTransform are required");
        continue;
      }
      String fromKey = key(fromName);
      String toKey = key(toName);
      String unresolvedFrom = state.unresolvedTransformReason("From", fromName, fromKey, finalKeys);
      if (unresolvedFrom != null) {
        results[i] = blocked(proposal, unresolvedFrom);
        batchErrors.add(
            "Invalid hop deletion (" + fromName + " -> " + toName + "): " + unresolvedFrom);
        continue;
      }
      String unresolvedTo = state.unresolvedTransformReason("To", toName, toKey, finalKeys);
      if (unresolvedTo != null) {
        results[i] = blocked(proposal, unresolvedTo);
        batchErrors.add(
            "Invalid hop deletion (" + fromName + " -> " + toName + "): " + unresolvedTo);
        continue;
      }

      String origFromKey = state.survivingOriginalExistingKey(fromKey);
      String origToKey = state.survivingOriginalExistingKey(toKey);
      if (origFromKey == null || origToKey == null) {
        results[i] = blocked(proposal, "Hop not found");
        continue;
      }
      TransformMeta origFrom =
          pipelineMeta.findTransform(state.existingDisplayNames.get(origFromKey));
      TransformMeta origTo = pipelineMeta.findTransform(state.existingDisplayNames.get(origToKey));
      if (origFrom == null
          || origTo == null
          || pipelineMeta.findPipelineHop(origFrom, origTo) == null) {
        results[i] = blocked(proposal, "Hop not found");
        continue;
      }
      String origDirected = origFromKey + "->" + origToKey;
      if (!state.deletedOriginalHopKeys.add(origDirected)) {
        String message = "Duplicate hop deletion: " + fromName + " -> " + toName;
        results[i] = blocked(proposal, message);
        batchErrors.add(message);
        continue;
      }
      results[i] = ok(proposal);
    }
  }

  private static void validateRemainingProposals(
      PipelineMeta pipelineMeta,
      List<AiProposal> proposals,
      AiProposalValidation[] results,
      BatchResolutionState state,
      IHopMetadataProvider metadataProvider,
      List<String> batchErrors) {
    Set<String> finalKeys = state.finalEffectiveKeys();
    Set<String> seenBatchHops = new HashSet<>();
    for (int i = 0; i < proposals.size(); i++) {
      if (results[i] != null) {
        continue;
      }
      AiProposal proposal = proposals.get(i);
      AiProposalTypes type = AiProposalTypes.of(proposal);
      if (type == null) {
        results[i] = blocked(proposal, "Missing or unknown proposal type");
        continue;
      }
      if (!type.isPipelineType()) {
        results[i] = blocked(proposal, "Not a pipeline proposal type: " + type);
        continue;
      }
      results[i] =
          switch (type) {
            case ADD_PIPELINE_HOP ->
                validateAddPipelineHop(
                    pipelineMeta, proposal, state, finalKeys, seenBatchHops, batchErrors);
            case SET_TRANSFORM_LOCATION -> validateSetTransformLocation(proposal, state, finalKeys);
            case ADD_PIPELINE_NOTE -> validateAddPipelineNote(proposal);
            case CONFIGURE_TRANSFORM ->
                validateConfigureTransform(pipelineMeta, proposal, state, finalKeys);
            case CLIPBOARD_TRANSFORMS -> validateClipboardTransforms(proposal);
            case REPLACE_TRANSFORM ->
                validateReplaceTransform(pipelineMeta, proposal, state, finalKeys);
            case CLIPBOARD_METADATA, SAVE_METADATA ->
                AiMetadataProposalSupport.validate(proposal, metadataProvider);
            default -> blocked(proposal, "Unsupported proposal type");
          };
    }
  }

  private static AiProposalValidation validateAddTransformProperties(
      AiProposal proposal, String name) {
    String pluginId = proposal.parameter("transformPluginId");
    if (Utils.isEmpty(pluginId)) {
      return blocked(proposal, "transformPluginId is required");
    }
    if (Utils.isEmpty(name)) {
      return blocked(proposal, "name is required");
    }
    if (PluginRegistry.getInstance().findPluginWithId(TransformPluginType.class, pluginId)
        == null) {
      return blocked(proposal, "Unknown transform plugin: " + pluginId);
    }
    if (!AiProposalParamSupport.parseLocation(proposal).isValid()) {
      return blocked(proposal, "locationX and locationY must be integers");
    }
    String xml = AiProposalXmlSupport.xmlParam(proposal);
    if (!Utils.isEmpty(xml)) {
      String xmlError = AiProposalXmlSupport.validatePipelineXml(xml);
      if (xmlError != null) {
        return blocked(proposal, xmlError);
      }
    } else if (AiTransformConfigSupport.hasConfig(proposal)) {
      Object meta = null;
      try {
        meta = AiTransformPluginSupport.loadTransformMeta(pluginId);
      } catch (Exception ignored) {
        // Plugin may not be instantiable in minimal test setups; still validate config JSON.
      }
      String configError = AiTransformConfigSupport.validate(meta, proposal);
      if (configError != null) {
        return blocked(proposal, configError);
      }
    }
    return null;
  }

  private static AiProposalValidation validateConfigureTransform(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      BatchResolutionState state,
      Set<String> finalKeys) {
    String transformName = trim(proposal.parameter("transformName"));
    if (Utils.isEmpty(transformName)) {
      return blocked(proposal, "transformName is required");
    }
    String k = key(transformName);
    String unresolved = state.unresolvedTransformReason(null, transformName, k, finalKeys);
    if (unresolved != null) {
      return blocked(proposal, unresolved);
    }
    if (!AiTransformConfigSupport.hasConfig(proposal)) {
      return blocked(proposal, "No configuration parameters");
    }
    Object meta = state.resolveEffectiveMeta(pipelineMeta, k);
    String configError = AiTransformConfigSupport.validate(meta, proposal);
    if (configError != null) {
      return blocked(proposal, configError);
    }
    return ok(proposal);
  }

  private static AiProposalValidation validateAddPipelineHop(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      BatchResolutionState state,
      Set<String> finalKeys,
      Set<String> seenBatchHops,
      List<String> batchErrors) {
    String fromName = trim(proposal.parameter("fromTransform"));
    String toName = trim(proposal.parameter("toTransform"));
    if (Utils.isEmpty(fromName) || Utils.isEmpty(toName)) {
      String msg = "fromTransform and toTransform are required";
      batchErrors.add("Dangling hop: " + msg);
      return blocked(proposal, msg);
    }
    String fromKey = key(fromName);
    String toKey = key(toName);
    String unresolvedFrom = state.unresolvedTransformReason("From", fromName, fromKey, finalKeys);
    if (unresolvedFrom != null) {
      batchErrors.add("Dangling hop (" + fromName + " -> " + toName + "): " + unresolvedFrom);
      return blocked(proposal, unresolvedFrom);
    }
    String unresolvedTo = state.unresolvedTransformReason("To", toName, toKey, finalKeys);
    if (unresolvedTo != null) {
      batchErrors.add("Dangling hop (" + fromName + " -> " + toName + "): " + unresolvedTo);
      return blocked(proposal, unresolvedTo);
    }
    if (fromKey.equals(toKey)) {
      return blocked(proposal, "Hop cannot connect a transform to itself");
    }
    String enabled = proposal.parameter("enabled");
    if (!Utils.isEmpty(enabled) && !AiProposalParamSupport.isYesNo(enabled)) {
      return blocked(proposal, "enabled must be Y or N");
    }

    String origFromKey = state.survivingOriginalExistingKey(fromKey);
    String origToKey = state.survivingOriginalExistingKey(toKey);
    boolean existingSurvivingHop = false;
    if (origFromKey != null && origToKey != null) {
      String origDirected = origFromKey + "->" + origToKey;
      if (!state.deletedOriginalHopKeys.contains(origDirected)) {
        TransformMeta origFrom =
            pipelineMeta.findTransform(state.existingDisplayNames.get(origFromKey));
        TransformMeta origTo =
            pipelineMeta.findTransform(state.existingDisplayNames.get(origToKey));
        existingSurvivingHop =
            origFrom != null
                && origTo != null
                && pipelineMeta.findPipelineHop(origFrom, origTo) != null;
      }
    }
    if (existingSurvivingHop || !seenBatchHops.add(fromKey + "->" + toKey)) {
      return warning(proposal, "Hop already exists");
    }
    return ok(proposal);
  }

  private static void validateGraphIntegrity(
      PipelineMeta pipelineMeta,
      List<AiProposal> proposals,
      AiProposalValidation[] results,
      BatchResolutionState state,
      List<String> batchErrors,
      List<String> batchWarnings) {
    Set<String> finalNodes = new LinkedHashSet<>(state.finalEffectiveKeys());
    Set<String> proposedNodes = new LinkedHashSet<>(state.finalProposedKeys());

    if (proposedNodes.isEmpty() || finalNodes.size() < 2) {
      return;
    }

    Map<String, Set<String>> adj = new HashMap<>();
    for (String node : finalNodes) {
      adj.put(node, new LinkedHashSet<>());
    }

    int remainingExistingHops = 0;
    for (PipelineHopMeta hop : pipelineMeta.getPipelineHops()) {
      if (hop.getFromTransform() == null || hop.getToTransform() == null) {
        continue;
      }
      String origFrom = key(hop.getFromTransform().getName());
      String origTo = key(hop.getToTransform().getName());
      if (state.deletedExistingKeys.contains(origFrom)
          || state.deletedExistingKeys.contains(origTo)
          || state.deletedOriginalHopKeys.contains(origFrom + "->" + origTo)) {
        continue;
      }
      String finalFrom = state.finalKeyForOriginalExisting(origFrom);
      String finalTo = state.finalKeyForOriginalExisting(origTo);
      if (adj.containsKey(finalFrom) && adj.containsKey(finalTo) && !finalFrom.equals(finalTo)) {
        adj.get(finalFrom).add(finalTo);
        adj.get(finalTo).add(finalFrom);
        remainingExistingHops++;
      }
    }

    int validBatchAddedHops = 0;
    for (int i = 0; i < proposals.size(); i++) {
      AiProposal proposal = proposals.get(i);
      if (AiProposalTypes.of(proposal) != AiProposalTypes.ADD_PIPELINE_HOP) {
        continue;
      }
      if (results[i] == null || results[i].isBlocked()) {
        continue;
      }
      String fk = key(proposal.parameter("fromTransform"));
      String tk = key(proposal.parameter("toTransform"));
      if (adj.containsKey(fk) && adj.containsKey(tk) && !fk.equals(tk)) {
        adj.get(fk).add(tk);
        adj.get(tk).add(fk);
        validBatchAddedHops++;
      }
    }

    if (validBatchAddedHops == 0 && remainingExistingHops == 0) {
      for (int i = 0; i < proposals.size(); i++) {
        AiProposal proposal = proposals.get(i);
        if (AiProposalTypes.of(proposal) != AiProposalTypes.ADD_TRANSFORM
            || results[i] == null
            || results[i].isBlocked()) {
          continue;
        }
        String name = trim(proposal.parameter("name"));
        appendWarning(results[i], "Transform '" + name + "' has no pipeline hops");
      }
      batchWarnings.add("Proposed transforms have no pipeline hops connecting them.");
      return;
    }

    Map<String, Integer> componentOf = computeConnectedComponents(finalNodes, adj);

    for (int i = 0; i < proposals.size(); i++) {
      AiProposal proposal = proposals.get(i);
      if (AiProposalTypes.of(proposal) != AiProposalTypes.ADD_TRANSFORM
          || results[i] == null
          || results[i].isBlocked()) {
        continue;
      }
      String rawName = trim(proposal.parameter("name"));
      String finalKey = state.finalKeyForAdded(key(rawName));
      String displayName = state.displayNameForFinalKey(finalKey, rawName);
      if (adj.getOrDefault(finalKey, Set.of()).isEmpty()) {
        String message =
            "Proposed transform '"
                + displayName
                + "' is disconnected (no hops connect it to the pipeline graph)";
        appendWarning(results[i], message);
        if (validBatchAddedHops > 0) {
          batchErrors.add(message);
        } else {
          batchWarnings.add(message);
        }
      }
    }

    if (validBatchAddedHops > 0) {
      Set<Integer> wiredProposedComponents = new LinkedHashSet<>();
      for (String node : proposedNodes) {
        if (!adj.getOrDefault(node, Set.of()).isEmpty()) {
          Integer comp = componentOf.get(node);
          if (comp != null) {
            wiredProposedComponents.add(comp);
          }
        }
      }
      if (wiredProposedComponents.size() > 1) {
        batchWarnings.add(
            "Proposed transforms form "
                + wiredProposedComponents.size()
                + " independent pipeline branches.");
      } else if (wiredProposedComponents.size() == 1
          && new HashSet<>(componentOf.values()).size() > 1) {
        batchWarnings.add("Proposed transforms form a separate branch from the existing pipeline.");
      }
    }
  }

  private static Map<String, Integer> computeConnectedComponents(
      Set<String> nodes, Map<String, Set<String>> adj) {
    Map<String, Integer> componentOf = new HashMap<>();
    int compId = 0;
    for (String start : nodes) {
      if (componentOf.containsKey(start)) {
        continue;
      }
      Queue<String> queue = new ArrayDeque<>();
      queue.add(start);
      componentOf.put(start, compId);
      while (!queue.isEmpty()) {
        String current = queue.poll();
        for (String neighbor : adj.getOrDefault(current, Set.of())) {
          if (!componentOf.containsKey(neighbor)) {
            componentOf.put(neighbor, compId);
            queue.add(neighbor);
          }
        }
      }
      compId++;
    }
    return componentOf;
  }

  private static AiProposalValidation validateSetTransformLocation(
      AiProposal proposal, BatchResolutionState state, Set<String> finalKeys) {
    String transformName = trim(proposal.parameter("transformName"));
    if (Utils.isEmpty(transformName)) {
      return blocked(proposal, "transformName is required");
    }
    String unresolved =
        state.unresolvedTransformReason(null, transformName, key(transformName), finalKeys);
    if (unresolved != null) {
      return blocked(proposal, unresolved);
    }
    if (!AiProposalParamSupport.parseLocation(proposal).isValid()) {
      return blocked(proposal, "locationX and locationY must be integers");
    }
    return ok(proposal);
  }

  private static AiProposalValidation validateClipboardTransforms(AiProposal proposal) {
    String xml = AiProposalXmlSupport.xmlParam(proposal);
    String error = AiProposalXmlSupport.validatePipelineXml(xml);
    if (error != null) {
      return blocked(proposal, error);
    }
    if (AiProposalXmlSupport.containsSecrets(xml)) {
      return warning(proposal, "XML contains password-like fields");
    }
    return warning(proposal, "Copies XML to the clipboard. Paste on the canvas (Ctrl-V).");
  }

  private static AiProposalValidation validateReplaceTransform(
      PipelineMeta pipelineMeta,
      AiProposal proposal,
      BatchResolutionState state,
      Set<String> finalKeys) {
    String transformName = trim(proposal.parameter("transformName"));
    if (Utils.isEmpty(transformName)) {
      return blocked(proposal, "transformName is required");
    }
    String k = key(transformName);
    String unresolved = state.unresolvedTransformReason(null, transformName, k, finalKeys);
    if (unresolved != null) {
      return blocked(proposal, unresolved);
    }
    String xml = AiProposalXmlSupport.xmlParam(proposal);
    String error = AiProposalXmlSupport.validatePipelineXml(xml);
    if (error != null) {
      return blocked(proposal, error);
    }
    String expectedPluginId = state.resolveEffectivePluginId(pipelineMeta, k);
    try {
      List<String> ids = AiProposalXmlSupport.transformPluginIds(xml);
      if (!ids.isEmpty()
          && !Utils.isEmpty(expectedPluginId)
          && !expectedPluginId.equals(ids.get(0))) {
        return blocked(
            proposal,
            "XML plugin id "
                + ids.get(0)
                + " does not match existing transform "
                + expectedPluginId);
      }
    } catch (Exception e) {
      return blocked(proposal, "Invalid transform XML");
    }
    if (AiProposalXmlSupport.containsSecrets(xml)) {
      return warning(proposal, "Replaces transform XML; payload contains password-like fields");
    }
    return warning(proposal, "Replaces the configuration of " + transformName);
  }

  private static AiProposalValidation validateAddPipelineNote(AiProposal proposal) {
    if (Utils.isEmpty(proposal.parameter("text"))) {
      return blocked(proposal, "text is required");
    }
    if (!AiProposalParamSupport.parseLocation(proposal).isValid()) {
      return blocked(proposal, "locationX and locationY must be integers");
    }
    return ok(proposal);
  }

  private static void appendWarning(AiProposalValidation validation, String warningMessage) {
    if (validation == null || Utils.isEmpty(warningMessage)) {
      return;
    }
    if (Utils.isEmpty(validation.getWarning())) {
      validation.setWarning(warningMessage);
    } else if (!validation.getWarning().contains(warningMessage)) {
      validation.setWarning(validation.getWarning() + "; " + warningMessage);
    }
  }

  private static AiProposalValidation ok(AiProposal proposal) {
    return validation(proposal, false, null, null);
  }

  private static AiProposalValidation warning(AiProposal proposal, String message) {
    return validation(proposal, false, null, message);
  }

  private static AiProposalValidation blocked(AiProposal proposal, String message) {
    return validation(proposal, true, message, null);
  }

  private static AiProposalValidation validation(
      AiProposal proposal, boolean blocked, String reason, String warning) {
    AiProposalValidation result = new AiProposalValidation();
    result.setProposalId(proposal != null ? proposal.getId() : null);
    result.setBlocked(blocked);
    result.setReason(reason);
    result.setWarning(warning);
    return result;
  }

  private static List<String> deduplicate(List<String> messages) {
    return new ArrayList<>(new LinkedHashSet<>(messages));
  }

  private static String trim(String value) {
    return value == null ? "" : value.trim();
  }

  private static String key(String value) {
    return trim(value).toLowerCase(Locale.ROOT);
  }

  private static final class BatchResolutionState {
    private final Map<String, String> existingDisplayNames = new LinkedHashMap<>();
    private final Set<String> deletedExistingKeys = new LinkedHashSet<>();
    private final Map<String, String> renamedExistingOldToNew = new LinkedHashMap<>();
    private final Set<String> identityRenamedExistingKeys = new LinkedHashSet<>();
    private final Map<String, String> renameTargetToOriginalExistingKey = new LinkedHashMap<>();

    private final Map<String, String> validAddedDisplayNames = new LinkedHashMap<>();
    private final Map<String, AiProposal> validAddedProposals = new LinkedHashMap<>();
    private final Set<String> blockedAddedKeys = new LinkedHashSet<>();
    private final Map<String, String> renamedAddedOldToNew = new LinkedHashMap<>();
    private final Set<String> identityRenamedAddedKeys = new LinkedHashSet<>();
    private final Map<String, String> renameTargetToAddedKey = new LinkedHashMap<>();

    private final Map<String, String> renameTargetDisplayNames = new LinkedHashMap<>();
    private final Map<String, String> renameOldToTargetDisplayNames = new LinkedHashMap<>();
    private final Set<String> deletedOriginalHopKeys = new HashSet<>();

    private BatchResolutionState(PipelineMeta pipelineMeta) {
      for (TransformMeta transform : pipelineMeta.getTransforms()) {
        if (!Utils.isEmpty(transform.getName())) {
          existingDisplayNames.put(key(transform.getName()), transform.getName().trim());
        }
      }
    }

    private Set<String> survivingUntouchedExistingKeys() {
      Set<String> keys = new LinkedHashSet<>(existingDisplayNames.keySet());
      keys.removeAll(deletedExistingKeys);
      keys.removeAll(renamedExistingOldToNew.keySet());
      return keys;
    }

    private Set<String> finalEffectiveKeys() {
      Set<String> keys = new LinkedHashSet<>(survivingUntouchedExistingKeys());
      for (String addedKey : validAddedDisplayNames.keySet()) {
        if (!renamedAddedOldToNew.containsKey(addedKey)) {
          keys.add(addedKey);
        }
      }
      keys.addAll(renameTargetDisplayNames.keySet());
      return keys;
    }

    private Set<String> finalProposedKeys() {
      Set<String> keys = new LinkedHashSet<>();
      for (String addedKey : validAddedDisplayNames.keySet()) {
        keys.add(finalKeyForAdded(addedKey));
      }
      return keys;
    }

    private String finalKeyForOriginalExisting(String origKey) {
      return renamedExistingOldToNew.getOrDefault(origKey, origKey);
    }

    private String finalKeyForAdded(String addedKey) {
      return renamedAddedOldToNew.getOrDefault(addedKey, addedKey);
    }

    private String survivingOriginalExistingKey(String finalKey) {
      if (survivingUntouchedExistingKeys().contains(finalKey)) {
        return finalKey;
      }
      return renameTargetToOriginalExistingKey.get(finalKey);
    }

    private String addedSourceKey(String finalKey) {
      if (validAddedDisplayNames.containsKey(finalKey)
          && !renamedAddedOldToNew.containsKey(finalKey)) {
        return finalKey;
      }
      return renameTargetToAddedKey.get(finalKey);
    }

    private String unresolvedTransformReason(
        String rolePrefix, String rawName, String k, Set<String> finalKeys) {
      if (finalKeys.contains(k)) {
        return null;
      }
      String renamedTarget = renameOldToTargetDisplayNames.get(k);
      if (renamedTarget != null) {
        String subject =
            rolePrefix != null
                ? rolePrefix + " transform '" + rawName + "'"
                : "Transform '" + rawName + "'";
        return subject + " was renamed to '" + renamedTarget + "'; use the final transform name";
      }
      if (deletedExistingKeys.contains(k)) {
        String subject =
            rolePrefix != null
                ? rolePrefix + " transform '" + rawName + "'"
                : "Transform '" + rawName + "'";
        return subject + " was deleted in this batch";
      }
      if (blockedAddedKeys.contains(k)) {
        return rolePrefix != null
            ? rolePrefix + " transform failed validation in this batch: " + rawName
            : "Transform failed validation in this batch: " + rawName;
      }
      return rolePrefix != null
          ? rolePrefix + " transform not found: " + rawName
          : "Transform not found: " + rawName;
    }

    private String displayNameForFinalKey(String finalKey, String fallback) {
      if (renameTargetDisplayNames.containsKey(finalKey)) {
        return renameTargetDisplayNames.get(finalKey);
      }
      if (validAddedDisplayNames.containsKey(finalKey)) {
        return validAddedDisplayNames.get(finalKey);
      }
      if (existingDisplayNames.containsKey(finalKey)) {
        return existingDisplayNames.get(finalKey);
      }
      return fallback;
    }

    private Object resolveEffectiveMeta(PipelineMeta pipelineMeta, String finalKey) {
      String addedKey = addedSourceKey(finalKey);
      if (addedKey != null) {
        AiProposal addProposal = validAddedProposals.get(addedKey);
        if (addProposal == null) {
          return null;
        }
        String xml = AiProposalXmlSupport.xmlParam(addProposal);
        if (!Utils.isEmpty(xml)) {
          try {
            return AiProposalXmlSupport.parseFirstTransform(xml, pipelineMeta.getMetadataProvider())
                .getTransform();
          } catch (Exception ignored) {
            return null;
          }
        }
        String pluginId = addProposal.parameter("transformPluginId");
        try {
          return AiTransformPluginSupport.loadTransformMeta(pluginId);
        } catch (Exception ignored) {
          return null;
        }
      }
      String origKey = survivingOriginalExistingKey(finalKey);
      if (origKey != null) {
        TransformMeta existing = pipelineMeta.findTransform(existingDisplayNames.get(origKey));
        return existing != null ? existing.getTransform() : null;
      }
      return null;
    }

    private String resolveEffectivePluginId(PipelineMeta pipelineMeta, String finalKey) {
      String addedKey = addedSourceKey(finalKey);
      if (addedKey != null) {
        AiProposal addProposal = validAddedProposals.get(addedKey);
        return addProposal != null ? addProposal.parameter("transformPluginId") : null;
      }
      String origKey = survivingOriginalExistingKey(finalKey);
      if (origKey != null) {
        TransformMeta existing = pipelineMeta.findTransform(existingDisplayNames.get(origKey));
        return existing != null ? existing.getTransformPluginId() : null;
      }
      return null;
    }
  }
}
