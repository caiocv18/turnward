package io.github.caiocv18.turnward.adapter.web.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.github.caiocv18.turnward.adapter.web.InMemoryEventStore;
import io.github.caiocv18.turnward.adapter.web.turn.TurnEventsController;
import io.github.caiocv18.turnward.domain.TurnId;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@WebMvcTest
@Import({AlertWebhookController.class, TurnEventsController.class, AlertLabelReader.class})
class AlertWebhookControllerTest {

    /** Alertmanager 0.28, trimmed to one firing alert; {@code truncatedAlerts} and the group fields stay. */
    static final String ALERTMANAGER = """
            {
              "version": "4",
              "groupKey": "{}:{alertname=\\"HighErrorRate\\"}",
              "truncatedAlerts": 0,
              "status": "firing",
              "receiver": "turnward",
              "groupLabels": {"alertname": "HighErrorRate"},
              "commonLabels": {"alertname": "HighErrorRate", "severity": "critical"},
              "commonAnnotations": {"summary": "5xx above 5%"},
              "externalURL": "http://alertmanager:9093",
              "alerts": [
                {
                  "status": "firing",
                  "labels": {"alertname": "HighErrorRate", "severity": "critical", "service": "stock"},
                  "annotations": {"summary": "5xx above 5%", "runbook_url": null},
                  "startsAt": "2026-12-04T11:58:30.123456789Z",
                  "endsAt": "0001-01-01T00:00:00Z",
                  "generatorURL": "http://prometheus:9090/graph",
                  "fingerprint": "c4f2a1b9d3e5f607"
                }
              ]
            }""";

    /** A Grafana Cloud webhook contact point: version 1 and fields Alertmanager does not send. */
    static final String GRAFANA = """
            {
              "receiver": "turnward",
              "status": "firing",
              "orgId": 1,
              "alerts": [
                {
                  "status": "firing",
                  "labels": {"alertname": "StockLow", "tenant": "acme", "grafana_folder": "Vortex"},
                  "annotations": {"description": "stock below 10"},
                  "startsAt": "2026-12-04T08:58:00-03:00",
                  "endsAt": "0001-01-01T00:00:00Z",
                  "generatorURL": "https://vortex.grafana.net/alerting/grafana/abc/view",
                  "fingerprint": "8a1d9c0e2f3b4a5c",
                  "silenceURL": "https://vortex.grafana.net/alerting/silence/new",
                  "dashboardURL": "",
                  "panelURL": "",
                  "values": {"A": 7},
                  "valueString": "[ var='A' value=7 ]"
                }
              ],
              "groupLabels": {"alertname": "StockLow"},
              "commonLabels": {"alertname": "StockLow"},
              "commonAnnotations": {},
              "externalURL": "https://vortex.grafana.net/",
              "version": "1",
              "groupKey": "{}:{alertname=\\"StockLow\\"}",
              "truncatedAlerts": 0,
              "title": "[FIRING:1] StockLow",
              "state": "alerting",
              "message": "**Firing** StockLow"
            }""";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private InMemoryEventStore store;

    @BeforeEach
    void emptyStore() {
        store.reset();
    }

    @Test
    void startsOneTurnPerFiringAlertAndAnswersWithItsId() throws Exception {
        String expected = TurnId.forAlert("vortex", "c4f2a1b9d3e5f607",
                Instant.parse("2026-12-04T11:58:30.123456789Z")).toString();

        deliver("/webhooks/alertmanager", ALERTMANAGER)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.turns", hasSize(1)))
                .andExpect(jsonPath("$.turns[0].turnId").value(expected))
                .andExpect(jsonPath("$.turns[0].alert").value("HighErrorRate"))
                .andExpect(jsonPath("$.turns[0].created").value(true))
                .andExpect(jsonPath("$.resolved").value(0))
                .andExpect(jsonPath("$.ignored").value(0));

        assertThat(store.eventCount()).isEqualTo(1);
    }

    @Test
    void aRedeliveryAnswers2xxWithTheSameTurnAndWritesNothing() throws Exception {
        String first = turnIdOf(deliver("/webhooks/alertmanager", ALERTMANAGER));

        deliver("/webhooks/alertmanager", ALERTMANAGER)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.turns[0].turnId").value(first))
                .andExpect(jsonPath("$.turns[0].created").value(false));

        assertThat(store.eventCount()).isEqualTo(1);
    }

    @Test
    void theTurnReadsBackAsTurnStarted() throws Exception {
        String turnId = turnIdOf(deliver("/webhooks/alertmanager", ALERTMANAGER));

        mvc.perform(get("/turns/{id}/events", turnId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].type").value("TurnStarted"))
                .andExpect(jsonPath("$[0].version").value(1))
                .andExpect(jsonPath("$[0].occurredAt").value("2026-12-04T12:00:00Z"))
                .andExpect(jsonPath("$[0].payload.alertFingerprint").value("c4f2a1b9d3e5f607"))
                .andExpect(jsonPath("$[0].payload.tenantId").value("vortex"))
                .andExpect(jsonPath("$[0].payload.severity").value("critical"))
                .andExpect(jsonPath("$[0].payload.alert.name").value("HighErrorRate"))
                .andExpect(jsonPath("$[0].payload.alert.labels.service").value("stock"))
                .andExpect(jsonPath("$[0].payload.alert.annotations.summary").value("5xx above 5%"))
                .andExpect(jsonPath("$[0].payload.alert.startsAt").value("2026-12-04T11:58:30.123456789Z"));
    }

    @Test
    void acceptsTheGrafanaContactPointWithItsTenantLabel() throws Exception {
        String expected = TurnId.forAlert("acme", "8a1d9c0e2f3b4a5c", Instant.parse("2026-12-04T11:58:00Z"))
                .toString();

        deliver("/webhooks/grafana", GRAFANA)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.turns[0].turnId").value(expected))
                .andExpect(jsonPath("$.turns[0].created").value(true));

        mvc.perform(get("/turns/{id}/events", expected))
                .andExpect(jsonPath("$[0].payload.tenantId").value("acme"))
                .andExpect(jsonPath("$[0].payload.severity").value("unknown"));
    }

    @Test
    void bothPathsTakeBothPayloads() throws Exception {
        deliver("/webhooks/alertmanager", GRAFANA).andExpect(status().isAccepted());
        deliver("/webhooks/grafana", ALERTMANAGER).andExpect(status().isAccepted());

        assertThat(store.eventCount()).isEqualTo(2);
    }

    @Test
    void resolvedAndUnknownStatusesAreAcceptedAndStartNothing() throws Exception {
        String body = """
                {"version": "4", "status": "resolved", "alerts": [
                  {"status": "resolved", "labels": {"alertname": "A"}, "startsAt": "2026-12-04T10:00:00Z"},
                  {"status": "pending", "labels": {"alertname": "B"}, "startsAt": "2026-12-04T10:00:00Z"}
                ]}""";

        deliver("/webhooks/alertmanager", body)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.turns", hasSize(0)))
                .andExpect(jsonPath("$.resolved").value(1))
                .andExpect(jsonPath("$.ignored").value(1));

        assertThat(store.eventCount()).isZero();
    }

    @Test
    void anAlertWithoutAFingerprintStillLandsOnOneTurn() throws Exception {
        String body = """
                {"alerts": [{"status": "firing", "labels": {"alertname": "A", "pod": "x"},
                  "startsAt": "2026-12-04T10:00:00Z"}]}""";

        String first = turnIdOf(deliver("/webhooks/alertmanager", body));
        String second = turnIdOf(deliver("/webhooks/alertmanager", body));

        assertThat(second).isEqualTo(first);
        assertThat(store.eventCount()).isEqualTo(1);
    }

    @Test
    void anInvalidAlertRejectsTheWholeBodyWithEveryProblem() throws Exception {
        String body = """
                {"alerts": [
                  {"status": "firing", "labels": {"alertname": "Fine"}, "startsAt": "2026-12-04T10:00:00Z"},
                  {"status": "firing", "labels": {"severity": "high"}, "startsAt": "yesterday"},
                  {"status": "firing", "startsAt": "2026-12-04T10:00:00Z"},
                  {"status": "firing", "labels": {"alertname": "NoStart"}},
                  {"labels": {"alertname": "NoStatus"}},
                  null
                ]}""";

        deliver("/webhooks/alertmanager", body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Invalid alert payload"))
                .andExpect(jsonPath("$.problems", contains(
                        "alerts[1].labels.alertname is required",
                        "alerts[1].startsAt is not an RFC 3339 timestamp: yesterday",
                        "alerts[2].labels is required",
                        "alerts[3].startsAt is required",
                        "alerts[4].status is required",
                        "alerts[5].status is required")));

        assertThat(store.eventCount()).as("the valid alert was not started either").isZero();
    }

    @Test
    void aBodyWithoutAlertsIsRejected() throws Exception {
        deliver("/webhooks/alertmanager", "{\"version\": \"4\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems", hasItem("alerts is required")));
    }

    @Test
    void aBodyThatIsNotJsonIsRejectedAndNotRetried() throws Exception {
        deliver("/webhooks/alertmanager", "{not json")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Invalid alert payload"));
        deliver("/webhooks/alertmanager", "{\"alerts\": {\"status\": \"firing\"}}")
                .andExpect(status().isBadRequest());
    }

    @Test
    void aStoreThatIsDownAnswers5xxSoTheSenderRetries() throws Exception {
        store.takeDown();

        deliver("/webhooks/alertmanager", ALERTMANAGER)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.title").value("Turn store unavailable"));
    }

    private ResultActions deliver(String path, String body) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String turnIdOf(ResultActions delivered) throws Exception {
        return JsonPath.read(delivered.andReturn().getResponse().getContentAsString(), "$.turns[0].turnId");
    }
}
