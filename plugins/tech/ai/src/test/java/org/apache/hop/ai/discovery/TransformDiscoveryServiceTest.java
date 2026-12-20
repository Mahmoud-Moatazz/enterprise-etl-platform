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

import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.apache.hop.ai.advisor.AiAdvisorRequest;
import org.apache.hop.ai.advisors.AiAdvisorInclusions;
import org.apache.hop.ai.advisors.pipeline.PipelineAiAdvisor;
import org.apache.hop.core.HopEnvironment;
import org.apache.hop.core.annotations.ActionTransformType;
import org.apache.hop.core.annotations.Transform;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.gui.plugin.GuiElementType;
import org.apache.hop.core.gui.plugin.GuiWidgetElement;
import org.apache.hop.core.plugins.IPlugin;
import org.apache.hop.core.plugins.Plugin;
import org.apache.hop.core.plugins.TransformPluginType;
import org.apache.hop.core.variables.Variables;
import org.apache.hop.metadata.api.HopMetadataProperty;
import org.apache.hop.metadata.api.HopMetadataPropertyType;
import org.apache.hop.metadata.api.IEnumHasCodeAndDescription;
import org.apache.hop.pipeline.PipelineMeta;
import org.apache.hop.pipeline.transform.BaseTransformMeta;
import org.apache.hop.pipeline.transform.ITransform;
import org.apache.hop.pipeline.transform.ITransformData;
import org.apache.hop.pipeline.transform.ITransformMeta;
import org.apache.hop.pipeline.transform.TransformMeta;
import org.apache.hop.pipeline.transforms.dummy.DummyMeta;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TransformDiscoveryServiceTest {

  @BeforeAll
  static void initHop() throws Exception {
    HopEnvironment.init();
  }

  @Test
  void discoversLiveRegisteredHopTransformsDynamically() {
    TransformDiscoveryService service = TransformDiscoveryService.getDefault();
    List<TransformCatalogEntry> catalog = service.listCatalog();

    assertFalse(catalog.isEmpty());
    assertTrue(
        catalog.stream().anyMatch(e -> "Dummy".equals(e.getPluginId())),
        "Expected core Dummy transform from PluginRegistry");
    assertFalse(service.listCategories().isEmpty());

    TransformInspectionResult dummy = service.inspect("Dummy");
    assertTrue(dummy.isFound());
    assertEquals("Dummy", dummy.getEntry().getPluginId());
    assertNotNull(dummy.getIo());
    assertTrue(dummy.getIo().isInputAcceptor());
    assertTrue(dummy.getIo().isOutputProducer());
  }

  @Test
  void searchesNaturalLanguageRequirementsAcrossCatalogWithoutHardcodedPlugins() {
    List<IPlugin> plugins = sampleCatalog();
    TransformDiscoveryService service = new TransformDiscoveryService(() -> plugins, p -> null);

    List<TransformSearchMatch> dbRead =
        service.search("extract customer records from a PostgreSQL database", 5);
    assertFalse(dbRead.isEmpty());
    assertEquals("TableInput", dbRead.get(0).getEntry().getPluginId());

    List<TransformSearchMatch> dedup = service.search("remove duplicate customers", 5);
    assertFalse(dedup.isEmpty());
    assertEquals("Unique", dedup.get(0).getEntry().getPluginId());

    List<TransformSearchMatch> clean = service.search("normalize phone numbers", 5);
    assertFalse(clean.isEmpty());
    assertEquals("StringOperations", clean.get(0).getEntry().getPluginId());

    List<TransformSearchMatch> dbWrite =
        service.search("load cleaned data into another database table", 5);
    assertFalse(dbWrite.isEmpty());
    assertEquals("TableOutput", dbWrite.get(0).getEntry().getPluginId());

    List<TransformSearchMatch> compound =
        service.discoverForPrompt(
            "extract customer records from a PostgreSQL database, remove duplicate customers, normalize phone numbers, and load the cleaned data into another database table",
            10);
    List<String> ids = compound.stream().map(m -> m.getEntry().getPluginId()).toList();
    assertTrue(ids.contains("TableInput"), "Expected source transform: " + ids);
    assertTrue(ids.contains("Unique"), "Expected deduplication transform: " + ids);
    assertTrue(ids.contains("StringOperations"), "Expected cleansing transform: " + ids);
    assertTrue(ids.contains("TableOutput"), "Expected sink transform: " + ids);
  }

  @Test
  void directPluginIdAndAliasSearchWinsRanking() {
    List<IPlugin> plugins = sampleCatalog();
    TransformDiscoveryService service = new TransformDiscoveryService(() -> plugins, p -> null);

    List<TransformSearchMatch> byId = service.search("TableInput", 5);
    assertEquals("TableInput", byId.get(0).getEntry().getPluginId());
    assertTrue(byId.get(0).getScore() >= 100);
  }

  @Test
  void inspectsRichMetadataNestedFieldsEnumsDefaultsAndRedactsSecrets() throws Exception {
    IPlugin richPlugin =
        plugin(
            new String[] {"RichSample"},
            "Sample",
            "Rich Sample",
            "Sample configurable transform",
            new String[] {"sample", "demo"},
            RichSampleMeta.class);

    TransformDiscoveryService service =
        new TransformDiscoveryService(
            () -> List.of(richPlugin),
            p -> {
              RichSampleMeta meta = new RichSampleMeta();
              meta.setDefault();
              return meta;
            });

    PipelineMeta pipelineMeta = new PipelineMeta();
    pipelineMeta.setName("read-only-check");
    DummyMeta dummyMeta = new DummyMeta();
    dummyMeta.setDefault();
    pipelineMeta.addTransform(new TransformMeta("Dummy", "Existing", dummyMeta));
    Variables vars = new Variables();
    String originalXml = pipelineMeta.getXml(vars);

    TransformInspectionResult result = service.inspect("RichSample");
    assertTrue(result.isFound());
    assertEquals(TransformInspectionResult.STATUS_FULL_METADATA, result.getInspectionStatus());
    assertTrue(result.getEntry().getActionTransformTypes().contains("RDBMS"));
    assertNotNull(result.getIo());

    TransformFieldSpec sqlSpec = findField(result.getFields(), "sql");
    assertNotNull(sqlSpec);
    assertEquals("SELECT 1", sqlSpec.getDefaultValue());
    assertEquals(HopMetadataPropertyType.RDBMS_SQL_SELECT.name(), sqlSpec.getPropertyType());
    assertEquals("MULTI_LINE_TEXT", sqlSpec.getGuiElementType());
    assertNull(sqlSpec.getRequired());

    TransformFieldSpec modeSpec = findField(result.getFields(), "mode");
    assertNotNull(modeSpec);
    assertEquals("FAST", modeSpec.getDefaultValue());
    assertEquals(List.of("FAST (Fast Mode)", "SAFE (Safe Mode)"), modeSpec.getChoices());

    TransformFieldSpec secretSpec = findField(result.getFields(), "api_secret");
    assertNotNull(secretSpec);
    assertTrue(secretSpec.isPassword());
    assertEquals("(redacted)", secretSpec.getDefaultValue());

    TransformFieldSpec itemsSpec = findField(result.getFields(), "item");
    assertNotNull(itemsSpec);
    assertEquals("List<SampleField>", itemsSpec.getType());
    assertNotNull(findField(itemsSpec.getNestedFields(), "field_name"));

    assertFalse(result.getLimitations().isEmpty());
    assertEquals(1, pipelineMeta.nrTransforms());
    assertEquals(originalXml, pipelineMeta.getXml(vars));
  }

  @Test
  void followUpPromptDiscoversLiveRegisteredTransformsWhenCatalogEnabled() throws Exception {
    PipelineMeta pipelineMeta = new PipelineMeta();
    pipelineMeta.setName("live-followup");
    AiAdvisorRequest request = new AiAdvisorRequest();
    request.setArtifact(pipelineMeta);
    request.setVariables(new Variables());
    request.setFollowUp(true);
    request.setUserPrompt("Add a Dummy verification transform");
    request.getInclusions().put(AiAdvisorInclusions.CATALOG, true);

    String userPrompt = new PipelineAiAdvisor().buildPrompt(request).getUserPrompt();
    assertTrue(userPrompt.contains("Relevant discovered transforms JSON"));
    assertTrue(userPrompt.contains("\"id\":\"Dummy\""));
  }

  @Test
  void handlesIncompleteLegacyBrokenUnknownAndEmptyCatalogGracefully() {
    IPlugin legacyPlugin =
        plugin(new String[] {"LegacyOnly"}, "Transform", "Legacy Only", "", null, null);
    IPlugin brokenPlugin =
        plugin(new String[] {"Broken"}, "Transform", "Broken", "Throws on load", null, null);

    TransformDiscoveryService service =
        new TransformDiscoveryService(
            () -> List.of(legacyPlugin, brokenPlugin),
            p -> {
              if ("Broken".equals(p.getIds()[0])) {
                throw new HopException("Simulated plugin load failure");
              }
              DummyMeta meta = new DummyMeta();
              meta.setDefault();
              return meta;
            });

    TransformInspectionResult legacyResult = service.inspect("LegacyOnly");
    assertTrue(legacyResult.isFound());
    assertEquals(
        TransformInspectionResult.STATUS_IO_ONLY_NO_FIELDS, legacyResult.getInspectionStatus());
    assertTrue(legacyResult.getFields().isEmpty());
    assertTrue(
        legacyResult.getLimitations().stream()
            .anyMatch(msg -> msg.contains("No @HopMetadataProperty fields")));

    TransformInspectionResult brokenResult = service.inspect("Broken");
    assertTrue(brokenResult.isFound());
    assertEquals(TransformInspectionResult.STATUS_LOAD_FAILED, brokenResult.getInspectionStatus());
    assertTrue(
        brokenResult.getLimitations().stream()
            .anyMatch(msg -> msg.contains("Simulated plugin load failure")));

    TransformInspectionResult unknownResult = service.inspect("DoesNotExist");
    assertFalse(unknownResult.isFound());
    assertEquals(TransformInspectionResult.STATUS_NOT_FOUND, unknownResult.getInspectionStatus());

    TransformDiscoveryService emptyService = new TransformDiscoveryService(List::of, p -> null);
    assertTrue(emptyService.listCatalog().isEmpty());
    assertTrue(emptyService.listCategories().isEmpty());
    assertTrue(emptyService.search("database", 5).isEmpty());
    assertFalse(emptyService.inspect("TableInput").isFound());
  }

  private static TransformFieldSpec findField(List<TransformFieldSpec> fields, String key) {
    return fields.stream().filter(f -> key.equals(f.getKey())).findFirst().orElse(null);
  }

  private static List<IPlugin> sampleCatalog() {
    return List.of(
        plugin(
            new String[] {"TableInput"},
            "Input",
            "Table Input",
            "Read information from a database table using SQL",
            new String[] {"table", "input", "sql", "database", "rdbms"},
            null),
        plugin(
            new String[] {"Unique"},
            "Transform",
            "Unique rows",
            "Remove double rows and leave only unique occurrences",
            new String[] {"unique", "duplicate", "deduplicate"},
            null),
        plugin(
            new String[] {"StringOperations"},
            "Transform",
            "String operations",
            "Trim, pad, case convert, and clean string fields",
            new String[] {"string", "trim", "clean", "operations"},
            null),
        plugin(
            new String[] {"FilterRows"},
            "Flow",
            "Filter rows",
            "Filter rows using simple conditions and route true/false streams",
            new String[] {"filter", "condition", "where"},
            null),
        plugin(
            new String[] {"TableOutput"},
            "Output",
            "Table Output",
            "Write information to a database table",
            new String[] {"table", "output", "insert", "database", "rdbms"},
            null));
  }

  private static IPlugin plugin(
      String[] ids,
      String category,
      String name,
      String description,
      String[] keywords,
      Class<?> metaClass) {
    Map<Class<?>, String> classMap =
        metaClass == null ? Map.of() : Map.of(ITransformMeta.class, metaClass.getName());
    return new Plugin(
        ids,
        TransformPluginType.class,
        metaClass != null ? metaClass : ITransformMeta.class,
        category,
        name,
        description,
        "",
        false,
        true,
        classMap,
        List.of(),
        null,
        keywords,
        (URL) null,
        false);
  }

  public enum SampleMode implements IEnumHasCodeAndDescription {
    FAST("FAST", "Fast Mode"),
    SAFE("SAFE", "Safe Mode");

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
  public static class SampleField {
    @HopMetadataProperty(key = "field_name")
    private String fieldName;

    @HopMetadataProperty(key = "trim_type")
    private String trimType;
  }

  @Transform(
      id = "RichSample",
      name = "Rich Sample",
      categoryDescription = "Sample",
      actionTransformTypes = {ActionTransformType.RDBMS})
  @Getter
  @Setter
  public static class RichSampleMeta extends BaseTransformMeta<ITransform, ITransformData> {
    @HopMetadataProperty(
        key = "sql",
        injectionKey = "SQL",
        hopMetadataPropertyType = HopMetadataPropertyType.RDBMS_SQL_SELECT)
    @GuiWidgetElement(
        id = "sql",
        type = GuiElementType.MULTI_LINE_TEXT,
        label = "SQL Query",
        toolTip = "Statement executed by the transform")
    private String sql;

    @HopMetadataProperty(key = "mode")
    private SampleMode mode;

    @HopMetadataProperty(key = "api_secret", password = true)
    private String apiSecret;

    @HopMetadataProperty(groupKey = "items", key = "item")
    private List<SampleField> items = new ArrayList<>();

    @Override
    public void setDefault() {
      this.sql = "SELECT 1";
      this.mode = SampleMode.FAST;
      this.apiSecret = "super-secret-value";
      this.items = new ArrayList<>();
    }
  }
}
