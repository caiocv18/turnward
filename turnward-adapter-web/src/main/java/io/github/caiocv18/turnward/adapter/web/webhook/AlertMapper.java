package io.github.caiocv18.turnward.adapter.web.webhook;

import io.github.caiocv18.turnward.domain.turn.AlertContext;
import io.github.caiocv18.turnward.domain.turn.TurnEvent;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Turns a webhook body into the {@code TurnStarted} of each firing alert. The whole body is checked before any turn
 * starts, so a 400 never leaves half of a group started: the sender keeps the group and the fix is to send it again.
 */
final class AlertMapper {

    static final String FIRING = "firing";
    static final String RESOLVED = "resolved";

    private final AlertLabelReader labelReader;

    AlertMapper(AlertLabelReader labelReader) {
        this.labelReader = Objects.requireNonNull(labelReader, "labelReader");
    }

    Plan plan(AlertWebhookPayload payload) {
        if (payload == null || payload.alerts() == null) {
            throw new InvalidAlertException(List.of("alerts is required"));
        }
        List<String> problems = new ArrayList<>();
        List<TurnEvent.TurnStarted> firing = new ArrayList<>();
        int resolved = 0;
        int ignored = 0;
        for (int i = 0; i < payload.alerts().size(); i++) {
            AlertWebhookPayload.Alert alert = payload.alerts().get(i);
            String path = "alerts[" + i + "]";
            if (alert == null || alert.status() == null) {
                problems.add(path + ".status is required");
            } else if (FIRING.equals(alert.status())) {
                started(alert, path, problems, firing);
            } else if (RESOLVED.equals(alert.status())) {
                resolved++;
            } else {
                ignored++;
            }
        }
        if (!problems.isEmpty()) {
            throw new InvalidAlertException(problems);
        }
        return new Plan(List.copyOf(firing), resolved, ignored);
    }

    private void started(AlertWebhookPayload.Alert alert, String path, List<String> problems,
            List<TurnEvent.TurnStarted> firing) {
        int before = problems.size();
        if (alert.labels() == null) {
            problems.add(path + ".labels is required");
            return;
        }
        Map<String, String> labels = withoutNulls(alert.labels());
        String name = labels.get("alertname");
        if (name == null || name.isBlank()) {
            problems.add(path + ".labels.alertname is required");
        }
        Instant startsAt = parse(alert.startsAt(), path, problems);
        if (problems.size() > before) {
            return;
        }
        String fingerprint = alert.fingerprint() == null || alert.fingerprint().isBlank()
                ? fingerprintOf(labels)
                : alert.fingerprint();
        Map<String, String> annotations = alert.annotations() == null ? Map.of() : withoutNulls(alert.annotations());
        firing.add(new TurnEvent.TurnStarted(fingerprint, labelReader.tenant(labels), labelReader.severity(labels),
                new AlertContext(name, labels, annotations, startsAt)));
    }

    private static Instant parse(String startsAt, String path, List<String> problems) {
        if (startsAt == null || startsAt.isBlank()) {
            problems.add(path + ".startsAt is required");
            return null;
        }
        try {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(startsAt, Instant::from);
        } catch (DateTimeParseException malformed) {
            problems.add(path + ".startsAt is not an RFC 3339 timestamp: " + startsAt);
            return null;
        }
    }

    /** A JSON {@code null} value carries nothing, and the domain's maps reject it. */
    private static Map<String, String> withoutNulls(Map<String, String> map) {
        Map<String, String> copy = new LinkedHashMap<>();
        map.forEach((key, value) -> {
            if (key != null && value != null) {
                copy.put(key, value);
            }
        });
        return copy;
    }

    /**
     * Stands in for the sender's fingerprint, which both senders compute from the labels too: the same labels give
     * the same value, so a redelivery still lands on the same turn. Sorted, because JSON objects have no order.
     */
    static String fingerprintOf(Map<String, String> labels) {
        StringBuilder canonical = new StringBuilder();
        new TreeMap<>(labels).forEach((key, value) -> canonical.append(key.length()).append(':').append(key)
                .append(value.length()).append(':').append(value));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("every JDK ships SHA-256", impossible);
        }
    }

    /**
     * @param resolved alerts that stopped firing: a no-op until a turn can be told its alert is gone
     * @param ignored alerts with a status that is neither firing nor resolved
     */
    record Plan(List<TurnEvent.TurnStarted> firing, int resolved, int ignored) {
    }
}
