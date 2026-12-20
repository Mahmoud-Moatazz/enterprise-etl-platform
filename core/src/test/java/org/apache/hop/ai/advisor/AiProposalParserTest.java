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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AiProposalParserTest {

  @Test
  void parsesAdviceAndHopProposalsBlock() {
    String raw =
        """
        ## Suggestion
        Add a Filter Rows transform after the input.

        ```hop_proposals
        {
          "proposals": [
            {
              "id": "1",
              "description": "Add filter step",
              "riskLevel": "LOW",
              "type": "ADD_TRANSFORM",
              "parameters": {
                "transformPluginId": "FilterRows",
                "name": "Filter bad rows",
                "locationX": "320",
                "locationY": "120"
              }
            }
          ]
        }
        ```
        """;

    AiAdvisorResponse response = AiProposalParser.parse(raw);

    assertTrue(response.getMarkdownAdvice().contains("Add a Filter Rows transform"));
    assertFalse(response.getMarkdownAdvice().contains("hop_proposals"));
    assertTrue(response.isProposalBlockPresent());
    assertEquals(1, response.getProposals().size());
    assertEquals("ADD_TRANSFORM", response.getProposals().get(0).getType());
    assertEquals("FilterRows", response.getProposals().get(0).parameter("transformPluginId"));
  }

  @Test
  void malformedBlockIsDroppedButAdviceRemains() {
    String raw =
        """
        Keep this advice.

        ```hop_proposals
        { not json
        ```
        """;
    AiAdvisorResponse response = AiProposalParser.parse(raw);
    assertTrue(response.isProposalBlockPresent());
    assertTrue(response.getProposals().isEmpty());
    assertTrue(response.getMarkdownAdvice().contains("Keep this advice."));
  }

  @Test
  void unknownTypeIsKeptForAdvisorSpecificHandling() {
    String raw =
        """
        ```hop_proposals
        {"proposals":[{"type":"CREATE_HUB","parameters":{"name":"HUB_CUSTOMER"}}]}
        ```
        """;
    AiAdvisorResponse response = AiProposalParser.parse(raw);
    assertTrue(response.isProposalBlockPresent());
    assertEquals(1, response.getProposals().size());
    assertEquals("CREATE_HUB", response.getProposals().get(0).getType());
    assertEquals("HUB_CUSTOMER", response.getProposals().get(0).parameter("name"));
  }

  @Test
  void nestedJsonParameterIsKeptAsJsonText() {
    String raw =
        """
        ```hop_proposals
        {
          "proposals": [
            {
              "type": "SAVE_METADATA",
              "parameters": {
                "typeKey": "rdbms",
                "name": "test_edw",
                "json": {
                  "name": "test_edw",
                  "rdbms": {
                    "POSTGRESQL": {
                      "pluginId": "POSTGRESQL",
                      "hostname": "localhost",
                      "port": "54320",
                      "databaseName": "test_edw"
                    }
                  }
                }
              }
            }
          ]
        }
        ```
        """;
    AiAdvisorResponse response = AiProposalParser.parse(raw);
    assertEquals(1, response.getProposals().size());
    String json = response.getProposals().get(0).parameter("json");
    assertTrue(json.contains("\"hostname\":\"localhost\""));
    assertTrue(json.contains("POSTGRESQL"));
    assertEquals("test_edw", response.getProposals().get(0).parameter("name"));
  }

  @Test
  void parsesWhitespaceVariationsInFenceHeaderAndCRLF() {
    String raw =
        "Intro advice.\r\n\r\n"
            + "   ```  hop_proposals  \r\n"
            + "  {\r\n"
            + "    \"proposals\": [\r\n"
            + "      {\r\n"
            + "        \"type\": \"ADD_TRANSFORM\",\r\n"
            + "        \"parameters\": {\r\n"
            + "          \"transformPluginId\": \"TableInput\",\r\n"
            + "          \"name\": \"Read customers\",\r\n"
            + "          \"locationX\": \"100\",\r\n"
            + "          \"locationY\": \"120\"\r\n"
            + "        }\r\n"
            + "      }\r\n"
            + "    ]\r\n"
            + "  }\r\n"
            + "   ```   \r\n\r\n"
            + "Outro explanation.";

    AiAdvisorResponse response = AiProposalParser.parse(raw);

    assertTrue(response.isProposalBlockPresent());
    assertTrue(AiProposalParser.hasProposalBlock(raw));
    assertEquals(1, response.getProposals().size());
    assertEquals("ADD_TRANSFORM", response.getProposals().get(0).getType());
    assertEquals("TableInput", response.getProposals().get(0).parameter("transformPluginId"));
    assertTrue(response.getMarkdownAdvice().contains("Intro advice."));
    assertTrue(response.getMarkdownAdvice().contains("Outro explanation."));
    assertFalse(response.getMarkdownAdvice().contains("TableInput"));
  }

  @Test
  void parsesHyphenatedHopProposalsFence() {
    String raw =
        """
        Use a Sort Rows transform.

        ```hop-proposals
        {"proposals":[{"type":"ADD_TRANSFORM","parameters":{"transformPluginId":"SortRows","name":"Sort"}}]}
        ```
        """;

    AiAdvisorResponse response = AiProposalParser.parse(raw);

    assertTrue(response.isProposalBlockPresent());
    assertEquals(1, response.getProposals().size());
    assertEquals("SortRows", response.getProposals().get(0).parameter("transformPluginId"));
    assertFalse(response.getMarkdownAdvice().contains("hop-proposals"));
  }

  @Test
  void parsesTildeFences() {
    String raw =
        """
        Add a Select Values step.

        ~~~hop_proposals
        {"proposals":[{"type":"ADD_TRANSFORM","parameters":{"transformPluginId":"SelectValues","name":"Pick cols"}}]}
        ~~~
        """;

    AiAdvisorResponse response = AiProposalParser.parse(raw);

    assertTrue(response.isProposalBlockPresent());
    assertEquals(1, response.getProposals().size());
    assertEquals("SelectValues", response.getProposals().get(0).parameter("transformPluginId"));
    assertEquals("Add a Select Values step.", response.getMarkdownAdvice());
  }

  @Test
  void parsesGenericJsonFenceWhenPayloadIsValidHopProposal() {
    String raw =
        """
        Recommended step:

        ```json
        {
          "proposals": [
            {
              "id": "1",
              "description": "Add table output",
              "riskLevel": "LOW",
              "type": "ADD_TRANSFORM",
              "parameters": {
                "transformPluginId": "TableOutput",
                "name": "Write archive"
              }
            }
          ]
        }
        ```
        """;

    AiAdvisorResponse response = AiProposalParser.parse(raw);

    assertTrue(response.isProposalBlockPresent());
    assertEquals(1, response.getProposals().size());
    assertEquals("ADD_TRANSFORM", response.getProposals().get(0).getType());
    assertEquals("TableOutput", response.getProposals().get(0).parameter("transformPluginId"));
    assertEquals("Recommended step:", response.getMarkdownAdvice());
  }

  @Test
  void parsesXmlStyleHopProposalsWrapper() {
    String raw =
        """
        Here is the pipeline change:

        <hop_proposals>
        {"proposals":[{"type":"ADD_TRANSFORM","parameters":{"transformPluginId":"Dummy","name":"Stage"}}]}
        </hop_proposals>

        Click Review to apply.
        """;

    AiAdvisorResponse response = AiProposalParser.parse(raw);

    assertTrue(response.isProposalBlockPresent());
    assertEquals(1, response.getProposals().size());
    assertEquals("Dummy", response.getProposals().get(0).parameter("transformPluginId"));
    assertTrue(response.getMarkdownAdvice().contains("Here is the pipeline change:"));
    assertTrue(response.getMarkdownAdvice().contains("Click Review to apply."));
    assertFalse(response.getMarkdownAdvice().contains("<hop_proposals>"));
  }

  @Test
  void parsesUnfencedValidProposalJsonPreservingSurroundingText() {
    String raw =
        """
        Before advice paragraph.

        {
          "hop_proposals": {
            "proposals": [
              {
                "type": "ADD_TRANSFORM",
                "description": "Add filter",
                "parameters": {
                  "transformPluginId": "FilterRows",
                  "name": "Active only"
                }
              }
            ]
          }
        }

        After advice paragraph.
        """;

    AiAdvisorResponse response = AiProposalParser.parse(raw);

    assertTrue(response.isProposalBlockPresent());
    assertEquals(1, response.getProposals().size());
    assertEquals("FilterRows", response.getProposals().get(0).parameter("transformPluginId"));
    assertTrue(response.getMarkdownAdvice().contains("Before advice paragraph."));
    assertTrue(response.getMarkdownAdvice().contains("After advice paragraph."));
    assertFalse(response.getMarkdownAdvice().contains("FilterRows"));
  }

  @Test
  void normalizesNestedHopProposalsObjectAndNestedArrayAndRootArray() {
    String nestedObj =
        """
        ```json
        {"hop_proposals":{"proposals":[{"type":"ADD_PIPELINE_HOP","parameters":{"fromTransform":"A","toTransform":"B"}}]}}
        ```
        """;
    AiAdvisorResponse r1 = AiProposalParser.parse(nestedObj);
    assertTrue(r1.isProposalBlockPresent());
    assertEquals(1, r1.getProposals().size());
    assertEquals("ADD_PIPELINE_HOP", r1.getProposals().get(0).getType());

    String nestedArr =
        """
        ```json
        {"hop_proposals":[{"type":"DELETE_TRANSFORM","parameters":{"transformName":"Old"}}]}
        ```
        """;
    AiAdvisorResponse r2 = AiProposalParser.parse(nestedArr);
    assertTrue(r2.isProposalBlockPresent());
    assertEquals(1, r2.getProposals().size());
    assertEquals("DELETE_TRANSFORM", r2.getProposals().get(0).getType());

    String rootArr =
        """
        ```json
        [
          {"type":"ADD_TRANSFORM","parameters":{"transformPluginId":"Dummy","name":"Check"}},
          {"type":"SET_TRANSFORM_LOCATION","parameters":{"transformName":"Check","locationX":"200","locationY":"100"}}
        ]
        ```
        """;
    AiAdvisorResponse r3 = AiProposalParser.parse(rootArr);
    assertTrue(r3.isProposalBlockPresent());
    assertEquals(2, r3.getProposals().size());
    assertEquals("ADD_TRANSFORM", r3.getProposals().get(0).getType());
    assertEquals("SET_TRANSFORM_LOCATION", r3.getProposals().get(1).getType());
  }

  @Test
  void preservesOrdinaryJsonAndCodeExamplesAndQuotes() {
    String ordinaryJsonProse =
        """
        Your sample row looks like {"customer_id": 42, "status": "ACTIVE"}.
        And this business list {"proposals":[{"title":"Q1 Budget","type":"marketing"}]} is not Hop.
        Also generic array [{"id":1,"name":"Alice"}] stays untouched.
        """;
    AiAdvisorResponse r1 = AiProposalParser.parse(ordinaryJsonProse);
    assertFalse(r1.isProposalBlockPresent());
    assertTrue(r1.getProposals().isEmpty());
    assertTrue(r1.getMarkdownAdvice().contains("\"customer_id\": 42"));
    assertTrue(r1.getMarkdownAdvice().contains("Q1 Budget"));
    assertTrue(r1.getMarkdownAdvice().contains("Alice"));

    String codeExamples =
        """
        Example row payload:

        ```json
        {
          "customer_id": 1001,
          "active": true
        }
        ```

        Quoted example should also stay untouched:
        > ```hop_proposals
        > {"proposals":[{"type":"ADD_TRANSFORM","parameters":{"transformPluginId":"Dummy","name":"Quoted"}}]}
        > ```
        """;
    AiAdvisorResponse r2 = AiProposalParser.parse(codeExamples);
    assertFalse(r2.isProposalBlockPresent());
    assertTrue(r2.getProposals().isEmpty());
    assertTrue(r2.getMarkdownAdvice().contains("\"customer_id\": 1001"));
    assertTrue(r2.getMarkdownAdvice().contains("Quoted"));
  }

  @Test
  void keepsUnrelatedCodeBlocksAlongsideExtractedProposalBlock() {
    String raw =
        """
        First check SQL:

        ```sql
        SELECT id, name FROM customers WHERE active = true;
        ```

        Sample output:

        ```json
        {"rows": [{"id": 1}]}
        ```

        Apply this transform:

        ```json
        {
          "proposals": [
            {
              "type": "ADD_TRANSFORM",
              "parameters": {
                "transformPluginId": "TableInput",
                "name": "Load customers"
              }
            }
          ]
        }
        ```

        Verify row counts after applying.
        """;

    AiAdvisorResponse response = AiProposalParser.parse(raw);

    assertTrue(response.isProposalBlockPresent());
    assertEquals(1, response.getProposals().size());
    assertEquals("TableInput", response.getProposals().get(0).parameter("transformPluginId"));
    assertTrue(response.getMarkdownAdvice().contains("SELECT id, name FROM customers"));
    assertTrue(response.getMarkdownAdvice().contains("{\"rows\": [{\"id\": 1}]}"));
    assertTrue(response.getMarkdownAdvice().contains("Verify row counts after applying."));
    assertFalse(response.getMarkdownAdvice().contains("TableInput"));
  }

  @Test
  void flagsMalformedOrInvalidProposalAttemptsWithoutDroppingSilently() {
    String malformedJsonBlock =
        """
        Guidance before.

        ```json
        { "hop_proposals": { "proposals": [ broken json
        ```
        """;
    AiAdvisorResponse r1 = AiProposalParser.parse(malformedJsonBlock);
    assertTrue(r1.isProposalBlockPresent());
    assertTrue(r1.getProposals().isEmpty());
    assertFalse(r1.getProposalParseErrors().isEmpty());
    assertTrue(r1.getMarkdownAdvice().contains("Guidance before."));

    String invalidExplicitStructure =
        """
        Keep this text.

        ```hop_proposals
        {"proposals":[{"description":"missing type"},{"type":"ADD_TRANSFORM","parameters":"not-an-object"}]}
        ```
        """;
    AiAdvisorResponse r2 = AiProposalParser.parse(invalidExplicitStructure);
    assertTrue(r2.isProposalBlockPresent());
    assertTrue(r2.getProposals().isEmpty());
    assertEquals(2, r2.getProposalParseErrors().size());
    assertTrue(r2.getProposalParseErrors().get(0).contains("#1"));
    assertTrue(r2.getProposalParseErrors().get(1).contains("#2"));
    assertTrue(r2.getMarkdownAdvice().contains("Keep this text."));

    String invalidWrapperType =
        """
        ```json
        {"hop_proposals":"invalid-string"}
        ```
        """;
    AiAdvisorResponse r3 = AiProposalParser.parse(invalidWrapperType);
    assertTrue(r3.isProposalBlockPresent());
    assertTrue(r3.getProposals().isEmpty());
    assertFalse(r3.getProposalParseErrors().isEmpty());
  }

  @Test
  void preservesValidProposalsWhileRecordingDiagnosticsForInvalidArrayElement() {
    String raw =
        """
        Here are the 6 pipeline changes.

        ```hop_proposals
        {
          "proposals": [
            {"type":"ADD_TRANSFORM","description":"Read Input","parameters":{"transformPluginId":"Dummy","name":"ReadInput"}},
            {"type":"ADD_TRANSFORM","description":"Sort Rows","parameters":{"transformPluginId":"Dummy","name":"SortRows"}},
            {"type":"ADD_TRANSFORM","description":"Deduplicate Customers","parameters":"not-an-object"},
            {"type":"ADD_TRANSFORM","description":"Standardize Phone","parameters":{"transformPluginId":"Dummy","name":"StandardizePhone"}},
            {"type":"ADD_TRANSFORM","description":"Add Constants","parameters":{"transformPluginId":"Dummy","name":"AddConstants"}},
            {"type":"ADD_TRANSFORM","description":"Write Output","parameters":{"transformPluginId":"Dummy","name":"WriteOutput"}}
          ]
        }
        ```
        """;

    AiAdvisorResponse response = AiProposalParser.parse(raw);

    assertTrue(response.isProposalBlockPresent());
    assertEquals(5, response.getProposals().size());
    assertEquals(1, response.getProposalParseErrors().size());
    String error = response.getProposalParseErrors().get(0);
    assertTrue(error.contains("#3"), error);
    assertTrue(error.contains("Deduplicate Customers"), error);
    assertTrue(error.contains("'parameters' must be a JSON object"), error);

    String xmlRaw =
        """
        <hop_proposals>
        {"proposals":[
          {"type":"ADD_TRANSFORM","description":"Stage","parameters":{"transformPluginId":"Dummy","name":"Stage"}},
          {"description":"Broken entry"}
        ]}
        </hop_proposals>
        """;
    AiAdvisorResponse xmlResponse = AiProposalParser.parse(xmlRaw);
    assertTrue(xmlResponse.isProposalBlockPresent());
    assertEquals(1, xmlResponse.getProposals().size());
    assertEquals(1, xmlResponse.getProposalParseErrors().size());
    assertTrue(xmlResponse.getProposalParseErrors().get(0).contains("#2"));
  }

  @Test
  void recordsDiagnosticsForGenericFencedAndUnfencedJsonWithMalformedElement() {
    String fencedGeneric =
        """
        Suggested change:

        ```json
        {
          "proposals": [
            {
              "type": "ADD_TRANSFORM",
              "description": "Step A",
              "parameters": {
                "transformPluginId": "Dummy",
                "name": "StepA"
              }
            },
            {
              "malformed": true
            }
          ]
        }
        ```
        """;
    AiAdvisorResponse fencedResponse = AiProposalParser.parse(fencedGeneric);
    assertTrue(fencedResponse.isProposalBlockPresent());
    assertEquals(1, fencedResponse.getProposals().size());
    assertEquals("StepA", fencedResponse.getProposals().get(0).parameter("name"));
    assertEquals(1, fencedResponse.getProposalParseErrors().size());
    assertTrue(fencedResponse.getProposalParseErrors().get(0).contains("#2"));

    String unfencedGeneric =
        """
        Here are the updates:

        {
          "proposals": [
            {
              "type": "ADD_TRANSFORM",
              "parameters": {
                "transformPluginId": "Dummy",
                "name": "StepA"
              }
            },
            {
              "malformed": true
            }
          ]
        }

        End of response.
        """;
    AiAdvisorResponse unfencedResponse = AiProposalParser.parse(unfencedGeneric);
    assertTrue(unfencedResponse.isProposalBlockPresent());
    assertEquals(1, unfencedResponse.getProposals().size());
    assertEquals("StepA", unfencedResponse.getProposals().get(0).parameter("name"));
    assertEquals(1, unfencedResponse.getProposalParseErrors().size());
    assertTrue(unfencedResponse.getMarkdownAdvice().contains("End of response."));

    String unfencedMissingParams =
        """
        {
          "proposals": [
            { "type": "ADD_TRANSFORM", "name": "StepA" },
            { "malformed": true }
          ]
        }
        """;
    AiAdvisorResponse missingParamsResponse = AiProposalParser.parse(unfencedMissingParams);
    assertTrue(missingParamsResponse.isProposalBlockPresent());
    assertTrue(missingParamsResponse.getProposals().isEmpty());
    assertEquals(2, missingParamsResponse.getProposalParseErrors().size());

    String unrelatedJson =
        """
        ```json
        {
          "proposals": [
            { "title": "Q1 Budget", "type": "marketing" }
          ]
        }
        ```
        Also unrelated: {"malformed": true}
        """;
    AiAdvisorResponse unrelatedResponse = AiProposalParser.parse(unrelatedJson);
    assertFalse(unrelatedResponse.isProposalBlockPresent());
    assertTrue(unrelatedResponse.getProposals().isEmpty());
    assertTrue(unrelatedResponse.getProposalParseErrors().isEmpty());
  }
}
