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

import org.apache.hop.core.extension.ExtensionPoint;
import org.apache.hop.core.extension.IExtensionPoint;
import org.apache.hop.core.logging.ILogChannel;
import org.apache.hop.core.variables.IVariables;

/**
 * Invalidates the active RAP session's {@link DatabaseMetadataCache} when a database connection is
 * deleted in Hop GUI.
 */
@ExtensionPoint(
    id = "AiDatabaseMetadataCacheOnObjectDeleted",
    extensionPointId = "HopGuiMetadataObjectDeleted",
    description =
        "Invalidates session AI JDBC metadata cache when a database connection is deleted",
    classLoaderGroup = "hop-ai")
public class DatabaseMetadataDeletedExtensionPoint implements IExtensionPoint<Object> {

  @Override
  public void callExtensionPoint(ILogChannel log, IVariables variables, Object object) {
    DatabaseMetadataCacheInvalidationExtensionPoint.invalidateForMetadataObject(object);
  }
}
