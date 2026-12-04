package com.swiftdrop.assistant.application;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Answers one customer message: asks the model, runs the tools it asks for, and asks again until it
 * gives a text answer (ADR 0010 §4). Logs only tool names and outcomes, never message text.
 */
@Service
public class AssistantService {

    private static final Logger log = LoggerFactory.getLogger(AssistantService.class);
    static final int DEFAULT_MAX_CONCURRENT_REQUESTS = 4;
    static final Duration DEFAULT_CONCURRENCY_WAIT = Duration.ofSeconds(2);
    static final Duration DEFAULT_REQUEST_BUDGET = Duration.ofSeconds(45);

    private final LlmClient llm;
    private final Map<String, AssistantTool> tools;
    private final int maxToolCalls;
    private final Semaphore concurrencySlots;
    private final Duration concurrencyWait;
    private final Duration requestBudget;

    @Autowired
    AssistantService(LlmClient llm, List<AssistantTool> tools, AssistantProperties properties) {
        this(llm, tools, properties, DEFAULT_MAX_CONCURRENT_REQUESTS, DEFAULT_CONCURRENCY_WAIT, DEFAULT_REQUEST_BUDGET);
    }

    AssistantService(LlmClient llm, List<AssistantTool> tools, AssistantProperties properties,
            int maxConcurrentRequests, Duration concurrencyWait, Duration requestBudget) {
        this.llm = llm;
        this.tools = tools.stream().collect(Collectors.toMap(tool -> tool.spec().name(), Function.identity()));
        this.maxToolCalls = properties.maxToolCalls();
        this.concurrencySlots = new Semaphore(Math.max(1, maxConcurrentRequests), true);
        this.concurrencyWait = concurrencyWait;
        this.requestBudget = requestBudget;
    }

    public AssistantAnswer reply(String message, List<ChatTurn> history) {
        boolean acquired;
        try {
            acquired = concurrencySlots.tryAcquire(concurrencyWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new AssistantAnswer(AssistantPrompt.UNAVAILABLE, true);
        }
        if (!acquired) {
            log.warn("Assistant busy: all concurrent request slots are in use");
            return new AssistantAnswer(AssistantPrompt.UNAVAILABLE, true);
        }
        try {
            List<LlmMessage> conversation = new ArrayList<>();
            history.forEach(turn -> conversation.add(new LlmMessage.Text(turn.role(), turn.text())));
            conversation.add(new LlmMessage.Text(ChatRole.USER, message));
            List<AssistantCard> cards = new ArrayList<>();
            long deadlineNanos = System.nanoTime() + requestBudget.toNanos();
            return new AssistantAnswer(answer(conversation, cards, deadlineNanos), false, cards);
        } catch (LlmUnavailableException e) {
            log.warn("Assistant model unavailable: {}", e.getMessage());
            return new AssistantAnswer(AssistantPrompt.UNAVAILABLE, true);
        } catch (RuntimeException e) {
            log.warn("Assistant request failed unexpectedly: {}", e.getClass().getSimpleName());
            return new AssistantAnswer(AssistantPrompt.UNAVAILABLE, true);
        } finally {
            concurrencySlots.release();
        }
    }

    private String answer(List<LlmMessage> conversation, List<AssistantCard> cards, long deadlineNanos) {
        List<ToolSpec> specs = tools.values().stream().map(AssistantTool::spec).toList();
        int toolCalls = 0;
        while (true) {
            checkBudget(deadlineNanos);
            LlmReply reply = llm.generate(AssistantPrompt.SYSTEM, conversation, specs);
            if (reply.toolCalls().isEmpty()) {
                return nonBlank(reply.text());
            }
            if (toolCalls + reply.toolCalls().size() > maxToolCalls) {
                // Too many tool calls for one message: ask once more, without tools, for a plain answer
                log.warn("Assistant stopped after {} tool calls", toolCalls);
                checkBudget(deadlineNanos);
                LlmReply last = llm.generate(AssistantPrompt.SYSTEM, conversation, List.of());
                return nonBlank(last.toolCalls().isEmpty() ? last.text() : "");
            }
            for (LlmMessage.ToolCall call : reply.toolCalls()) {
                conversation.add(call);
                Map<String, Object> result = run(call);
                conversation.add(new LlmMessage.ToolResult(call.name(), result));
                if (isCardWorthy(result)) {
                    cards.add(new AssistantCard(call.name(), result));
                }
                toolCalls++;
            }
        }
    }

    private static void checkBudget(long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            throw new LlmUnavailableException("Assistant request time budget exceeded");
        }
    }

    /** Errors and "not found" stay in the text answer; only real findings become cards. */
    private static boolean isCardWorthy(Map<String, Object> result) {
        return !result.containsKey("error") && !Boolean.FALSE.equals(result.get("found"));
    }

    private Map<String, Object> run(LlmMessage.ToolCall call) {
        AssistantTool tool = tools.get(call.name());
        if (tool == null) {
            log.warn("Assistant model asked for an unknown tool");
            return Map.of("error", "Unknown tool.");
        }
        long started = System.nanoTime();
        try {
            Map<String, Object> result = tool.execute(call.arguments());
            log.info("Assistant tool {} finished in {} ms", call.name(), (System.nanoTime() - started) / 1_000_000);
            return result;
        } catch (RuntimeException e) {
            log.warn("Assistant tool {} failed: {}", call.name(), e.getClass().getSimpleName());
            return Map.of("error", "The tool failed. Try again later.");
        }
    }

    private static String nonBlank(String text) {
        if (text == null || text.isBlank()) {
            throw new LlmUnavailableException("The model returned no text");
        }
        return text.trim();
    }
}
