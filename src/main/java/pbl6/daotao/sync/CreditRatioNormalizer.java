package pbl6.daotao.sync;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Normalizes {@code HocVu.TCTyle} ({@code academic-results.credit_ratio}) at the SIS source
 * to {@code decimal(28,10)} using {@link RoundingMode#HALF_UP} so CTSV keeps strict scale validation.
 */
public final class CreditRatioNormalizer {

    public static final int MAX_SCALE = 10;
    public static final int MAX_INTEGER_DIGITS = 18;

    private CreditRatioNormalizer() {}

    public static BigDecimal normalize(BigDecimal raw) {
        if (raw == null) {
            return null;
        }
        BigDecimal normalized = raw.scale() > MAX_SCALE
                ? raw.setScale(MAX_SCALE, RoundingMode.HALF_UP)
                : raw;
        if (normalized.scale() < 0) {
            normalized = normalized.setScale(0);
        }
        if (normalized.signum() == 0) {
            return BigDecimal.ZERO;
        }
        if (normalized.precision() - normalized.scale() > MAX_INTEGER_DIGITS) {
            throw new IllegalArgumentException("credit_ratio exceeds decimal(28,10) integer bound");
        }
        return normalized;
    }

    public static BigDecimal normalizeText(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return normalize(new BigDecimal(raw.trim()));
    }

    public static String toWireString(BigDecimal raw) {
        BigDecimal normalized = normalize(raw);
        return normalized == null ? null : normalized.toPlainString();
    }
}
