package io.github.caiocv18.turnward.adapter.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.caiocv18.turnward.application.llm.LlmMessage;
import io.github.caiocv18.turnward.application.llm.LlmRequest;
import io.github.caiocv18.turnward.application.llm.LlmResponse;
import io.github.caiocv18.turnward.application.tool.ToolDefinition;
import io.github.caiocv18.turnward.domain.tool.RiskLevel;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

/** What the adapter makes of answers that no fake server gives: any provider of {@code ChatModel} may. */
class SpringAiLlmTest {

    private static final LlmRequest REQUEST = new LlmRequest("", List.of(new LlmMessage.User("Alert")),
            List.of(new ToolDefinition("query_metrics", "Reads a metric", List.of("service"), RiskLevel.READ_ONLY)));

    private static LlmResponse answerTo(AssistantMessage... messages) {
        List<Generation> generations = List.of(messages).stream().map(Generation::new).toList();
        return new SpringAiLlm(new StubModel(new ChatResponse(generations))).call(REQUEST);
    }

    private static AssistantMessage asking(String arguments) {
        return AssistantMessage.builder().content(null).toolCalls(List.of(
                new AssistantMessage.ToolCall("call-1", "function", "query_metrics", arguments))).build();
    }

    private static Map<String, String> argsOf(String arguments) {
        return answerTo(asking(arguments)).toolCalls().getFirst().args();
    }

    @Test
    void theModelIsTheOneInTheOptions() {
        assertThat(new SpringAiLlm(new StubModel(null)).model()).isEqualTo("stub-model");
    }

    /** Anthropic answers an empty content with no generation at all: usage is known, the text is not. */
    @Test
    void aResponseWithoutAnyResultIsAnEmptyAnswerThatKeepsTheUsage() {
        ChatResponse empty = new ChatResponse(List.of(),
                ChatResponseMetadata.builder().usage(new DefaultUsage(120, 3)).build());

        LlmResponse response = new SpringAiLlm(new StubModel(empty)).call(REQUEST);

        assertThat(response).isEqualTo(new LlmResponse("", 120, 3, List.of()));
    }

    @Test
    void aNullTextIsEmpty() {
        assertThat(answerTo(new AssistantMessage(null)).text()).isEmpty();
    }

    @Test
    void textAndToolCallsInSeparateResultsAreOneAnswer() {
        LlmResponse response = answerTo(new AssistantMessage("Let me look."), asking("{\"service\": \"checkout\"}"));

        assertThat(response.text()).isEqualTo("Let me look.");
        assertThat(response.toolCalls()).hasSize(1);
    }

    @Test
    void argumentsThatAreNotStringsBecomeTheirText() {
        assertThat(argsOf("""
                {"service": "checkout", "replicas": 3, "force": true, "ratio": 0.50, "none": null,
                 "labels": {"env": "demo"}, "pods": ["a", "b"]}"""))
                .isEqualTo(Map.of("service", "checkout", "replicas", "3", "force", "true", "ratio", "0.50",
                        "labels", "{\"env\":\"demo\"}", "pods", "[\"a\",\"b\"]"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  ", "{}"})
    void aCallWithoutArgumentsHasNone(String arguments) {
        assertThat(argsOf(arguments)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"[\"checkout\"]", "\"checkout\"", "{\"service\": "})
    void argumentsThatAreNotAnObjectFailTheCall(String arguments) {
        assertThatThrownBy(() -> argsOf(arguments)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void theToolsTheModelSeesCannotRun() {
        StubModel model = new StubModel(new ChatResponse(List.of(new Generation(new AssistantMessage("Done.")))));
        new SpringAiLlm(model).call(REQUEST);

        ToolCallback sent = ((ToolCallingChatOptions) model.asked.getOptions()).getToolCallbacks().getFirst();

        assertThat(sent.getToolDefinition().name()).isEqualTo("query_metrics");
        assertThatThrownBy(() -> sent.call("{}")).isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("query_metrics");
    }

    @Test
    void aModelThatCannotTakeToolsIsRefusedAtStartup() {
        ChatModel plain = prompt -> new ChatResponse(List.of());

        assertThatIllegalArgumentException().isThrownBy(() -> new SpringAiLlm(plain))
                .withMessageContaining("tool");
    }

    @Test
    void aModelWithoutANameIsRefusedAtStartup() {
        ChatModel nameless = new StubModel(null) {
            @Override
            public ChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }
        };

        assertThatIllegalArgumentException().isThrownBy(() -> new SpringAiLlm(nameless))
                .withMessageContaining("name");
    }

    /** Answers the same to everything and keeps the last prompt. */
    private static class StubModel implements ChatModel {

        private final ChatResponse answer;
        private Prompt asked;

        StubModel(ChatResponse answer) {
            this.answer = answer;
        }

        @Override
        public ChatOptions getOptions() {
            return ToolCallingChatOptions.builder().model("stub-model").build();
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            asked = prompt;
            return answer;
        }
    }
}
