package io.github.caiocv18.turnward;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.github.caiocv18.turnward.application.port.EventStore;
import io.github.caiocv18.turnward.application.port.LlmPort;
import io.github.caiocv18.turnward.application.turn.AdvanceTurn;
import io.github.caiocv18.turnward.domain.TurnId;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** The api role end to end on the mock servlet environment: the webhook writes to Postgres and reads it back. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("api")
@Import(PostgresTestConfiguration.class)
class ApiProfileTest {

    private static final String ALERT = """
            {"version": "4", "status": "firing", "receiver": "turnward", "alerts": [
              {"status": "firing", "labels": {"alertname": "HighErrorRate", "severity": "critical"},
               "annotations": {"summary": "5xx above 5%%"}, "startsAt": "2026-12-04T11:58:30Z",
               "fingerprint": "%s"}
            ]}""";

    @Autowired
    private Environment environment;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private EventStore eventStore;

    @Autowired
    private ApplicationContext context;

    @Test
    void startsWithTheApiRole() {
        assertThat(environment.getProperty("turnward.role")).isEqualTo("api");
        assertThat(environment.getProperty("turnward.webhook.default-tenant")).isEqualTo("vortex");
    }

    /** The model starter is on the classpath of both roles; only the worker may call a model or move a turn. */
    @Test
    void hasNoModelAndMovesNoTurn() {
        assertThat(context.getBeanNamesForType(ChatModel.class)).isEmpty();
        assertThat(context.getBeanNamesForType(LlmPort.class)).isEmpty();
        assertThat(context.getBeanNamesForType(AdvanceTurn.class)).isEmpty();
        assertThat(context.containsBean("turnPoller")).isFalse();
    }

    @Test
    void aDeliveredAlertBecomesOneTurnInPostgresAndReadsBack() throws Exception {
        String body = ALERT.formatted("api-profile-" + getClass().getSimpleName());

        String response = mvc.perform(post("/webhooks/alertmanager").contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.turns[0].created").value(true))
                .andReturn().getResponse().getContentAsString();
        String turnId = JsonPath.read(response, "$.turns[0].turnId");

        mvc.perform(post("/webhooks/alertmanager").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.turns[0].turnId").value(turnId))
                .andExpect(jsonPath("$.turns[0].created").value(false));

        mvc.perform(get("/turns/{id}/events", turnId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].type").value("TurnStarted"))
                .andExpect(jsonPath("$[0].version").value(1))
                .andExpect(jsonPath("$[0].payload.tenantId").value("vortex"));

        assertThat(eventStore.load(TurnId.of(turnId))).hasSize(1);
    }
}
