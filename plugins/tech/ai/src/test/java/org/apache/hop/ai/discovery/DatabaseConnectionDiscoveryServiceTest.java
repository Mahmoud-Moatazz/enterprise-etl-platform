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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTimeoutException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.database.DatabaseMeta;
import org.apache.hop.core.database.NoneDatabaseMeta;
import org.apache.hop.core.exception.HopDatabaseException;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.metadata.serializer.memory.MemoryMetadataProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class DatabaseConnectionDiscoveryServiceTest {

  @BeforeAll
  static void initHop() throws Exception {
    HopEnvironment.init();
  }

  @Test
  void listsExistingConnectionsSortedWithoutExposingCredentials() throws Exception {
    MemoryMetadataProvider provider = new MemoryMetadataProvider();
    provider
        .getSerializer(DatabaseMeta.class)
        .save(postgresDb("DW_PROD", "dw_db", "dw_user", "s3cr3tDW!"));
    provider
        .getSerializer(DatabaseMeta.class)
        .save(postgresDb("CRM_DB", "crm_db", "crm_user", "s3cr3tCRM!"));

    DatabaseConnectionDiscoveryService service =
        new DatabaseConnectionDiscoveryService(provider, new Variables());

    DatabaseDiscoveryResult result = service.listConnections();
    assertTrue(result.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_OK, result.getStatus());
    assertEquals(2, result.getConnections().size());
    assertEquals("CRM_DB", result.getConnections().get(0).getName());
    assertEquals("DW_PROD", result.getConnections().get(1).getName());
    assertEquals("POSTGRESQL", result.getConnections().get(0).getDatabaseType());
    assertEquals("crm_db", result.getConnections().get(0).getDatabaseName());

    String json = service.toJson(result);
    assertFalse(json.contains("s3cr3tCRM!"));
    assertFalse(json.contains("s3cr3tDW!"));
    assertFalse(json.contains("crm_user"));
    assertFalse(json.contains("dw_user"));
    assertFalse(json.contains("jdbc:postgresql"));
    assertEquals(2, provider.getSerializer(DatabaseMeta.class).listObjectNames().size());
  }

  @Test
  void handlesEmptyCatalogNullProviderAndUnknownConnectionSafely() throws Exception {
    DatabaseConnectionDiscoveryService noProvider =
        new DatabaseConnectionDiscoveryService(null, new Variables());
    DatabaseDiscoveryResult missingProvider = noProvider.listConnections();
    assertFalse(missingProvider.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_NO_METADATA_PROVIDER, missingProvider.getStatus());

    MemoryMetadataProvider emptyProvider = new MemoryMetadataProvider();
    DatabaseConnectionDiscoveryService emptyService =
        new DatabaseConnectionDiscoveryService(emptyProvider, new Variables());
    DatabaseDiscoveryResult emptyList = emptyService.listConnections();
    assertTrue(emptyList.isSuccess());
    assertTrue(emptyList.getConnections().isEmpty());

    DatabaseDiscoveryResult unknownConn =
        emptyService.inspectConnection("MISSING_DB", true, false, null, null, 20);
    assertFalse(unknownConn.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_CONNECTION_NOT_FOUND, unknownConn.getStatus());
    assertTrue(unknownConn.getMessage().contains("does not exist"));
    assertTrue(emptyProvider.getSerializer(DatabaseMeta.class).listObjectNames().isEmpty());
  }

  @Test
  void inspectsConnectionSchemasTablesTruncationAndClosesSession() throws Exception {
    MemoryMetadataProvider provider = new MemoryMetadataProvider();
    provider.getSerializer(DatabaseMeta.class).save(postgresDb("CRM_DB", "crm", "u", "p"));

    AtomicInteger closedCount = new AtomicInteger();
    DatabaseMetaData metaData =
        fakeMetaData(
            "PostgreSQL",
            "16.4",
            List.of("crm"),
            List.of(schemaRow("public", "crm"), schemaRow("sales", "crm")),
            List.of(
                tableRow("crm", "public", "customers", "TABLE"),
                tableRow("crm", "public", "orders", "TABLE"),
                tableRow("crm", "sales", "active_customers", "VIEW")),
            Map.of(),
            Map.of(),
            true);

    DatabaseConnectionDiscoveryService service =
        new DatabaseConnectionDiscoveryService(
            provider,
            new Variables(),
            (meta, vars) -> sessionFor(metaData, new String[] {"TABLE", "VIEW"}, closedCount));

    DatabaseDiscoveryResult result = service.inspectConnection("CRM_DB", true, true, null, null, 2);

    assertTrue(result.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_OK, result.getStatus());
    assertEquals("PostgreSQL", result.getDatabaseProductName());
    assertEquals(2, result.getSchemas().size());
    assertEquals(2, result.getTables().size());
    assertTrue(result.isTablesTruncated());
    assertEquals(Boolean.TRUE, result.getConnection().getAvailable());
    assertEquals(1, closedCount.get());
  }

  @Test
  void inspectsTableColumnsPrimaryKeysHandlesMissingPkAndCaseSensitivity() throws Exception {
    MemoryMetadataProvider provider = new MemoryMetadataProvider();
    provider.getSerializer(DatabaseMeta.class).save(postgresDb("CRM_DB", "crm", "u", "p"));

    AtomicInteger closedCount = new AtomicInteger();
    List<Map<String, Object>> cols =
        List.of(
            columnRow(
                "customer_id",
                Types.BIGINT,
                "int8",
                19,
                0,
                DatabaseMetaData.columnNoNulls,
                1,
                "YES"),
            columnRow(
                "phone_number",
                Types.VARCHAR,
                "varchar",
                32,
                null,
                DatabaseMetaData.columnNullable,
                2,
                "NO"),
            columnRow(
                "credit_limit",
                Types.DECIMAL,
                "numeric",
                12,
                2,
                DatabaseMetaData.columnNullableUnknown,
                3,
                ""));
    DatabaseMetaData metaData =
        fakeMetaData(
            "PostgreSQL",
            "16.4",
            List.of("crm"),
            List.of(schemaRow("public", "crm")),
            List.of(tableRow("crm", "public", "customers", "TABLE")),
            Map.of("public.customers", cols),
            Map.of("public.customers", List.of(pkRow("customer_id", 1, "pk_customers"))),
            true);

    DatabaseConnectionDiscoveryService service =
        new DatabaseConnectionDiscoveryService(
            provider,
            new Variables(),
            (meta, vars) -> sessionFor(metaData, new String[] {"TABLE", "VIEW"}, closedCount));

    DatabaseDiscoveryResult res = service.inspectTable("CRM_DB", "CUSTOMERS", null);
    assertTrue(res.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_OK, res.getStatus());
    assertEquals("public.customers", res.getTable().getQualifiedName());
    assertTrue(res.getTable().isPrimaryKeyMetadataAvailable());
    assertEquals(3, res.getTable().getColumns().size());

    DatabaseColumnInfo idCol = res.getTable().getColumns().get(0);
    assertEquals("customer_id", idCol.getName());
    assertEquals("BIGINT", idCol.getJdbcTypeName());
    assertEquals("int8", idCol.getDatabaseTypeName());
    assertEquals(Boolean.FALSE, idCol.getNullable());
    assertEquals("NOT_NULL", idCol.getNullableStatus());
    assertEquals(Boolean.TRUE, idCol.getPrimaryKey());
    assertEquals(1, idCol.getPrimaryKeySequence());
    assertEquals("pk_customers", idCol.getPrimaryKeyName());
    assertEquals(Boolean.TRUE, idCol.getAutoGenerated());

    DatabaseColumnInfo phoneCol = res.getTable().getColumns().get(1);
    assertEquals(Boolean.FALSE, phoneCol.getPrimaryKey());
    assertEquals(Boolean.FALSE, phoneCol.getAutoGenerated());

    DatabaseColumnInfo limitCol = res.getTable().getColumns().get(2);
    assertNull(limitCol.getNullable());
    assertEquals("UNKNOWN", limitCol.getNullableStatus());
    assertEquals(2, limitCol.getDecimalDigits());
    assertNull(limitCol.getAutoGenerated());
    assertEquals(1, closedCount.get());
  }

  @Test
  void detectsAmbiguousAndMissingTablesAndDoesNotGuessPrimaryKeysWhenUnsupported()
      throws Exception {
    MemoryMetadataProvider provider = new MemoryMetadataProvider();
    provider.getSerializer(DatabaseMeta.class).save(postgresDb("CRM_DB", "crm", "u", "p"));

    AtomicInteger closedCount = new AtomicInteger();
    DatabaseMetaData ambiguousMd =
        fakeMetaData(
            "PostgreSQL",
            "16.4",
            List.of("crm"),
            List.of(schemaRow("sales", "crm"), schemaRow("archive", "crm")),
            List.of(
                tableRow("crm", "sales", "customers", "TABLE"),
                tableRow("crm", "archive", "customers", "TABLE"),
                tableRow("crm", "sales", "empty_tbl", "TABLE")),
            Map.of(
                "sales.customers",
                List.of(
                    columnRow(
                        "customer_id",
                        Types.INTEGER,
                        "int4",
                        10,
                        0,
                        DatabaseMetaData.columnNoNulls,
                        1,
                        "NO"))),
            Map.of(),
            false);

    DatabaseConnectionDiscoveryService service =
        new DatabaseConnectionDiscoveryService(
            provider,
            new Variables(),
            (meta, vars) -> sessionFor(ambiguousMd, new String[] {"TABLE"}, closedCount));

    DatabaseDiscoveryResult ambiguous = service.inspectTable("CRM_DB", "customers", null);
    assertFalse(ambiguous.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_AMBIGUOUS_TABLE, ambiguous.getStatus());
    assertEquals(2, ambiguous.getTables().size());

    DatabaseDiscoveryResult qualified = service.inspectTable("CRM_DB", "sales.customers", null);
    assertTrue(qualified.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_PARTIAL_METADATA, qualified.getStatus());
    assertFalse(qualified.getTable().isPrimaryKeyMetadataAvailable());
    assertNull(
        qualified.getTable().getColumns().get(0).getPrimaryKey(),
        "Must not infer primaryKey=true solely because column name ends with _id");
    assertTrue(
        qualified.getLimitations().stream().anyMatch(l -> l.toLowerCase().contains("primary-key")));

    DatabaseDiscoveryResult emptyCols = service.inspectTable("CRM_DB", "sales.empty_tbl", null);
    assertTrue(emptyCols.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_PARTIAL_METADATA, emptyCols.getStatus());
    assertTrue(emptyCols.getTable().getColumns().isEmpty());

    DatabaseDiscoveryResult missing = service.inspectTable("CRM_DB", "nonexistent_table", null);
    assertFalse(missing.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_TABLE_NOT_FOUND, missing.getStatus());
    assertEquals(4, closedCount.get());
  }

  @Test
  void redactsSecretsInConnectionFailureAndClosesSessionOnException() throws Exception {
    MemoryMetadataProvider provider = new MemoryMetadataProvider();
    provider
        .getSerializer(DatabaseMeta.class)
        .save(postgresDb("CRM_DB", "crm", "crm_secret_user", "TopSecretPw#99"));

    AtomicBoolean closedOnFailure = new AtomicBoolean(false);
    DatabaseConnectionDiscoveryService service =
        new DatabaseConnectionDiscoveryService(
            provider,
            new Variables(),
            (meta, vars) ->
                new DatabaseConnectionDiscoveryService.MetadataSession() {
                  @Override
                  public DatabaseMetaData getDatabaseMetaData() throws HopDatabaseException {
                    throw new HopDatabaseException(
                        new SQLTimeoutException(
                            "FATAL: auth failed for jdbc:postgresql://crm_secret_user:TopSecretPw#99@db.local:5432/crm password=TopSecretPw#99"));
                  }

                  @Override
                  public String[] getTableTypes() {
                    return new String[] {"TABLE"};
                  }

                  @Override
                  public void close() {
                    closedOnFailure.set(true);
                  }
                });

    DatabaseDiscoveryResult failed = service.inspectTable("CRM_DB", "customers", null);
    assertFalse(failed.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_CONNECTION_FAILED, failed.getStatus());
    assertTrue(closedOnFailure.get(), "Session must close even when metadata lookup throws");

    String json = service.toJson(failed);
    assertFalse(json.contains("TopSecretPw#99"));
    assertFalse(json.contains("crm_secret_user"));
  }

  @Test
  void resolvesPostgresCatalogSchemaAndTableFormatsConsistentlyWithInspectConnection()
      throws Exception {
    MemoryMetadataProvider provider = new MemoryMetadataProvider();
    provider
        .getSerializer(DatabaseMeta.class)
        .save(postgresDb("CustomerDB_postgres", "CustomerDB", "u", "p"));

    AtomicInteger closedCount = new AtomicInteger();
    List<Map<String, Object>> cols =
        List.of(
            columnRow(
                "customer_id",
                Types.INTEGER,
                "int4",
                10,
                0,
                DatabaseMetaData.columnNoNulls,
                1,
                "NO"),
            columnRow(
                "email",
                Types.VARCHAR,
                "varchar",
                255,
                null,
                DatabaseMetaData.columnNullable,
                2,
                "NO"));
    DatabaseMetaData pgMetaData =
        fakeMetaData(
            "PostgreSQL",
            "17.3",
            List.of("CustomerDB"),
            List.of(schemaRow("hop_ai_test", "CustomerDB")),
            List.of(
                tableRow("CustomerDB", "hop_ai_test", "customers_raw", "TABLE"),
                tableRow("CustomerDB", "hop_ai_test", "customers_clean", "TABLE")),
            Map.of("hop_ai_test.customers_raw", cols),
            Map.of(
                "hop_ai_test.customers_raw", List.of(pkRow("customer_id", 1, "pk_customers_raw"))),
            true);

    DatabaseConnectionDiscoveryService service =
        new DatabaseConnectionDiscoveryService(
            provider,
            new Variables(),
            (meta, vars) -> sessionFor(pgMetaData, new String[] {"TABLE", "VIEW"}, closedCount));

    DatabaseDiscoveryResult connResult =
        service.inspectConnection("CustomerDB_postgres", true, true, "hop_ai_test", null, 20);
    assertTrue(connResult.isSuccess());
    assertTrue(
        connResult.getTables().stream()
            .anyMatch(
                t ->
                    "CustomerDB".equals(t.getCatalog())
                        && "hop_ai_test".equals(t.getSchema())
                        && "customers_raw".equals(t.getTableName())));

    // 1. Two-part qualified name: hop_ai_test.customers_raw
    DatabaseDiscoveryResult twoPart =
        service.inspectTable("CustomerDB_postgres", "hop_ai_test.customers_raw", null);
    assertVerifiedRawCustomersTable(twoPart);

    // 2. Separate schema and table arguments
    DatabaseDiscoveryResult splitArgs =
        service.inspectTable("CustomerDB_postgres", "customers_raw", "hop_ai_test");
    assertVerifiedRawCustomersTable(splitArgs);

    // 3. Explicit three-part qualifier with exact catalog case
    DatabaseDiscoveryResult threePartExact =
        service.inspectTable("CustomerDB_postgres", "CustomerDB.hop_ai_test.customers_raw", null);
    assertVerifiedRawCustomersTable(threePartExact);

    // 4. Explicit three-part qualifier with different catalog case
    DatabaseDiscoveryResult threePartLower =
        service.inspectTable("CustomerDB_postgres", "customerdb.hop_ai_test.customers_raw", null);
    assertVerifiedRawCustomersTable(threePartLower);

    // Explicit wrong catalog must not accidentally resolve CustomerDB table during retry
    DatabaseDiscoveryResult wrongCatalog =
        service.inspectTable("CustomerDB_postgres", "OtherDB.hop_ai_test.customers_raw", null);
    assertFalse(wrongCatalog.isSuccess());
    assertEquals(DatabaseDiscoveryResult.STATUS_TABLE_NOT_FOUND, wrongCatalog.getStatus());

    // 4 distinct JDBC sessions: inspectConnection, two-part/split (1 hit), three-part case
    // variants (1 hit), and wrong-catalog lookup (TABLE_NOT_FOUND, not cached).
    assertEquals(4, closedCount.get());
  }

  @Test
  void resolvesTablesOnCatalogLessDatabaseWithNullOrEmptyCatalog() throws Exception {
    MemoryMetadataProvider provider = new MemoryMetadataProvider();
    provider.getSerializer(DatabaseMeta.class).save(postgresDb("LOCAL_CATLESS", "local", "u", "p"));

    AtomicInteger closedCount = new AtomicInteger();
    List<Map<String, Object>> cols =
        List.of(
            columnRow(
                "id", Types.INTEGER, "INTEGER", 10, 0, DatabaseMetaData.columnNoNulls, 1, "YES"),
            columnRow(
                "name",
                Types.VARCHAR,
                "TEXT",
                100,
                null,
                DatabaseMetaData.columnNullable,
                2,
                "NO"));
    DatabaseMetaData catlessMd =
        fakeMetaData(
            "SQLite",
            "3.45",
            List.of(),
            List.of(),
            List.of(
                tableRow(null, "", "events_null_cat", "TABLE"),
                tableRow("", "main", "events_empty_cat", "TABLE")),
            Map.of(
                "events_null_cat", cols,
                "main.events_empty_cat", cols),
            Map.of(
                "events_null_cat", List.of(pkRow("id", 1, "pk_events_null")),
                "main.events_empty_cat", List.of(pkRow("id", 1, "pk_events_empty"))),
            true);

    DatabaseConnectionDiscoveryService service =
        new DatabaseConnectionDiscoveryService(
            provider,
            new Variables(),
            (meta, vars) -> sessionFor(catlessMd, new String[] {"TABLE"}, closedCount));

    DatabaseDiscoveryResult nullCat =
        service.inspectTable("LOCAL_CATLESS", "events_null_cat", null);
    assertTrue(nullCat.isSuccess());
    assertEquals(2, nullCat.getTable().getColumns().size());
    assertEquals(Boolean.TRUE, nullCat.getTable().getColumns().get(0).getPrimaryKey());

    DatabaseDiscoveryResult emptyCat =
        service.inspectTable("LOCAL_CATLESS", "main.events_empty_cat", null);
    assertTrue(emptyCat.isSuccess());
    assertEquals("main.events_empty_cat", emptyCat.getTable().getQualifiedName());
    assertEquals(2, emptyCat.getTable().getColumns().size());
    assertEquals(Boolean.TRUE, emptyCat.getTable().getColumns().get(0).getPrimaryKey());
    assertEquals(2, closedCount.get());
  }

  private static void assertVerifiedRawCustomersTable(DatabaseDiscoveryResult result) {
    assertTrue(result.isSuccess(), () -> "Expected success but got: " + result.getMessage());
    assertEquals(DatabaseDiscoveryResult.STATUS_OK, result.getStatus());
    assertNotNull(result.getTable());
    assertEquals("CustomerDB", result.getTable().getCatalog());
    assertEquals("hop_ai_test", result.getTable().getSchema());
    assertEquals("customers_raw", result.getTable().getTableName());
    assertEquals("hop_ai_test.customers_raw", result.getTable().getQualifiedName());
    assertEquals(2, result.getTable().getColumns().size());
    assertEquals("customer_id", result.getTable().getColumns().get(0).getName());
    assertEquals("INTEGER", result.getTable().getColumns().get(0).getJdbcTypeName());
    assertEquals(Boolean.TRUE, result.getTable().getColumns().get(0).getPrimaryKey());
    assertEquals("pk_customers_raw", result.getTable().getColumns().get(0).getPrimaryKeyName());
    assertEquals("email", result.getTable().getColumns().get(1).getName());
    assertEquals(Boolean.FALSE, result.getTable().getColumns().get(1).getPrimaryKey());
  }

  private static DatabaseMeta postgresDb(String name, String dbName, String user, String password) {
    NoneDatabaseMeta backend = new NoneDatabaseMeta();
    backend.setPluginId("POSTGRESQL");
    backend.setPluginName("PostgreSQL");
    backend.setHostname("db.internal");
    backend.setPort("5432");
    backend.setDatabaseName(dbName);
    backend.setUsername(user);
    backend.setPassword(password);
    backend.setAccessType(DatabaseMeta.TYPE_ACCESS_NATIVE);
    DatabaseMeta meta = new DatabaseMeta();
    meta.setIDatabase(backend);
    meta.setName(name);
    return meta;
  }

  private static DatabaseConnectionDiscoveryService.MetadataSession sessionFor(
      DatabaseMetaData metaData, String[] tableTypes, AtomicInteger closeCounter) {
    return new DatabaseConnectionDiscoveryService.MetadataSession() {
      @Override
      public DatabaseMetaData getDatabaseMetaData() {
        return metaData;
      }

      @Override
      public String[] getTableTypes() {
        return tableTypes;
      }

      @Override
      public void close() {
        closeCounter.incrementAndGet();
      }
    };
  }

  private static DatabaseMetaData fakeMetaData(
      String productName,
      String productVersion,
      List<String> catalogs,
      List<Map<String, Object>> schemas,
      List<Map<String, Object>> tables,
      Map<String, List<Map<String, Object>>> columnsByQualifiedTable,
      Map<String, List<Map<String, Object>>> pkByQualifiedTable,
      boolean supportsPk) {
    return (DatabaseMetaData)
        Proxy.newProxyInstance(
            DatabaseMetaData.class.getClassLoader(),
            new Class<?>[] {DatabaseMetaData.class},
            (proxy, method, args) ->
                switch (method.getName()) {
                  case "getDatabaseProductName" -> productName;
                  case "getDatabaseProductVersion" -> productVersion;
                  case "getCatalogs" -> {
                    List<Map<String, Object>> rows = new ArrayList<>();
                    for (String c : catalogs) {
                      rows.add(Map.of("TABLE_CAT", c));
                    }
                    yield fakeResultSet(rows);
                  }
                  case "getSchemas" -> fakeResultSet(schemas);
                  case "getTables" -> {
                    String catalogArg = args[0] != null ? args[0].toString() : null;
                    String schemaArg = args[1] != null ? args[1].toString() : null;
                    String tablePattern = args[2] != null ? args[2].toString() : null;
                    List<Map<String, Object>> filtered = new ArrayList<>();
                    for (Map<String, Object> t : tables) {
                      String cat =
                          t.get("TABLE_CAT") == null ? "" : String.valueOf(t.get("TABLE_CAT"));
                      String sch =
                          t.get("TABLE_SCHEM") == null ? "" : String.valueOf(t.get("TABLE_SCHEM"));
                      String tbl = String.valueOf(t.get("TABLE_NAME"));
                      // Enforce strict JDBC / PostgreSQL catalog semantics: non-null catalog must
                      // equal TABLE_CAT (so "" fails against "CustomerDB", while null matches all).
                      if (catalogArg != null && !catalogArg.equals(cat)) {
                        continue;
                      }
                      if (schemaArg != null && !sch.equalsIgnoreCase(schemaArg)) {
                        continue;
                      }
                      if (tablePattern != null
                          && !tablePattern.equals("%")
                          && !tbl.equalsIgnoreCase(tablePattern)) {
                        continue;
                      }
                      filtered.add(t);
                    }
                    yield fakeResultSet(filtered);
                  }
                  case "getColumns" -> {
                    String catalogArg = args[0] != null ? args[0].toString() : null;
                    if (catalogArg != null && !catalogs.contains(catalogArg)) {
                      yield fakeResultSet(List.of());
                    }
                    String schema = args[1] == null ? "" : args[1].toString();
                    String key =
                        schema.isEmpty() ? String.valueOf(args[2]) : schema + "." + args[2];
                    yield fakeResultSet(columnsByQualifiedTable.getOrDefault(key, List.of()));
                  }
                  case "getPrimaryKeys" -> {
                    if (!supportsPk) {
                      throw new SQLFeatureNotSupportedException("Primary keys unsupported");
                    }
                    String catalogArg = args[0] != null ? args[0].toString() : null;
                    if (catalogArg != null && !catalogs.contains(catalogArg)) {
                      yield fakeResultSet(List.of());
                    }
                    String schema = args[1] == null ? "" : args[1].toString();
                    String key =
                        schema.isEmpty() ? String.valueOf(args[2]) : schema + "." + args[2];
                    yield fakeResultSet(pkByQualifiedTable.getOrDefault(key, List.of()));
                  }
                  default -> null;
                });
  }

  private static ResultSet fakeResultSet(List<Map<String, Object>> rows) {
    final int[] index = {-1};
    return (ResultSet)
        Proxy.newProxyInstance(
            ResultSet.class.getClassLoader(),
            new Class<?>[] {ResultSet.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if ("next".equals(name)) {
                index[0]++;
                return index[0] < rows.size();
              }
              if ("close".equals(name)) {
                return null;
              }
              if ("wasNull".equals(name)) {
                return false;
              }
              if (index[0] < 0 || index[0] >= rows.size()) {
                return null;
              }
              Map<String, Object> row = rows.get(index[0]);
              if ("getString".equals(name)) {
                if (args[0] instanceof String colName) {
                  Object v = row.get(colName);
                  return v == null ? null : String.valueOf(v);
                }
                if (args[0] instanceof Integer colIdx) {
                  List<Object> values = new ArrayList<>(row.values());
                  int i = colIdx - 1;
                  if (i >= 0 && i < values.size() && values.get(i) != null) {
                    return String.valueOf(values.get(i));
                  }
                  return null;
                }
              }
              if ("getInt".equals(name)) {
                if (args[0] instanceof String colName) {
                  Object v = row.get(colName);
                  if (v == null) {
                    throw new SQLException("Column null");
                  }
                  return ((Number) v).intValue();
                }
                if (args[0] instanceof Integer colIdx) {
                  List<Object> values = new ArrayList<>(row.values());
                  int i = colIdx - 1;
                  if (i >= 0 && i < values.size() && values.get(i) != null) {
                    return ((Number) values.get(i)).intValue();
                  }
                  throw new SQLException("Column null");
                }
              }
              return null;
            });
  }

  private static Map<String, Object> schemaRow(String schema, String catalog) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("TABLE_SCHEM", schema);
    m.put("TABLE_CATALOG", catalog);
    return m;
  }

  private static Map<String, Object> tableRow(
      String catalog, String schema, String tableName, String tableType) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("TABLE_CAT", catalog);
    m.put("TABLE_SCHEM", schema);
    m.put("TABLE_NAME", tableName);
    m.put("TABLE_TYPE", tableType);
    m.put("REMARKS", "");
    return m;
  }

  private static Map<String, Object> columnRow(
      String name,
      int dataType,
      String typeName,
      Integer size,
      Integer digits,
      int nullable,
      int ordinal,
      String autoInc) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("COLUMN_NAME", name);
    m.put("DATA_TYPE", dataType);
    m.put("TYPE_NAME", typeName);
    m.put("COLUMN_SIZE", size);
    m.put("DECIMAL_DIGITS", digits);
    m.put("NULLABLE", nullable);
    m.put("ORDINAL_POSITION", ordinal);
    m.put("IS_AUTOINCREMENT", autoInc);
    return m;
  }

  private static Map<String, Object> pkRow(String colName, int seq, String pkName) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("COLUMN_NAME", colName);
    m.put("KEY_SEQ", seq);
    m.put("PK_NAME", pkName);
    return m;
  }
}
