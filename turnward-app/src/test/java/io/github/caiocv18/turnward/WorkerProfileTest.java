package io.github.caiocv18.turnward;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.caiocv18.turnward.adapter.web.turn.TurnEventsController;
import io.github.caiocv18.turnward.adapter.web.webhook.AlertLabelReader;
import io.github.caiocv18.turnward.adapter.web.webhook.AlertWebhookController;
import io.github.caiocv18.turnward.application.port.EventStore;
import io.github.caiocv18.turnward.domain.TurnId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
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
}
