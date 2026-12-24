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

package org.apache.hop.ai.metadata;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.hop.ai.AiAuthKind;
import org.apache.hop.ai.provider.BaseAiProvider;
import org.apache.hop.ai.providers.AnthropicProvider;
import org.apache.hop.ai.providers.CustomOpenAiProvider;
import org.apache.hop.ai.providers.OllamaProvider;
import org.apache.hop.ai.providers.OpenAiProvider;
import org.junit.jupiter.api.Test;

class AiProviderEditorTest {

  @Test
  void apiKeyVisibilityFollowsAuthKindAndRequiredFlag() {
    OpenAiProvider openAi = new OpenAiProvider();
    assertTrue(openAi.requiresApiKey());
    assertFalse(AiProviderEditor.shouldHideApiKey(openAi));

    AnthropicProvider anthropic = new AnthropicProvider();
    assertTrue(anthropic.requiresApiKey());
    assertFalse(AiProviderEditor.shouldHideApiKey(anthropic));

    CustomOpenAiProvider custom = new CustomOpenAiProvider();
    assertFalse(custom.requiresApiKey());
    assertFalse(AiProviderEditor.shouldHideApiKey(custom));

    OllamaProvider ollama = new OllamaProvider();
    assertFalse(ollama.requiresApiKey());
    assertTrue(AiProviderEditor.shouldHideApiKey(ollama));
  }

  @Test
  void nullProviderAndOtherAuthKindsPreserveExistingBehavior() {
    assertFalse(AiProviderEditor.shouldHideApiKey(null));

    BaseAiProvider oauthOptional =
        new BaseAiProvider() {
          {
            setAuthKind(AiAuthKind.OAUTH);
            setRequiresApiKey(false);
          }
        };
    assertTrue(AiProviderEditor.shouldHideApiKey(oauthOptional));

    BaseAiProvider apiKeyOptional =
        new BaseAiProvider() {
          {
            setAuthKind(AiAuthKind.API_KEY);
            setRequiresApiKey(false);
          }
        };
    assertFalse(AiProviderEditor.shouldHideApiKey(apiKeyOptional));
  }
}
