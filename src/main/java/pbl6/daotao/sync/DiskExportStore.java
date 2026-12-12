package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Private indexed disk spool; only one requested page is materialized in heap. */
public class DiskExportStore implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DiskExportStore.class);

    @FunctionalInterface
    public interface Producer {
        void read(Consumer<CtMetadata> metadata, Consumer<JsonNode> rows);
    }

    public record CompletionResult(UUID exportId, String status, boolean released) {}

    private static final Duration MIN_RECEIPT_TTL = Duration.ofMinutes(30);

    private final ObjectMapper json = new ObjectMapper();
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, CtSchema> schemas = new ConcurrentHashMap<>();
    private final Path root;
    private final Clock clock;
    private final int maxSlots;
    private final long maxBytes;
    private final Duration ttl;
    private final int maxCompletedReceipts;
    private final Duration receiptTtl;
    private FileChannel lockChannel;
    private FileLock directoryLock;
    private ScheduledExecutorService janitor;
    private final Map<UUID, Batch> batches = new HashMap<>();
    private final Map<UUID, CompletedReceipt> completedExports = new LinkedHashMap<>();
    private final List<PendingCleanup> pendingCleanup = new ArrayList<>();
    private int slots;
    private long reserved;

    private record Batch(
            CtResource resource,
            String caller,
            CtMetadata metadata,
            int limit,
            long rows,
            long bytes,
            Instant expires,
            byte[] key,
            Path data,
            Path index) {}

    private record CompletedReceipt(String caller, String resource, UUID epoch, Instant expires) {}

    private record PendingCleanup(Path data, Path index, long bytes) {}

    public DiskExportStore(Path root, Clock clock) {
        this(root, clock, 2, 256L * 1048576, Duration.ofMinutes(15), CtProviderProperties.Spool.DEFAULT_MAX_COMPLETED_RECEIPTS);
    }

    public DiskExportStore(Path root, Clock clock, int maxSlots, long maxBytes, Duration ttl) {
        this(root, clock, maxSlots, maxBytes, ttl, CtProviderProperties.Spool.DEFAULT_MAX_COMPLETED_RECEIPTS);
    }

    public DiskExportStore(
            Path root,
            Clock clock,
            int maxSlots,
            long maxBytes,
            Duration ttl,
            int maxCompletedReceipts) {
        if (maxSlots < 1 || maxBytes < 1 || ttl.isNegative() || ttl.isZero() || maxCompletedReceipts < 1) {
            throw new IllegalArgumentException("Invalid spool limits");
        }
        this.root = root.toAbsolutePath().normalize();
        this.clock = clock;
        this.maxSlots = maxSlots;
        this.maxBytes = maxBytes;
        this.ttl = ttl;
        this.maxCompletedReceipts = maxCompletedReceipts;
        this.receiptTtl = ttl.compareTo(MIN_RECEIPT_TTL) > 0 ? ttl : MIN_RECEIPT_TTL;
        try {
            if (Files.isSymbolicLink(this.root)) {
                throw new IOException("Spool symlink refused");
            }
            Files.createDirectories(this.root);
            Path marker = this.root.resolve(".ct26-owner");
            if (!Files.exists(marker)) {
                try (var files = Files.list(this.root)) {
                    if (files.findAny().isPresent()) {
                        throw new IOException("Unowned spool directory");
                    }
                }
                Files.writeString(marker, "CT26_PRIVATE_SPOOL");
            }
            if (!"CT26_PRIVATE_SPOOL".equals(Files.readString(marker))) {
                throw new IOException("Wrong spool owner marker");
            }
            restrict(this.root, true);
            lockChannel = openLockChannel(this.root.resolve(".lock"));
            directoryLock = lockChannel.tryLock();
            if (directoryLock == null) {
                throw new IOException("Spool already owned by a provider");
            }
            try (var files = Files.list(this.root)) {
                for (Path file : files.toList()) {
                    if (file.getFileName().toString().matches("ct-[0-9a-f-]{36}\\.(data|index)")) {
                        Files.delete(file);
                    }
                }
            }
            janitor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "ct26-spool-cleanup");
                t.setDaemon(true);
                return t;
            });
            janitor.scheduleAtFixedRate(() -> {
                synchronized (this) {
                    try {
                        prune();
                    } catch (RuntimeException ignored) {
                        // Keep failed deletion charged and retry on next tick; never publish stale data.
                    }
                }
            }, 1000, 1000, TimeUnit.MILLISECONDS);
        } catch (IOException | RuntimeException e) {
            try {
                if (directoryLock != null && directoryLock.isValid()) {
                    directoryLock.release();
                }
            } catch (IOException ignored) {
                // Best effort release on constructor failure.
            }
            try {
                if (lockChannel != null) {
                    lockChannel.close();
                }
            } catch (IOException ignored) {
                // Best effort close on constructor failure.
            }
            throw new IllegalStateException("Cannot initialize private spool", e);
        }
    }

    protected FileChannel openLockChannel(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    protected void afterRecordStored(long rows) throws IOException {}

    protected void deleteFile(Path file) throws IOException {
        Files.deleteIfExists(file);
    }

    private static void restrict(Path path, boolean directory) throws IOException {
        var posix = Files.getFileAttributeView(path, PosixFileAttributeView.class);
        if (posix != null) {
            posix.setPermissions(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
            return;
        }
        var acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
        if (acl == null) {
            throw new IOException("Private spool requires filesystem permissions");
        }
        var builder = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(Files.getOwner(path))
                .setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if (directory) {
            builder.setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT);
        }
        acl.setAcl(List.of(builder.build()));
    }

    public ObjectNode create(CtResource resource, String caller, CtRequest request, Producer producer) {
        synchronized (this) {
            prune();
            if (slots >= maxSlots) {
                throw new CtApiException(503, "EXPORT_CAPACITY_EXCEEDED");
            }
            slots++;
        }
        UUID id = UUID.randomUUID();
        Path data = root.resolve("ct-" + id + ".data");
        Path index = root.resolve("ct-" + id + ".index");
        final long[] rows = {0};
        final long[] charge = {0};
        final long[] previous = {0};
        final CtMetadata[] metadata = {null};
        byte[] key = new byte[32];
        random.nextBytes(key);
        var validator = schemas.computeIfAbsent(resource.resource(), CtSchema::new);
        boolean releasedOrPublished = false;
        try {
            try (var output = new RandomAccessFile(data.toFile(), "rw");
                 var offsets = new DataOutputStream(Files.newOutputStream(index, StandardOpenOption.CREATE_NEW))) {
                restrict(data, false);
                restrict(index, false);
                producer.read(
                        m -> {
                            if (metadata[0] != null) {
                                throw new IllegalStateException("Duplicate metadata");
                            }
                            metadata[0] = new CtMetadata(m.mode(), m.epoch(), id, m.fromVersion(), m.toVersion(), m.asOf());
                        },
                        row -> {
                            try {
                                if (metadata[0] == null) {
                                    throw new IllegalStateException("Metadata required before rows");
                                }
                                var one = json.createArrayNode().add(row);
                                validator.validate(metadata[0].page(one, null));
                                long current = CtSchema.number(row.path("source_id"));
                                if (current <= previous[0]) {
                                    throw new CtApiException(503, "SYNC_NOT_READY");
                                }
                                previous[0] = current;
                                if (++rows[0] > resource.profile().maxRows()) {
                                    throw new CtApiException(503, "EXPORT_LIMIT_EXCEEDED");
                                }
                                byte[] bytes = json.writeValueAsBytes(row);
                                reserve(bytes.length, charge, resource);
                                offsets.writeLong(output.getFilePointer());
                                output.write(bytes);
                                output.write('\n');
                                afterRecordStored(rows[0]);
                            } catch (IOException e) {
                                throw new CtApiException(503, "SOURCE_UNAVAILABLE");
                            }
                        });
                if (metadata[0] == null) {
                    throw new CtApiException(503, "SYNC_NOT_READY");
                }
                validator.validate(metadata[0].page(json.createArrayNode(), null));
                // Charge actual wrapper, commas and next-cursor for every page, not only data strings.
                long pages = Math.max(1, (rows[0] + request.limit() - 1) / request.limit());
                for (long page = 0; page < pages; page++) {
                    long count = Math.min(request.limit(), rows[0] - page * request.limit());
                    String cursor = page + 1 < pages ? cursor(id, (page + 1) * request.limit(), key) : null;
                    long overhead = json.writeValueAsBytes(metadata[0].page(json.createArrayNode(), cursor)).length
                            + Math.max(0, count - 1);
                    reserve(overhead, charge, resource);
                }
            }
            Batch batch = new Batch(
                    resource, caller, metadata[0], request.limit(), rows[0], charge[0],
                    clock.instant().plus(ttl), key, data, index);
            // Read page 0 once before publishing/releasing to avoid janitor races and double-release.
            ObjectNode firstPage = readPage(batch, 0);
            synchronized (this) {
                if (rows[0] <= request.limit()) {
                    // Single-page export (next_cursor == null) releases files/slot immediately and records receipt.
                    releaseFilesOrPending(batch.data, batch.index, batch.bytes);
                    recordCompletedReceipt(caller, resource.resource(), id, batch.metadata.epoch());
                } else {
                    // Multi-page export publishes after SQL SNAPSHOT commit and retains until complete() or TTL.
                    batches.put(id, batch);
                }
                releasedOrPublished = true;
            }
            return firstPage;
        } catch (Exception e) {
            if (!releasedOrPublished) {
                synchronized (this) {
                    batches.remove(id);
                    releaseFilesOrPending(data, index, charge[0]);
                }
            }
            if (e instanceof CtApiException api) {
                throw api;
            }
            if (e instanceof IllegalArgumentException) {
                throw new CtApiException(503, "SYNC_NOT_READY");
            }
            throw new CtApiException(503, "SOURCE_UNAVAILABLE");
        }
    }

    private synchronized void reserve(long amount, long[] charge, CtResource r) {
        if (amount > r.profile().maxBytes() - charge[0]) {
            throw new CtApiException(503, "EXPORT_LIMIT_EXCEEDED");
        }
        if (amount > maxBytes - reserved) {
            throw new CtApiException(503, "EXPORT_CAPACITY_EXCEEDED");
        }
        charge[0] += amount;
        reserved += amount;
    }

    public ObjectNode next(String token, String caller, String resource, UUID epoch) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.US_ASCII).split(":", -1);
            if (parts.length != 3 || parts[0].length() != 36 || !parts[1].matches("[1-9][0-9]*")) {
                throw CtApiException.invalid("cursor");
            }
            UUID id = UUID.fromString(parts[0]);
            long offset = Long.parseLong(parts[1]);
            synchronized (this) {
                prune();
                var b = batches.get(id);
                if (b == null) {
                    throw new CtApiException(409, "EXPORT_EXPIRED");
                }
                if (!b.metadata.epoch().equals(epoch)) {
                    throw new CtApiException(409, "SOURCE_EPOCH_CHANGED");
                }
                if (!MessageDigest.isEqual(
                        token.getBytes(StandardCharsets.US_ASCII),
                        cursor(id, offset, b.key).getBytes(StandardCharsets.US_ASCII))
                        || offset % b.limit != 0
                        || offset >= b.rows) {
                    throw CtApiException.invalid("cursor");
                }
                return page(id, offset, caller, resource);
            }
        } catch (CtApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw CtApiException.invalid("cursor");
        }
    }

    public synchronized CompletionResult complete(String caller, String resource, UUID exportId, UUID sourceEpoch) {
        prune();
        Batch active = batches.get(exportId);
        if (active != null && active.caller.equals(caller) && active.resource.resource().equals(resource)) {
            if (!active.metadata.epoch().equals(sourceEpoch)) {
                throw new CtApiException(409, "SOURCE_EPOCH_CHANGED");
            }
            batches.remove(exportId);
            releaseFilesOrPending(active.data, active.index, active.bytes);
            recordCompletedReceipt(caller, resource, exportId, active.metadata.epoch());
            return new CompletionResult(exportId, "completed", true);
        }
        CompletedReceipt receipt = completedExports.get(exportId);
        if (receipt != null && receipt.caller.equals(caller) && receipt.resource.equals(resource)) {
            if (!receipt.epoch.equals(sourceEpoch)) {
                throw new CtApiException(409, "SOURCE_EPOCH_CHANGED");
            }
            return new CompletionResult(exportId, "already_completed", false);
        }
        throw new CtApiException(404, "EXPORT_NOT_FOUND");
    }

    private synchronized ObjectNode page(UUID id, long start, String caller, String resource) {
        prune();
        Batch b = batches.get(id);
        if (b == null) {
            throw new CtApiException(409, "EXPORT_EXPIRED");
        }
        if (!b.caller.equals(caller) || !b.resource.resource().equals(resource)) {
            throw CtApiException.invalid("cursor");
        }
        try {
            return readPage(b, start);
        } catch (IOException e) {
            batches.remove(id);
            releaseFilesOrPending(b.data, b.index, b.bytes);
            throw new CtApiException(503, "SOURCE_UNAVAILABLE");
        }
    }

    private ObjectNode readPage(Batch b, long start) throws IOException {
        var items = json.createArrayNode();
        try (var offsets = new RandomAccessFile(b.index.toFile(), "r");
             var input = new RandomAccessFile(b.data.toFile(), "r")) {
            long end = Math.min(b.rows, start + b.limit);
            for (long i = start; i < end; i++) {
                offsets.seek(i * 8);
                long from = offsets.readLong();
                long to = i + 1 < b.rows ? offsets.readLong() : input.length();
                if (to - from > Integer.MAX_VALUE) {
                    throw new IOException("Record too large");
                }
                byte[] bytes = new byte[(int) (to - from - 1)];
                input.seek(from);
                input.readFully(bytes);
                items.add(json.readTree(bytes));
            }
            String nextCursor = end < b.rows ? cursor(b.metadata.exportId(), end, b.key) : null;
            return b.metadata.page(items, nextCursor);
        }
    }

    private String cursor(UUID id, long offset, byte[] key) {
        try {
            String body = id + ":" + offset;
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            String signature = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(body.getBytes(StandardCharsets.US_ASCII)));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((body + ":" + signature).getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private void recordCompletedReceipt(String caller, String resource, UUID exportId, UUID epoch) {
        completedExports.remove(exportId);
        completedExports.put(exportId, new CompletedReceipt(caller, resource, epoch, clock.instant().plus(receiptTtl)));
        while (completedExports.size() > maxCompletedReceipts) {
            Iterator<UUID> oldest = completedExports.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
    }

    private void prune() {
        retryPendingCleanup();
        Instant now = clock.instant();
        for (var entry : new ArrayList<>(batches.entrySet())) {
            if (!now.isBefore(entry.getValue().expires)) {
                Batch b = batches.remove(entry.getKey());
                if (b != null) {
                    releaseFilesOrPending(b.data, b.index, b.bytes);
                }
            }
        }
        completedExports.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().expires));
    }

    private void releaseFilesOrPending(Path data, Path index, long chargeBytes) {
        Path remainingData = tryDelete(data) ? null : data;
        Path remainingIndex = tryDelete(index) ? null : index;
        if (remainingData == null && remainingIndex == null) {
            slots--;
            reserved -= chargeBytes;
        } else {
            LOG.warn("Spool file cleanup deferred to janitor for data={} index={} bytes={}",
                    remainingData == null ? "deleted" : remainingData.getFileName(),
                    remainingIndex == null ? "deleted" : remainingIndex.getFileName(),
                    chargeBytes);
            pendingCleanup.add(new PendingCleanup(remainingData, remainingIndex, chargeBytes));
        }
    }

    private void retryPendingCleanup() {
        for (int i = pendingCleanup.size() - 1; i >= 0; i--) {
            PendingCleanup entry = pendingCleanup.get(i);
            Path remainingData = entry.data == null || tryDelete(entry.data) ? null : entry.data;
            Path remainingIndex = entry.index == null || tryDelete(entry.index) ? null : entry.index;
            if (remainingData == null && remainingIndex == null) {
                pendingCleanup.remove(i);
                slots--;
                reserved -= entry.bytes;
            } else {
                pendingCleanup.set(i, new PendingCleanup(remainingData, remainingIndex, entry.bytes));
            }
        }
    }

    private boolean tryDelete(Path file) {
        try {
            deleteFile(file);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    public synchronized int active() {
        prune();
        return slots;
    }

    public synchronized long bytes() {
        prune();
        return reserved;
    }

    public synchronized int pendingCleanupCount() {
        prune();
        return pendingCleanup.size();
    }

    @Override
    public synchronized void close() {
        if (janitor != null) {
            janitor.shutdownNow();
        }
        try {
            for (var entry : new ArrayList<>(batches.entrySet())) {
                Batch b = batches.remove(entry.getKey());
                if (b != null) {
                    releaseFilesOrPending(b.data, b.index, b.bytes);
                }
            }
            retryPendingCleanup();
        } finally {
            try {
                directoryLock.release();
                lockChannel.close();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
