package io.github.caiocv18.turnward.adapter.web.webhook;

import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Component;

/**
 * Reads who owns an alert and how bad it is from its labels.
 *
 * <p>Without authentication this is not a security boundary: any caller can write any {@code tenant} label. When the
 * webhook gets a token (S3), this is the class that checks the label against the token's claim.
 */
@Component
@ConditionalOnWebApplication
public class AlertLabelReader {

    static final String UNKNOWN_SEVERITY = "unknown";

    private final String defaultTenant;

    public AlertLabelReader(@Value("${turnward.webhook.default-tenant:vortex}") String defaultTenant) {
        if (defaultTenant == null || defaultTenant.isBlank()) {
            throw new IllegalArgumentException("turnward.webhook.default-tenant must not be blank");
        }
        this.defaultTenant = defaultTenant;
    }

    /** The {@code tenant} label, or the configured default when the sender has no notion of tenants. */
    String tenant(Map<String, String> labels) {
        return valueOr(labels.get("tenant"), defaultTenant);
    }

    String severity(Map<String, String> labels) {
        return valueOr(labels.get("severity"), UNKNOWN_SEVERITY);
    }

    private static String valueOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
