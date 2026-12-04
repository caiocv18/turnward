package io.github.caiocv18.turnward.adapter.web.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Map;

/**
 * The part of a webhook body that both senders share: Alertmanager's version 4 and the Grafana contact point's
 * version 1, which adds fields such as {@code orgId}, {@code title}, {@code values} and the URLs of each alert.
 * Unknown fields are ignored, so a sender that grows a field does not start failing deliveries.
 *
 * <p>Every field is a plain string or map: what is missing or malformed is reported by {@link AlertMapper} with the
 * path of the alert, instead of a generic message from the JSON reader.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
record AlertWebhookPayload(String version, String status, List<Alert> alerts) {

    /**
     * @param status {@code firing} or {@code resolved}, per alert: a group can hold both
     * @param startsAt RFC 3339, the same across redeliveries of one firing
     * @param fingerprint the sender's hash of the labels; derived from the labels when absent
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Alert(String status, Map<String, String> labels, Map<String, String> annotations, String startsAt,
            String fingerprint) {
    }
}
