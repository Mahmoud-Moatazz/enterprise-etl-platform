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

/** Structured, safe result envelope returned by {@link DatabaseConnectionDiscoveryService}. */
@Getter
@Builder
public final class DatabaseDiscoveryResult {
  public static final String STATUS_OK = "OK";
  public static final String STATUS_NO_METADATA_PROVIDER = "NO_METADATA_PROVIDER";
  public static final String STATUS_CONNECTION_NOT_FOUND = "CONNECTION_NOT_FOUND";
  public static final String STATUS_CONNECTION_FAILED = "CONNECTION_FAILED";
  public static final String STATUS_TABLE_NOT_FOUND = "TABLE_NOT_FOUND";
  public static final String STATUS_AMBIGUOUS_TABLE = "AMBIGUOUS_TABLE";
  public static final String STATUS_PARTIAL_METADATA = "PARTIAL_METADATA";
  public static final String STATUS_UNSUPPORTED = "UNSUPPORTED";

  private final boolean success;
  private final String status;
  private final String message;
  private final List<DatabaseConnectionInfo> connections;
  private final DatabaseConnectionInfo connection;
  private final String databaseProductName;
  private final String databaseProductVersion;
  private final List<String> catalogs;
  private final List<DatabaseSchemaInfo> schemas;
  private final List<DatabaseTableInfo> tables;
  private final boolean tablesTruncated;
  private final DatabaseTableInfo table;
  private final List<String> limitations;
}
