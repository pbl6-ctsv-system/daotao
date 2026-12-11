package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static pbl6.daotao.sync.SyncSourceTestDatabase.assertRootSqlError;
import static pbl6.daotao.sync.SyncSourceTestDatabase.dataSource;
import static pbl6.daotao.sync.SyncSourceTestDatabase.migrateTo;
import static pbl6.daotao.sync.SyncSourceTestDatabase.open;
import static pbl6.daotao.sync.SyncSourceTestDatabase.prepareCleanLatestSchema;
import static pbl6.daotao.sync.SyncSourceTestDatabase.resetAndMigrate;
import static pbl6.daotao.sync.SyncSourceTestDatabase.scalarLong;

/**
 * Self-contained SYNC-02 SQL Server and HTTP integration tests on dedicated {@code sis_sync_test}
 * ({@code -Dsync.test.enabled=true}). Every test is independent and reproducible in any execution order.
 */
class SyncSourceSchemaAndBindingIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID EPOCH = UUID.fromString("22222222-aaaa-4444-bbbb-222222222222");

    @TempDir
    Path spoolRoot;

    @Test
    void freshMigrationV1ToV7PreservesInventoryIndexesConstraintsAnd26TrackedTables() throws Exception {
        var flyway = resetAndMigrate(null);
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("7");
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        flyway.validate();

        try (var c = open()) {
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM dbo.flyway_schema_history WHERE success = 1"))
                    .isEqualTo(7);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM sys.tables WHERE is_ms_shipped = 0 AND name <> 'flyway_schema_history'"))
                    .isEqualTo(26);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM sys.foreign_keys"))
                    .isEqualTo(46);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM sys.change_tracking_tables"))
                    .isEqualTo(26);

            assertThat(scalarLong(c, """
                    SELECT COUNT(*) FROM sys.indexes
                    WHERE name IN (
                        N'ix_KhungCT_HocPhanDuocThayTheID',
                        N'ix_DiemKyHoc_HocPhanTuongDuongID',
                        N'ix_DiemMien_HocPhanTuongDuongID')
                    """)).isEqualTo(3);

            assertThat(scalarLong(c, """
                    SELECT COUNT(*) FROM sys.key_constraints
                    WHERE type = 'UQ'
                      AND parent_object_id = OBJECT_ID(N'dbo.HoSoCanBo')
                      AND name = N'uq_HoSoCanBo_MaHS'
                    """)).isEqualTo(1);
        }
    }

    @Test
    void upgradeFromV5FailsFastWithoutFabricatingCodesWhenStaffCodeIsNullBlankOrDuplicate() throws Exception {
        // Case A: NULL MaHS -> 51301
        resetAndMigrate("5");
        try (var c = open(); var st = c.createStatement()) {
            st.execute("INSERT dbo.HoSoCanBo(MaHS, HoTen) VALUES (NULL, N'Cán bộ thiếu mã')");
        }
        assertRootSqlError(() -> migrateTo(null), 51301);
        try (var c = open()) {
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM dbo.HoSoCanBo WHERE MaHS IS NULL")).isEqualTo(1);
        }

        // Case B: Blank whitespace MaHS -> 51301
        resetAndMigrate("5");
        try (var c = open(); var st = c.createStatement()) {
            st.execute("INSERT dbo.HoSoCanBo(MaHS, HoTen) VALUES (N'   ', N'Cán bộ mã trắng')");
        }
        assertRootSqlError(() -> migrateTo(null), 51301);

        // Case C: Duplicate MaHS -> 51302
        resetAndMigrate("5");
        try (var c = open(); var st = c.createStatement()) {
            st.execute("""
                    INSERT dbo.HoSoCanBo(MaHS, HoTen)
                    VALUES (N'CB-DUP-01', N'Cán bộ A'), (N'CB-DUP-01', N'Cán bộ B')
                    """);
        }
        assertRootSqlError(() -> migrateTo(null), 51302);

        // Case D: Clean existing rows upgrade cleanly from V5 -> V7
        resetAndMigrate("5");
        try (var c = open(); var st = c.createStatement()) {
            st.execute("INSERT dbo.HoSoCanBo(MaHS, HoTen) VALUES (N'CB-OK-01', N'Cán bộ hợp lệ')");
        }
        var upgraded = migrateTo(null);
        assertThat(upgraded.info().current().getVersion().getVersion()).isEqualTo("7");
        try (var c = open()) {
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM dbo.HoSoCanBo WHERE MaHS = N'CB-OK-01'")).isEqualTo(1);
        }
    }

    @Test
    void all25Ct26ResourcesMatchRuntimeSqlColumnsTypesNullabilityAndChangeTracking() throws Exception {
        prepareCleanLatestSchema();
        var specs = new ArrayList<JsonNode>();
        for (var node : JSON.readTree(
                SyncSourceSchemaAndBindingIT.class.getResourceAsStream("/contracts/foundation-resources.json"))) {
            specs.add(node);
        }
        assertThat(specs).hasSize(25);

        try (var c = open()) {
            var catalog = new CtCatalog();
            for (var spec : specs) {
                var resource = catalog.resource(spec.path("resource").asText());
                CtBootstrap.verifyKey(c, resource);
                assertTableTracked(c, resource.table());
                for (var field : spec.path("fields")) {
                    assertColumnMatches(c, resource.table(), field);
                }
            }
        }
    }

    @Test
    void staffFullIncrementalUpdateDeleteAndConstraintChecksWorkEndToEnd() throws Exception {
        prepareCleanLatestSchema();
        long unitId;
        long activeStaffId;
        long retiredStaffId;
        try (var c = open()) {
            unitId = insertScalar(c, "INSERT dbo.DonVi(MaDV, TenDV) VALUES (N'102', N'Khoa CNTT'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            activeStaffId = insertScalar(c, """
                    INSERT dbo.HoSoCanBo(MaHS, DonViID, HoTen, MaChucVu, Email, HuuTri, HetHL, ThuocDV, MaBP)
                    VALUES (N'CB10201', ?, N'Nguyễn Văn Trưởng', N'CV1209', N'truong@dut.udn.vn', N'0', N'0', N'102', N'102');
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, unitId);
            retiredStaffId = insertScalar(c, """
                    INSERT dbo.HoSoCanBo(MaHS, DonViID, HoTen, MaChucVu, Email, HuuTri, HetHL, ThuocDV, MaBP)
                    VALUES (N'CB99001', ?, N'Trần Văn Nghỉ', NULL, NULL, N'1', N'1', N'990', N'990');
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, unitId);

            // Runtime constraints: duplicate MaHS -> 2627, blank MaHS -> 547
            assertRootSqlError(() -> insertScalar(c,
                    "INSERT dbo.HoSoCanBo(MaHS, HoTen) VALUES (N'CB10201', N'Trùng mã'); SELECT CAST(SCOPE_IDENTITY() AS bigint)"), 2627);
            assertRootSqlError(() -> insertScalar(c,
                    "INSERT dbo.HoSoCanBo(MaHS, HoTen) VALUES (N'   ', N'Mã rỗng'); SELECT CAST(SCOPE_IDENTITY() AS bigint)"), 547);
        }

        var binding = SisResourceMapper.binding("staff");
        var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
        try (var store = new DiskExportStore(spoolRoot.resolve("staff"), Clock.systemUTC())) {
            var fullReq = new CtRequest(null, null, 500, null);
            var fullPage = store.create(binding.resource(), "ctsv", fullReq, (m, sink) -> reader.read(binding, fullReq, m, sink));
            new CtSchema("staff").validate(fullPage);
            assertThat(fullPage.path("items")).hasSize(2);

            var first = fullPage.path("items").get(0);
            assertThat(first.path("source_id").asText()).isEqualTo(Long.toString(activeStaffId));
            assertThat(first.path("data").path("staff_code").asText()).isEqualTo("CB10201");
            assertThat(first.path("data").path("unit_source_id").asText()).isEqualTo(Long.toString(unitId));
            assertThat(first.path("data").path("position_code").asText()).isEqualTo("CV1209");
            assertThat(first.path("data").path("department_code").asText()).isEqualTo("102");
            assertThat(first.path("data").path("retirement_status").asText()).isEqualTo("0");

            long upperVersion = CtSchema.number(fullPage.path("to_version"));
            try (var c = open(); var st = c.createStatement()) {
                st.execute("UPDATE dbo.HoSoCanBo SET MaChucVu = N'CV1210' WHERE ID = " + activeStaffId);
                st.execute("DELETE FROM dbo.HoSoCanBo WHERE ID = " + retiredStaffId);
            }

            var deltaReq = new CtRequest(upperVersion, EPOCH, 500, null);
            var deltaPage = store.create(binding.resource(), "ctsv", deltaReq, (m, sink) -> reader.read(binding, deltaReq, m, sink));
            new CtSchema("staff").validate(deltaPage);
            assertThat(deltaPage.path("items")).hasSize(2);
            assertThat(deltaPage.path("items").get(0).path("operation").asText()).isEqualTo("upsert");
            assertThat(deltaPage.path("items").get(0).path("data").path("position_code").asText()).isEqualTo("CV1210");
            assertThat(deltaPage.path("items").get(1).path("source_id").asText()).isEqualTo(Long.toString(retiredStaffId));
            assertThat(deltaPage.path("items").get(1).path("operation").asText()).isEqualTo("delete");
            assertThat(deltaPage.path("items").get(1).path("data").isNull()).isTrue();
        }
    }

    @Test
    void classAdvisorsFullIncrementalDeletePreservesAdvisorVsHomeroomNullHomeroomAndRfc3339Utc() throws Exception {
        prepareCleanLatestSchema();
        long planId;
        long classId;
        long advisorStaffId;
        long homeroomStaffId;
        long assignmentId;
        long nullHomeroomAssignmentId;
        try (var c = open()) {
            long unitId = insertScalar(c, "INSERT dbo.DonVi(MaDV, TenDV) VALUES (N'103', N'Khoa Điện'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            planId = insertScalar(c, "INSERT dbo.KeHoach(MaKH, TenKH) VALUES (N'2520', N'HK2 2025-2026'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long cohortId = insertScalar(c, "INSERT dbo.KhoaHoc(MaKH, NamTuyenSinh) VALUES (N'22', 2022); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long qgId = insertScalar(c, "INSERT dbo.NganhQG(MaNganhQG, TenNganhQG) VALUES (N'7480201', N'CNTT'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long tqId = insertScalar(c, "INSERT dbo.NganhTQ(MaNganhTQ, TenNganhTQ, NganhQGID) VALUES (N'102', N'CNTT', ?); SELECT CAST(SCOPE_IDENTITY() AS bigint)", qgId);
            long programId = insertScalar(c, "INSERT dbo.Nganh(MaNganh, TenNganh, NganhTQID, NganhQGID) VALUES (N'102-CLC', N'CNTT CLC', ?, ?); SELECT CAST(SCOPE_IDENTITY() AS bigint)", tqId, qgId);
            classId = insertScalar(c, "INSERT dbo.Lop(MaLop, TenLop, NganhID, KhoaQLID, KhoaHocID) VALUES (N'22T_DT1', N'22T_DT1', ?, ?, ?); SELECT CAST(SCOPE_IDENTITY() AS bigint)", programId, unitId, cohortId);

            advisorStaffId = insertScalar(c, "INSERT dbo.HoSoCanBo(MaHS, DonViID, HoTen) VALUES (N'GV-ADV-01', ?, N'Cố vấn A'); SELECT CAST(SCOPE_IDENTITY() AS bigint)", unitId);
            homeroomStaffId = insertScalar(c, "INSERT dbo.HoSoCanBo(MaHS, DonViID, HoTen) VALUES (N'GV-CN-01', ?, N'Chủ nhiệm B'); SELECT CAST(SCOPE_IDENTITY() AS bigint)", unitId);

            assignmentId = insertScalar(c, """
                    INSERT dbo.CVHT_GV(LopID, KeHoachID, HoSoCanBoID, NgayGan, NguoiGan, HoSoGVCNID)
                    VALUES (?, ?, ?, CAST('2026-11-12T07:00:00+07:00' AS datetimeoffset(7)), N'pdt.admin', ?);
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, classId, planId, advisorStaffId, homeroomStaffId);
            // Common real-data edge case: advisor present (HoSoCanBoID), homeroom missing (HoSoGVCNID IS NULL)
            nullHomeroomAssignmentId = insertScalar(c, """
                    INSERT dbo.CVHT_GV(LopID, KeHoachID, HoSoCanBoID, NgayGan, NguoiGan, HoSoGVCNID)
                    VALUES (?, ?, ?, NULL, N'pdt.temp', NULL);
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, classId, planId, advisorStaffId);
        }

        var binding = SisResourceMapper.binding("class-advisors");
        var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
        try (var store = new DiskExportStore(spoolRoot.resolve("advisors"), Clock.systemUTC())) {
            var fullReq = new CtRequest(null, null, 500, null);
            var fullPage = store.create(binding.resource(), "ctsv", fullReq, (m, sink) -> reader.read(binding, fullReq, m, sink));
            new CtSchema("class-advisors").validate(fullPage);
            assertThat(fullPage.path("items")).hasSize(2);

            var data0 = fullPage.path("items").get(0).path("data");
            assertThat(fullPage.path("items").get(0).path("source_id").asText()).isEqualTo(Long.toString(assignmentId));
            assertThat(data0.path("class_source_id").asText()).isEqualTo(Long.toString(classId));
            assertThat(data0.path("plan_source_id").asText()).isEqualTo(Long.toString(planId));
            assertThat(data0.path("staff_source_id").asText()).isEqualTo(Long.toString(advisorStaffId));
            assertThat(data0.path("homeroom_staff_source_id").asText()).isEqualTo(Long.toString(homeroomStaffId));
            assertThat(data0.path("assigned_at").asText()).isEqualTo("2026-11-12T00:00:00Z");
            assertThat(data0.path("assigned_by_source").asText()).isEqualTo("pdt.admin");

            var data1 = fullPage.path("items").get(1).path("data");
            assertThat(data1.path("staff_source_id").asText()).isEqualTo(Long.toString(advisorStaffId));
            assertThat(data1.path("homeroom_staff_source_id").isNull()).isTrue();
            assertThat(data1.path("assigned_at").isNull()).isTrue();

            long upperVersion = CtSchema.number(fullPage.path("to_version"));
            try (var c = open(); var st = c.createStatement()) {
                st.execute("UPDATE dbo.CVHT_GV SET HoSoGVCNID = " + advisorStaffId + " WHERE ID = " + assignmentId);
                st.execute("DELETE FROM dbo.CVHT_GV WHERE ID = " + nullHomeroomAssignmentId);
            }

            var deltaReq = new CtRequest(upperVersion, EPOCH, 500, null);
            var deltaPage = store.create(binding.resource(), "ctsv", deltaReq, (m, sink) -> reader.read(binding, deltaReq, m, sink));
            new CtSchema("class-advisors").validate(deltaPage);
            assertThat(deltaPage.path("items")).hasSize(2);
            assertThat(deltaPage.path("items").get(0).path("operation").asText()).isEqualTo("upsert");
            assertThat(deltaPage.path("items").get(0).path("data").path("homeroom_staff_source_id").asText())
                    .isEqualTo(Long.toString(advisorStaffId));
            assertThat(deltaPage.path("items").get(1).path("source_id").asText()).isEqualTo(Long.toString(nullHomeroomAssignmentId));
            assertThat(deltaPage.path("items").get(1).path("operation").asText()).isEqualTo("delete");
            assertThat(deltaPage.path("items").get(1).path("data").isNull()).isTrue();
        }
    }

    @Test
    void studentsPositionCodeFullIncrementalUpsertDeleteAndG1NullableForeignKeysWorkCleanly() throws Exception {
        prepareCleanLatestSchema();
        long leaderId;
        long updatedStudentId;
        long deletedStudentId;
        try (var c = open()) {
            long planId = insertScalar(c, "INSERT dbo.KeHoach(MaKH, TenKH) VALUES (N'2521', N'HK1 2026-2027'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long courseId = insertScalar(c, "INSERT dbo.HocPhan(MaHP, TenHP) VALUES (N'IT101', N'Lập trình'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            leaderId = insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen, MaChucVu) VALUES (N'102220001', N'Lớp Trưởng', N'LT'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            updatedStudentId = insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen, MaChucVu) VALUES (N'102220002', N'Sinh Viên Cập Nhật', NULL); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            deletedStudentId = insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen, MaChucVu) VALUES (N'102220003', N'Sinh Viên Xóa', NULL); SELECT CAST(SCOPE_IDENTITY() AS bigint)");

            // G1: Insert NULL in all 3 relaxed FK columns
            insertScalar(c, "INSERT dbo.KhungCT(MaKhung, HocPhanID, HocPhanDuocThayTheID) VALUES (N'K22', ?, NULL); SELECT CAST(SCOPE_IDENTITY() AS bigint)", courseId);
            insertScalar(c, "INSERT dbo.DiemKyHoc(KeHoachID, HoSoSVID, HocPhanID, HocPhanTuongDuongID) VALUES (?, ?, ?, NULL); SELECT CAST(SCOPE_IDENTITY() AS bigint)", planId, leaderId, courseId);
            insertScalar(c, "INSERT dbo.DiemMien(KeHoachID, HocPhanID, HoSoSVID, HocPhanTuongDuongID) VALUES (?, ?, ?, NULL); SELECT CAST(SCOPE_IDENTITY() AS bigint)", planId, courseId, leaderId);
        }

        var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
        try (var store = new DiskExportStore(spoolRoot.resolve("students-g1"), Clock.systemUTC(), 8, 64L * 1048576, Duration.ofMinutes(15))) {
            var studentsBinding = SisResourceMapper.binding("students");
            var fullReq = new CtRequest(null, null, 500, null);
            var studentsPage = store.create(studentsBinding.resource(), "ctsv", fullReq, (m, sink) -> reader.read(studentsBinding, fullReq, m, sink));
            new CtSchema("students").validate(studentsPage);
            assertThat(studentsPage.path("items")).hasSize(3);
            assertThat(studentsPage.path("items").get(0).path("data").path("position_code").asText()).isEqualTo("LT");
            assertThat(studentsPage.path("items").get(1).path("data").path("position_code").isNull()).isTrue();
            assertThat(studentsPage.path("items").get(2).path("data").path("position_code").isNull()).isTrue();

            long upper = CtSchema.number(studentsPage.path("to_version"));
            try (var c = open(); var st = c.createStatement()) {
                st.execute("UPDATE dbo.HoSoSV SET MaChucVu = N'LP' WHERE ID = " + updatedStudentId);
                st.execute("DELETE FROM dbo.HoSoSV WHERE ID = " + deletedStudentId);
            }
            var deltaReq = new CtRequest(upper, EPOCH, 500, null);
            var deltaStudents = store.create(studentsBinding.resource(), "ctsv", deltaReq, (m, sink) -> reader.read(studentsBinding, deltaReq, m, sink));
            new CtSchema("students").validate(deltaStudents);
            assertThat(deltaStudents.path("items")).hasSize(2);
            assertThat(deltaStudents.path("items").get(0).path("source_id").asText()).isEqualTo(Long.toString(updatedStudentId));
            assertThat(deltaStudents.path("items").get(0).path("operation").asText()).isEqualTo("upsert");
            assertThat(deltaStudents.path("items").get(0).path("data").path("position_code").asText()).isEqualTo("LP");
            assertThat(deltaStudents.path("items").get(1).path("source_id").asText()).isEqualTo(Long.toString(deletedStudentId));
            assertThat(deltaStudents.path("items").get(1).path("operation").asText()).isEqualTo("delete");
            assertThat(deltaStudents.path("items").get(1).path("data").isNull()).isTrue();

            // G1 null FK export checks
            for (var check : List.of(
                    new String[]{"curriculum-items", "replaced_course_source_id"},
                    new String[]{"course-results", "equivalent_course_source_id"},
                    new String[]{"recognized-course-results", "equivalent_course_source_id"})) {
                var b = SisResourceMapper.binding(check[0]);
                var page = store.create(b.resource(), "ctsv", fullReq, (m, sink) -> reader.read(b, fullReq, m, sink));
                new CtSchema(check[0]).validate(page);
                assertThat(page.path("items")).hasSize(1);
                assertThat(page.path("items").get(0).path("data").path(check[1]).isNull()).isTrue();
            }
        }
    }

    @Test
    void httpControllerAndServiceKeyFilterEnforceAuthAndUrlPatternsWithoutTouchingUnits() throws Exception {
        prepareCleanLatestSchema();
        try (var c = open()) {
            long unitId = insertScalar(c, "INSERT dbo.DonVi(MaDV, TenDV) VALUES (N'102', N'Khoa CNTT'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long planId = insertScalar(c, "INSERT dbo.KeHoach(MaKH, TenKH) VALUES (N'2520', N'HK2'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long classId = insertScalar(c, "INSERT dbo.Lop(MaLop, TenLop, KhoaQLID) VALUES (N'22T1', N'22T1', ?); SELECT CAST(SCOPE_IDENTITY() AS bigint)", unitId);
            long staffId = insertScalar(c, "INSERT dbo.HoSoCanBo(MaHS, DonViID, HoTen, MaChucVu) VALUES (N'CB-HTTP-1', ?, N'GV HTTP', N'CV1209'); SELECT CAST(SCOPE_IDENTITY() AS bigint)", unitId);
            insertScalar(c, """
                    INSERT dbo.CVHT_GV(LopID, KeHoachID, HoSoCanBoID, NgayGan, NguoiGan, HoSoGVCNID)
                    VALUES (?, ?, ?, CAST('2026-11-12T07:00:00+07:00' AS datetimeoffset(7)), N'pdt.http', ?);
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, classId, planId, staffId, staffId);
            insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen, MaChucVu) VALUES (N'102220099', N'SV HTTP', N'LT'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
        }

        var bindings = List.of(
                SisResourceMapper.binding("staff"),
                SisResourceMapper.binding("class-advisors"),
                SisResourceMapper.binding("students"));
        var props = new CtProviderProperties(
                EPOCH,
                spoolRoot.resolve("http"),
                Map.of("ctsv", "sync02-valid-key", "other", "sync02-limited-key"),
                Map.of("ctsv", Set.of("staff", "class-advisors", "students"), "other", Set.of("students")),
                CtProviderProperties.Spool.defaults());

        try (var store = new DiskExportStore(spoolRoot.resolve("http"), Clock.systemUTC(), 8, 64L * 1048576, Duration.ofMinutes(15))) {
            var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
            var service = new CtExportService(bindings, reader, store, EPOCH);
            assertThat(service.binding("/api/dao-tao/don-vi")).isNull();

            var registration = new CtProviderConfiguration().ctServiceKeyFilter(bindings, props, JSON);
            assertThat(registration.getUrlPatterns())
                    .contains("/api/dao-tao/can-bo", "/api/dao-tao/co-van-lop", "/api/dao-tao/sinh-vien")
                    .doesNotContain("/api/dao-tao/don-vi");

            var mvc = MockMvcBuilders.standaloneSetup(new CtExportController(service))
                    .setControllerAdvice(new CtProblemHandler())
                    .addFilters(registration.getFilter())
                    .build();

            // Missing key -> 401
            mvc.perform(get("/api/dao-tao/can-bo"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("INVALID_SERVICE_KEY"));

            // Invalid key -> 401
            mvc.perform(get("/api/dao-tao/co-van-lop").header("X-Service-Key", "wrong-key"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("INVALID_SERVICE_KEY"));

            // Authorized caller without staff/class-advisors scope -> 403
            mvc.perform(get("/api/dao-tao/can-bo").header("X-Service-Key", "sync02-limited-key"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("SERVICE_FORBIDDEN"));
            mvc.perform(get("/api/dao-tao/co-van-lop").header("X-Service-Key", "sync02-limited-key"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("SERVICE_FORBIDDEN"));

            // Authorized caller with scope -> 200 valid schema + Cache-Control: no-store
            var staffRes = mvc.perform(get("/api/dao-tao/can-bo").header("X-Service-Key", "sync02-valid-key"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.mode").value("full"))
                    .andExpect(jsonPath("$.items[0].data.staff_code").value("CB-HTTP-1"))
                    .andReturn();
            new CtSchema("staff").validate(JSON.readTree(staffRes.getResponse().getContentAsString()));

            var advisorRes = mvc.perform(get("/api/dao-tao/co-van-lop").header("X-Service-Key", "sync02-valid-key"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.mode").value("full"))
                    .andExpect(jsonPath("$.items[0].data.assigned_at").value("2026-11-12T00:00:00Z"))
                    .andReturn();
            new CtSchema("class-advisors").validate(JSON.readTree(advisorRes.getResponse().getContentAsString()));

            var studentRes = mvc.perform(get("/api/dao-tao/sinh-vien").header("X-Service-Key", "sync02-valid-key"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].data.position_code").value("LT"))
                    .andReturn();
            new CtSchema("students").validate(JSON.readTree(studentRes.getResponse().getContentAsString()));
        }
    }

    private static long insertScalar(Connection c, String sql, Object... args) throws Exception {
        try (var ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (var rows = ps.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static void assertTableTracked(Connection c, String tableName) throws Exception {
        try (var ps = c.prepareStatement(
                "SELECT COUNT(*) FROM sys.change_tracking_tables WHERE object_id = OBJECT_ID(?)")) {
            ps.setString(1, "dbo." + tableName);
            try (var rows = ps.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).as("CT enabled on dbo.%s", tableName).isEqualTo(1);
            }
        }
    }

    private static void assertColumnMatches(Connection c, String tableName, JsonNode field) throws Exception {
        String sql = """
                SELECT TYPE_NAME(system_type_id), max_length, precision, scale, is_nullable
                FROM sys.columns
                WHERE object_id = OBJECT_ID(?) AND name = ?
                """;
        try (var ps = c.prepareStatement(sql)) {
            ps.setString(1, "dbo." + tableName);
            ps.setString(2, field.path("sql").asText());
            try (var rows = ps.executeQuery()) {
                assertThat(rows.next()).as("%s.%s exists", tableName, field.path("sql").asText()).isTrue();
                String type = rows.getString(1);
                if ("nvarchar".equals(type) || "varchar".equals(type)) {
                    type += "(" + (rows.getInt(2) / ("nvarchar".equals(type) ? 2 : 1)) + ")";
                } else if ("decimal".equals(type)) {
                    type += "(" + rows.getInt(3) + "," + rows.getInt(4) + ")";
                }
                assertThat(type)
                        .as("%s.%s type", tableName, field.path("sql").asText())
                        .isEqualTo(field.path("sqlType").asText());
                assertThat(rows.getBoolean(5))
                        .as("%s.%s nullable", tableName, field.path("sql").asText())
                        .isEqualTo(field.path("nullable").asBoolean());
            }
        }
    }
}
