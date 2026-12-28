package io.github.caiocv18.turnward.adapter.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.caiocv18.turnward.application.llm.LlmMessage;
import io.github.caiocv18.turnward.application.llm.LlmRequest;
import io.github.caiocv18.turnward.application.llm.LlmResponse;
import io.github.caiocv18.turnward.application.tool.ToolDefinition;
import io.github.caiocv18.turnward.domain.tool.RiskLevel;
import io.github.caiocv18.turnward.domain.turn.LlmToolCall;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The adapter over the real {@code OllamaChatModel}, read from what reaches the wire. */
class SpringAiLlmOllamaTest {

    private static final List<ToolDefinition> TOOLS = List.of(
            new ToolDefinition("query_metrics", "Reads a metric", List.of("service", "metric"), RiskLevel.READ_ONLY),
            new ToolDefinition("list_deployments", "Lists deployments", List.of(), RiskLevel.READ_ONLY));

    private static final String ASKS_FOR_A_TOOL = """
            {"model": "test-model", "created_at": "2026-12-28T12:00:00Z", "done": true, "done_reason": "stop",
             "prompt_eval_count": 210, "eval_count": 34,
             "message": {"role": "assistant", "content": "", "tool_calls": [
               {"function": {"name": "query_metrics",
                             "arguments": {"service": "checkout-demo", "metric": "5xx"}}}]}}""";

    private static final String ANSWERS = """
            {"model": "test-model", "created_at": "2026-12-28T12:00:00Z", "done": true, "done_reason": "stop",
             "prompt_eval_count": 300, "eval_count": 21,
             "message": {"role": "assistant", "content": "Errors are back to normal."}}""";

    private final JsonMapper json = JsonMapper.builder().build();
    private final FakeOllama ollama = new FakeOllama();
    private final SpringAiLlm llm = new SpringAiLlm(OllamaChatModel.builder()
            .ollamaApi(OllamaApi.builder().baseUrl(ollama.baseUrl())
                    .responseErrorHandler(RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER).build())
            .options(OllamaChatOptions.builder().model("test-model").numCtx(8192).disableThinking().build())
            .retryTemplate(new RetryTemplate(RetryPolicy.withMaxRetries(0)))
            .build());

    @AfterEach
    void stopOllama() {
        ollama.close();
    }

    @Test
    void theRequestCarriesTheToolsTheContextSizeAndNoThinking() {
        ollama.answers(ANSWERS);

        llm.call(new LlmRequest("You handle incidents.", List.of(new LlmMessage.User("Alert: HighErrorRate")), TOOLS));

        JsonNode request = ollama.requests().getFirst();
        assertThat(request.at("/model").asString()).isEqualTo("test-model");
        assertThat(request.at("/stream").asBoolean()).isFalse();
        assertThat(request.at("/think")).as("thinking off, not just absent: qwen3 thinks by default")
                .isEqualTo(json.readTree("false"));
        assertThat(request.at("/options/num_ctx").asInt()).isEqualTo(8192);
        assertThat(request.at("/messages")).isEqualTo(json.readTree("""
                [{"role": "system", "content": "You handle incidents."},
                 {"role": "user", "content": "Alert: HighErrorRate"}]"""));
        assertThat(request.at("/tools")).isEqualTo(json.readTree("""
                [{"type": "function", "function": {
                    "name": "query_metrics", "description": "Reads a metric",
                    "parameters": {"type": "object",
                      "properties": {"service": {"type": "string"}, "metric": {"type": "string"}},
                      "required": ["service", "metric"]}}},
                 {"type": "function", "function": {
                    "name": "list_deployments", "description": "Lists deployments",
                    "parameters": {"type": "object", "properties": {}, "required": []}}}]"""));
    }

    @Test
    void whatTheModelAsksForComesBackWithoutRunning() {
        ollama.answers(ASKS_FOR_A_TOOL);

        LlmResponse response = llm.call(new LlmRequest("", List.of(new LlmMessage.User("Alert")), TOOLS));

        assertThat(response).isEqualTo(new LlmResponse("", 210, 34, List.of(new LlmToolCall("", "query_metrics",
                Map.of("service", "checkout-demo", "metric", "5xx")))));
        assertThat(ollama.requests()).as("one call: nothing ran the tool and went back to the model").hasSize(1);
    }

    @Test
    void theConversationIsReplayedWithTheToolCallsAndTheirResults() {
        ollama.answers(ANSWERS);

        LlmResponse response = llm.call(new LlmRequest("", List.of(
                new LlmMessage.User("Alert"),
                new LlmMessage.Assistant("Looking.", List.of(
                        new LlmToolCall("llm-2_0", "query_metrics",
                                Map.of("service", "checkout-demo", "metric", "5xx")),
                        new LlmToolCall("llm-2_1", "list_deployments", Map.of()))),
                new LlmMessage.ToolResult("llm-2_0", "query_metrics", "0.2%"),
                new LlmMessage.ToolResult("llm-2_1", "list_deployments", "v41, v42")), TOOLS));

        assertThat(response).isEqualTo(new LlmResponse("Errors are back to normal.", 300, 21, List.of()));
        JsonNode messages = ollama.requests().getFirst().at("/messages");
        assertThat(messages.get(2)).isEqualTo(json.readTree("""
                {"role": "assistant", "content": "Looking.", "tool_calls": [
                  {"id": "llm-2_0", "function": {"name": "query_metrics",
                    "arguments": {"metric": "5xx", "service": "checkout-demo"}}},
                  {"id": "llm-2_1", "function": {"name": "list_deployments", "arguments": {}}}]}"""));
        assertThat(messages.get(3)).isEqualTo(json.readTree("{\"role\": \"tool\", \"content\": \"0.2%\"}"));
        assertThat(messages.get(4)).isEqualTo(json.readTree("{\"role\": \"tool\", \"content\": \"v41, v42\"}"));
        assertThat(messages).hasSize(5);
    }

    @Test
    void aFailedCallIsAnExceptionWithWhatTheServerSaid() {
        ollama.answersWith(404, "{\"error\": \"model 'test-model' not found\"}");

        assertThatThrownBy(() -> llm.call(new LlmRequest("", List.of(new LlmMessage.User("Alert")), List.of())))
                .hasMessageContaining("model 'test-model' not found");
    }
}
