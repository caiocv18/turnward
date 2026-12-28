package io.github.caiocv18.turnward;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.github.caiocv18.turnward.application.port.EventStore;
import io.github.caiocv18.turnward.application.port.ToolPort;
import io.github.caiocv18.turnward.application.tool.ToolCatalog;
import io.github.caiocv18.turnward.application.tool.ToolDefinition;
import io.github.caiocv18.turnward.application.tool.ToolInvocation;
import io.github.caiocv18.turnward.domain.TurnId;
import io.github.caiocv18.turnward.domain.tool.RiskLevel;
import io.github.caiocv18.turnward.domain.turn.TurnEvent;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * An alert from the webhook to the end of its turn, with both roles in one context and Postgres between them: only
 * the model and the tools are fake. Nothing here calls {@code AdvanceTurn}; the worker's own thread does.
 */
@SpringBootTest(properties = {"spring.main.web-application-type=servlet", "turnward.worker.poll-interval=50ms"})
@AutoConfigureMockMvc
@ActiveProfiles({"worker", "api"})
@Import({PostgresTestConfiguration.class, AlertToCompletionTest.Fakes.class})
class AlertToCompletionTest {

    private static final String NEEDS_A_QUERY = "HighErrorRate";
    private static final String NEEDS_A_ROLLBACK = "BadRelease";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private EventStore eventStore;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private FakeTools tools;

    @Test
    void anAlertIsInvestigatedWithAToolAndItsTurnCompletes() throws Exception {
        String turn = deliver(NEEDS_A_QUERY, "fp-query");

        awaitLast(turn, "TurnCompleted");

        assertThat(types(turn)).containsExactly("TurnStarted", "LlmCallStarted", "LlmCallCompleted",
                "ToolCallProposed", "ToolCallStarted", "ToolCallCompleted", "LlmCallStarted", "LlmCallCompleted",
                "TurnCompleted");
        String events = events(turn);
        assertThat(JsonPath.<String>read(events, "$[1].payload.model")).isEqualTo("fake-model");
        assertThat(JsonPath.<String>read(events, "$[3].payload.riskLevel")).isEqualTo("READ_ONLY");
        assertThat(JsonPath.<String>read(events, "$[8].payload.summary"))
                .isEqualTo("After query_metrics: checkout-demo is fine");
        assertThat(JsonPath.<String>read(events, "$[8].payload.resolution")).isEqualTo("tools run: query_metrics");
        assertThat(tools.runsOf(turn)).extracting(ToolInvocation::tool).containsExactly("query_metrics");
    }

    @Test
    void aRollbackWaitsForAnApprovalAndThenRunsOnce() throws Exception {
        String turn = deliver(NEEDS_A_ROLLBACK, "fp-rollback");
        awaitLast(turn, "ApprovalRequested");
        List<String> parked = types(turn);

        // A whole turn that started later ends meanwhile, so the poller went past the parked one several times.
        awaitLast(deliver(NEEDS_A_QUERY, "fp-after-the-rollback"), "TurnCompleted");
        assertThat(types(turn)).isEqualTo(parked).doesNotContain("ToolCallStarted");
        assertThat(tools.runsOf(turn)).isEmpty();

        String toolCall = JsonPath.read(events(turn), "$[-1].payload.toolCallId");
        eventStore.append(TurnId.of(turn), "vortex", parked.size(),
                List.of(new TurnEvent.ApprovalGranted(toolCall, "approver-a")));
        awaitLast(turn, "TurnCompleted");

        assertThat(types(turn)).startsWith(parked.toArray(String[]::new)).endsWith("ApprovalGranted",
                "ToolCallStarted", "ToolCallCompleted", "LlmCallStarted", "LlmCallCompleted", "TurnCompleted");
        assertThat(tools.runsOf(turn)).extracting(ToolInvocation::tool).containsExactly("rollback_deployment");
        assertThat(JsonPath.<String>read(events(turn), "$[-1].payload.resolution"))
                .isEqualTo("tools run: rollback_deployment");
    }

    /** The first turn cannot even be read, so it throws on every run; it started first, so it is always tried first. */
    @Test
    void aTurnThatCannotBeReadDoesNotStopTheNextOne() throws Exception {
        TurnId broken = TurnId.of("00000000-0000-7000-8000-0000000000bb");
        jdbc.sql("""
                insert into events (event_id, stream_id, version, tenant_id, type, payload, occurred_at)
                values (gen_random_uuid(), ?, 1, 'vortex', 'TurnFromTheFuture', '{}', '2020-01-01T00:00:00Z')""")
                .param(broken.value()).update();
        try {
            assertThat(eventStore.openTurns()).startsWith(broken);

            awaitLast(deliver(NEEDS_A_QUERY, "fp-behind-a-broken-one"), "TurnCompleted");
        } finally {
            jdbc.sql("delete from events where stream_id = ?").param(broken.value()).update();
        }
    }

    private String deliver(String alert, String fingerprint) throws Exception {
        String response = mvc.perform(post("/webhooks/alertmanager").contentType(MediaType.APPLICATION_JSON).content("""
                        {"version": "4", "status": "firing", "receiver": "turnward", "alerts": [
                          {"status": "firing", "labels": {"alertname": "%s", "severity": "critical"},
                           "annotations": {}, "startsAt": "2026-12-28T12:00:00Z", "fingerprint": "%s"}
                        ]}""".formatted(alert, fingerprint)))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(response, "$.turns[0].turnId");
    }

    private String events(String turn) throws Exception {
        return mvc.perform(get("/turns/{id}/events", turn)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private List<String> types(String turn) throws Exception {
        return JsonPath.read(events(turn), "$[*].type");
    }

    private void awaitLast(String turn, String type) {
        await().atMost(Duration.ofSeconds(30)).until(() -> types(turn).getLast().equals(type));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fakes {

        @Bean
        @Primary
        ChatModel fakeModel() {
            return new FakeModel();
        }

        @Bean
        @Primary
        FakeTools fakeTools() {
            return new FakeTools();
        }

        @Bean
        @Primary
        ToolCatalog fakeCatalog() {
            return new ToolCatalog(List.of(
                    new ToolDefinition("query_metrics", "Reads a metric", List.of("service"), RiskLevel.READ_ONLY),
                    new ToolDefinition("rollback_deployment", "Rolls back a service", List.of("service"),
                            RiskLevel.DANGEROUS)));
        }
    }

    /** Asks for the tool the alert calls for, then answers with what the tool returned. Keeps no state. */
    static final class FakeModel implements ChatModel {

        /** The interface's own default takes no tools. */
        @Override
        public ChatOptions getOptions() {
            return ToolCallingChatOptions.builder().model("fake-model").build();
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            Message last = prompt.getInstructions().getLast();
            if (last instanceof ToolResponseMessage results) {
                ToolResponseMessage.ToolResponse result = results.getResponses().getFirst();
                return answer(new AssistantMessage("After " + result.name() + ": " + result.responseData()));
            }
            String tool = last.getText().contains(NEEDS_A_ROLLBACK) ? "rollback_deployment" : "query_metrics";
            return answer(AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall("call-1",
                    "function", tool, "{\"service\": \"checkout-demo\"}"))).build());
        }

        private static ChatResponse answer(AssistantMessage message) {
            return new ChatResponse(List.of(new Generation(message)));
        }
    }

    static final class FakeTools implements ToolPort {

        private final List<ToolInvocation> invocations = new CopyOnWriteArrayList<>();

        @Override
        public String execute(ToolInvocation invocation) {
            invocations.add(invocation);
            return invocation.args().get("service") + " is fine";
        }

        List<ToolInvocation> runsOf(String turn) {
            return invocations.stream().filter(run -> run.idempotencyKey().startsWith(turn + ":")).toList();
        }
    }
}
