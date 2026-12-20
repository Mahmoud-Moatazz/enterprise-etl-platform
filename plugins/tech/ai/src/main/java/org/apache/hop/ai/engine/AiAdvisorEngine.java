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

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.output.FinishReason;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.hop.ai.advisor.AiAdvisorPrompt;
import org.apache.hop.ai.advisor.AiAdvisorRequest;
import org.apache.hop.ai.advisor.AiAdvisorResponse;
import org.apache.hop.ai.advisor.IAiAdvisor;
import org.apache.hop.ai.config.HopAiConfig;
import org.apache.hop.ai.config.HopAiConfigSingleton;
import org.apache.hop.ai.metadata.AiProvider;
import org.apache.hop.ai.session.AiAdvisorSession;
import org.apache.hop.ai.session.AiAdvisorTurn;
import org.apache.hop.core.Const;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.util.Utils;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.metadata.api.IHopMetadataProvider;

/** Runs one advisory turn: advisor prompt → {@link AiChatFactory} → parsed response. */
public final class AiAdvisorEngine {

  private static final Pattern PROPOSAL_FENCE_LINE =
      Pattern.compile("^ {0,3}(`{3,}|~{3,})\\s*(.*)$");
  private static final Pattern EXPLICIT_PROPOSAL_INFO =
      Pattern.compile("^hop[_-]proposals(?:\\s*:|\\s+json)?$", Pattern.CASE_INSENSITIVE);
  private static final Pattern JSON_PROPOSAL_INFO =
      Pattern.compile("^(?:json|jsonc)$", Pattern.CASE_INSENSITIVE);
  private static final Pattern URL_QUERY_PARAM_PATTERN =
      Pattern.compile("(?<=[\\w/.-])\\?[a-zA-Z0-9_=&%.-]+");
  private static final Pattern SQL_PLACEHOLDER_PATTERN =
      Pattern.compile(
          "(?:'\\?'|(?:=|<>|!=|<=|>=|<|>|,|\\(|\\bVALUES\\b|\\bIN\\b|\\bLIKE\\b|\\bSET\\b)\\s*\\?)",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern CONDITIONAL_OFFER_PATTERN =
      Pattern.compile(
          "(?:if you(?:'d| would)? like(?: me)? to|if you want(?: me)? to|would you like(?: me)? to|let me know)",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern DEFERRED_PROPOSAL_NARRATION =
      Pattern.compile(
          "\\b(?:let me|i will|i'll|i am going to|i'm going to|ready to|proceeding to)\\s+"
              + "(?:now\\s+)?(?:create|build|generate|prepare|construct|assemble|draft|write|"
              + "emit|output|put together|produce|design|provide)\\b[^.?!\\n]{0,120}\\b"
              + "(?:proposal|proposals|hop_proposals|pipeline|workflow|transforms?|actions?|hops?|changes?|json)\\b",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern TRANSITION_STATUS_NARRATION =
      Pattern.compile(
          "\\b(?:(?:now|great|okay),?\\s+)?i have\\s+(?:a\\s+clear\\s+picture|"
              + "all\\s+the\\s+(?:information|details|metadata|columns|transforms?|requirements)|"
              + "everything\\s+needed)\\b[^\\n]{0,180}\\b"
              + "(?:let me|i will|i'll|i am going to|i'm going to|next)\\b",
          Pattern.CASE_INSENSITIVE);

  private static final String LENGTH_TRAILING_NOTE =
      "[Note: trailing explanation after the proposal block was truncated at the model output token limit.]\n\n";

  private AiAdvisorEngine() {}

  public static AiAdvisorResponse advise(
      AiAdvisorSession session,
      IAiAdvisor advisor,
      IVariables variables,
      IHopMetadataProvider metadataProvider)
      throws HopException {
    return advise(session, advisor, variables, metadataProvider, null);
  }

  /**
   * @param logExcerpt execution log captured on the UI thread before this method runs in the
   *     background. When non-null it is used as-is so SWT log widgets are not touched here.
   */
  public static AiAdvisorResponse advise(
      AiAdvisorSession session,
      IAiAdvisor advisor,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      String logExcerpt)
      throws HopException {
    return advise(
        session,
        session != null ? session.getActiveRequestId() : null,
        advisor,
        variables,
        metadataProvider,
        logExcerpt);
  }

  public static AiAdvisorResponse advise(
      AiAdvisorSession session,
      String requestId,
      IAiAdvisor advisor,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      String logExcerpt)
      throws HopException {
    HopAiConfig config = HopAiConfigSingleton.getConfig();
    if (!config.isAiEnabled()) {
      throw new HopException(
          "AI advisory is disabled. Enable it under Configuration → Plugins → AI Assistant.");
    }
    if (advisor == null) {
      throw new HopException("Select an AI advisor for this session.");
    }
    AiProvider provider = loadProvider(session, metadataProvider);
    AiAdvisorRequest request = toRequest(session, variables, metadataProvider, logExcerpt);

    if (isRequestCancelled(session, requestId)) {
      throw new HopException("AI request was cancelled");
    }
    AiAdvisorPrompt prompt = advisor.buildPrompt(request);
    AiAdvisorExtraContext.apply(prompt, advisor, variables);
    List<ChatMessage> history = historyFrom(session);
    IAiToolExecutor toolExecutor =
        advisor instanceof IAiToolAwareAdvisor toolAware ? toolAware.toolExecutor(request) : null;
    AiChatResult chat =
        AiToolChatExecutor.generateResult(
            provider,
            variables,
            prompt.getSystemPrompt(),
            prompt.getUserPrompt(),
            history,
            toolExecutor,
            () -> isRequestCancelled(session, requestId),
            requestId,
            (candidate, attempt, maxContinuations) ->
                assessResult(request, advisor, candidate, attempt, maxContinuations));
    if (isRequestCancelled(session, requestId) || Thread.currentThread().isInterrupted()) {
      throw new HopException("AI request was cancelled");
    }
    return finalizeResponse(requestId, request, advisor, chat);
  }

  static AiToolChatExecutor.ResponseAssessment assessResult(
      AiAdvisorRequest request,
      IAiAdvisor advisor,
      AiChatResult candidate,
      int attempt,
      int maxContinuations) {
    FinishReason finishReason = candidate == null ? null : candidate.getFinishReason();
    if (finishReason == FinishReason.CONTENT_FILTER) {
      return AiToolChatExecutor.ResponseAssessment.failed(
          "AI provider blocked the response under its content policy (finishReason=CONTENT_FILTER). "
              + "Rephrase the request and try again.");
    }

    String rawText = candidate == null ? "" : Const.NVL(candidate.getText(), "");
    String trimmed = rawText.trim();
    if (trimmed.isEmpty()) {
      if (attempt < maxContinuations) {
        if (candidate != null && candidate.isHasThinking()) {
          return AiToolChatExecutor.ResponseAssessment.needsContinuation(
              "Your previous reply contained only internal reasoning without a visible user-facing "
                  + "response. Provide your final answer or complete hop_proposals block now.");
        }
        return AiToolChatExecutor.ResponseAssessment.needsContinuation(
            "Your previous reply was empty. Provide your final user-facing answer or complete "
                + "hop_proposals block now.");
      }
      if (candidate != null && candidate.isHasThinking()) {
        return AiToolChatExecutor.ResponseAssessment.failed(
            "AI model returned internal reasoning only without a visible response.");
      }
      String reasonSuffix = finishReason == null ? "" : " (finishReason=" + finishReason + ")";
      return AiToolChatExecutor.ResponseAssessment.failed(
          "AI provider returned an empty response" + reasonSuffix + ".");
    }

    AiAdvisorResponse parsed = parseSafely(advisor, rawText);
    boolean hasProposals = !parsed.getProposals().isEmpty();
    boolean blockPresent = parsed.isProposalBlockPresent();
    boolean hasParseErrors = !parsed.getProposalParseErrors().isEmpty();
    boolean unclosedProposal = hasUnclosedProposalBlock(rawText);

    if (finishReason == FinishReason.LENGTH) {
      if (hasProposals && !hasParseErrors && !unclosedProposal) {
        return AiToolChatExecutor.ResponseAssessment.complete();
      }
      if (attempt < maxContinuations) {
        return AiToolChatExecutor.ResponseAssessment.needsContinuation(
            "Your previous response was cut off at the output length limit (finishReason=LENGTH). "
                + "Reply concisely now with a complete, valid, closed ```hop_proposals JSON block "
                + "or a concise final answer without extra prose.");
      }
      return AiToolChatExecutor.ResponseAssessment.failed(
          "AI response was truncated at the model output token limit (finishReason=LENGTH) before "
              + "producing a complete proposal or answer. Simplify the request or increase "
              + "HOP_AI_MAX_OUTPUT_TOKENS.");
    }

    if (unclosedProposal || (blockPresent && !hasProposals && hasParseErrors)) {
      if (attempt < maxContinuations) {
        return AiToolChatExecutor.ResponseAssessment.needsContinuation(
            "Your previous response contained an incomplete or invalid hop_proposals block. "
                + "Emit one complete, valid, closed ```hop_proposals JSON block now.");
      }
      return AiToolChatExecutor.ResponseAssessment.failed(
          "AI response contained an incomplete hop_proposals block that could not be parsed cleanly.");
    }

    if (!blockPresent && !hasProposals && isPlanningOnlyNarration(request, trimmed)) {
      if (attempt < maxContinuations) {
        return AiToolChatExecutor.ResponseAssessment.needsContinuation(
            "Your previous reply only described a plan or intention without completing the "
                + "deliverable. Do not repeat planning text. Based on the verified information and "
                + "tool results already gathered, either emit one complete, valid, closed "
                + "```hop_proposals JSON block now, or ask one concise clarification question if "
                + "required information is missing.");
      }
      return AiToolChatExecutor.ResponseAssessment.failed(
          "AI stopped after planning narration without producing a complete proposal or "
              + "clarification question. Try rephrasing the request or breaking it into smaller "
              + "steps.");
    }

    return AiToolChatExecutor.ResponseAssessment.complete();
  }

  static AiAdvisorResponse finalizeResponse(
      String requestId, AiAdvisorRequest request, IAiAdvisor advisor, AiChatResult chat)
      throws HopException {
    if (chat == null) {
      throw new HopException("AI provider returned no response.");
    }
    FinishReason finishReason = chat.getFinishReason();
    if (finishReason == FinishReason.CONTENT_FILTER) {
      throw new HopException(
          "AI provider blocked the response under its content policy (finishReason=CONTENT_FILTER). "
              + "Rephrase the request and try again.");
    }
    String rawText = Const.NVL(chat.getText(), "");
    if (rawText.trim().isEmpty()) {
      if (chat.isHasThinking()) {
        throw new HopException(
            "AI model returned internal reasoning only without a visible response.");
      }
      String reasonSuffix = finishReason == null ? "" : " (finishReason=" + finishReason + ")";
      throw new HopException("AI provider returned an empty response" + reasonSuffix + ".");
    }

    AiAdvisorResponse parsed = parseSafely(advisor, rawText);
    boolean hasProposals = !parsed.getProposals().isEmpty();
    boolean hasParseErrors = !parsed.getProposalParseErrors().isEmpty();
    boolean unclosedProposal = hasUnclosedProposalBlock(rawText);

    if (finishReason == FinishReason.LENGTH) {
      if (hasProposals && !hasParseErrors && !unclosedProposal) {
        parsed.setMarkdownAdvice(LENGTH_TRAILING_NOTE + Const.NVL(parsed.getMarkdownAdvice(), ""));
      } else {
        throw new HopException(
            "AI response was truncated at the model output token limit (finishReason=LENGTH) before "
                + "producing a complete proposal or answer. Simplify the request or increase "
                + "HOP_AI_MAX_OUTPUT_TOKENS.");
      }
    } else if (unclosedProposal
        || (parsed.isProposalBlockPresent() && !hasProposals && hasParseErrors)) {
      throw new HopException(
          "AI response contained an incomplete hop_proposals block that did not close cleanly.");
    }

    parsed.setInputTokenCount(chat.getInputTokenCount());
    parsed.setOutputTokenCount(chat.getOutputTokenCount());
    parsed.setDurationMs(chat.getDurationMs());
    parsed.setFinishReason(finishReason != null ? finishReason.name() : null);

    if (LogChannel.GENERAL.isDebug()) {
      String responseKind =
          parsed.isProposalBlockPresent()
              ? "PROPOSALS"
              : (isClarificationQuestion(rawText) ? "CLARIFICATION" : "CONVERSATION");
      LogChannel.GENERAL.logDebug(
          "AI advisor completed turn [requestId="
              + (Utils.isEmpty(requestId) ? "-" : requestId)
              + ", scenario="
              + (request != null && !Utils.isEmpty(request.getScenarioId())
                  ? request.getScenarioId()
                  : "-")
              + ", kind="
              + responseKind
              + ", proposals="
              + parsed.getProposals().size()
              + ", parseErrors="
              + parsed.getProposalParseErrors().size()
              + ", finishReason="
              + parsed.getFinishReason()
              + ", durationMs="
              + chat.getDurationMs()
              + "]");
    }
    return parsed;
  }

  static boolean isClarificationQuestion(String text) {
    if (Utils.isEmpty(text)) {
      return false;
    }
    String prose = stripTechnicalQuestionMarks(stripCodeAndQuotes(text)).trim();
    if (prose.isEmpty() || !prose.contains("?")) {
      return false;
    }
    int lastQ = prose.lastIndexOf('?');
    String trailingAfterLastQ = prose.substring(lastQ + 1).trim();
    if (DEFERRED_PROPOSAL_NARRATION.matcher(trailingAfterLastQ).find()
        || TRANSITION_STATUS_NARRATION.matcher(trailingAfterLastQ).find()) {
      return false;
    }
    if (trailingAfterLastQ.isEmpty() || trailingAfterLastQ.matches("[\"'\\)\\]\\*\\s]*")) {
      // Check if the question before the trailing '?' is an actual multi-word question rather than
      // a one-word hook without context.
      String questionClause = extractTrailingClauseBefore(prose, lastQ);
      return questionClause.indexOf(' ') >= 0
          || questionClause.equalsIgnoreCase("confirm")
          || questionClause.equalsIgnoreCase("clarify");
    }
    // Question followed by brief clarifying follow-up (e.g. "Which schema? Please specify.")
    String questionClause = extractTrailingClauseBefore(prose, lastQ);
    return questionClause.indexOf(' ') >= 0 && trailingAfterLastQ.length() <= 160;
  }

  private static String extractTrailingClauseBefore(String prose, int questionIndex) {
    int start = 0;
    for (int i = questionIndex - 1; i >= 0; i--) {
      char c = prose.charAt(i);
      if (c == '\n' || c == '.' || c == '!' || c == '?') {
        start = i + 1;
        break;
      }
    }
    return prose.substring(start, questionIndex).trim();
  }

  private static String stripTechnicalQuestionMarks(String text) {
    String cleaned = URL_QUERY_PARAM_PATTERN.matcher(text).replaceAll("");
    cleaned = SQL_PLACEHOLDER_PATTERN.matcher(cleaned).replaceAll(" ");
    return cleaned;
  }

  private static String stripCodeAndQuotes(String text) {
    String[] lines = text.replace("\r\n", "\n").split("\n", -1);
    StringBuilder out = new StringBuilder(text.length());
    boolean inFence = false;
    char fenceChar = 0;
    int fenceLen = 0;
    for (String line : lines) {
      String trimmed = line.stripLeading();
      if (!inFence && trimmed.startsWith(">")) {
        continue;
      }
      Matcher matcher = PROPOSAL_FENCE_LINE.matcher(line);
      if (!inFence) {
        if (matcher.matches()) {
          String ticks = matcher.group(1);
          inFence = true;
          fenceChar = ticks.charAt(0);
          fenceLen = ticks.length();
          continue;
        }
        out.append(stripInlineCode(line)).append('\n');
      } else if (matcher.matches()) {
        String ticks = matcher.group(1);
        String info = matcher.group(2) == null ? "" : matcher.group(2).trim();
        if (ticks.charAt(0) == fenceChar && ticks.length() >= fenceLen && info.isEmpty()) {
          inFence = false;
        }
      }
    }
    return out.toString();
  }

  private static String stripInlineCode(String line) {
    if (line.indexOf('`') < 0) {
      return line;
    }
    StringBuilder sb = new StringBuilder(line.length());
    int i = 0;
    int len = line.length();
    while (i < len) {
      if (line.charAt(i) == '`') {
        int ticks = 1;
        while (i + ticks < len && line.charAt(i + ticks) == '`') {
          ticks++;
        }
        int close = findClosingInlineBackticks(line, i + ticks, ticks);
        if (close >= 0) {
          sb.append(' ');
          i = close + ticks;
          continue;
        }
      }
      sb.append(line.charAt(i));
      i++;
    }
    return sb.toString();
  }

  private static int findClosingInlineBackticks(String line, int start, int ticks) {
    int len = line.length();
    int i = start;
    while (i < len) {
      if (line.charAt(i) == '`') {
        int count = 1;
        while (i + count < len && line.charAt(i + count) == '`') {
          count++;
        }
        if (count == ticks) {
          return i;
        }
        i += count;
      } else {
        i++;
      }
    }
    return -1;
  }

  static boolean isPlanningOnlyNarration(AiAdvisorRequest request, String trimmedText) {
    if (Utils.isEmpty(trimmedText)) {
      return false;
    }
    if (CONDITIONAL_OFFER_PATTERN.matcher(trimmedText).find()) {
      return false;
    }
    if (isClarificationQuestion(trimmedText)) {
      return false;
    }
    String prose = stripCodeAndQuotes(trimmedText);
    return DEFERRED_PROPOSAL_NARRATION.matcher(prose).find()
        || TRANSITION_STATUS_NARRATION.matcher(prose).find();
  }

  static boolean hasUnclosedProposalBlock(String rawText) {
    if (Utils.isEmpty(rawText)) {
      return false;
    }
    String normalized = rawText.replace("\r\n", "\n");
    String[] lines = normalized.split("\n", -1);
    StringBuilder outsideNonProposalCode = new StringBuilder(normalized.length());
    boolean inFence = false;
    char fenceChar = 0;
    int fenceLen = 0;
    String fenceInfo = "";
    StringBuilder fenceBody = new StringBuilder();

    for (String line : lines) {
      if (!inFence && line.stripLeading().startsWith(">")) {
        continue;
      }
      Matcher matcher = PROPOSAL_FENCE_LINE.matcher(line);
      if (!inFence) {
        if (matcher.matches()) {
          String ticks = matcher.group(1);
          String info = matcher.group(2) == null ? "" : matcher.group(2).trim();
          if (ticks.charAt(0) != '`' || info.indexOf('`') < 0) {
            inFence = true;
            fenceChar = ticks.charAt(0);
            fenceLen = ticks.length();
            fenceInfo = info;
            fenceBody.setLength(0);
            continue;
          }
        }
        outsideNonProposalCode.append(stripInlineCode(line)).append('\n');
      } else {
        if (matcher.matches()) {
          String ticks = matcher.group(1);
          String info = matcher.group(2) == null ? "" : matcher.group(2).trim();
          if (ticks.charAt(0) == fenceChar && ticks.length() >= fenceLen && info.isEmpty()) {
            inFence = false;
            fenceInfo = "";
            fenceBody.setLength(0);
            continue;
          }
        }
        fenceBody.append(line).append('\n');
      }
    }

    if (inFence) {
      if (EXPLICIT_PROPOSAL_INFO.matcher(fenceInfo).matches()) {
        return true;
      }
      if (JSON_PROPOSAL_INFO.matcher(fenceInfo).matches()) {
        String lowerBody = fenceBody.toString().toLowerCase(Locale.ROOT);
        if (lowerBody.contains("\"hop_proposals\"")
            || lowerBody.contains("\"hop-proposals\"")
            || lowerBody.contains("\"proposals\"")) {
          return true;
        }
      }
      return false;
    }

    String lowerOutside = outsideNonProposalCode.toString().toLowerCase(Locale.ROOT);
    int xmlOpen =
        Math.max(
            lowerOutside.lastIndexOf("<hop_proposals"), lowerOutside.lastIndexOf("<hop-proposals"));
    if (xmlOpen >= 0) {
      int xmlClose =
          Math.max(
              lowerOutside.lastIndexOf("</hop_proposals>"),
              lowerOutside.lastIndexOf("</hop-proposals>"));
      if (xmlClose < xmlOpen) {
        return true;
      }
    }
    return false;
  }

  private static AiAdvisorResponse parseSafely(IAiAdvisor advisor, String rawText) {
    AiAdvisorResponse parsed = advisor.parseResponse(rawText);
    if (parsed == null) {
      parsed = new AiAdvisorResponse();
      parsed.setMarkdownAdvice("");
    }
    return parsed;
  }

  private static boolean isRequestCancelled(AiAdvisorSession session, String requestId) {
    if (session == null) {
      return Thread.currentThread().isInterrupted();
    }
    return session.isCancelledFor(requestId) || Thread.currentThread().isInterrupted();
  }

  static AiAdvisorRequest toRequest(
      AiAdvisorSession session,
      IVariables variables,
      IHopMetadataProvider metadataProvider,
      String logExcerpt) {
    AiAdvisorRequest request = new AiAdvisorRequest();
    if (session == null) {
      return request;
    }
    request.setLocation(session.getLocation());
    request.setScenarioId(session.getScenarioId());
    request.setUserPrompt(
        session.isEmpty()
            ? ""
            : session.getTurns().get(session.getTurns().size() - 1).getUserPrompt());
    request.setFocusNodeName(session.getFocusNodeName());
    request.setAiProviderName(session.getProviderName());
    request.setVariables(variables);
    request.setMetadataProvider(metadataProvider);
    request.setArtifact(session.getArtifact());
    request.setInclusions(
        session.getInclusions() == null
            ? new LinkedHashMap<>()
            : new LinkedHashMap<>(session.getInclusions()));
    request.setMetadataSelections(
        session.getMetadataSelections() == null
            ? new ArrayList<>()
            : new ArrayList<>(session.getMetadataSelections()));
    request.setAttributes(copyAttributes(session.getAttributes()));
    request.setInclusionSelections(copyInclusionSelections(session.getInclusionSelections()));
    request.setFollowUp(hasSuccessfulPriorTurn(session));
    request.setAppliedChangeSummaries(session.consumePendingAppliedSummaries());
    if (logExcerpt != null) {
      request.setLogExcerpt(logExcerpt);
    } else if (session.getLogSupplier() != null) {
      request.setLogExcerpt(session.getLogSupplier().get());
    }
    return request;
  }

  static Map<String, Object> copyAttributes(Map<String, Object> source) {
    return source == null ? new LinkedHashMap<>() : new LinkedHashMap<>(source);
  }

  static Map<String, List<String>> copyInclusionSelections(Map<String, List<String>> source) {
    Map<String, List<String>> copy = new LinkedHashMap<>();
    if (source == null) {
      return copy;
    }
    for (Map.Entry<String, List<String>> entry : source.entrySet()) {
      copy.put(
          entry.getKey(),
          entry.getValue() == null ? new ArrayList<>() : new ArrayList<>(entry.getValue()));
    }
    return copy;
  }

  public static AiProvider loadProvider(
      AiAdvisorSession session, IHopMetadataProvider metadataProvider) throws HopException {
    String name = session.getProviderName();
    if (Utils.isEmpty(name)) {
      name = HopAiConfigSingleton.getConfig().getDefaultProviderName();
    }
    if (Utils.isEmpty(name)) {
      throw new HopException(
          "No AI provider is selected. Create one under Metadata → AI Provider.");
    }
    AiProvider provider = metadataProvider.getSerializer(AiProvider.class).load(name);
    if (provider == null) {
      throw new HopException("AI provider '" + name + "' was not found.");
    }
    return provider;
  }

  static boolean hasSuccessfulPriorTurn(AiAdvisorSession session) {
    List<AiAdvisorTurn> turns = session.getTurns();
    for (int i = 0; i < turns.size() - 1; i++) {
      if (!Utils.isEmpty(turns.get(i).getAssistantAdvice())) {
        return true;
      }
    }
    return false;
  }

  static List<ChatMessage> historyFrom(AiAdvisorSession session) {
    List<AiAdvisorTurn> turns = session.getTurns();
    if (turns.size() <= 1) {
      return List.of();
    }
    int from = Math.max(0, turns.size() - 1 - AiAdvisorSession.MAX_HISTORY_TURNS);
    List<ChatMessage> history = new ArrayList<>();
    for (int i = from; i < turns.size() - 1; i++) {
      AiAdvisorTurn turn = turns.get(i);
      if (!Utils.isEmpty(turn.getUserPrompt()) && !Utils.isEmpty(turn.getAssistantAdvice())) {
        history.add(new UserMessage(turn.getUserPrompt()));
        history.add(new AiMessage(turn.getAssistantAdvice()));
      }
    }
    return history;
  }
}
