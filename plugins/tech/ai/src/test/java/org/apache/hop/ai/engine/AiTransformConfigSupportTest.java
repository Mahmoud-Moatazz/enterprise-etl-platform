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

package org.apache.hop.ai.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.apache.hop.ai.advisor.AiProposal;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.metadata.api.HopMetadataProperty;
import org.apache.hop.metadata.api.IEnumHasCodeAndDescription;
import org.apache.hop.pipeline.transforms.constant.ConstantField;
import org.apache.hop.pipeline.transforms.constant.ConstantMeta;
import org.apache.hop.pipeline.transforms.rowgenerator.GeneratorField;
import org.apache.hop.pipeline.transforms.rowgenerator.RowGeneratorMeta;
import org.junit.jupiter.api.Test;

class AiTransformConfigSupportTest {

  @Test
  void overlaysSqlConnectionAndNestedFileName() throws Exception {
    SampleMeta meta = new SampleMeta();
    meta.file = new SampleFile();
    AiProposal proposal = new AiProposal();
    proposal.setType("ADD_TRANSFORM");
    proposal.setParameters(
        Map.of(
            "transformPluginId",
            "TableInput",
            "name",
            "Read current customers",
            "locationX",
            "100",
            "locationY",
            "80",
            "sql",
            "SELECT customer_id FROM d_customer",
            "connection",
            "test_edw",
            "filename",
            "${PROJECT_HOME}/output/current_customers.xlsx",
            "sheet",
            "current_customers",
            "header",
            "Y"));

    AiTransformConfigSupport.apply(meta, proposal);

    assertEquals("SELECT customer_id FROM d_customer", meta.getSql());
    assertEquals("test_edw", meta.getConnection());
    assertEquals("${PROJECT_HOME}/output/current_customers.xlsx", meta.getFile().getFileName());
    assertEquals("current_customers", meta.getFile().getSheetname());
    assertTrue(meta.isHeader());
  }

  @Test
  void configJsonIsFlattenedThenOverlaid() throws Exception {
    SampleMeta meta = new SampleMeta();
    meta.file = new SampleFile();
    AiProposal proposal = new AiProposal();
    proposal.setParameters(
        Map.of("config", "{\"sql\":\"SELECT 1\",\"file\":{\"name\":\"out.xlsx\"}}"));

    AiTransformConfigSupport.apply(meta, proposal);

    assertEquals("SELECT 1", meta.getSql());
    assertEquals("out.xlsx", meta.getFile().getFileName());
  }

  @Test
  void populatesRowGeneratorLimitNeverEndingAndNestedFields() throws Exception {
    RowGeneratorMeta meta = new RowGeneratorMeta();
    AiProposal proposal = new AiProposal();
    proposal.setType("ADD_TRANSFORM");
    proposal.setParameters(
        Map.of(
            "transformPluginId",
            "RowGenerator",
            "name",
            "Generate Customers",
            "limit",
            "3",
            "never_ending",
            "N",
            "fields",
            "[{\"name\":\"customer_id\",\"type\":\"Integer\",\"value\":\"101\",\"length\":9,\"precision\":0},"
                + "{\"name\":\"customer_name\",\"type\":\"String\",\"nullif\":\"Alice\",\"length\":50,\"precision\":-1}]"));

    AiTransformConfigSupport.apply(meta, proposal);

    assertEquals("3", meta.getRowLimit());
    assertFalse(meta.isNeverEnding());
    assertEquals(2, meta.getFields().size());

    GeneratorField first = meta.getFields().get(0);
    assertEquals("customer_id", first.getName());
    assertEquals("Integer", first.getType());
    assertEquals("101", first.getValue());
    assertEquals(9, first.getLength());
    assertEquals(0, first.getPrecision());

    GeneratorField second = meta.getFields().get(1);
    assertEquals("customer_name", second.getName());
    assertEquals("String", second.getType());
    assertEquals("Alice", second.getValue());
    assertEquals(50, second.getLength());
    assertEquals(-1, second.getPrecision());
  }

  @Test
  void populatesConstantFieldsPreservingTimestampExpressionAndFormat() throws Exception {
    ConstantMeta meta = new ConstantMeta();
    AiProposal proposal = new AiProposal();
    proposal.setType("ADD_TRANSFORM");
    proposal.setParameters(
        Map.of(
            "transformPluginId",
            "Constant",
            "name",
            "Add Load Timestamp",
            "config",
            "{\"fields\":[{\"name\":\"loaded_at\",\"type\":\"Timestamp\","
                + "\"value\":\"2026-12-10 00:00:00.000\",\"format\":\"yyyy-MM-dd HH:mm:ss.SSS\"}]}"));

    assertTrue(AiTransformConfigSupport.hasConfig(proposal));
    AiTransformConfigSupport.apply(meta, proposal);

    assertEquals(1, meta.getFields().size());
    ConstantField field = meta.getFields().get(0);
    assertEquals("loaded_at", field.getFieldName());
    assertEquals("Timestamp", field.getFieldType());
    assertEquals("2026-12-10 00:00:00.000", field.getValue());
    assertEquals("yyyy-MM-dd HH:mm:ss.SSS", field.getFieldFormat());
  }

  @Test
  void resolvesGroupKeyInjectionKeyScalarListsAndHopEnums() throws Exception {
    GroupAndEnumMeta meta = new GroupAndEnumMeta();
    AiProposal proposal = new AiProposal();
    proposal.setParameters(
        Map.of(
            "config",
            "{\"fields\":[{\"name\":\"id\",\"case_insensitive\":true}],"
                + "\"tags\":[\"raw\",\"cleaned\"],"
                + "\"counts\":[1,2,3],"
                + "\"modes\":[\"fast\",\"SAFE\",\"Slow Mode\"],"
                + "\"MODE_KEY\":\"safe\"}"));

    AiTransformConfigSupport.apply(meta, proposal);

    assertEquals(1, meta.getCompareFields().size());
    assertEquals("id", meta.getCompareFields().get(0).getName());
    assertTrue(meta.getCompareFields().get(0).isCaseInsensitive());
    assertEquals(List.of("raw", "cleaned"), meta.getTags());
    assertEquals(List.of(1, 2, 3), meta.getCounts());
    assertEquals(List.of(SampleMode.FAST, SampleMode.SAFE, SampleMode.SLOW), meta.getModes());
    assertEquals(SampleMode.SAFE, meta.getPrimaryMode());
  }

  @Test
  void invalidNestedAndScalarValuesProduceClearErrorsInsteadOfSilentDrop() {
    RowGeneratorMeta rowGen = new RowGeneratorMeta();

    AiProposal invalidLength = new AiProposal();
    invalidLength.setParameters(
        Map.of("fields", "[{\"name\":\"id\",\"type\":\"Integer\",\"length\":\"not_an_int\"}]"));
    HopException lengthEx =
        assertThrows(
            HopException.class, () -> AiTransformConfigSupport.apply(rowGen, invalidLength));
    assertTrue(lengthEx.getMessage().contains("fields[0].length"));
    assertTrue(lengthEx.getMessage().contains("int"));

    AiProposal unknownNestedProp = new AiProposal();
    unknownNestedProp.setParameters(Map.of("fields", "[{\"bogus_key\":\"x\"}]"));
    HopException unknownEx =
        assertThrows(
            HopException.class, () -> AiTransformConfigSupport.apply(rowGen, unknownNestedProp));
    assertTrue(unknownEx.getMessage().contains("fields[0].bogus_key"));

    AiProposal nonArrayList = new AiProposal();
    nonArrayList.setParameters(Map.of("fields", "{\"name\":\"id\"}"));
    HopException listEx =
        assertThrows(
            HopException.class, () -> AiTransformConfigSupport.apply(rowGen, nonArrayList));
    assertTrue(listEx.getMessage().contains("fields"));
    assertTrue(listEx.getMessage().contains("JSON array"));

    AiProposal invalidBool = new AiProposal();
    invalidBool.setParameters(Map.of("never_ending", "maybe"));
    HopException boolEx =
        assertThrows(HopException.class, () -> AiTransformConfigSupport.apply(rowGen, invalidBool));
    assertTrue(boolEx.getMessage().contains("never_ending"));
    assertTrue(boolEx.getMessage().contains("boolean"));

    GroupAndEnumMeta enumMeta = new GroupAndEnumMeta();
    AiProposal invalidEnum = new AiProposal();
    invalidEnum.setParameters(Map.of("modes", "[\"UNKNOWN_MODE\"]"));
    HopException enumEx =
        assertThrows(
            HopException.class, () -> AiTransformConfigSupport.apply(enumMeta, invalidEnum));
    assertTrue(enumEx.getMessage().contains("modes[0]"));
    assertTrue(enumEx.getMessage().contains("SampleMode"));
  }

  @Test
  void failedApplyLeavesExistingScalarAndNestedFieldsUnchangedForBothEntryPoints() {
    RowGeneratorMeta meta = new RowGeneratorMeta();
    meta.setRowLimit("10");
    GeneratorField originalField =
        new GeneratorField("existing_id", "Integer", "", 9, 0, "", "", "", "42", false);
    meta.setFields(new ArrayList<>(List.of(originalField)));

    Map<String, String> invalidMap = new LinkedHashMap<>();
    invalidMap.put("limit", "3");
    invalidMap.put("never_ending", "Y");
    invalidMap.put("fields", "[{\"name\":\"new_id\",\"type\":\"Integer\",\"length\":\"bad_int\"}]");

    HopException mapEx =
        assertThrows(HopException.class, () -> AiTransformConfigSupport.apply(meta, invalidMap));
    assertTrue(mapEx.getMessage().contains("fields[0].length"));
    assertEquals("10", meta.getRowLimit());
    assertFalse(meta.isNeverEnding());
    assertEquals(1, meta.getFields().size());
    assertEquals("existing_id", meta.getFields().get(0).getName());
    assertEquals("42", meta.getFields().get(0).getValue());

    AiProposal invalidProposal = new AiProposal();
    invalidProposal.setType("CONFIGURE_TRANSFORM");
    invalidProposal.setParameters(
        Map.of(
            "transformName",
            "GenRows",
            "config",
            "{\"limit\":\"3\",\"fields\":[{\"name\":\"new_id\",\"length\":\"bad_int\"}]}"));

    HopException proposalEx =
        assertThrows(
            HopException.class, () -> AiTransformConfigSupport.apply(meta, invalidProposal));
    assertTrue(proposalEx.getMessage().contains("fields[0].length"));
    assertEquals("10", meta.getRowLimit());
    assertFalse(meta.isNeverEnding());
    assertEquals(1, meta.getFields().size());
    assertEquals("existing_id", meta.getFields().get(0).getName());
    assertEquals("42", meta.getFields().get(0).getValue());
  }

  @Test
  void hasConfigRejectsEmptyObjectsAndPreservesArraysAndMalformedJsonReporting() {
    AiProposal emptyObject = new AiProposal();
    emptyObject.setParameters(Map.of("transformName", "Gen", "config", "{}"));
    assertFalse(AiTransformConfigSupport.hasConfig(emptyObject));

    AiProposal whitespaceEmptyObject = new AiProposal();
    whitespaceEmptyObject.setParameters(Map.of("transformName", "Gen", "config", "  {\n  } \t "));
    assertFalse(AiTransformConfigSupport.hasConfig(whitespaceEmptyObject));

    AiProposal nonEmptyObject = new AiProposal();
    nonEmptyObject.setParameters(Map.of("transformName", "Gen", "config", "{\"limit\":5}"));
    assertTrue(AiTransformConfigSupport.hasConfig(nonEmptyObject));

    AiProposal arrayOnly = new AiProposal();
    arrayOnly.setParameters(
        Map.of("transformName", "Gen", "config", "{\"fields\":[{\"name\":\"id\"}]}"));
    assertTrue(AiTransformConfigSupport.hasConfig(arrayOnly));

    AiProposal malformedJson = new AiProposal();
    malformedJson.setParameters(Map.of("transformName", "Gen", "config", "{bad-json"));
    assertTrue(AiTransformConfigSupport.hasConfig(malformedJson));
    String error = AiTransformConfigSupport.validate(new RowGeneratorMeta(), malformedJson);
    assertNotNull(error);
    assertTrue(error.contains("Invalid config JSON"), error);

    AiProposal topLevelOnly = new AiProposal();
    topLevelOnly.setParameters(Map.of("transformName", "Gen", "limit", "5"));
    assertTrue(AiTransformConfigSupport.hasConfig(topLevelOnly));
    assertNull(AiTransformConfigSupport.validate(new RowGeneratorMeta(), topLevelOnly));
  }

  public static class SampleMeta {
    @HopMetadataProperty(key = "sql")
    private String sql;

    @HopMetadataProperty private String connection;

    @HopMetadataProperty(key = "header")
    private boolean header;

    @HopMetadataProperty private SampleFile file;

    public String getSql() {
      return sql;
    }

    public void setSql(String sql) {
      this.sql = sql;
    }

    public String getConnection() {
      return connection;
    }

    public void setConnection(String connection) {
      this.connection = connection;
    }

    public boolean isHeader() {
      return header;
    }

    public void setHeader(boolean header) {
      this.header = header;
    }

    public SampleFile getFile() {
      return file;
    }

    public void setFile(SampleFile file) {
      this.file = file;
    }
  }

  public static class SampleFile {
    @HopMetadataProperty(key = "name")
    private String fileName;

    @HopMetadataProperty private String sheetname;

    public String getFileName() {
      return fileName;
    }

    public void setFileName(String fileName) {
      this.fileName = fileName;
    }

    public String getSheetname() {
      return sheetname;
    }

    public void setSheetname(String sheetname) {
      this.sheetname = sheetname;
    }
  }

  public enum SampleMode implements IEnumHasCodeAndDescription {
    FAST("fast", "Fast Mode"),
    SAFE("safe", "Safe Mode"),
    SLOW("slow", "Slow Mode");

    private final String code;
    private final String description;

    SampleMode(String code, String description) {
      this.code = code;
      this.description = description;
    }

    @Override
    public String getCode() {
      return code;
    }

    @Override
    public String getDescription() {
      return description;
    }
  }

  @Getter
  @Setter
  public static class DistinctKeyField {
    @HopMetadataProperty private String name;

    @HopMetadataProperty(key = "case_insensitive")
    private boolean caseInsensitive;
  }

  @Getter
  @Setter
  public static class GroupAndEnumMeta {
    @HopMetadataProperty(groupKey = "fields", key = "field")
    private List<DistinctKeyField> compareFields = new ArrayList<>();

    @HopMetadataProperty(groupKey = "tags", key = "tag")
    private List<String> tags = new ArrayList<>();

    @HopMetadataProperty(groupKey = "counts", key = "count")
    private List<Integer> counts = new ArrayList<>();

    @HopMetadataProperty(groupKey = "modes", key = "mode")
    private List<SampleMode> modes = new ArrayList<>();

    @HopMetadataProperty(key = "primary_mode", injectionKey = "MODE_KEY")
    private SampleMode primaryMode;
  }
}
