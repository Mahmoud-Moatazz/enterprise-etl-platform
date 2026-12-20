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

package org.apache.hop.ai.discovery;

import java.util.List;
import lombok.Builder;
import lombok.Getter;

/** Detailed read-only metadata inspection report for a single registered transform plugin. */
@Getter
@Builder
public final class TransformInspectionResult {
  public static final String STATUS_FULL_METADATA = "FULL_METADATA";
  public static final String STATUS_IO_ONLY_NO_FIELDS = "IO_ONLY_NO_FIELDS";
  public static final String STATUS_NOT_FOUND = "NOT_FOUND";
  public static final String STATUS_LOAD_FAILED = "LOAD_FAILED";

  private final boolean found;
  private final String requestedPluginId;
  private final TransformCatalogEntry entry;
  private final TransformIoCapability io;
  private final List<TransformFieldSpec> fields;
  private final String inspectionStatus;
  private final List<String> limitations;
}
