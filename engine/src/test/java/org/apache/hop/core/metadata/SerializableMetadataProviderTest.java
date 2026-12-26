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

package org.apache.hop.core.metadata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.apache.hop.ai.provider.AiProviderPluginType;
import org.apache.hop.ai.provider.BaseAiProvider;
import org.apache.hop.ai.provider.IAiProvider;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.plugins.Plugin;
import org.apache.hop.core.plugins.PluginRegistry;
import org.apache.hop.core.util.TestUtil;
import org.apache.hop.junit.rules.RestoreHopEngineEnvironmentExtension;
import org.apache.hop.metadata.api.HopMetadata;
import org.apache.hop.metadata.api.HopMetadataBase;
import org.apache.hop.metadata.api.HopMetadataProperty;
import org.apache.hop.metadata.api.IHopMetadata;
import org.apache.hop.metadata.api.IHopMetadataProvider;
import org.apache.hop.metadata.api.IHopMetadataSerializer;
import org.apache.hop.metadata.plugin.MetadataPluginType;
import org.apache.hop.metadata.serializer.memory.MemoryMetadataProvider;
import org.apache.hop.server.HopServerMeta;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(RestoreHopEngineEnvironmentExtension.class)
class SerializableMetadataProviderTest {

  @BeforeEach
  void before() throws Exception {
    TestUtil.registerTestPluginTypes();
  }

  @Test
  void testRoundTrip() throws Exception {
    MemoryMetadataProvider source = new MemoryMetadataProvider();
    IHopMetadataSerializer<HopServerMeta> sourceSerializer =
        source.getSerializer(HopServerMeta.class);
    HopServerMeta sourceServer1 =
        new HopServerMeta(
            "server1", "hostname1", "8181", "username1", "password1", null, null, null, false);
    sourceSerializer.save(sourceServer1);
    HopServerMeta sourceServer2 =
        new HopServerMeta(
            "server2", "hostname2", "8282", "username2", "password2", null, null, null, true);
    sourceSerializer.save(sourceServer2);

    SerializableMetadataProvider serializableMetadataProvider =
        new SerializableMetadataProvider(source);
    String json = serializableMetadataProvider.toJson();
    SerializableMetadataProvider target = new SerializableMetadataProvider(json);
    IHopMetadataSerializer<HopServerMeta> targetSerializer =
        target.getSerializer(HopServerMeta.class);
    HopServerMeta targetServer1 = targetSerializer.load("server1");
    assertNotNull(targetServer1);
    assertEquals(sourceServer1.getName(), targetServer1.getName());
    assertEquals(sourceServer1.getHostname(), targetServer1.getHostname());
    assertEquals(sourceServer1.getPort(), targetServer1.getPort());
    assertEquals(sourceServer1.getUsername(), targetServer1.getUsername());
    assertEquals(sourceServer1.getPassword(), targetServer1.getPassword());

    HopServerMeta targetServer2 = targetSerializer.load("server2");
    assertNotNull(targetServer2);
    assertEquals(sourceServer2.getName(), targetServer2.getName());
    assertEquals(sourceServer2.getHostname(), targetServer2.getHostname());
    assertEquals(sourceServer2.getPort(), targetServer2.getPort());
    assertEquals(sourceServer2.getUsername(), targetServer2.getUsername());
    assertEquals(sourceServer2.getPassword(), targetServer2.getPassword());
  }

  /**
   * An object which can't be loaded, for example a pipeline run configuration referencing an engine
   * plugin which isn't installed, shouldn't keep the other objects from being copied. Otherwise a
   * pipeline or workflow which doesn't use that object at all can't even be prepared for execution.
   */
  @Test
  void testUnloadableObjectIsSkipped() throws Exception {
    MemoryMetadataProvider source =
        new MemoryMetadataProvider() {
          @Override
          public <T extends IHopMetadata> IHopMetadataSerializer<T> getSerializer(
              Class<T> managedClass) throws HopException {
            IHopMetadataSerializer<T> serializer = super.getSerializer(managedClass);
            if (HopServerMeta.class.equals(managedClass)) {
              return new FailingOnLoadSerializer<>(serializer, "broken");
            }
            return serializer;
          }
        };
    IHopMetadataSerializer<HopServerMeta> sourceSerializer =
        source.getSerializer(HopServerMeta.class);
    sourceSerializer.save(
        new HopServerMeta(
            "server1", "hostname1", "8181", "username1", "password1", null, null, null, false));
    sourceSerializer.save(
        new HopServerMeta(
            "broken", "hostname2", "8282", "username2", "password2", null, null, null, false));

    SerializableMetadataProvider target = new SerializableMetadataProvider(source);
    IHopMetadataSerializer<HopServerMeta> targetSerializer =
        target.getSerializer(HopServerMeta.class);

    assertNotNull(targetSerializer.load("server1"));
    assertNull(targetSerializer.load("broken"));

    // The same needs to hold for the JSON round trip used to ship metadata to an engine.
    //
    SerializableMetadataProvider roundTripped = new SerializableMetadataProvider(target.toJson());
    assertNotNull(roundTripped.getSerializer(HopServerMeta.class).load("server1"));
  }

  @Test
  void testMalformedRootJsonStillThrowsHopException() {
    assertThrows(HopException.class, () -> new SerializableMetadataProvider("{not-json"));
  }

  @Test
  void testMissingPluginObjectIsSkippedAndSubsequentObjectsStillLoad() throws Exception {
    PluginRegistry registry = PluginRegistry.getInstance();
    PluginRegistry.addPluginType(AiProviderPluginType.getInstance());
    PluginRegistry.addPluginType(MetadataPluginType.getInstance());
    Plugin customPlugin =
        new Plugin(
            new String[] {"openai-custom"},
            AiProviderPluginType.class,
            IAiProvider.class,
            "",
            "Custom (OpenAI compatible)",
            "Test",
            "",
            false,
            false,
            Map.of(IAiProvider.class, TestAiBackend.class.getName()),
            List.of(),
            null,
            null,
            null,
            false);
    Plugin metadataPlugin =
        new Plugin(
            new String[] {"ai-provider"},
            MetadataPluginType.class,
            IHopMetadata.class,
            "",
            "AI Provider",
            "Test",
            "",
            false,
            false,
            Map.of(IHopMetadata.class, TestAiMetadata.class.getName()),
            List.of(),
            null,
            null,
            null,
            false);
    registry.registerPlugin(AiProviderPluginType.class, customPlugin);
    registry.registerPlugin(MetadataPluginType.class, metadataPlugin);

    String json =
        "{"
            + "\"server\":[{\"name\":\"s1\",\"hostname\":\"h1\",\"port\":\"8080\"}],"
            + "\"ai-provider\":["
            + "{\"name\":\"first-valid\",\"provider\":{\"openai-custom\":{}}},"
            + "{\"name\":\"broken-null\",\"provider\":{\"null\":{}}},"
            + "{\"name\":\"broken-unknown\",\"provider\":{\"does-not-exist\":{}}},"
            + "{\"name\":\"last-valid\",\"provider\":{\"openai-custom\":{}}}"
            + "]"
            + "}";

    SerializableMetadataProvider reloaded = new SerializableMetadataProvider(json);
    assertNotNull(reloaded.getSerializer(HopServerMeta.class).load("s1"));
    IHopMetadataSerializer<TestAiMetadata> aiSerializer =
        reloaded.getSerializer(TestAiMetadata.class);
    TestAiMetadata first = aiSerializer.load("first-valid");
    TestAiMetadata last = aiSerializer.load("last-valid");
    assertNotNull(first);
    assertNotNull(first.provider);
    assertEquals("openai-custom", first.provider.getPluginId());
    assertEquals("Custom (OpenAI compatible)", first.provider.getPluginName());
    assertNull(aiSerializer.load("broken-null"));
    assertNull(aiSerializer.load("broken-unknown"));
    assertNotNull(last);
    assertNotNull(last.provider);
    assertEquals("openai-custom", last.provider.getPluginId());
  }

  @Test
  void testNonAiMissingPluginFailureIsNotSkipped() throws Exception {
    PluginRegistry registry = PluginRegistry.getInstance();
    PluginRegistry.addPluginType(AiProviderPluginType.getInstance());
    PluginRegistry.addPluginType(MetadataPluginType.getInstance());
    Plugin nonAiMetadataPlugin =
        new Plugin(
            new String[] {"test-non-ai-provider"},
            MetadataPluginType.class,
            IHopMetadata.class,
            "",
            "Non-AI Test Metadata",
            "Test",
            "",
            false,
            false,
            Map.of(IHopMetadata.class, TestNonAiMetadata.class.getName()),
            List.of(),
            null,
            null,
            null,
            false);
    registry.registerPlugin(MetadataPluginType.class, nonAiMetadataPlugin);

    String json =
        "{"
            + "\"test-non-ai-provider\":["
            + "{\"name\":\"broken-core\",\"provider\":{\"does-not-exist\":{}}}"
            + "]"
            + "}";

    assertThrows(HopException.class, () -> new SerializableMetadataProvider(json));
  }

  @Test
  void testNonMissingPluginErrorInAiProviderIsNotSkipped() throws Exception {
    PluginRegistry registry = PluginRegistry.getInstance();
    PluginRegistry.addPluginType(AiProviderPluginType.getInstance());
    PluginRegistry.addPluginType(MetadataPluginType.getInstance());
    Plugin customPlugin =
        new Plugin(
            new String[] {"openai-custom"},
            AiProviderPluginType.class,
            IAiProvider.class,
            "",
            "Custom (OpenAI compatible)",
            "Test",
            "",
            false,
            false,
            Map.of(IAiProvider.class, TestAiBackend.class.getName()),
            List.of(),
            null,
            null,
            null,
            false);
    Plugin metadataPlugin =
        new Plugin(
            new String[] {"ai-provider"},
            MetadataPluginType.class,
            IHopMetadata.class,
            "",
            "AI Provider",
            "Test",
            "",
            false,
            false,
            Map.of(IHopMetadata.class, TestAiMetadata.class.getName()),
            List.of(),
            null,
            null,
            null,
            false);
    registry.registerPlugin(AiProviderPluginType.class, customPlugin);
    registry.registerPlugin(MetadataPluginType.class, metadataPlugin);

    // Invalid integer value for non-plugin field triggers NumberFormatException (not
    // HopMissingPluginsException) and must NOT be skipped.
    String json =
        "{\"ai-provider\":[{\"name\":\"corrupt\",\"provider\":{\"openai-custom\":{}},\"timeoutSeconds\":\"not-a-number\"}]}";
    assertThrows(HopException.class, () -> new SerializableMetadataProvider(json));
  }

  public static class TestAiBackend extends BaseAiProvider {}

  @HopMetadata(key = "ai-provider", name = "AI Provider", description = "Test")
  public static class TestAiMetadata extends HopMetadataBase implements IHopMetadata {
    @HopMetadataProperty(key = "provider")
    private IAiProvider provider;

    @HopMetadataProperty(key = "timeoutSeconds")
    private int timeoutSeconds;

    public IAiProvider getProvider() {
      return provider;
    }

    public void setProvider(IAiProvider provider) {
      this.provider = provider;
    }

    public int getTimeoutSeconds() {
      return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
      this.timeoutSeconds = timeoutSeconds;
    }
  }

  @HopMetadata(key = "test-non-ai-provider", name = "Non-AI Test Metadata", description = "Test")
  public static class TestNonAiMetadata extends HopMetadataBase implements IHopMetadata {
    @HopMetadataProperty(key = "provider")
    private IAiProvider provider;

    public IAiProvider getProvider() {
      return provider;
    }

    public void setProvider(IAiProvider provider) {
      this.provider = provider;
    }
  }

  /** Delegates everything but throws when one specific object is loaded. */
  private static class FailingOnLoadSerializer<T extends IHopMetadata>
      implements IHopMetadataSerializer<T> {
    private final IHopMetadataSerializer<T> delegate;
    private final String failingName;

    FailingOnLoadSerializer(IHopMetadataSerializer<T> delegate, String failingName) {
      this.delegate = delegate;
      this.failingName = failingName;
    }

    @Override
    public T load(String objectName) throws HopException {
      if (failingName.equals(objectName)) {
        throw new HopException("Unable to find the plugin for object '" + objectName + "'");
      }
      return delegate.load(objectName);
    }

    @Override
    public String getDescription() {
      return delegate.getDescription();
    }

    @Override
    public void save(T object) throws HopException {
      delegate.save(object);
    }

    @Override
    public T delete(String name) throws HopException {
      return delegate.delete(name);
    }

    @Override
    public List<String> listObjectNames() throws HopException {
      return delegate.listObjectNames();
    }

    @Override
    public List<T> loadAll() throws HopException {
      return delegate.loadAll();
    }

    @Override
    public boolean exists(String name) throws HopException {
      return delegate.exists(name);
    }

    @Override
    public Class<T> getManagedClass() {
      return delegate.getManagedClass();
    }

    @Override
    public IHopMetadataProvider getMetadataProvider() {
      return delegate.getMetadataProvider();
    }
  }
}
