package io.github.caiocv18.turnward.adapter.web.webhook;

import java.util.List;

/**
 * What the webhook did with each alert. The turn ids are in the body because the caller needs them to read the turn
 * back ({@code GET /turns/{id}/events}).
 *
 * @param resolved resolved alerts in the body, accepted and not acted on
 * @param ignored alerts with an unknown status, accepted and not acted on
 */
public record WebhookResponse(List<StartedTurn> turns, int resolved, int ignored) {

    /** @param created false when the alert had been delivered before and its turn already existed */
    public record StartedTurn(String turnId, String alert, boolean created) {
    }
}
