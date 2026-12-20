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

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.ai.advisor.AiProposalBatchValidation;
import org.apache.hop.ai.advisor.AiProposalValidation;
import org.apache.hop.core.util.Utils;
import org.apache.hop.i18n.BaseMessages;
import org.apache.hop.ui.core.FormDataBuilder;
import org.apache.hop.ui.core.PropsUi;
import org.apache.hop.ui.core.gui.WindowProperty;
import org.apache.hop.ui.pipeline.transform.BaseTransformDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;

/** Review and selectively apply AI-proposed pipeline or workflow graph changes. */
public class AiAdvisorProposalReviewDialog {

  private static final Class<?> PKG = AiAdvisorPerspective.class;
  private static final String BLOCKED_ITEM_KEY = "blocked";

  private final Shell parent;
  private final List<AiProposal> proposals;
  private final AiProposalBatchValidation batchValidation;
  private final List<AiProposalValidation> validations;
  private final Function<AiProposal, String> previewFn;
  private final Function<List<AiProposal>, AiProposalBatchValidation> subsetValidator;
  private Shell shell;
  private Table wProposals;
  private Text wDiagnostics;
  private Label wlSelectionStatus;
  private Text wPreview;
  private Button wApply;
  private boolean applied;
  private List<AiProposal> selectedProposals = List.of();

  public AiAdvisorProposalReviewDialog(
      Shell parent,
      List<AiProposal> proposals,
      List<AiProposalValidation> validations,
      Function<AiProposal, String> previewFn) {
    this(
        parent,
        proposals,
        new AiProposalBatchValidation(
            validations != null ? new ArrayList<>(validations) : new ArrayList<>(),
            new ArrayList<>(),
            new ArrayList<>()),
        previewFn,
        null);
  }

  public AiAdvisorProposalReviewDialog(
      Shell parent,
      List<AiProposal> proposals,
      AiProposalBatchValidation batchValidation,
      Function<AiProposal, String> previewFn) {
    this(parent, proposals, batchValidation, previewFn, null);
  }

  public AiAdvisorProposalReviewDialog(
      Shell parent,
      List<AiProposal> proposals,
      AiProposalBatchValidation batchValidation,
      Function<AiProposal, String> previewFn,
      Function<List<AiProposal>, AiProposalBatchValidation> subsetValidator) {
    this.parent = parent;
    this.proposals = proposals != null ? proposals : List.of();
    this.batchValidation =
        batchValidation != null ? batchValidation : new AiProposalBatchValidation();
    this.validations =
        this.batchValidation.getItemValidations() != null
            ? this.batchValidation.getItemValidations()
            : List.of();
    this.previewFn = previewFn != null ? previewFn : proposal -> "";
    this.subsetValidator = subsetValidator;
  }

  public boolean open() {
    shell = new Shell(parent, SWT.DIALOG_TRIM | SWT.RESIZE | SWT.MAX);
    PropsUi.setLook(shell);
    shell.setText(BaseMessages.getString(PKG, "AiAdvisorProposalReviewDialog.Title"));
    shell.setLayout(PropsUi.getInstance().createFormLayout());

    int margin = PropsUi.getMargin();
    boolean applyBlocked = isBatchApplyBlocked(batchValidation);
    String diagnosticsText = formatBatchDiagnostics(batchValidation);
    boolean hasDiagnostics = !Utils.isEmpty(diagnosticsText);

    wApply = new Button(shell, SWT.PUSH);
    wApply.setText(BaseMessages.getString(PKG, "AiAdvisorProposalReviewDialog.Apply.Label"));
    wApply.setToolTipText(
        BaseMessages.getString(
            PKG,
            applyBlocked
                ? "AiAdvisorProposalReviewDialog.Apply.Blocked.Tooltip"
                : "AiAdvisorProposalReviewDialog.Apply.Tooltip"));
    wApply.setEnabled(!applyBlocked);
    wApply.addListener(SWT.Selection, e -> applySelected());
    Button wCancel = new Button(shell, SWT.PUSH);
    wCancel.setText(BaseMessages.getString(PKG, "AiAdvisorProposalReviewDialog.Cancel.Label"));
    wCancel.addListener(SWT.Selection, e -> cancel());
    BaseTransformDialog.positionBottomButtons(shell, new Button[] {wApply, wCancel}, margin, null);

    Label wlGit = new Label(shell, SWT.WRAP | SWT.LEFT);
    wlGit.setText(BaseMessages.getString(PKG, "AiAdvisor.GitWarning"));
    wlGit.setToolTipText(BaseMessages.getString(PKG, "AiAdvisor.GitWarning.Tooltip"));
    PropsUi.setLook(wlGit);
    wlGit.setLayoutData(
        new FormDataBuilder().left(0, margin).right(100, -margin).bottom(wApply, -margin).result());

    wlSelectionStatus = new Label(shell, SWT.WRAP | SWT.LEFT);
    wlSelectionStatus.setText("");
    PropsUi.setLook(wlSelectionStatus);
    wlSelectionStatus.setLayoutData(
        new FormDataBuilder().left(0, margin).right(100, -margin).bottom(wlGit, -margin).result());

    Label wlList = new Label(shell, SWT.LEFT);
    wlList.setText(BaseMessages.getString(PKG, "AiAdvisorProposalReviewDialog.Proposals.Label"));
    PropsUi.setLook(wlList);
    wlList.setLayoutData(new FormDataBuilder().left(0, margin).top(0, margin).result());

    wDiagnostics = null;
    if (hasDiagnostics) {
      wDiagnostics =
          new Text(shell, SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL | SWT.READ_ONLY);
      PropsUi.setLook(wDiagnostics);
      wDiagnostics.setText(diagnosticsText);
      if (applyBlocked) {
        AiAdvisorTranscriptPanel.applyRoleLook(wDiagnostics, AiAdvisorTranscriptPanel.Role.ERROR);
      }
      wDiagnostics.setLayoutData(
          new FormDataBuilder()
              .left(0, margin)
              .top(34, 0)
              .bottom(52, 0)
              .right(100, -margin)
              .result());
    }

    Label wlPreview = new Label(shell, SWT.LEFT);
    wlPreview.setText(BaseMessages.getString(PKG, "AiAdvisorProposalReviewDialog.Preview.Label"));
    PropsUi.setLook(wlPreview);
    if (hasDiagnostics) {
      wlPreview.setLayoutData(
          new FormDataBuilder().left(0, margin).top(wDiagnostics, margin).result());
    } else {
      wlPreview.setLayoutData(new FormDataBuilder().left(0, margin).top(34, 0).result());
    }

    wProposals =
        new Table(
            shell,
            SWT.CHECK | SWT.BORDER | SWT.V_SCROLL | SWT.H_SCROLL | SWT.FULL_SELECTION | SWT.MULTI);
    PropsUi.setLook(wProposals);
    wProposals.setHeaderVisible(false);
    wProposals.setLinesVisible(true);
    TableColumn column = new TableColumn(wProposals, SWT.NONE);
    column.setResizable(true);
    column.setWidth(580);
    wProposals.setLayoutData(
        new FormDataBuilder()
            .left(0, margin)
            .top(wlList, margin)
            .right(100, -margin)
            .bottom(hasDiagnostics ? wDiagnostics : wlPreview, -margin)
            .result());

    for (int i = 0; i < proposals.size(); i++) {
      AiProposal proposal = proposals.get(i);
      AiProposalValidation validation = i < validations.size() ? validations.get(i) : null;
      boolean blocked = validation != null && validation.isBlocked();
      TableItem item = new TableItem(wProposals, SWT.NONE);
      item.setText(proposalLabel(proposal, validation));
      item.setChecked(!blocked);
      if (blocked) {
        item.setData(BLOCKED_ITEM_KEY, Boolean.TRUE);
      }
    }
    column.pack();

    wProposals.addListener(
        SWT.Selection,
        e -> {
          if (e.detail == SWT.CHECK) {
            TableItem item = (TableItem) e.item;
            if (item != null && Boolean.TRUE.equals(item.getData(BLOCKED_ITEM_KEY))) {
              item.setChecked(false);
            }
          }
          refreshSelectionState();
        });

    wPreview =
        new Text(shell, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL | SWT.READ_ONLY);
    PropsUi.setLook(wPreview);
    wPreview.setLayoutData(
        new FormDataBuilder()
            .left(0, margin)
            .top(wlPreview, margin)
            .bottom(wlSelectionStatus, -margin)
            .right(100, -margin)
            .result());

    refreshSelectionState();
    BaseTransformDialog.setSize(shell);
    shell.open();
    while (!shell.isDisposed()) {
      if (!parent.getDisplay().readAndDispatch()) {
        parent.getDisplay().sleep();
      }
    }
    return applied;
  }

  public List<AiProposal> getSelectedProposals() {
    return selectedProposals;
  }

  private List<AiProposal> readSelectedFromWidgets() {
    List<AiProposal> selected = new ArrayList<>();
    if (wProposals == null || wProposals.isDisposed()) {
      return selected;
    }
    for (int i = 0; i < wProposals.getItemCount() && i < proposals.size(); i++) {
      TableItem item = wProposals.getItem(i);
      if (item.getChecked()) {
        selected.add(proposals.get(i));
      }
    }
    return selected;
  }

  private void refreshSelectionState() {
    List<AiProposal> selected = readSelectedFromWidgets();
    AiProposalBatchValidation selectionValidation =
        evaluateSelectionValidation(batchValidation, selected, subsetValidator);
    boolean canApply = canApplySelection(batchValidation, selected, selectionValidation);

    wApply.setEnabled(canApply);
    wApply.setToolTipText(
        BaseMessages.getString(
            PKG,
            canApply
                ? "AiAdvisorProposalReviewDialog.Apply.Tooltip"
                : "AiAdvisorProposalReviewDialog.Apply.Blocked.Tooltip"));

    String selectionDiagnostics =
        isBatchApplyBlocked(batchValidation) ? "" : formatBatchDiagnostics(selectionValidation);
    if (wlSelectionStatus != null && !wlSelectionStatus.isDisposed()) {
      wlSelectionStatus.setText(selectionDiagnostics);
      if (!Utils.isEmpty(selectionDiagnostics) && isBatchApplyBlocked(selectionValidation)) {
        AiAdvisorTranscriptPanel.applyRoleLook(
            wlSelectionStatus, AiAdvisorTranscriptPanel.Role.ERROR);
      } else {
        PropsUi.setLook(wlSelectionStatus);
      }
      shell.layout(true, true);
    }

    StringBuilder preview = new StringBuilder();
    if (!Utils.isEmpty(selectionDiagnostics)) {
      preview.append(selectionDiagnostics);
    }
    for (int i = 0; i < selected.size(); i++) {
      if (!preview.isEmpty()) {
        preview.append("\n\n---\n\n");
      }
      preview.append(previewFn.apply(selected.get(i)));
    }
    wPreview.setText(preview.toString());
  }

  private void applySelected() {
    List<AiProposal> selected = readSelectedFromWidgets();
    AiProposalBatchValidation selectionValidation =
        evaluateSelectionValidation(batchValidation, selected, subsetValidator);
    if (!canApplySelection(batchValidation, selected, selectionValidation)) {
      refreshSelectionState();
      return;
    }
    selectedProposals = selected;
    applied = true;
    PropsUi.getInstance().setScreen(new WindowProperty(shell));
    shell.dispose();
  }

  private void cancel() {
    applied = false;
    selectedProposals = List.of();
    shell.dispose();
  }

  static AiProposalBatchValidation evaluateSelectionValidation(
      AiProposalBatchValidation initialBatch,
      List<AiProposal> selected,
      Function<List<AiProposal>, AiProposalBatchValidation> subsetValidator) {
    if (isBatchApplyBlocked(initialBatch)) {
      return initialBatch;
    }
    if (selected == null || selected.isEmpty()) {
      return new AiProposalBatchValidation();
    }
    if (subsetValidator == null) {
      return new AiProposalBatchValidation();
    }
    AiProposalBatchValidation result = subsetValidator.apply(selected);
    return result != null ? result : new AiProposalBatchValidation();
  }

  static boolean canApplySelection(
      AiProposalBatchValidation initialBatch,
      List<AiProposal> selected,
      AiProposalBatchValidation selectionValidation) {
    if (selected == null || selected.isEmpty()) {
      return false;
    }
    if (isBatchApplyBlocked(initialBatch)) {
      return false;
    }
    return !isBatchApplyBlocked(selectionValidation);
  }

  static boolean isBatchApplyBlocked(AiProposalBatchValidation batchValidation) {
    return batchValidation != null && batchValidation.isApplyBlocked();
  }

  static String formatBatchDiagnostics(AiProposalBatchValidation batchValidation) {
    if (batchValidation == null) {
      return "";
    }
    StringBuilder out = new StringBuilder();
    List<String> errors = batchValidation.getBatchErrors();
    if (errors != null && !errors.isEmpty()) {
      out.append(BaseMessages.getString(PKG, "AiAdvisorProposalReviewDialog.Issues.Errors.Label"));
      for (String error : errors) {
        if (!Utils.isEmpty(error)) {
          out.append("\n• ").append(error.trim());
        }
      }
    }
    List<String> warnings = batchValidation.getBatchWarnings();
    if (warnings != null && !warnings.isEmpty()) {
      if (!out.isEmpty()) {
        out.append("\n\n");
      }
      out.append(
          BaseMessages.getString(PKG, "AiAdvisorProposalReviewDialog.Issues.Warnings.Label"));
      for (String warning : warnings) {
        if (!Utils.isEmpty(warning)) {
          out.append("\n• ").append(warning.trim());
        }
      }
    }
    return out.toString();
  }

  static String proposalLabel(AiProposal proposal, AiProposalValidation validation) {
    String description =
        !Utils.isEmpty(proposal.getDescription()) ? proposal.getDescription() : proposal.getType();
    StringBuilder label = new StringBuilder();
    label.append('[').append(proposal.getRiskLevel()).append("] ");
    if (validation != null && validation.isBlocked()) {
      label.append("[BLOCKED] ").append(description);
      if (!Utils.isEmpty(validation.getReason())) {
        label.append(" — ").append(validation.getReason());
      }
    } else if (validation != null && !Utils.isEmpty(validation.getWarning())) {
      label
          .append("[WARNING] ")
          .append(description)
          .append(" (")
          .append(validation.getWarning())
          .append(')');
    } else {
      label.append(description);
    }
    return label.toString();
  }
}
