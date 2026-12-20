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

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.ContentFilteredException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.exception.UnresolvedModelServerException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.apache.hop.ai.metadata.AiProvider;
import org.apache.hop.core.Const;
import org.apache.hop.core.exception.HopException;
import org.apache.hop.core.logging.LogChannel;
import org.apache.hop.core.util.Utils;
import org.apache.hop.core.variables.IVariables;
import org.apache.hop.pipeline.transforms.languagemodelchat.LanguageModelChatMeta;
import org.apache.hop.pipeline.transforms.languagemodelchat.internals.LanguageModelFacade;

/**
 * Executes a bounded LangChain4j tool-calling conversation loop over {@link ChatModel}, with
 * bounded proposal-completion continuations and strict round-0 tool-schema fallback handling.
 */
public final class AiToolChatExecutor {

  static final int MAX_TOOL_ROUNDS = 6;
  static final int MAX_COMPLETION_CONTINUATIONS = 2;
  static final int MAX_CAUSE_DEPTH = 32;

  private static final String MAX_TOOL_ROUNDS_FINAL_INSTRUCTION =
      "Tool execution has reached the maximum step limit for this turn. Using only the tool "
          + "results already gathered above, provide your complete final response now: emit the "
          + "complete hop_proposals block if applying pipeline changes, or ask a concise "
          + "clarification question if required details are missing. Do not fabricate "
          + "unverified components or columns.";

  enum FailureCategory {
    CANCELLED,
    RATE_LIMIT,
    TIMEOUT,
    AUTHENTICATION,
    CONNECTION,
    SERVER_ERROR,
    CONTENT_FILTER,
    TOOL_SCHEMA_UNSUPPORTED,
    BAD_REQUEST,
    PROVIDER_ERROR
  }

  enum ResponseStatus {
    COMPLETE,
    NEEDS_CONTINUATION,
    FAILED
  }

  static final class ResponseAssessment {
    private final ResponseStatus status;
    private final String continuationPrompt;
    private final String failureMessage;

    private ResponseAssessment(
        ResponseStatus status, String continuationPrompt, String failureMessage) {
      this.status = status;
      this.continuationPrompt = continuationPrompt;
      this.failureMessage = failureMessage;
    }

    static ResponseAssessment complete() {
      return new ResponseAssessment(ResponseStatus.COMPLETE, null, null);
    }

    static ResponseAssessment needsContinuation(String continuationPrompt) {
      return new ResponseAssessment(ResponseStatus.NEEDS_CONTINUATION, continuationPrompt, null);
    }

    static ResponseAssessment failed(String failureMessage) {
      return new ResponseAssessment(ResponseStatus.FAILED, null, failureMessage);
    }

    ResponseStatus getStatus() {
      return status;
    }

    String getContinuationPrompt() {
      return continuationPrompt;
    }

    String getFailureMessage() {
      return failureMessage;
    }
  }

  @FunctionalInterface
  interface ResponseAssessor {
    ResponseAssessment assess(
        AiChatResult candidate, int continuationAttempt, int maxContinuations);
  }

  @FunctionalInterface
  interface ModelFactory {
    ChatModel create(AiProvider provider, IVariables variables) throws HopException;
  }

  private AiToolChatExecutor() {}

  public static AiChatResult generateResult(
      AiProvider provider,
      IVariables variables,
      String systemPrompt,
      String userPrompt,
      List<ChatMessage> history,
      IAiToolExecutor toolExecutor,
      BooleanSupplier cancelled)
      throws HopException {
    return generateResult(
        provider,
        variables,
        systemPrompt,
        userPrompt,
        history,
        toolExecutor,
        cancelled,
        null,
        null);
  }

  static AiChatResult generateResult(
      AiProvider provider,
      IVariables variables,
      String systemPrompt,
      String userPrompt,
      List<ChatMessage> history,
      IAiToolExecutor toolExecutor,
      BooleanSupplier cancelled,
      String requestId,
      ResponseAssessor responseAssessor)
      throws HopException {
    return generateResult(
        provider,
        variables,
        systemPrompt,
        userPrompt,
        history,
        toolExecutor,
        cancelled,
        requestId,
        responseAssessor,
        AiToolChatExecutor::createDefaultModel);
  }

  static AiChatResult generateResult(
      AiProvider provider,
      IVariables variables,
      String systemPrompt,
      String userPrompt,
      List<ChatMessage> history,
      IAiToolExecutor toolExecutor,
      BooleanSupplier cancelled,
      String requestId,
      ResponseAssessor responseAssessor,
      ModelFactory modelFactory)
      throws HopException {
    if (isCancelled(cancelled)) {
      throw new HopException("AI request was cancelled");
    }
    ModelFactory effectiveFactory =
        modelFactory != null ? modelFactory : AiToolChatExecutor::createDefaultModel;
    ChatModel model = effectiveFactory.create(provider, variables);
    List<ChatMessage> messages = buildMessages(systemPrompt, userPrompt, history);

    boolean hasTools =
        toolExecutor != null
            && toolExecutor.specifications() != null
            && !toolExecutor.specifications().isEmpty();
    if (!hasTools) {
      return executeChat(model, messages, null, cancelled, requestId, responseAssessor, false);
    }

    try {
      return executeChat(
          model, messages, toolExecutor, cancelled, requestId, responseAssessor, true);
    } catch (HopException e) {
      throw e;
    } catch (RuntimeException e) {
      if (isCancelled(cancelled)) {
        throw new HopException("AI request was cancelled", e);
      }
      FailureCategory category = classifyFailure(e);
      if (category != FailureCategory.TOOL_SCHEMA_UNSUPPORTED) {
        LogChannel.GENERAL.logMinimal(
            "AI chat skipped tool-free fallback [requestId="
                + requestIdTag(requestId)
                + ", category="
                + category
                + "]");
        throw new HopException(formatFailureMessage(category, e), e);
      }
      LogChannel.GENERAL.logMinimal(
          "AI provider rejected tool schema on round 0; retrying without tools [requestId="
              + requestIdTag(requestId)
              + "]");
      return executeChat(model, messages, null, cancelled, requestId, responseAssessor, false);
    }
  }

  private static ChatModel createDefaultModel(AiProvider provider, IVariables variables)
      throws HopException {
    AiChatFactory.validate(provider);
    LanguageModelChatMeta meta = AiChatFactory.toLanguageModelChatMeta(provider, variables);
    LanguageModelFacade facade = new LanguageModelFacade(variables, meta);
    return facade.model();
  }

  static AiChatResult executeChat(
      ChatModel model,
      List<ChatMessage> initialMessages,
      IAiToolExecutor toolExecutor,
      BooleanSupplier cancelled)
      throws HopException {
    return executeChat(model, initialMessages, toolExecutor, cancelled, null, null);
  }

  static AiChatResult executeChat(
      ChatModel model,
      List<ChatMessage> initialMessages,
      IAiToolExecutor toolExecutor,
      BooleanSupplier cancelled,
      String requestId,
      ResponseAssessor responseAssessor)
      throws HopException {
    boolean allowFallback =
        toolExecutor != null
            && toolExecutor.specifications() != null
            && !toolExecutor.specifications().isEmpty();
    return executeChat(
        model,
        initialMessages,
        toolExecutor,
        cancelled,
        requestId,
        responseAssessor,
        allowFallback);
  }

  private static AiChatResult executeChat(
      ChatModel model,
      List<ChatMessage> initialMessages,
      IAiToolExecutor toolExecutor,
      BooleanSupplier cancelled,
      String requestId,
      ResponseAssessor responseAssessor,
      boolean allowRoundZeroFallback)
      throws HopException {
    long startedAt = System.currentTimeMillis();
    List<ChatMessage> conversation = new ArrayList<>(initialMessages);
    List<ToolSpecification> specs =
        toolExecutor == null || toolExecutor.specifications() == null
            ? List.of()
            : toolExecutor.specifications();

    TokenAccumulator tokens = new TokenAccumulator();
    String reqTag = requestIdTag(requestId);

    for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
      if (isCancelled(cancelled)) {
        throw new HopException("AI request was cancelled");
      }
      ChatRequest request =
          specs.isEmpty()
              ? ChatRequest.builder().messages(conversation).build()
              : ChatRequest.builder().messages(conversation).toolSpecifications(specs).build();

      ChatResponse response;
      try {
        response = model.chat(request);
      } catch (RuntimeException e) {
        if (isCancelled(cancelled)) {
          throw new HopException("AI request was cancelled", e);
        }
        FailureCategory category = classifyFailure(e);
        if (allowRoundZeroFallback
            && round == 0
            && !specs.isEmpty()
            && category == FailureCategory.TOOL_SCHEMA_UNSUPPORTED) {
          LogChannel.GENERAL.logMinimal(
              "AI tool-schema rejection detected at round 0 [requestId=" + reqTag + "]");
          throw e;
        }
        LogChannel.GENERAL.logError(
            "AI chat failed at round "
                + round
                + " [requestId="
                + reqTag
                + ", category="
                + category
                + "]: "
                + safeMessage(e));
        throw new HopException(formatFailureMessage(category, e), e);
      }

      tokens.add(response);

      AiMessage aiMessage = response == null ? null : response.aiMessage();
      if (aiMessage != null && aiMessage.hasToolExecutionRequests() && toolExecutor != null) {
        List<ToolExecutionRequest> toolRequests = aiMessage.toolExecutionRequests();
        if (LogChannel.GENERAL.isDebug()) {
          LogChannel.GENERAL.logDebug(
              "AI tool round "
                  + round
                  + " requested "
                  + toolRequests.size()
                  + " tool(s) [requestId="
                  + reqTag
                  + ", tools="
                  + summarizeToolNames(toolRequests)
                  + "]");
        }
        conversation.add(aiMessage);
        for (ToolExecutionRequest toolRequest : toolRequests) {
          if (isCancelled(cancelled)) {
            throw new HopException("AI request was cancelled");
          }
          String resultJson = toolExecutor.execute(toolRequest);
          conversation.add(ToolExecutionResultMessage.from(toolRequest, resultJson));
        }
        continue;
      }

      return finalizeOrContinue(
          model, conversation, response, tokens, startedAt, cancelled, reqTag, responseAssessor);
    }

    if (isCancelled(cancelled)) {
      throw new HopException("AI request was cancelled");
    }
    LogChannel.GENERAL.logMinimal(
        "AI request reached max tool rounds ("
            + MAX_TOOL_ROUNDS
            + "); requesting final response without tools [requestId="
            + reqTag
            + "]");
    if (responseAssessor != null) {
      conversation.add(UserMessage.from(MAX_TOOL_ROUNDS_FINAL_INSTRUCTION));
    }

    ChatResponse finalResponse;
    try {
      finalResponse = model.chat(ChatRequest.builder().messages(conversation).build());
    } catch (RuntimeException e) {
      if (isCancelled(cancelled)) {
        throw new HopException("AI request was cancelled", e);
      }
      FailureCategory category = classifyFailure(e);
      LogChannel.GENERAL.logError(
          "AI final response after max tool rounds failed [requestId="
              + reqTag
              + ", category="
              + category
              + "]: "
              + safeMessage(e));
      throw new HopException(formatFailureMessage(category, e), e);
    }
    tokens.add(finalResponse);
    return finalizeOrContinue(
        model, conversation, finalResponse, tokens, startedAt, cancelled, reqTag, responseAssessor);
  }

  private static AiChatResult finalizeOrContinue(
      ChatModel model,
      List<ChatMessage> conversation,
      ChatResponse initialResponse,
      TokenAccumulator tokens,
      long startedAt,
      BooleanSupplier cancelled,
      String reqTag,
      ResponseAssessor responseAssessor)
      throws HopException {
    ChatResponse currentResponse = initialResponse;
    AiChatResult candidate = buildResult(currentResponse, tokens, startedAt);
    if (responseAssessor == null) {
      return candidate;
    }

    for (int attempt = 0; ; attempt++) {
      ResponseAssessment assessment =
          responseAssessor.assess(candidate, attempt, MAX_COMPLETION_CONTINUATIONS);
      if (assessment == null || assessment.getStatus() == ResponseStatus.COMPLETE) {
        return candidate;
      }
      if (assessment.getStatus() == ResponseStatus.FAILED
          || attempt >= MAX_COMPLETION_CONTINUATIONS) {
        String failureMsg =
            !Utils.isEmpty(assessment.getFailureMessage())
                ? assessment.getFailureMessage()
                : "AI assistant stopped before completing the requested response.";
        LogChannel.GENERAL.logMinimal(
            "AI completion failed [requestId="
                + reqTag
                + ", attempt="
                + attempt
                + ", finishReason="
                + candidate.getFinishReason()
                + "]");
        throw new HopException(failureMsg);
      }

      if (isCancelled(cancelled)) {
        throw new HopException("AI request was cancelled");
      }

      int nextAttempt = attempt + 1;
      LogChannel.GENERAL.logMinimal(
          "AI response incomplete; requesting continuation "
              + nextAttempt
              + "/"
              + MAX_COMPLETION_CONTINUATIONS
              + " [requestId="
              + reqTag
              + ", finishReason="
              + candidate.getFinishReason()
              + "]");

      AiMessage previousMessage = currentResponse == null ? null : currentResponse.aiMessage();
      if (previousMessage != null && !Utils.isEmpty(previousMessage.text())) {
        conversation.add(AiMessage.from(previousMessage.text()));
      }
      String continuationPrompt = assessment.getContinuationPrompt();
      conversation.add(
          UserMessage.from(
              Const.NVL(
                  continuationPrompt, "Continue and provide the complete final response now.")));

      try {
        currentResponse = model.chat(ChatRequest.builder().messages(conversation).build());
      } catch (RuntimeException e) {
        if (isCancelled(cancelled)) {
          throw new HopException("AI request was cancelled", e);
        }
        FailureCategory category = classifyFailure(e);
        LogChannel.GENERAL.logError(
            "AI continuation "
                + nextAttempt
                + " failed [requestId="
                + reqTag
                + ", category="
                + category
                + "]: "
                + safeMessage(e));
        throw new HopException(formatFailureMessage(category, e), e);
      }
      tokens.add(currentResponse);
      candidate = buildResult(currentResponse, tokens, startedAt);
    }
  }

  private static AiChatResult buildResult(
      ChatResponse response, TokenAccumulator tokens, long startedAt) {
    AiMessage aiMessage = response == null ? null : response.aiMessage();
    String text = aiMessage == null ? "" : Const.NVL(aiMessage.text(), "");
    boolean hasThinking = aiMessage != null && !Utils.isEmpty(aiMessage.thinking());
    FinishReason finishReason = response == null ? null : response.finishReason();
    return new AiChatResult(
        text,
        tokens.sawTokenUsage ? tokens.totalInputTokens : null,
        tokens.sawTokenUsage ? tokens.totalOutputTokens : null,
        Math.max(0L, System.currentTimeMillis() - startedAt),
        finishReason,
        hasThinking);
  }

  static FailureCategory classifyFailure(Throwable error) {
    if (error == null) {
      return FailureCategory.PROVIDER_ERROR;
    }
    List<Throwable> causeChain = collectCauseChain(error);
    // Check explicit non-fallback failure categories across the full cause chain first.
    for (Throwable current : causeChain) {
      if (current instanceof InterruptedException) {
        return FailureCategory.CANCELLED;
      }
      if (current instanceof ContentFilteredException) {
        return FailureCategory.CONTENT_FILTER;
      }
      if (current instanceof RateLimitException) {
        return FailureCategory.RATE_LIMIT;
      }
      if (current instanceof TimeoutException
          || current instanceof java.util.concurrent.TimeoutException
          || current instanceof HttpTimeoutException
          || current instanceof SocketTimeoutException) {
        return FailureCategory.TIMEOUT;
      }
      if (current instanceof AuthenticationException) {
        return FailureCategory.AUTHENTICATION;
      }
      if (current instanceof UnresolvedModelServerException || current instanceof IOException) {
        return FailureCategory.CONNECTION;
      }
      if (current instanceof InternalServerException) {
        return FailureCategory.SERVER_ERROR;
      }
      if (current instanceof ModelNotFoundException) {
        return FailureCategory.BAD_REQUEST;
      }
      if (current instanceof HttpException httpException) {
        FailureCategory byStatus = classifyHttpStatus(httpException.statusCode(), current);
        if (byStatus != null) {
          return byStatus;
        }
      }
    }

    for (Throwable current : causeChain) {
      if (current instanceof UnsupportedFeatureException) {
        if (looksLikeToolSchemaRejection(current.getMessage())) {
          return FailureCategory.TOOL_SCHEMA_UNSUPPORTED;
        }
        return FailureCategory.PROVIDER_ERROR;
      }
      if (current instanceof InvalidRequestException
          || current instanceof IllegalStateException
          || current instanceof IllegalArgumentException
          || current instanceof RuntimeException) {
        if (looksLikeToolSchemaRejection(current.getMessage())) {
          return FailureCategory.TOOL_SCHEMA_UNSUPPORTED;
        }
        if (current instanceof InvalidRequestException) {
          return FailureCategory.BAD_REQUEST;
        }
      }
    }
    return FailureCategory.PROVIDER_ERROR;
  }

  static List<Throwable> collectCauseChain(Throwable root) {
    List<Throwable> chain = new ArrayList<>();
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    Throwable current = root;
    while (current != null && chain.size() < MAX_CAUSE_DEPTH && visited.add(current)) {
      chain.add(current);
      current = current.getCause();
    }
    return chain;
  }

  private static FailureCategory classifyHttpStatus(int statusCode, Throwable error) {
    if (statusCode == 429) {
      return FailureCategory.RATE_LIMIT;
    }
    if (statusCode == 408 || statusCode == 504) {
      return FailureCategory.TIMEOUT;
    }
    if (statusCode == 401 || statusCode == 403) {
      return FailureCategory.AUTHENTICATION;
    }
    if (statusCode >= 500 && statusCode <= 599) {
      return FailureCategory.SERVER_ERROR;
    }
    if (statusCode == 400 || statusCode == 422) {
      return looksLikeToolSchemaRejection(error.getMessage())
          ? FailureCategory.TOOL_SCHEMA_UNSUPPORTED
          : FailureCategory.BAD_REQUEST;
    }
    return null;
  }

  private static boolean looksLikeToolSchemaRejection(String message) {
    if (Utils.isEmpty(message)) {
      return false;
    }
    String lower = message.toLowerCase(Locale.ROOT);
    if (lower.contains("tool_choice")
        || lower.contains("tool_calls")
        || lower.contains("tool calling")
        || lower.contains("tool use")
        || lower.contains("tool definition")
        || lower.contains("tools parameter")
        || lower.contains("function_call")
        || lower.contains("function calling")
        || lower.contains("functions parameter")) {
      return true;
    }
    boolean mentionsToolSchemaTarget =
        lower.contains("tool")
            || lower.contains("tools")
            || lower.contains("function_call")
            || lower.contains("functions parameter");
    return mentionsToolSchemaTarget
        && (lower.contains("unsupported")
            || lower.contains("not support")
            || lower.contains("not allowed")
            || lower.contains("unknown parameter")
            || lower.contains("unrecognized")
            || lower.contains("invalid")
            || lower.contains("rejected")
            || lower.contains("disabled"));
  }

  static String formatFailureMessage(FailureCategory category, Throwable error) {
    String detail = safeMessage(error);
    switch (category) {
      case CANCELLED:
        return "AI request was cancelled";
      case RATE_LIMIT:
        return "AI provider rate limit exceeded (HTTP 429). Wait a moment and retry."
            + appendDetail(detail);
      case TIMEOUT:
        return "AI provider request timed out." + appendDetail(detail);
      case AUTHENTICATION:
        return "AI provider authentication failed. Check the configured credentials and permissions."
            + appendDetail(detail);
      case CONNECTION:
        return "Could not reach the AI provider endpoint." + appendDetail(detail);
      case SERVER_ERROR:
        return "AI provider returned a temporary server error." + appendDetail(detail);
      case CONTENT_FILTER:
        return "AI provider blocked the response under its content policy." + appendDetail(detail);
      default:
        return "AI request failed" + appendDetail(detail);
    }
  }

  private static String appendDetail(String detail) {
    return Utils.isEmpty(detail) ? "" : " Details: " + detail;
  }

  private static String safeMessage(Throwable error) {
    if (error == null || Utils.isEmpty(error.getMessage())) {
      return "";
    }
    return error.getMessage().replaceAll("\\s+", " ").trim();
  }

  private static String summarizeToolNames(List<ToolExecutionRequest> requests) {
    if (requests == null || requests.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < requests.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      ToolExecutionRequest req = requests.get(i);
      sb.append(req == null ? "?" : Const.NVL(req.name(), "?"));
    }
    return sb.toString();
  }

  private static String requestIdTag(String requestId) {
    return Utils.isEmpty(requestId) ? "-" : requestId;
  }

  private static final class TokenAccumulator {
    int totalInputTokens;
    int totalOutputTokens;
    boolean sawTokenUsage;

    void add(ChatResponse response) {
      if (response == null || response.tokenUsage() == null) {
        return;
      }
      TokenUsage usage = response.tokenUsage();
      if (usage.inputTokenCount() != null) {
        totalInputTokens += usage.inputTokenCount();
        sawTokenUsage = true;
      }
      if (usage.outputTokenCount() != null) {
        totalOutputTokens += usage.outputTokenCount();
        sawTokenUsage = true;
      }
    }
  }

  static List<ChatMessage> buildMessages(
      String systemPrompt, String userPrompt, List<ChatMessage> history) {
    List<ChatMessage> messages = new ArrayList<>();
    if (systemPrompt != null && !systemPrompt.isBlank()) {
      messages.add(SystemMessage.from(systemPrompt));
    }
    if (history != null) {
      messages.addAll(history);
    }
    messages.add(UserMessage.from(Const.NVL(userPrompt, "")));
    return messages;
  }

  private static boolean isCancelled(BooleanSupplier cancelled) {
    return (cancelled != null && cancelled.getAsBoolean())
        || Thread.currentThread().isInterrupted();
  }
}
