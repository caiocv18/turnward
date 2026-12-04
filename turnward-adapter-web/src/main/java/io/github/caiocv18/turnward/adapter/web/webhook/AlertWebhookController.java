package io.github.caiocv18.turnward.adapter.web.webhook;

import io.github.caiocv18.turnward.application.turn.StartTurn;
import io.github.caiocv18.turnward.domain.turn.TurnEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Receives alerts from Alertmanager (payload version 4) and from a Grafana webhook contact point (version 1) and
 * starts one turn per firing alert.
 *
 * <p>Idempotent: {@link StartTurn} derives the turn from the alert, so a redelivery answers 2xx with the same turn id
 * and writes nothing. A 409 would make the sender retry a delivery that already worked. When the store fails the
 * answer is 5xx, because sending the whole group again is safe.
 */
@RestController
@ConditionalOnWebApplication
public class AlertWebhookController {

    private static final Logger LOG = LoggerFactory.getLogger(AlertWebhookController.class);

    private final StartTurn startTurn;
    private final AlertMapper mapper;

    public AlertWebhookController(StartTurn startTurn, AlertLabelReader labelReader) {
        this.startTurn = Objects.requireNonNull(startTurn, "startTurn");
        this.mapper = new AlertMapper(labelReader);
    }

    @PostMapping(path = {"/webhooks/alertmanager", "/webhooks/grafana"}, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    public WebhookResponse receive(@RequestBody AlertWebhookPayload payload) {
        AlertMapper.Plan plan = mapper.plan(payload);
        List<WebhookResponse.StartedTurn> turns = new ArrayList<>();
        for (TurnEvent.TurnStarted started : plan.firing()) {
            StartTurn.Result result = startTurn.start(started);
            LOG.info("alert {} of tenant {}: turn {} {}", started.alert().name(), started.tenantId(),
                    result.turnId(), result.created() ? "started" : "already existed");
            turns.add(new WebhookResponse.StartedTurn(result.turnId().toString(), started.alert().name(),
                    result.created()));
        }
        if (plan.resolved() > 0) {
            LOG.info("{} resolved alert(s) ignored: a turn is not told yet that its alert is gone", plan.resolved());
        }
        if (plan.ignored() > 0) {
            LOG.warn("{} alert(s) with a status other than firing or resolved ignored", plan.ignored());
        }
        return new WebhookResponse(List.copyOf(turns), plan.resolved(), plan.ignored());
    }

    @ExceptionHandler(InvalidAlertException.class)
    ProblemDetail invalid(InvalidAlertException invalid) {
        LOG.warn("alert webhook rejected: {}", invalid.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, invalid.getMessage());
        problem.setTitle("Invalid alert payload");
        problem.setProperty("problems", invalid.problems());
        return problem;
    }

    /**
     * Not JSON, or JSON of the wrong shape. Declared here because the catch-all below would otherwise take it: it is
     * a {@code RuntimeException} too, and a body that cannot be read is no reason to retry.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail unreadable(HttpMessageNotReadableException unreadable) {
        LOG.warn("alert webhook body unreadable: {}", unreadable.getMostSpecificCause().getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "The body is not an Alertmanager or Grafana webhook payload.");
        problem.setTitle("Invalid alert payload");
        return problem;
    }

    /** Anything else is the store or a bug: either way nothing half-done stays behind, so the sender may retry. */
    @ExceptionHandler(RuntimeException.class)
    ProblemDetail unavailable(RuntimeException failure) {
        LOG.error("alert webhook failed; the sender may deliver the group again", failure);
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "The turn could not be stored. Delivering the same alerts again is safe.");
        problem.setTitle("Turn store unavailable");
        return problem;
    }
}
