package pbl6.daotao.sync;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("sis.ct26")
public record CtProviderProperties(
        UUID sourceEpoch,
        Path spoolDirectory,
        Map<String, String> serviceKeys,
        Map<String, Set<String>> serviceResources,
        Spool spool) {

    public record Spool(Integer maxSlots, Long maxBytes, Duration ttl, Integer maxCompletedReceipts) {
        public static final int DEFAULT_MAX_SLOTS = 8;
        public static final long DEFAULT_MAX_BYTES = 536_870_912L;
        public static final Duration DEFAULT_TTL = Duration.ofMinutes(15);
        public static final int DEFAULT_MAX_COMPLETED_RECEIPTS = 1024;
        public static final long MIN_MAX_BYTES = 1_048_576L;
        public static final int MIN_COMPLETED_RECEIPTS = 64;

        public Spool {
            maxSlots = maxSlots == null ? DEFAULT_MAX_SLOTS : maxSlots;
            maxBytes = maxBytes == null ? DEFAULT_MAX_BYTES : maxBytes;
            ttl = ttl == null ? DEFAULT_TTL : ttl;
            maxCompletedReceipts = maxCompletedReceipts == null
                    ? DEFAULT_MAX_COMPLETED_RECEIPTS
                    : maxCompletedReceipts;
            if (maxSlots < 1
                    || maxBytes < MIN_MAX_BYTES
                    || ttl.isNegative()
                    || ttl.isZero()
                    || maxCompletedReceipts < MIN_COMPLETED_RECEIPTS) {
                throw new IllegalArgumentException("Invalid sis.ct26.spool limits");
            }
        }

        public static Spool defaults() {
            return new Spool(
                    DEFAULT_MAX_SLOTS,
                    DEFAULT_MAX_BYTES,
                    DEFAULT_TTL,
                    DEFAULT_MAX_COMPLETED_RECEIPTS);
        }
    }

    public CtProviderProperties {
        serviceKeys = serviceKeys == null ? Map.of() : Map.copyOf(serviceKeys);
        serviceResources = serviceResources == null ? Map.of() : Map.copyOf(serviceResources);
        spool = spool == null ? Spool.defaults() : spool;
        if (serviceKeys.values().stream().anyMatch(String::isBlank)
                || new HashSet<>(serviceKeys.values()).size() != serviceKeys.size()) {
            throw new IllegalArgumentException("Unique nonblank service credentials required");
        }
    }

    @Override
    public String toString() {
        return "CtProviderProperties[credentials redacted]";
    }
}
