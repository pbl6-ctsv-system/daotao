package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static pbl6.daotao.sync.SyncSourceTestDatabase.dataSource;
import static pbl6.daotao.sync.SyncSourceTestDatabase.open;
import static pbl6.daotao.sync.SyncSourceTestDatabase.prepareCleanLatestSchema;

/**
 * Unified provider HTTP export & completion integration tests on guarded {@code sis_sync_test}:
 * real loopback HTTP (row/byte/slot limits, units replay/delta/lineage) and MockMvc protocol,
 * completion handshake, anti-oracle security, and {@code TCTyle} normalization.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ct26.enabled=true", "server.address=127.0.0.1", "sis.ct26.spool.max-slots=2"})
@ActiveProfiles("test")
@DirtiesContext
class SyncExportHttpIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID EPOCH = UUID.fromString("33333333-cccc-4444-dddd-333333333333");
    private static final UUID OTHER_EPOCH = UUID.fromString("44444444-dddd-4444-eeee-444444444444");
    private static final String CTSV_KEY = "sync-http-ctsv-key";
    private static final String OTHER_KEY = "sync-http-other-key";
    private static final Pattern SCHEMA_DECIMAL = Pattern.compile("^-?(?:0|[1-9][0-9]{0,17})(?:\\.[0-9]{1,10})?$");

    @TempDir
    static Path serverSpool;

    @TempDir
    Path spoolRoot;

    @LocalServerPort
    int port;

    @Autowired
    DiskExportStore serverStore;

    @TestConfiguration(proxyBeanMethods = false)
    static class GuardedDatabase {
        @Bean
        DataSource testDataSource() throws SQLException {
            return SyncSourceTestDatabase.dataSource();
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry props) {
        props.add("sis.ct26.source-epoch", EPOCH::toString);
        props.add("sis.ct26.spool-directory", () -> serverSpool.resolve("spool").toString());
        props.add("sis.ct26.service-keys.ctsv", () -> CTSV_KEY);
        props.add("sis.ct26.service-keys.denied", () -> OTHER_KEY);
        props.add("sis.ct26.service-resources.ctsv", () -> "units");
        props.add("sis.ct26.service-resources.denied", () -> "students");
    }

    private void resetFixtures() throws Exception {
        prepareCleanLatestSchema();
        assertThat(serverStore.active()).isZero();
    }

    @Test
    void realLoopbackHttpUnitsFullReplayCompletionInactiveRawUpdateDeleteAndLineage() throws Exception {
        resetFixtures();
        execute("INSERT dbo.DonVi(MaDV,TenDV,LuuTru,IsUs,dang_hoat_dong) VALUES"
                + "(N'S1',N'Đơn vị',N'raw',N'A',0),(N'S2',NULL,NULL,NULL,1)");
        try (var client = HttpClient.newHttpClient()) {
            unitsRequest(client, "", null, 401);
            unitsRequest(client, "", "invalid", 401);
            unitsRequest(client, "", OTHER_KEY, 403);
            unitsRequest(client, "?limit=501", CTSV_KEY, 400);
            unitsRequest(client, "?limit=1&limit=1", CTSV_KEY, 400);
            unitsRequest(client, "?bad=1", CTSV_KEY, 400);
            var first = unitsRequest(client, "?limit=1", CTSV_KEY, 200);
            String since = "?since_version=" + first.path("to_version").asText() + "&source_epoch=" + EPOCH;
            var row = first.at("/items/0/data");
            assertThat(row.path("is_active").isBoolean()).isTrue();
            assertThat(row.path("is_active").booleanValue()).isFalse();
            assertThat(row.path("unit_name").asText()).isEqualTo("Đơn vị");
            assertThat(row.path("archive_status").asText()).isEqualTo("raw");
            assertThat(row.path("unit_classification").asText()).isEqualTo("A");
            execute("UPDATE dbo.DonVi SET LuuTru=N'new' WHERE MaDV=N'S1'");
            execute("DELETE dbo.DonVi WHERE MaDV=N'S2'");
            String cursor = "?cursor=" + first.path("next_cursor").asText();
            var last = unitsRequest(client, cursor, CTSV_KEY, 200);
            assertThat(last.at("/items/0/data/is_active").booleanValue()).isTrue();
            assertThat(last.at("/items/0/data/department_code").isNull()).isTrue();
            assertThat(unitsRequest(client, cursor, CTSV_KEY, 200)).isEqualTo(last);
            String complete = unitsCompletion(first);
            unitsRequest(client, complete, null, 401);
            unitsRequest(client, complete, OTHER_KEY, 403);
            assertThat(serverStore.active()).isOne();
            assertThat(unitsRequest(client, complete, CTSV_KEY, 200).path("released").booleanValue()).isTrue();
            assertThat(unitsRequest(client, complete, CTSV_KEY, 200).path("status").asText()).isEqualTo("already_completed");
            var delta = unitsRequest(client, since, CTSV_KEY, 200);
            assertThat(delta.path("items")).hasSize(2);
            assertThat(delta.at("/items/0/data/archive_status").asText()).isEqualTo("new");
            assertThat(delta.at("/items/0/data/is_active").booleanValue()).isFalse();
            assertThat(delta.at("/items/1/operation").asText()).isEqualTo("delete");
            assertThat(delta.at("/items/1/source_id")).isEqualTo(last.at("/items/0/source_id"));
            assertThat(delta.at("/items/1/data").isNull()).isTrue();
            var empty = unitsRequest(client, "?since_version=" + delta.path("to_version").asText()
                    + "&source_epoch=" + EPOCH, CTSV_KEY, 200);
            assertThat(empty.path("items").size()).isZero();
            assertThat(unitsRequest(client, since.replace(EPOCH.toString(), UUID.randomUUID().toString()), CTSV_KEY, 409)
                    .path("code").textValue()).isEqualTo("SOURCE_EPOCH_CHANGED");
            assertThat(unitsRequest(client, "?since_version=" + Long.MAX_VALUE + "&source_epoch=" + EPOCH, CTSV_KEY, 409)
                    .path("code").textValue()).isEqualTo("SOURCE_LINEAGE_INVALID");
            assertThat(serverStore.active()).isZero();
        }
    }

    @Test
    void realLoopbackHttpSharedSpoolHonoursRowByteAndSlotLimitsWithoutTruncation() throws Exception {
        resetFixtures();
        try (var client = HttpClient.newHttpClient()) {
            String since = "?since_version=" + unitsRequest(client, "", CTSV_KEY, 200).path("to_version").asText()
                    + "&source_epoch=" + EPOCH;
            execute("""
                    INSERT dbo.DonVi(MaDV)
                    SELECT TOP (10000) CONCAT(N'U',ROW_NUMBER() OVER(ORDER BY (SELECT NULL)))
                    FROM sys.all_objects a CROSS JOIN sys.all_objects b
                    """);
            var full = unitsRequest(client, "?limit=500", CTSV_KEY, 200);
            var delta = unitsRequest(client, since + "&limit=500", CTSV_KEY, 200);
            assertThat(unitsRequest(client, "", CTSV_KEY, 503).path("code").asText()).isEqualTo("EXPORT_CAPACITY_EXCEEDED");
            for (var page : new JsonNode[]{full, delta}) {
                int count = page.path("items").size();
                while (!page.path("next_cursor").isNull()) {
                    page = unitsRequest(client, "?cursor=" + page.path("next_cursor").asText(), CTSV_KEY, 200);
                    count += page.path("items").size();
                }
                assertThat(count).isEqualTo(10_000);
                unitsRequest(client, unitsCompletion(page), CTSV_KEY, 200);
            }
            execute("INSERT dbo.DonVi(MaDV) VALUES(N'OVERFLOW')");
            assertThat(unitsRequest(client, "", CTSV_KEY, 503).path("code").asText()).isEqualTo("EXPORT_LIMIT_EXCEEDED");
            assertThat(unitsRequest(client, since, CTSV_KEY, 503).path("code").asText()).isEqualTo("EXPORT_LIMIT_EXCEEDED");
            execute("DELETE dbo.DonVi WHERE MaDV=N'OVERFLOW'");
            execute("UPDATE dbo.DonVi SET TenDV=REPLICATE(N'ệ',512)");
            assertThat(unitsRequest(client, "", CTSV_KEY, 503).path("code").asText()).isEqualTo("EXPORT_LIMIT_EXCEEDED");
            assertThat(serverStore.active()).isZero();
            assertThat(serverStore.bytes()).isZero();
        }
    }

    @Test
    void sequentialMultiResourceFullAndIncrementalExportsNeverStallOnTwoSlotSpool() throws Exception {
        resetFixtures();
        long dt1;
        long dt2;
        try (var c = open()) {
            insertScalar(c, "INSERT dbo.DonVi(MaDV,dang_hoat_dong) VALUES(N'U1',0),(N'U2',1); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            dt1 = insertScalar(c, "INSERT dbo.DanToc(MaDanToc, TenDanToc) VALUES (N'01', N'Kinh'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            dt2 = insertScalar(c, "INSERT dbo.DanToc(MaDanToc, TenDanToc) VALUES (N'02', N'Tày'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, "INSERT dbo.QuocTich(MaQuocTich, TenQuocTich) VALUES (N'VN', N'Việt Nam'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, "INSERT dbo.QuocTich(MaQuocTich, TenQuocTich) VALUES (N'LA', N'Lào'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen) VALUES (N'102220101', N'SV 1'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen) VALUES (N'102220102', N'SV 2'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
        }

        var bindings = List.of(
                SisResourceMapper.binding("units"),
                SisResourceMapper.binding("ethnicities"),
                SisResourceMapper.binding("nationalities"),
                SisResourceMapper.binding("students"));
        try (var store = new DiskExportStore(spoolRoot.resolve("seq"), Clock.systemUTC(), 2, 16L * 1048576, Duration.ofMinutes(15), 1024)) {
            MockMvc mvc = buildMvc(bindings, store);

            String[] urls = {"/api/dao-tao/dan-toc", "/api/dao-tao/quoc-tich", "/api/dao-tao/sinh-vien", "/api/dao-tao/don-vi"};
            String[] names = {"ethnicities", "nationalities", "students", "units"};
            long lastEthnicityVersion = 0;
            for (int round = 0; round < 2; round++) {
                for (int i = 0; i < urls.length; i++) {
                    JsonNode p1 = JSON.readTree(mvc.perform(get(urls[i] + "?limit=1").header("X-Service-Key", CTSV_KEY))
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString());
                    new CtSchema(names[i]).validate(p1);
                    String exportId = p1.path("export_id").asText();
                    String cursor = p1.path("next_cursor").asText();
                    assertThat(store.active()).isEqualTo(1);

                    JsonNode p2 = JSON.readTree(mvc.perform(get(urls[i] + "?cursor=" + cursor).header("X-Service-Key", CTSV_KEY))
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString());
                    new CtSchema(names[i]).validate(p2);
                    assertThat(p2.path("next_cursor").isNull()).isTrue();
                    if (i == 0) {
                        lastEthnicityVersion = CtSchema.number(p2.path("to_version"));
                    }

                    mvc.perform(post(urls[i] + "/exports/" + exportId + "/complete")
                                    .param("source_epoch", EPOCH.toString())
                                    .header("X-Service-Key", CTSV_KEY))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.export_id").value(exportId))
                            .andExpect(jsonPath("$.status").value("completed"))
                            .andExpect(jsonPath("$.released").value(true));
                    assertThat(store.active()).isZero();
                    assertThat(store.bytes()).isZero();
                }
            }

            for (int i = 0; i < 4; i++) {
                JsonNode single = JSON.readTree(mvc.perform(get("/api/dao-tao/dan-toc?limit=10").header("X-Service-Key", CTSV_KEY))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
                assertThat(single.path("next_cursor").isNull()).isTrue();
                assertThat(store.active()).isZero();
                assertThat(store.bytes()).isZero();
            }

            try (var c = open(); var st = c.createStatement()) {
                st.execute("UPDATE dbo.DanToc SET TenDanToc = N'Kinh (cập nhật)' WHERE DanTocID = " + dt1);
                st.execute("DELETE FROM dbo.DanToc WHERE DanTocID = " + dt2);
            }
            JsonNode d1 = JSON.readTree(mvc.perform(get("/api/dao-tao/dan-toc")
                            .param("since_version", Long.toString(lastEthnicityVersion))
                            .param("source_epoch", EPOCH.toString())
                            .param("limit", "1")
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            new CtSchema("ethnicities").validate(d1);
            assertThat(d1.path("items").get(0).path("operation").asText()).isEqualTo("upsert");
            String deltaExportId = d1.path("export_id").asText();
            JsonNode d2 = JSON.readTree(mvc.perform(get("/api/dao-tao/dan-toc")
                            .param("cursor", d1.path("next_cursor").asText())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            new CtSchema("ethnicities").validate(d2);
            assertThat(d2.path("items").get(0).path("operation").asText()).isEqualTo("delete");
            assertThat(d2.path("items").get(0).path("data").isNull()).isTrue();
            assertThat(d2.path("next_cursor").isNull()).isTrue();

            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + deltaExportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("completed"))
                    .andExpect(jsonPath("$.released").value(true));
            assertThat(store.active()).isZero();
        }
    }

    @Test
    void lostFinalPageResponseReplaysLastCursorUntilCompleteThenIdempotentReplay() throws Exception {
        resetFixtures();
        try (var c = open()) {
            insertScalar(c, "INSERT dbo.DanToc(MaDanToc, TenDanToc) VALUES (N'01', N'Kinh'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, "INSERT dbo.DanToc(MaDanToc, TenDanToc) VALUES (N'02', N'Tày'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, "INSERT dbo.DanToc(MaDanToc, TenDanToc) VALUES (N'03', N'Thái'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
        }

        var bindings = List.of(SisResourceMapper.binding("ethnicities"));
        try (var store = new DiskExportStore(spoolRoot.resolve("replay"), Clock.systemUTC(), 4, 16L * 1048576, Duration.ofMinutes(15), 1024)) {
            MockMvc mvc = buildMvc(bindings, store);

            JsonNode p1 = JSON.readTree(mvc.perform(get("/api/dao-tao/dan-toc?limit=1").header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            String exportId = p1.path("export_id").asText();
            JsonNode p2 = JSON.readTree(mvc.perform(get("/api/dao-tao/dan-toc?cursor=" + p1.path("next_cursor").asText()).header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            String lastCursor = p2.path("next_cursor").asText();

            String lastBody1 = mvc.perform(get("/api/dao-tao/dan-toc?cursor=" + lastCursor).header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andReturn().getResponse().getContentAsString();
            String lastBody2 = mvc.perform(get("/api/dao-tao/dan-toc?cursor=" + lastCursor).header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(lastBody2).isEqualTo(lastBody1);
            assertThat(JSON.readTree(lastBody1).path("next_cursor").isNull()).isTrue();
            assertThat(store.active()).isEqualTo(1);

            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.export_id").value(exportId))
                    .andExpect(jsonPath("$.status").value("completed"))
                    .andExpect(jsonPath("$.released").value(true));
            assertThat(store.active()).isZero();

            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.export_id").value(exportId))
                    .andExpect(jsonPath("$.status").value("already_completed"))
                    .andExpect(jsonPath("$.released").value(false));

            mvc.perform(get("/api/dao-tao/dan-toc?cursor=" + lastCursor).header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isConflict())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("EXPORT_EXPIRED"));
        }
    }

    @Test
    void completionEndpointEnforcesAuthValidationAntiOracleAndRejectsCrossResourceCompletion() throws Exception {
        resetFixtures();
        try (var c = open()) {
            insertScalar(c, "INSERT dbo.DanToc(MaDanToc, TenDanToc) VALUES (N'01', N'Kinh'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, "INSERT dbo.DanToc(MaDanToc, TenDanToc) VALUES (N'02', N'Tày'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
        }

        var bindings = List.of(
                SisResourceMapper.binding("units"),
                SisResourceMapper.binding("ethnicities"),
                SisResourceMapper.binding("nationalities"));
        try (var store = new DiskExportStore(spoolRoot.resolve("security"), Clock.systemUTC(), 4, 16L * 1048576, Duration.ofMinutes(15), 1024)) {
            var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
            var service = new CtExportService(bindings, reader, store, EPOCH);
            MockMvc mvc = buildMvc(bindings, service);

            JsonNode p1 = JSON.readTree(mvc.perform(get("/api/dao-tao/dan-toc?limit=1").header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            String exportId = p1.path("export_id").asText();

            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete").param("source_epoch", EPOCH.toString()))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                    .andExpect(jsonPath("$.code").value("INVALID_SERVICE_KEY"));
            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", "wrong-key"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("INVALID_SERVICE_KEY"));
            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY)
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("INVALID_SERVICE_KEY"));

            MockMvc controllerOnly = MockMvcBuilders.standaloneSetup(new CtExportController(service))
                    .setControllerAdvice(new CtProblemHandler())
                    .build();
            controllerOnly.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString()))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("INVALID_SERVICE_KEY"));

            mvc.perform(post("/api/dao-tao/quoc-tich/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", OTHER_KEY))
                    .andExpect(status().isForbidden())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("SERVICE_FORBIDDEN"));

            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY)
                            .content("{}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                    .andExpect(jsonPath("$.errors[0].field").value("body"));
            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .header("X-Service-Key", CTSV_KEY)
                            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                            .content("source_epoch=" + EPOCH))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                    .andExpect(jsonPath("$.errors[0].field").value("body"));
            mvc.perform(post("/api/dao-tao/dan-toc/exports/not-a-uuid/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                    .andExpect(jsonPath("$.errors[0].field").value("export_id"));
            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                    .andExpect(jsonPath("$.errors[0].field").value("source_epoch"));
            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", "not-uuid")
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                    .andExpect(jsonPath("$.errors[0].field").value("source_epoch"));
            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .param("source_epoch", OTHER_EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                    .andExpect(jsonPath("$.errors[0].field").value("source_epoch"));
            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .param("extra", "1")
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                    .andExpect(jsonPath("$.errors[0].field").value("extra"));
            mvc.perform(post(URI.create("/api/dao-tao/dan-toc/exports/" + exportId + ";v=1/complete?source_epoch=" + EPOCH))
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"));
            mvc.perform(post(URI.create("/api/dao-tao/dan-toc/exports/" + exportId + "/complete/extra?source_epoch=" + EPOCH))
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"));

            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + UUID.randomUUID() + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isNotFound())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("EXPORT_NOT_FOUND"));
            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", OTHER_KEY))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("EXPORT_NOT_FOUND"));
            mvc.perform(post("/api/dao-tao/quoc-tich/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("EXPORT_NOT_FOUND"));

            var epochErr = mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", OTHER_EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isConflict())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.code").value("SOURCE_EPOCH_CHANGED"))
                    .andReturn().getResponse().getContentAsString();
            assertThat(epochErr).doesNotContain(CTSV_KEY, OTHER_KEY, "SQLServerException", "jdbc:sqlserver");

            var wrongResource = "/api/dao-tao/don-vi/exports/" + exportId + "/complete";
            mvc.perform(post(wrongResource)).andExpect(status().isUnauthorized());
            mvc.perform(post(wrongResource).header("X-Service-Key", OTHER_KEY)).andExpect(status().isForbidden());
            mvc.perform(post("/api/dao-tao/don-vi/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isNotFound())
                    .andExpect(header().string("Cache-Control", "no-store"));

            assertThat(store.active()).isEqualTo(1);
            mvc.perform(post("/api/dao-tao/dan-toc/exports/" + exportId + "/complete")
                            .param("source_epoch", EPOCH.toString())
                            .header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.released").value(true));
            assertThat(store.active()).isZero();
        }
    }

    @Test
    void academicResultsSqlRoundTripNormalizesHocVuCreditRatioToValidScale10() throws Exception {
        resetFixtures();
        try (var c = open()) {
            long planId = insertScalar(c, "INSERT dbo.KeHoach(MaKH, TenKH) VALUES (N'2521', N'HK1 2026-2027'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long sv1 = insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen) VALUES (N'106200234', N'SV A'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long sv2 = insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen) VALUES (N'106200250', N'SV B'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long sv3 = insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen) VALUES (N'106200253', N'SV C'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");

            insertHocVu(c, sv1, planId, CreditRatioNormalizer.normalize(new BigDecimal("0.9473684210526315")));
            insertHocVu(c, sv2, planId, CreditRatioNormalizer.normalize(new BigDecimal("0.5789473684210527")));
            insertHocVu(c, sv3, planId, null);
        }

        var bindings = List.of(SisResourceMapper.binding("academic-results"));
        try (var store = new DiskExportStore(spoolRoot.resolve("hocvu"), Clock.systemUTC(), 4, 16L * 1048576, Duration.ofMinutes(15), 1024)) {
            MockMvc mvc = buildMvc(bindings, store);
            String body = mvc.perform(get("/api/dao-tao/hoc-vu").header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andReturn().getResponse().getContentAsString();
            JsonNode page = JSON.readTree(body);
            new CtSchema("academic-results").validate(page);
            assertThat(page.path("items")).hasSize(3);
            assertThat(page.path("items").get(0).path("data").path("credit_ratio").asText()).isEqualTo("0.9473684211");
            assertThat(page.path("items").get(1).path("data").path("credit_ratio").asText()).isEqualTo("0.5789473684");
            assertThat(page.path("items").get(2).path("data").path("credit_ratio").isNull()).isTrue();
            assertThat(store.active()).isZero();
        }
    }

    @Test
    void deliveredHocVuCsvAllRowsNormalizeToValidCt26SchemaDecimals() throws Exception {
        String override = System.getProperty("daotao.hocvu.csv");
        Path csv = (override != null && !override.isBlank())
                ? Path.of(override)
                : Path.of("..", "docs", "database", "DUT_ThamKhao", "DaoTao", "HocVu.csv").normalize();
        assertThat(Files.exists(csv))
                .as("Delivered reference CSV must exist at %s (or set -Ddaotao.hocvu.csv=...)", csv.toAbsolutePath())
                .isTrue();

        long totalRows = 0;
        long nonEmpty = 0;
        long roundedOverScale10 = 0;
        try (BufferedReader reader = Files.newBufferedReader(csv, StandardCharsets.UTF_8)) {
            List<String> header = readCsvRecord(reader);
            assertThat(header).isNotNull();
            int tcTyleIdx = header.indexOf("TCTyle");
            assertThat(tcTyleIdx).isEqualTo(header.size() - 1);

            List<String> fields;
            while ((fields = readCsvRecord(reader)) != null) {
                totalRows++;
                assertThat(fields).hasSize(header.size());
                String raw = fields.get(tcTyleIdx).trim();
                if (raw.isEmpty()) {
                    continue;
                }
                nonEmpty++;
                BigDecimal parsed = new BigDecimal(raw);
                if (parsed.scale() > CreditRatioNormalizer.MAX_SCALE) {
                    roundedOverScale10++;
                }
                BigDecimal normalized = CreditRatioNormalizer.normalize(parsed);
                assertThat(normalized.scale()).isBetween(0, CreditRatioNormalizer.MAX_SCALE);
                assertThat(normalized.precision() - normalized.scale())
                        .isLessThanOrEqualTo(CreditRatioNormalizer.MAX_INTEGER_DIGITS);
                assertThat(SCHEMA_DECIMAL.matcher(normalized.toPlainString()).matches()).isTrue();
            }
        }
        assertThat(totalRows).isEqualTo(96_749L);
        assertThat(nonEmpty).isEqualTo(94_619L);
        assertThat(roundedOverScale10).isGreaterThanOrEqualTo(50_517L);
    }

    private MockMvc buildMvc(List<CtBinding> bindings, DiskExportStore store) throws Exception {
        var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
        var service = new CtExportService(bindings, reader, store, EPOCH);
        return buildMvc(bindings, service);
    }

    private MockMvc buildMvc(List<CtBinding> bindings, CtExportService service) {
        var props = new CtProviderProperties(
                EPOCH,
                spoolRoot.resolve("unused"),
                Map.of("ctsv", CTSV_KEY, "other", OTHER_KEY),
                Map.of(
                        "ctsv", Set.of("units", "ethnicities", "nationalities", "students", "academic-results"),
                        "other", Set.of("ethnicities")),
                CtProviderProperties.Spool.defaults());
        var registration = new CtProviderConfiguration().ctServiceKeyFilter(bindings, props, JSON);
        return MockMvcBuilders.standaloneSetup(new CtExportController(service))
                .setControllerAdvice(new CtProblemHandler())
                .addFilters(registration.getFilter())
                .build();
    }

    private static void execute(String sql) throws SQLException {
        try (var c = open(); var statement = c.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static String unitsCompletion(JsonNode page) {
        return "/exports/" + page.path("export_id").asText() + "/complete?source_epoch=" + EPOCH;
    }

    private JsonNode unitsRequest(HttpClient client, String suffix, String key, int expected) throws Exception {
        var url = URI.create("http://127.0.0.1:" + port + "/api/dao-tao/don-vi" + suffix);
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(60));
        if (key != null) {
            request.header("X-Service-Key", key);
        }
        boolean post = suffix.startsWith("/exports/");
        if (post) {
            request.POST(HttpRequest.BodyPublishers.noBody());
        }
        var result = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).as("units %s", post ? "completion" : "export").isEqualTo(expected);
        assertThat(result.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(result.body()).doesNotContain(CTSV_KEY, OTHER_KEY);
        var json = JSON.readTree(result.body());
        if (expected == 200 && !post) {
            new CtSchema("units").validate(json);
        }
        return json;
    }

    private static List<String> readCsvRecord(BufferedReader reader) throws Exception {
        var fields = new ArrayList<String>();
        var current = new StringBuilder();
        boolean inQuotes = false;
        boolean started = false;
        int ch;
        while ((ch = reader.read()) != -1) {
            if (!started && (ch == '\r' || ch == '\n')) {
                continue;
            }
            started = true;
            if (inQuotes) {
                if (ch == '"') {
                    reader.mark(1);
                    int next = reader.read();
                    if (next == '"') {
                        current.append('"');
                    } else {
                        inQuotes = false;
                        if (next != -1) {
                            reader.reset();
                        }
                    }
                } else {
                    current.append((char) ch);
                }
            } else if (ch == '"') {
                inQuotes = true;
            } else if (ch == ',') {
                fields.add(current.toString());
                current.setLength(0);
            } else if (ch == '\r' || ch == '\n') {
                if (ch == '\r') {
                    reader.mark(1);
                    if (reader.read() != '\n') {
                        reader.reset();
                    }
                }
                fields.add(current.toString());
                return fields;
            } else {
                current.append((char) ch);
            }
        }
        if (!started) {
            return null;
        }
        fields.add(current.toString());
        return fields;
    }

    private static void insertHocVu(Connection c, long studentId, long planId, BigDecimal creditRatio) throws Exception {
        try (var ps = c.prepareStatement(
                "INSERT dbo.HocVu(HoSoSVID, KeHoachID, TCKhung, TCTiendo, TCTyle) VALUES (?, ?, 19, 18, ?)")) {
            ps.setLong(1, studentId);
            ps.setLong(2, planId);
            if (creditRatio == null) {
                ps.setNull(3, Types.DECIMAL);
            } else {
                ps.setBigDecimal(3, creditRatio);
            }
            ps.executeUpdate();
        }
    }

    private static long insertScalar(Connection c, String sql) throws Exception {
        try (var ps = c.prepareStatement(sql); var rows = ps.executeQuery()) {
            assertThat(rows.next()).isTrue();
            return rows.getLong(1);
        }
    }
}
