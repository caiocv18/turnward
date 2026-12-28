package io.github.caiocv18.turnward.adapter.llm;

import io.github.caiocv18.turnward.application.llm.LlmMessage;
import io.github.caiocv18.turnward.application.llm.LlmRequest;
import io.github.caiocv18.turnward.application.llm.LlmResponse;
import io.github.caiocv18.turnward.application.port.LlmPort;
import io.github.caiocv18.turnward.domain.turn.LlmToolCall;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

/**
 * {@link LlmPort} on a Spring AI {@link ChatModel} (ADR-0011). Never on a {@code ChatClient}, which would run the
 * tools by itself: the model only sees them, and what it asks for goes back to the decider.
 */
final class SpringAiLlm implements LlmPort {

    private final ChatModel chatModel;
    private final ToolCallingChatOptions options;
    private final String model;

    SpringAiLlm(ChatModel chatModel) {
        this.chatModel = Objects.requireNonNull(chatModel, "chatModel");
        if (!(chatModel.getOptions() instanceof ToolCallingChatOptions toolCalling)) {
            throw new IllegalArgumentException("%s takes no tools: its options are not ToolCallingChatOptions"
                    .formatted(chatModel.getClass().getName()));
        }
        this.options = toolCalling;
        this.model = toolCalling.getModel();
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("the chat model has no name in its options");
        }
    }

    @Override
    public String model() {
        return model;
    }

    @Override
    public LlmResponse call(LlmRequest request) {
        List<ToolCallback> tools = request.tools().stream()
                .<ToolCallback>map(tool ->
                        new SeenOnlyTool(tool.name(), tool.description(), ToolJson.schema(tool.parameters())))
                .toList();
        // A prompt with options is used as it comes, without the model's own, so these start from them.
        return answer(chatModel.call(
                new Prompt(messages(request), options.mutate().toolCallbacks(tools).build())));
    }

    private static List<Message> messages(LlmRequest request) {
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(request.system()));
        List<ToolResponseMessage.ToolResponse> results = new ArrayList<>();
        for (LlmMessage message : request.messages()) {
            if (!(message instanceof LlmMessage.ToolResult)) {
                flush(results, messages);
            }
            switch (message) {
                case LlmMessage.User user -> messages.add(new UserMessage(user.text()));
                case LlmMessage.Assistant assistant -> messages.add(AssistantMessage.builder()
                        .content(assistant.text())
                        .toolCalls(assistant.toolCalls().stream().map(SpringAiLlm::asked).toList())
                        .build());
                case LlmMessage.ToolResult result -> results.add(new ToolResponseMessage.ToolResponse(
                        result.toolCallId(), result.tool(), result.content()));
            }
        }
        flush(results, messages);
        return messages;
    }

    /** The results of one answer go in one message, the shape Spring AI's own tool loop sends. */
    private static void flush(List<ToolResponseMessage.ToolResponse> results, List<Message> messages) {
        if (!results.isEmpty()) {
            messages.add(ToolResponseMessage.builder().responses(List.copyOf(results)).build());
            results.clear();
        }
    }

    private static AssistantMessage.ToolCall asked(LlmToolCall call) {
        return new AssistantMessage.ToolCall(call.toolCallId(), "function", call.tool(),
                ToolJson.write(call.args()));
    }

    /**
     * Reads every result, never only the first: an empty content comes with none, and a provider may put the text and
     * each tool call in results of their own. Nothing at all gives an empty answer, which the caller records as a
     * failed call.
     */
    private static LlmResponse answer(ChatResponse response) {
        StringBuilder text = new StringBuilder();
        List<LlmToolCall> toolCalls = new ArrayList<>();
        for (Generation generation : response.getResults()) {
            AssistantMessage output = generation.getOutput();
            text.append(Objects.requireNonNullElse(output.getText(), ""));
            for (AssistantMessage.ToolCall call : output.getToolCalls()) {
                // Ollama may leave the id out, and nobody uses it: AdvanceTurn gives each call an id of its own.
                toolCalls.add(new LlmToolCall(Objects.requireNonNullElse(call.id(), ""), call.name(),
                        ToolJson.readArgs(call.name(), call.arguments())));
            }
        }
        Usage usage = response.getMetadata().getUsage();
        return new LlmResponse(text.toString(), usage.getPromptTokens(), usage.getCompletionTokens(), toolCalls);
    }
}
