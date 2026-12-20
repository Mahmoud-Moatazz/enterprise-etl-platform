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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.hop.core.json.HopJson;
import org.apache.hop.core.util.Utils;

/**
 * Parses advisory text and extracts {@code hop_proposals} JSON blocks. Third-party advisors that
 * use a different fence override {@link IAiAdvisor#parseResponse(String)}.
 */
public final class AiProposalParser {

  private static final Pattern FENCE_OPEN_PATTERN = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");
  private static final Pattern EXPLICIT_FENCE_INFO =
      Pattern.compile("^hop[_-]proposals(?:\\s*:|\\s+json)?$", Pattern.CASE_INSENSITIVE);
  private static final Pattern JSON_FENCE_INFO =
      Pattern.compile("^(?:json|jsonc)$", Pattern.CASE_INSENSITIVE);
  private static final Pattern XML_WRAPPER_PATTERN =
      Pattern.compile(
          "<hop[_-]proposals\\b[^>]*>([\\s\\S]*?)</hop[_-]proposals>", Pattern.CASE_INSENSITIVE);
  private static final Pattern HOP_PROPOSAL_TYPE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]{2,}$");
  private static final Pattern STRONG_HOP_TYPE_PATTERN =
      Pattern.compile(
          "^(?:.*_(?:TRANSFORM|TRANSFORMS|PIPELINE_HOP|PIPELINE_NOTE|ACTION|ACTIONS|WORKFLOW_HOP|WORKFLOW_NOTE|METADATA))$");
  private static final Pattern JSON_HINT_PATTERN =
      Pattern.compile("\"hop[_-]proposals\"", Pattern.CASE_INSENSITIVE);

  private static final ObjectMapper MAPPER = HopJson.newMapper();

  private AiProposalParser() {}

  public static boolean hasProposalBlock(String rawResponse) {
    return parse(rawResponse).isProposalBlockPresent();
  }

  public static AiAdvisorResponse parse(String rawResponse) {
    AiAdvisorResponse response = new AiAdvisorResponse();
    response.setRawResponse(rawResponse);
    if (Utils.isEmpty(rawResponse)) {
      response.setMarkdownAdvice("");
      return response;
    }

    List<AiProposal> proposals = new ArrayList<>();
    List<String> parseErrors = new ArrayList<>();
    List<Span> removalSpans = new ArrayList<>();
    List<Span> protectedSpans = new ArrayList<>();
    boolean[] blockPresent = {false};

    scanFencedBlocks(
        rawResponse, proposals, parseErrors, removalSpans, protectedSpans, blockPresent);
    scanXmlWrappers(
        rawResponse, proposals, parseErrors, removalSpans, protectedSpans, blockPresent);
    scanUnfencedJson(
        rawResponse, proposals, parseErrors, removalSpans, protectedSpans, blockPresent);

    response.setProposalBlockPresent(blockPresent[0]);
    response.setProposalParseErrors(parseErrors);
    response.setMarkdownAdvice(stripSpans(rawResponse, removalSpans));
    response.setProposals(proposals);
    return response;
  }

  private static void scanFencedBlocks(
      String text,
      List<AiProposal> proposals,
      List<String> parseErrors,
      List<Span> removalSpans,
      List<Span> protectedSpans,
      boolean[] blockPresent) {
    int length = text.length();
    int pos = 0;
    boolean inFence = false;
    char fenceChar = 0;
    int fenceLength = 0;
    String fenceInfo = "";
    int blockStart = 0;
    int bodyStart = 0;

    while (pos < length) {
      int lineStart = pos;
      int newlineIdx = text.indexOf('\n', pos);
      int lineContentEnd = newlineIdx >= 0 ? newlineIdx : length;
      int nextPos = newlineIdx >= 0 ? newlineIdx + 1 : length;
      String rawLine = text.substring(lineStart, lineContentEnd);
      String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;

      if (!inFence) {
        if (isBlockquoteLine(line)) {
          protectedSpans.add(new Span(lineStart, nextPos));
          pos = nextPos;
          continue;
        }
        Matcher openMatcher = FENCE_OPEN_PATTERN.matcher(line);
        if (openMatcher.matches()) {
          String fence = openMatcher.group(1);
          String info = normalizeFenceInfo(openMatcher.group(2));
          // Backtick code fences cannot have backticks inside info strings in CommonMark.
          if (fence.charAt(0) != '`' || info.indexOf('`') < 0) {
            inFence = true;
            fenceChar = fence.charAt(0);
            fenceLength = fence.length();
            fenceInfo = info;
            blockStart = lineStart;
            bodyStart = nextPos;
          }
        }
      } else if (isClosingFence(line, fenceChar, fenceLength)) {
        String body = text.substring(bodyStart, lineStart);
        int blockEnd = nextPos;
        handleFencedBlock(
            fenceInfo,
            body,
            blockStart,
            blockEnd,
            proposals,
            parseErrors,
            removalSpans,
            protectedSpans,
            blockPresent);
        inFence = false;
      }
      pos = nextPos;
    }

    // Handle a hop_proposals / json fence that reached EOF without a closing fence line.
    if (inFence) {
      String body = bodyStart <= length ? text.substring(bodyStart) : "";
      if (EXPLICIT_FENCE_INFO.matcher(fenceInfo).matches()) {
        handleFencedBlock(
            fenceInfo,
            body,
            blockStart,
            length,
            proposals,
            parseErrors,
            removalSpans,
            protectedSpans,
            blockPresent);
      } else if (JSON_FENCE_INFO.matcher(fenceInfo).matches()) {
        ParseAttempt attempt = parseProposalJson(body, true);
        if (attempt.recognizedProposalAttempt) {
          blockPresent[0] = true;
          removalSpans.add(new Span(blockStart, length));
          proposals.addAll(attempt.proposals);
          parseErrors.addAll(attempt.errors);
        } else {
          protectedSpans.add(new Span(blockStart, length));
        }
      } else {
        protectedSpans.add(new Span(blockStart, length));
      }
    }
  }

  private static void handleFencedBlock(
      String fenceInfo,
      String body,
      int blockStart,
      int blockEnd,
      List<AiProposal> proposals,
      List<String> parseErrors,
      List<Span> removalSpans,
      List<Span> protectedSpans,
      boolean[] blockPresent) {
    boolean explicitProposalFence = EXPLICIT_FENCE_INFO.matcher(fenceInfo).matches();
    boolean jsonOrUntagged =
        Utils.isEmpty(fenceInfo) || JSON_FENCE_INFO.matcher(fenceInfo).matches();

    if (explicitProposalFence) {
      blockPresent[0] = true;
      removalSpans.add(new Span(blockStart, blockEnd));
      ParseAttempt attempt = parseProposalJson(stripOptionalLanguageHeader(body), false);
      proposals.addAll(attempt.proposals);
      parseErrors.addAll(attempt.errors);
      if (attempt.proposals.isEmpty() && attempt.errors.isEmpty()) {
        parseErrors.add("Failed to parse hop_proposals block");
      }
      return;
    }

    if (jsonOrUntagged) {
      ParseAttempt attempt = parseProposalJson(body, true);
      if (attempt.recognizedProposalAttempt) {
        blockPresent[0] = true;
        removalSpans.add(new Span(blockStart, blockEnd));
        proposals.addAll(attempt.proposals);
        parseErrors.addAll(attempt.errors);
        return;
      }
    }

    // Keep unrelated code blocks intact and shield them from later XML / unfenced JSON scans.
    protectedSpans.add(new Span(blockStart, blockEnd));
  }

  private static void scanXmlWrappers(
      String text,
      List<AiProposal> proposals,
      List<String> parseErrors,
      List<Span> removalSpans,
      List<Span> protectedSpans,
      boolean[] blockPresent) {
    List<Span> inlineCodeSpans = findInlineCodeSpans(text);
    Matcher matcher = XML_WRAPPER_PATTERN.matcher(text);
    while (matcher.find()) {
      int start = matcher.start();
      int end = matcher.end();
      if (overlapsAny(start, end, removalSpans)
          || overlapsAny(start, end, protectedSpans)
          || overlapsAny(start, end, inlineCodeSpans)) {
        continue;
      }
      String inner = matcher.group(1) == null ? "" : matcher.group(1).trim();
      if (Utils.isEmpty(inner) || (!inner.startsWith("{") && !inner.startsWith("["))) {
        continue;
      }
      ParseAttempt attempt = parseProposalJson(inner, false);
      if (!attempt.proposals.isEmpty()
          || attempt.recognizedProposalAttempt
          || looksMalformedJsonAttempt(inner)) {
        blockPresent[0] = true;
        removalSpans.add(new Span(start, end));
        proposals.addAll(attempt.proposals);
        parseErrors.addAll(attempt.errors);
        if (attempt.proposals.isEmpty() && attempt.errors.isEmpty()) {
          parseErrors.add("Failed to parse <hop_proposals> block");
        }
      }
    }
  }

  private static List<Span> findInlineCodeSpans(String text) {
    List<Span> spans = new ArrayList<>();
    int i = 0;
    int len = text.length();
    while (i < len) {
      if (text.charAt(i) == '`') {
        int end = skipInlineCode(text, i);
        if (end > i + 1) {
          spans.add(new Span(i, end));
        }
        i = end;
      } else {
        i++;
      }
    }
    return spans;
  }

  private static void scanUnfencedJson(
      String text,
      List<AiProposal> proposals,
      List<String> parseErrors,
      List<Span> removalSpans,
      List<Span> protectedSpans,
      boolean[] blockPresent) {
    int length = text.length();
    int i = 0;
    while (i < length) {
      if (overlapsAny(i, i + 1, removalSpans) || overlapsAny(i, i + 1, protectedSpans)) {
        i++;
        continue;
      }
      char c = text.charAt(i);
      if (c == '`') {
        i = skipInlineCode(text, i);
        continue;
      }
      if (c != '{' && c != '[') {
        i++;
        continue;
      }
      int end = findBalancedJsonEnd(text, i);
      if (end < 0) {
        // Check for truncated unfenced JSON that explicitly attempts hop_proposals.
        String tail = text.substring(i);
        if (JSON_HINT_PATTERN.matcher(tail).find()) {
          blockPresent[0] = true;
          parseErrors.add("Detected truncated or unbalanced hop_proposals JSON block");
        }
        break;
      }
      if (overlapsAny(i, end, removalSpans) || overlapsAny(i, end, protectedSpans)) {
        i = end;
        continue;
      }
      String candidate = text.substring(i, end);
      ParseAttempt attempt = parseProposalJson(candidate, true);
      if (attempt.recognizedProposalAttempt) {
        blockPresent[0] = true;
        removalSpans.add(new Span(i, end));
        proposals.addAll(attempt.proposals);
        parseErrors.addAll(attempt.errors);
        i = end;
        continue;
      }
      i++;
    }
  }

  private static ParseAttempt parseProposalJson(String jsonText, boolean strictAmbiguousCheck) {
    if (Utils.isEmpty(jsonText)) {
      return ParseAttempt.NOT_PROPOSAL;
    }
    String trimmed = jsonText.trim();
    if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
      return ParseAttempt.NOT_PROPOSAL;
    }
    try {
      JsonNode root = MAPPER.readTree(trimmed);
      JsonNode array = null;
      boolean hasExplicitWrapper = false;
      boolean hasProposalsWrapper = false;
      boolean allowPartialInArray = !strictAmbiguousCheck;

      if (root.isObject()) {
        JsonNode hopWrapper = firstPresentField(root, "hop_proposals", "hop-proposals");
        if (hopWrapper != null && !hopWrapper.isMissingNode()) {
          hasExplicitWrapper = true;
          allowPartialInArray = true;
          if (hopWrapper.isObject()) {
            array = firstPresentField(hopWrapper, "proposals");
          } else if (hopWrapper.isArray()) {
            array = hopWrapper;
          }
        } else if (root.has("proposals")) {
          hasProposalsWrapper = true;
          array = root.get("proposals");
        }
      } else if (root.isArray()) {
        array = root;
      }

      if (array == null || !array.isArray()) {
        if (hasExplicitWrapper) {
          return new ParseAttempt(
              true,
              List.of(),
              List.of("Expected a JSON array of proposals inside hop_proposals block"));
        }
        return ParseAttempt.NOT_PROPOSAL;
      }

      if (array.isEmpty()) {
        if (hasExplicitWrapper || !strictAmbiguousCheck) {
          return new ParseAttempt(
              true, List.of(), List.of("hop_proposals block contained an empty proposals array"));
        }
        return ParseAttempt.NOT_PROPOSAL;
      }

      if (strictAmbiguousCheck && !hasExplicitWrapper) {
        if (hasProposalsWrapper) {
          if (!hasConfidentHopProposalSignal(array)) {
            return ParseAttempt.NOT_PROPOSAL;
          }
          allowPartialInArray = true;
        } else if (!allPlausibleProposalNodes(array)) {
          return ParseAttempt.NOT_PROPOSAL;
        }
      }

      List<AiProposal> extracted = new ArrayList<>();
      List<String> diagnostics = new ArrayList<>();
      boolean valid = true;
      int index = 0;
      for (JsonNode node : array) {
        AiProposal proposal = toProposal(node, !strictAmbiguousCheck);
        if (proposal == null) {
          valid = false;
          diagnostics.add(describeRejectedElement(index, node, !strictAmbiguousCheck));
          if (!allowPartialInArray) {
            return new ParseAttempt(
                hasExplicitWrapper || !strictAmbiguousCheck, List.of(), diagnostics);
          }
        } else {
          extracted.add(proposal);
        }
        index++;
      }
      if (!valid && !allowPartialInArray) {
        return new ParseAttempt(
            hasExplicitWrapper || !strictAmbiguousCheck, List.of(), diagnostics);
      }
      return new ParseAttempt(true, extracted, diagnostics);
    } catch (Exception e) {
      if (!strictAmbiguousCheck || JSON_HINT_PATTERN.matcher(trimmed).find()) {
        String detail =
            !Utils.isEmpty(e.getMessage()) ? e.getMessage().lines().findFirst().orElse("") : "";
        String msg =
            Utils.isEmpty(detail)
                ? "Invalid JSON in hop_proposals block"
                : "Invalid JSON in hop_proposals block: " + detail;
        return new ParseAttempt(true, List.of(), List.of(msg));
      }
      return ParseAttempt.NOT_PROPOSAL;
    }
  }

  private static boolean hasConfidentHopProposalSignal(JsonNode array) {
    if (array == null || !array.isArray() || array.isEmpty()) {
      return false;
    }
    for (JsonNode node : array) {
      if (isPlausibleProposalNode(node)) {
        return true;
      }
      if (node != null && node.isObject()) {
        String typeValue = node.path("type").asText("").trim();
        if (STRONG_HOP_TYPE_PATTERN.matcher(typeValue).matches()) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean allPlausibleProposalNodes(JsonNode array) {
    if (array == null || !array.isArray() || array.isEmpty()) {
      return false;
    }
    for (JsonNode node : array) {
      if (!isPlausibleProposalNode(node)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isPlausibleProposalNode(JsonNode node) {
    if (node == null || !node.isObject()) {
      return false;
    }
    String typeValue = node.path("type").asText("").trim();
    if (!HOP_PROPOSAL_TYPE_PATTERN.matcher(typeValue).matches()) {
      return false;
    }
    JsonNode parameters = node.get("parameters");
    return parameters != null && parameters.isObject();
  }

  private static AiProposal toProposal(JsonNode node, boolean allowMissingParameters) {
    if (node == null || !node.isObject()) {
      return null;
    }
    String typeValue = node.path("type").asText("");
    if (Utils.isEmpty(typeValue)) {
      return null;
    }
    JsonNode parameters = node.get("parameters");
    if (parameters != null && !parameters.isNull() && !parameters.isObject()) {
      return null;
    }
    if (!allowMissingParameters && (parameters == null || !parameters.isObject())) {
      return null;
    }
    AiProposal proposal = new AiProposal();
    String id = node.path("id").asText("");
    proposal.setId(Utils.isEmpty(id) ? null : id);
    proposal.setDescription(node.path("description").asText(""));
    proposal.setRiskLevel(parseRisk(node.path("riskLevel").asText("MEDIUM")));
    proposal.setType(typeValue.trim());
    if (parameters != null && parameters.isObject()) {
      Map<String, String> map = new LinkedHashMap<>();
      Iterator<Map.Entry<String, JsonNode>> fields = parameters.fields();
      while (fields.hasNext()) {
        Map.Entry<String, JsonNode> entry = fields.next();
        map.put(entry.getKey(), parameterValue(entry.getValue()));
      }
      proposal.setParameters(map);
    }
    return proposal;
  }

  private static String describeRejectedElement(
      int index, JsonNode node, boolean allowMissingParameters) {
    String prefix = "Proposal element #" + (index + 1);
    if (node == null || !node.isObject()) {
      return prefix + " rejected: expected a JSON object";
    }
    StringBuilder context = new StringBuilder();
    String typeValue = node.path("type").asText("").trim();
    String desc = node.path("description").asText("").trim();
    if (!Utils.isEmpty(typeValue)) {
      context.append("type='").append(typeValue).append('\'');
    }
    if (!Utils.isEmpty(desc)) {
      if (!context.isEmpty()) {
        context.append(", ");
      }
      context.append("description='").append(desc).append('\'');
    }
    String label = context.isEmpty() ? prefix : prefix + " (" + context + ")";
    if (Utils.isEmpty(typeValue)) {
      return label + " rejected: missing required 'type'";
    }
    JsonNode parameters = node.get("parameters");
    if (parameters != null && !parameters.isNull() && !parameters.isObject()) {
      return label + " rejected: 'parameters' must be a JSON object";
    }
    if (!allowMissingParameters && (parameters == null || !parameters.isObject())) {
      return label + " rejected: 'parameters' object is required";
    }
    return label + " rejected: invalid proposal structure";
  }

  private static JsonNode firstPresentField(JsonNode object, String... names) {
    for (String target : names) {
      if (object.has(target)) {
        return object.get(target);
      }
      Iterator<Map.Entry<String, JsonNode>> it = object.fields();
      while (it.hasNext()) {
        Map.Entry<String, JsonNode> entry = it.next();
        if (entry.getKey().equalsIgnoreCase(target)) {
          return entry.getValue();
        }
      }
    }
    return null;
  }

  private static boolean looksMalformedJsonAttempt(String inner) {
    return !Utils.isEmpty(inner) && (inner.startsWith("{") || inner.startsWith("["));
  }

  private static boolean isBlockquoteLine(String line) {
    int i = 0;
    while (i < line.length() && i < 3 && line.charAt(i) == ' ') {
      i++;
    }
    return i < line.length() && line.charAt(i) == '>';
  }

  private static String normalizeFenceInfo(String rawInfo) {
    if (rawInfo == null) {
      return "";
    }
    return rawInfo.trim().toLowerCase(Locale.ROOT);
  }

  private static boolean isClosingFence(String line, char fenceChar, int minFenceLen) {
    int i = 0;
    while (i < line.length() && i < 3 && line.charAt(i) == ' ') {
      i++;
    }
    int count = 0;
    while (i + count < line.length() && line.charAt(i + count) == fenceChar) {
      count++;
    }
    if (count < minFenceLen) {
      return false;
    }
    for (int j = i + count; j < line.length(); j++) {
      if (!Character.isWhitespace(line.charAt(j))) {
        return false;
      }
    }
    return true;
  }

  private static String stripOptionalLanguageHeader(String body) {
    if (Utils.isEmpty(body)) {
      return "";
    }
    String trimmed = body.trim();
    if (trimmed.toLowerCase(Locale.ROOT).startsWith("json\n")) {
      return trimmed.substring(5).trim();
    }
    if (trimmed.toLowerCase(Locale.ROOT).startsWith("json\r\n")) {
      return trimmed.substring(6).trim();
    }
    return trimmed;
  }

  private static int skipInlineCode(String text, int start) {
    int len = text.length();
    int tickCount = 0;
    while (start + tickCount < len && text.charAt(start + tickCount) == '`') {
      tickCount++;
    }
    int i = start + tickCount;
    while (i < len) {
      if (text.charAt(i) == '`') {
        int closeCount = 0;
        while (i + closeCount < len && text.charAt(i + closeCount) == '`') {
          closeCount++;
        }
        if (closeCount == tickCount) {
          return i + closeCount;
        }
        i += closeCount;
      } else {
        i++;
      }
    }
    return start + tickCount;
  }

  private static int findBalancedJsonEnd(String text, int start) {
    char open = text.charAt(start);
    char expectedClose = open == '{' ? '}' : ']';
    int depth = 0;
    boolean inString = false;
    boolean escape = false;
    int len = text.length();
    for (int i = start; i < len; i++) {
      char c = text.charAt(i);
      if (inString) {
        if (escape) {
          escape = false;
        } else if (c == '\\') {
          escape = true;
        } else if (c == '"') {
          inString = false;
        }
        continue;
      }
      if (c == '"') {
        inString = true;
      } else if (c == '{' || c == '[') {
        depth++;
      } else if (c == '}' || c == ']') {
        depth--;
        if (depth == 0) {
          return c == expectedClose ? i + 1 : -1;
        }
        if (depth < 0) {
          return -1;
        }
      }
    }
    return -1;
  }

  private static boolean overlapsAny(int start, int end, List<Span> spans) {
    for (Span span : spans) {
      if (start < span.end && end > span.start) {
        return true;
      }
    }
    return false;
  }

  private static String stripSpans(String text, List<Span> removalSpans) {
    if (removalSpans.isEmpty()) {
      return text.trim();
    }
    List<Span> sorted = new ArrayList<>(removalSpans);
    sorted.sort(Comparator.comparingInt(s -> s.start));
    StringBuilder out = new StringBuilder(text.length());
    int cursor = 0;
    for (Span span : sorted) {
      if (span.start > cursor) {
        out.append(text, cursor, span.start);
      }
      cursor = Math.max(cursor, span.end);
    }
    if (cursor < text.length()) {
      out.append(text, cursor, text.length());
    }
    String result = out.toString().replaceAll("(\\r?\\n){3,}", "\n\n");
    return result.trim();
  }

  private record Span(int start, int end) {}

  private record ParseAttempt(
      boolean recognizedProposalAttempt, List<AiProposal> proposals, List<String> errors) {
    private static final ParseAttempt NOT_PROPOSAL = new ParseAttempt(false, List.of(), List.of());
  }

  /**
   * Object and array parameter values (typical for {@code json} / {@code config}) must be kept as
   * JSON text. {@link JsonNode#asText()} returns empty for those nodes.
   */
  public static String parameterValue(JsonNode value) {
    if (value == null || value.isNull() || value.isMissingNode()) {
      return "";
    }
    if (value.isTextual() || value.isNumber() || value.isBoolean()) {
      return value.asText("");
    }
    if (value.isObject() || value.isArray()) {
      try {
        return MAPPER.writeValueAsString(value);
      } catch (Exception e) {
        return "";
      }
    }
    return value.asText("");
  }

  private static String parseRisk(String value) {
    if (Utils.isEmpty(value)) {
      return "MEDIUM";
    }
    String normalized = value.trim().toUpperCase();
    if ("LOW".equals(normalized) || "MEDIUM".equals(normalized) || "HIGH".equals(normalized)) {
      return normalized;
    }
    return "MEDIUM";
  }
}
