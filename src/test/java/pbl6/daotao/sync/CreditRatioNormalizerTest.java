package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CreditRatioNormalizerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID EPOCH = UUID.fromString("11111111-aaaa-4444-bbbb-111111111111");
    private static final Pattern SCHEMA_DECIMAL = Pattern.compile("^-?(?:0|[1-9][0-9]{0,17})(?:\\.[0-9]{1,10})?$");

    @Test
    void sisResourceMapperNormalizesAcademicResultsCreditRatioHalfUpToScale10AndPassesSchema() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("TCTyle")).thenReturn(new BigDecimal("0.9473684210526315"));
        when(rs.getBigDecimal("TCTyle")).thenReturn(new BigDecimal("0.9473684210526315"));

        JsonNode data = SisResourceMapper.binding("academic-results").mapper().data(rs);
        assertThat(data.path("credit_ratio").asText()).isEqualTo("0.9473684211");

        ObjectNode page = academicResultsPage("627430", data);
        new CtSchema("academic-results").validate(page);
    }

    @Test
    void sisResourceMapperDoesNotSilentlyRoundOtherDecimalFields() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("DiemTBHT10")).thenReturn(new BigDecimal("8.123456789012"));
        when(rs.getBigDecimal("DiemTBHT10")).thenReturn(new BigDecimal("8.123456789012"));

        JsonNode data = SisResourceMapper.binding("academic-results").mapper().data(rs);
        assertThat(data.path("study_average_10").asText()).isEqualTo("8.123456789012");
        assertThatThrownBy(() -> new CtSchema("academic-results").validate(academicResultsPage("627431", data)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalizerAppliesHalfUpRoundingHandlesBoundaryCasesAndRejectsIntegerOverflow() {
        assertThat(CreditRatioNormalizer.normalize(null)).isNull();
        assertThat(CreditRatioNormalizer.normalizeText(null)).isNull();
        assertThat(CreditRatioNormalizer.normalizeText("   ")).isNull();

        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("0.9473684210526315"))).isEqualTo("0.9473684211");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("0.5789473684210527"))).isEqualTo("0.5789473684");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("0.9444444444444444"))).isEqualTo("0.9444444444");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("0.7777777777777778"))).isEqualTo("0.7777777778");

        // Exact HALF_UP ties (positive & negative)
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("0.12345678905"))).isEqualTo("0.1234567891");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("-0.12345678905"))).isEqualTo("-0.1234567891");

        // Tiny / scientific / negative-zero normalization
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("-0.00000000004"))).isEqualTo("0");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("1E-12"))).isEqualTo("0");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("1E+2"))).isEqualTo("100");

        // Scale <= 10 preserved verbatim (including max 18 integer digits)
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("123456789012345678.1234567890")))
                .isEqualTo("123456789012345678.1234567890");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("0.75"))).isEqualTo("0.75");

        // Integer overflow (> 18 digits) rejected
        assertThatThrownBy(() -> CreditRatioNormalizer.normalize(new BigDecimal("1000000000000000000")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CreditRatioNormalizer.normalizeText("not-a-number"))
                .isInstanceOf(NumberFormatException.class);
    }

    @Test
    void representativeDeliveredHocVuSamplesNormalizeToValidCt26SchemaDecimals() {
        var samples = List.of(
                new String[]{"0", "0"},
                new String[]{"1", "1"},
                new String[]{"0.9473684210526315", "0.9473684211"},
                new String[]{"0.5789473684210527", "0.5789473684"},
                new String[]{"0.9444444444444444", "0.9444444444"},
                new String[]{"0.7777777777777778", "0.7777777778"},
                new String[]{"0.3333333333333333", "0.3333333333"},
                new String[]{"0.6666666666666666", "0.6666666667"},
                new String[]{"0.8571428571428571", "0.8571428571"},
                new String[]{"1.0526315789473684", "1.0526315789"},
                new String[]{"0.05555555555555555", "0.0555555556"});

        for (String[] pair : samples) {
            BigDecimal normalized = CreditRatioNormalizer.normalizeText(pair[0]);
            assertThat(normalized).isNotNull();
            assertThat(normalized.scale()).isBetween(0, CreditRatioNormalizer.MAX_SCALE);
            assertThat(normalized.precision() - normalized.scale())
                    .isLessThanOrEqualTo(CreditRatioNormalizer.MAX_INTEGER_DIGITS);
            String wire = normalized.toPlainString();
            assertThat(wire).isEqualTo(pair[1]);
            assertThat(SCHEMA_DECIMAL.matcher(wire).matches()).isTrue();
        }
    }

    private static ObjectNode academicResultsPage(String sourceId, JsonNode data) {
        ObjectNode page = JSON.createObjectNode()
                .put("mode", "full")
                .put("source_epoch", EPOCH.toString())
                .put("export_id", UUID.randomUUID().toString())
                .put("to_version", "1")
                .put("as_of", "2026-12-11T00:00:00Z");
        page.putNull("from_version");
        page.putNull("next_cursor");
        ObjectNode item = page.putArray("items").addObject()
                .put("source_id", sourceId)
                .put("operation", "upsert");
        item.putNull("change_version");
        item.set("data", data);
        return page;
    }
}
