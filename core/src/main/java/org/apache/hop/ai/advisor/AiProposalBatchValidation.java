/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hop.ai.advisor;

import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Result of validating an entire {@link AiProposal} batch, separating per-item validations,
 * non-blocking warnings, and batch-level structural errors that forbid partial application.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class AiProposalBatchValidation {
  private List<AiProposalValidation> itemValidations = new ArrayList<>();
  private List<String> batchErrors = new ArrayList<>();
  private List<String> batchWarnings = new ArrayList<>();

  public boolean hasBlockedItems() {
    if (itemValidations == null) {
      return false;
    }
    for (AiProposalValidation validation : itemValidations) {
      if (validation != null && validation.isBlocked()) {
        return true;
      }
    }
    return false;
  }

  public boolean isApplyBlocked() {
    return (batchErrors != null && !batchErrors.isEmpty()) || hasBlockedItems();
  }
}
