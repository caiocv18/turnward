package io.github.caiocv18.turnward;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.caiocv18.turnward.adapter.web.turn.TurnEventsController;
import io.github.caiocv18.turnward.adapter.web.webhook.AlertLabelReader;
import io.github.caiocv18.turnward.adapter.web.webhook.AlertWebhookController;
import io.github.caiocv18.turnward.application.port.EventStore;
import io.github.caiocv18.turnward.application.port.LlmPort;
import io.github.caiocv18.turnward.application.port.ToolPort;
import io.github.caiocv18.turnward.application.tool.ToolCatalog;
import io.github.caiocv18.turnward.application.tool.ToolFailedException;
import io.github.caiocv18.turnward.application.tool.ToolInvocation;
import io.github.caiocv18.turnward.domain.TurnId;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@ActiveProfiles("worker")
@Import(PostgresTestConfiguration.class)
class WorkerProfileTest {

    @Autowired
    private Environment environment;

    @Autowired
    private EventStore eventStore;

    @Autowired
    private ApplicationContext context;

    @Test
    void startsWithTheWorkerRoleAndNoWebServer() {
        assertThat(environment.getProperty("turnward.role")).isEqualTo("worker");
        assertThat(environment.getProperty("spring.main.web-application-type")).isEqualTo("none");
        assertThat(context).isNotInstanceOf(WebApplicationContext.class);
    }

    /** The web adapter is on the classpath of both roles; only the api role may expose its endpoints. */
    @Test
    void exposesNoEndpoint() {
        assertThat(context.getBeanNamesForType(AlertWebhookController.class)).isEmpty();
        assertThat(context.getBeanNamesForType(TurnEventsController.class)).isEmpty();
        assertThat(context.getBeanNamesForType(AlertLabelReader.class)).isEmpty();
    }

    @Test
    void wiresTheEventStoreOnTheMigratedDatabase() {
        assertThat(eventStore.load(TurnId.of("00000000-0000-7000-8000-000000000000"))).isEmpty();
    }

    /** OllamaSettingsTest reads what these settings put on the wire. */
    @Test
    void callsOllamaAndOffersNoToolYet() {
        assertThat(context.getBean(LlmPort.class).model()).isEqualTo("qwen3:1.7b");
        assertThat(environment.getProperty("spring.http.clients.read-timeout")).isEqualTo("5m");
        assertThat(context.getBean(ToolCatalog.class).tools()).isEmpty();
        assertThatThrownBy(() -> context.getBean(ToolPort.class)
                .execute(new ToolInvocation("made_up", Map.of(), "turn:llm-2_0")))
                .as("an approved call to a tool that is not there certainly did nothing")
                .isInstanceOf(ToolFailedException.class)
                .hasMessageContaining("made_up");
    }

    @Test
    void pollsForOpenTurns() {
        assertThat(context.getBean("turnPoller", SmartLifecycle.class).isRunning()).isTrue();
    }

    /** It runs tools by itself, past the decider, so nothing here may get one injected. */
    @Test
    void hasNoChatClient() {
        assertThat(context.getBeanNamesForType(ChatClient.Builder.class)).isEmpty();
    }
}
