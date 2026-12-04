package io.github.caiocv18.turnward.adapter.web.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AlertMapperTest {

    @Test
    void theDerivedFingerprintDoesNotDependOnLabelOrder() {
        Map<String, String> one = new LinkedHashMap<>();
        one.put("alertname", "A");
        one.put("pod", "x");
        Map<String, String> other = new LinkedHashMap<>();
        other.put("pod", "x");
        other.put("alertname", "A");

        assertThat(AlertMapper.fingerprintOf(one)).isEqualTo(AlertMapper.fingerprintOf(other)).hasSize(16);
    }

    @Test
    void theDerivedFingerprintKeepsLabelBoundaries() {
        assertThat(AlertMapper.fingerprintOf(Map.of("a", "bc")))
                .isNotEqualTo(AlertMapper.fingerprintOf(Map.of("ab", "c")));
    }

    @Test
    void tenantAndSeverityFallBackWhenTheLabelsLackThem() {
        AlertLabelReader reader = new AlertLabelReader("vortex");

        assertThat(reader.tenant(Map.of())).isEqualTo("vortex");
        assertThat(reader.tenant(Map.of("tenant", " "))).isEqualTo("vortex");
        assertThat(reader.tenant(Map.of("tenant", "acme"))).isEqualTo("acme");
        assertThat(reader.severity(Map.of())).isEqualTo("unknown");
        assertThat(reader.severity(Map.of("severity", "warning"))).isEqualTo("warning");
    }

    @Test
    void aBlankDefaultTenantIsAConfigurationError() {
        assertThatThrownBy(() -> new AlertLabelReader(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AlertLabelReader(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aMissingBodyIsInvalid() {
        assertThatThrownBy(() -> new AlertMapper(new AlertLabelReader("vortex")).plan(null))
                .isInstanceOf(InvalidAlertException.class)
                .hasMessage("alerts is required");
    }
}
