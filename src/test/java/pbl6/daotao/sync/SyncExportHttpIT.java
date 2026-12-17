package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
import static pbl6.daotao.sync.SyncSourceTestDatabase.insertScalar;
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

                    String p2Body = mvc.perform(get(urls[i] + "?cursor=" + cursor).header("X-Service-Key", CTSV_KEY))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andReturn().getResponse().getContentAsString();
                    if (round == 0 && i == 0) {
                        // Last cursor replays identically until explicit /complete.
                        String replayBody = mvc.perform(get(urls[i] + "?cursor=" + cursor).header("X-Service-Key", CTSV_KEY))
                                .andExpect(status().isOk())
                                .andReturn().getResponse().getContentAsString();
                        assertThat(replayBody).isEqualTo(p2Body);
                    }
                    JsonNode p2 = JSON.readTree(p2Body);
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
                    if (round == 0 && i == 0) {
                        // Second /complete is idempotent and cursor thereafter returns 409 EXPORT_EXPIRED.
                        mvc.perform(post(urls[i] + "/exports/" + exportId + "/complete")
                                        .param("source_epoch", EPOCH.toString())
                                        .header("X-Service-Key", CTSV_KEY))
                                .andExpect(status().isOk())
                                .andExpect(header().string("Cache-Control", "no-store"))
                                .andExpect(jsonPath("$.export_id").value(exportId))
                                .andExpect(jsonPath("$.status").value("already_completed"))
                                .andExpect(jsonPath("$.released").value(false));
                        mvc.perform(get(urls[i] + "?cursor=" + cursor).header("X-Service-Key", CTSV_KEY))
                                .andExpect(status().isConflict())
                                .andExpect(header().string("Cache-Control", "no-store"))
                                .andExpect(jsonPath("$.code").value("EXPORT_EXPIRED"));
                    }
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
    void httpControllerAndServiceKeyFilterEnforceAuthAndUrlPatternsAcrossSlices() throws Exception {
        resetFixtures();
        long nationalId;
        long unitId;
        long staffId;
        try (var c = open()) {
            unitId = insertScalar(c, "INSERT dbo.DonVi(MaDV, TenDV) VALUES (N'102', N'Khoa CNTT'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            nationalId = insertScalar(c, "INSERT dbo.NganhQG(MaNganhQG) VALUES ('QG-HTTP'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, "INSERT dbo.Nganh(MaNganh,NganhQGID,KhoaQLID) VALUES ('CT-HTTP',?,?); SELECT CAST(SCOPE_IDENTITY() AS bigint)", nationalId, unitId);
            long planId = insertScalar(c, "INSERT dbo.KeHoach(MaKH, TenKH) VALUES (N'2520', N'HK2'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long classId = insertScalar(c, "INSERT dbo.Lop(MaLop, TenLop, KhoaQLID) VALUES (N'22T1', N'22T1', ?); SELECT CAST(SCOPE_IDENTITY() AS bigint)", unitId);
            staffId = insertScalar(c, "INSERT dbo.HoSoCanBo(MaHS, DonViID, HoTen, MaChucVu) VALUES (N'CB-HTTP-1', ?, N'GV HTTP', N'CV1209'); SELECT CAST(SCOPE_IDENTITY() AS bigint)", unitId);
            long courseId = insertScalar(c, "INSERT dbo.HocPhan(MaHP, TenHP) VALUES (N'1020101', N'Cấu trúc dữ liệu'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, """
                    INSERT dbo.LopHocPhan(MaLopHP, TenLopHP, KeHoachID, HoSoCanBoID, HocPhanID, NgayCapNhat)
                    VALUES ('10201012520.01', N'Cấu trúc dữ liệu (Nhóm 01)', ?, ?, ?, CAST('2026-12-17T07:00:00+07:00' AS datetimeoffset(7)));
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, planId, staffId, courseId);
            insertScalar(c, """
                    INSERT dbo.CVHT_GV(LopID, KeHoachID, HoSoCanBoID, NgayGan, NguoiGan, HoSoGVCNID)
                    VALUES (?, ?, ?, CAST('2026-11-12T07:00:00+07:00' AS datetimeoffset(7)), N'pdt.http', ?);
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, classId, planId, staffId, staffId);
            long sv = insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen) VALUES (N'102220099', N'SV HTTP'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            insertScalar(c, "INSERT dbo.PhanCongLop(LopID,KeHoachID,HoSoSVID,MaChucVu) VALUES(?,?,?,N'LT'); SELECT CAST(SCOPE_IDENTITY() AS bigint)", classId, planId, sv);
        }

        var bindings = List.of(
                SisResourceMapper.binding("programs"),
                SisResourceMapper.binding("units"),
                SisResourceMapper.binding("staff"),
                SisResourceMapper.binding("class-advisors"),
                SisResourceMapper.binding("class-officers"),
                SisResourceMapper.binding("students"),
                SisResourceMapper.binding("course-sections"));
        var props = new CtProviderProperties(
                EPOCH,
                spoolRoot.resolve("http"),
                Map.of("ctsv", CTSV_KEY, "other", OTHER_KEY),
                Map.of("ctsv", Set.of("units", "staff", "class-advisors", "class-officers", "students", "programs", "course-sections"),
                        "other", Set.of("students")),
                CtProviderProperties.Spool.defaults());

        try (var store = new DiskExportStore(spoolRoot.resolve("http"), Clock.systemUTC(), 8, 64L * 1048576, Duration.ofMinutes(15))) {
            var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
            var service = new CtExportService(bindings, reader, store, EPOCH);
            assertThat(service.binding("/api/dao-tao/don-vi")).isNotNull();

            var registration = new CtProviderConfiguration().createServiceKeyFilter(bindings, props, JSON);
            assertThat(registration.getUrlPatterns())
                    .contains("/api/dao-tao/can-bo", "/api/dao-tao/co-van-lop", "/api/dao-tao/sinh-vien")
                    .contains("/api/dao-tao/don-vi", "/api/dao-tao/don-vi/exports/*");

            var mvc = MockMvcBuilders.standaloneSetup(new CtExportController(service))
                    .setControllerAdvice(new CtProblemHandler())
                    .addFilters(registration.getFilter())
                    .build();

            var routes = MockMvcBuilders.standaloneSetup(new CtExportController(service)).build();
            routes.perform(get("/api/dao-tao/nganh-noi-bo")).andExpect(status().isNotFound());
            routes.perform(post("/api/dao-tao/nganh-noi-bo/exports/{id}/complete", UUID.randomUUID()))
                    .andExpect(status().isNotFound());
            var progRes = mvc.perform(get("/api/dao-tao/chuong-trinh-dao-tao").header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].data.national_major_source_id").value(Long.toString(nationalId)))
                    .andExpect(jsonPath("$.items[0].data.management_unit_source_id").value(Long.toString(unitId)))
                    .andExpect(jsonPath("$.items[0].data.internal_major_source_id").doesNotHaveJsonPath())
                    .andReturn();
            new CtSchema("programs").validate(JSON.readTree(progRes.getResponse().getContentAsString()));

            var sectionRes = mvc.perform(get("/api/dao-tao/lop-hoc-phan").header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.items[0].data.course_class_code").value("10201012520.01"))
                    .andExpect(jsonPath("$.items[0].data.staff_source_id").value(Long.toString(staffId)))
                    .andExpect(jsonPath("$.items[0].data.updated_at").value("2026-12-17T00:00:00Z"))
                    .andReturn();
            new CtSchema("course-sections").validate(JSON.readTree(sectionRes.getResponse().getContentAsString()));

            mvc.perform(get("/api/dao-tao/can-bo"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("INVALID_SERVICE_KEY"));
            mvc.perform(get("/api/dao-tao/co-van-lop").header("X-Service-Key", "wrong-key"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("INVALID_SERVICE_KEY"));
            mvc.perform(get("/api/dao-tao/can-bo").header("X-Service-Key", OTHER_KEY))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("SERVICE_FORBIDDEN"));
            mvc.perform(get("/api/dao-tao/co-van-lop").header("X-Service-Key", OTHER_KEY))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("SERVICE_FORBIDDEN"));

            var staffRes = mvc.perform(get("/api/dao-tao/can-bo").header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.mode").value("full"))
                    .andExpect(jsonPath("$.items[0].data.staff_code").value("CB-HTTP-1"))
                    .andReturn();
            new CtSchema("staff").validate(JSON.readTree(staffRes.getResponse().getContentAsString()));

            var advisorRes = mvc.perform(get("/api/dao-tao/co-van-lop").header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.mode").value("full"))
                    .andExpect(jsonPath("$.items[0].data.assigned_at").value("2026-11-12T00:00:00Z"))
                    .andReturn();
            new CtSchema("class-advisors").validate(JSON.readTree(advisorRes.getResponse().getContentAsString()));

            mvc.perform(get("/api/dao-tao/phan-cong-lop").header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].data.position_code").value("LT"));
            var studentRes = mvc.perform(get("/api/dao-tao/sinh-vien").header("X-Service-Key", CTSV_KEY))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].data.position_code").doesNotExist())
                    .andReturn();
            new CtSchema("students").validate(JSON.readTree(studentRes.getResponse().getContentAsString()));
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

    private MockMvc buildMvc(List<CtCatalog.Binding> bindings, DiskExportStore store) throws Exception {
        var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
        var service = new CtExportService(bindings, reader, store, EPOCH);
        return buildMvc(bindings, service);
    }

    private MockMvc buildMvc(List<CtCatalog.Binding> bindings, CtExportService service) {
        var props = new CtProviderProperties(
                EPOCH,
                spoolRoot.resolve("unused"),
                Map.of("ctsv", CTSV_KEY, "other", OTHER_KEY),
                Map.of(
                        "ctsv", Set.of("units", "ethnicities", "nationalities", "students", "academic-results"),
                        "other", Set.of("ethnicities")),
                CtProviderProperties.Spool.defaults());
        var registration = new CtProviderConfiguration().createServiceKeyFilter(bindings, props, JSON);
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
}
