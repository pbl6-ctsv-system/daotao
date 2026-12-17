package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static pbl6.daotao.sync.SyncSourceTestDatabase.assertRootSqlError;
import static pbl6.daotao.sync.SyncSourceTestDatabase.dataSource;
import static pbl6.daotao.sync.SyncSourceTestDatabase.insertScalar;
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
    private static final Pattern SCHEMA_DECIMAL = Pattern.compile("^-?[0-9]{1,18}(\\.[0-9]{1,10})?$");

    @TempDir
    Path spoolRoot;

    @Test
    void upgradeFromV7PreservesDirectMajorAndNeverDerivesItFromTheRetiredTable() throws Exception {
        resetAndMigrate("7");
        long nationalId;
        try (var c = open()) {
            nationalId = insertScalar(c, "INSERT dbo.NganhQG(MaNganhQG) VALUES ('QG-OTHER'), ('QG-A'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long internalId = insertScalar(c, """
                    INSERT dbo.NganhTQ(MaNganhTQ, NganhQGID) VALUES ('TQ-A', ?);
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, nationalId);
            assertThat(internalId).isNotEqualTo(nationalId);
            try (var insert = c.prepareStatement("""
                    INSERT dbo.Nganh(MaNganh, NganhTQID, NganhQGID)
                    VALUES ('DIRECT', ?, ?), ('ONLY-INTERNAL', ?, NULL)
                    """)) {
                insert.setLong(1, internalId);
                insert.setLong(2, nationalId);
                insert.setLong(3, internalId);
                assertThat(insert.executeUpdate()).isEqualTo(2);
            }
        }
        var upgraded = migrateTo(null);
        upgraded.validate();
        try (var c = open()) {
            assertThat(scalarLong(c, """
                    SELECT IIF(OBJECT_ID('dbo.NganhTQ') IS NULL AND COL_LENGTH('dbo.Nganh','NganhTQID') IS NULL
                        AND OBJECT_ID('dbo.tr_Nganh_same_major') IS NULL
                        AND OBJECT_ID('dbo.tr_NganhTQ_same_major') IS NULL, 1, 0)
                    """)).isOne();
            assertThat(scalarLong(c, "SELECT NganhQGID FROM dbo.Nganh WHERE MaNganh='DIRECT'")).isEqualTo(nationalId);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM dbo.Nganh WHERE MaNganh='ONLY-INTERNAL' AND NganhQGID IS NULL")).isOne();
            assertThat(scalarLong(c, """
                    SELECT COUNT(*) FROM sys.foreign_keys
                    WHERE name='fk_Nganh_NganhQGID' AND is_disabled=0 AND is_not_trusted=0
                    """)).isOne();
        }
    }

    @Test
    void freshMigrationV1ToV10PreservesInventoryIndexesConstraintsAnd27TrackedTables() throws Exception {
        var flyway = resetAndMigrate(null);
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("10");
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        flyway.validate();

        try (var c = open()) {
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM dbo.flyway_schema_history WHERE success = 1"))
                    .isEqualTo(10);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM sys.tables WHERE is_ms_shipped = 0 AND name <> 'flyway_schema_history'"))
                    .isEqualTo(27);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM sys.foreign_keys"))
                    .isEqualTo(48);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM sys.change_tracking_tables"))
                    .isEqualTo(27);

            assertThat(scalarLong(c, """
                    SELECT COUNT(*) FROM sys.indexes
                    WHERE name IN (
                        N'ix_KhungCT_HocPhanDuocThayTheID',
                        N'ix_DiemKyHoc_HocPhanTuongDuongID',
                        N'ix_Nganh_KhoaQLID',
                        N'ix_LopHocPhan_KeHoach_CanBo',
                        N'ix_LopHocPhan_HocPhanID')
                    """)).isEqualTo(5);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM sys.columns WHERE object_id=OBJECT_ID('dbo.PhanCongLop')")).isEqualTo(7);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM sys.columns WHERE object_id=OBJECT_ID('dbo.Nganh')")).isEqualTo(18);
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM sys.columns WHERE object_id=OBJECT_ID('dbo.LopHocPhan')")).isEqualTo(8);
            assertThat(scalarLong(c, """
                    SELECT IIF(OBJECT_ID('dbo.DiemMien') IS NULL AND OBJECT_ID('dbo.TienDoSinhVien') IS NULL
                        AND COL_LENGTH('dbo.HoSoSV','MaChucVu') IS NULL
                        AND COL_LENGTH('dbo.Nganh','KhoaQLID') IS NOT NULL
                        AND OBJECT_ID('dbo.LopHocPhan','U') IS NOT NULL, 1, 0)
                    """)).isEqualTo(1);

            assertThat(scalarLong(c, """
                    SELECT COUNT(*) FROM sys.key_constraints
                    WHERE type = 'UQ'
                      AND ((parent_object_id = OBJECT_ID(N'dbo.HoSoCanBo') AND name = N'uq_HoSoCanBo_MaHS')
                        OR (parent_object_id = OBJECT_ID(N'dbo.LopHocPhan') AND name = N'uq_LopHocPhan_MaLopHP'))
                    """)).isEqualTo(2);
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

        // Case D: Clean existing rows upgrade cleanly from V5 -> V10
        resetAndMigrate("5");
        try (var c = open(); var st = c.createStatement()) {
            st.execute("INSERT dbo.HoSoCanBo(MaHS, HoTen) VALUES (N'CB-OK-01', N'Cán bộ hợp lệ')");
        }
        var upgraded = migrateTo(null);
        assertThat(upgraded.info().current().getVersion().getVersion()).isEqualTo("10");
        try (var c = open()) {
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM dbo.HoSoCanBo WHERE MaHS = N'CB-OK-01'")).isEqualTo(1);
        }
    }

    @Test
    void all27Ct26ResourcesMatchRuntimeSqlColumnsTypesNullabilityAndChangeTracking() throws Exception {
        prepareCleanLatestSchema();
        var specs = new ArrayList<JsonNode>();
        for (var node : JSON.readTree(
                SyncSourceSchemaAndBindingIT.class.getResourceAsStream("/contracts/foundation-resources.json"))) {
            specs.add(node);
        }
        assertThat(specs).hasSize(27);

        try (var c = open()) {
            var catalog = new CtCatalog();
            for (var spec : specs) {
                var resource = catalog.resource(spec.path("resource").asText());
                CtSnapshotReader.verifyKey(c, resource);
                assertTableTracked(c, resource.table());
                for (var field : spec.path("fields")) {
                    assertColumnMatches(c, resource.table(), field);
                }
            }
        }
    }

    @TestFactory
    Stream<DynamicTest> sqlRepresentationsMatchPinnedSchemaForEveryCt26Resource() throws Exception {
        prepareCleanLatestSchema();
        var specs = new ArrayList<JsonNode>();
        for (var node : JSON.readTree(
                SyncSourceSchemaAndBindingIT.class.getResourceAsStream("/contracts/foundation-resources.json"))) {
            specs.add(node);
        }
        return specs.stream().map(spec -> DynamicTest.dynamicTest(spec.path("resource").asText(), () -> {
            String resource = spec.path("resource").asText();
            var expr = new ArrayList<String>();
            for (var f : spec.path("fields")) {
                String type = f.path("sqlType").asText();
                String literal = List.of("tuition-paid-lines", "tuition-due-lines").contains(resource)
                        && "IDCode".equals(f.path("sql").asText()) ? "N'2521'"
                        : "course-sections".equals(resource) && "MaLopHP".equals(f.path("sql").asText()) ? "'10102832510.01'"
                        : type.equals("bit") ? "0"
                        : type.equals("date") ? "'2026-11-12'"
                        : type.startsWith("datetimeoffset") ? "'2026-11-12T00:00:00+00:00'"
                        : type.startsWith("decimal") ? "'123456789012345678.1234567890'"
                        : type.matches("bigint|int|smallint") ? "7" : "N'RAW'";
                expr.add("CAST(" + literal + " AS " + type + ") AS [" + f.path("sql").asText() + "]");
            }
            try (var c = open(); var s = c.createStatement(); var row = s.executeQuery("SELECT " + String.join(",", expr))) {
                assertThat(row.next()).isTrue();
                var data = SisResourceMapper.binding(resource).mapper().data(row);
                new CtSchema(resource).validate(SyncContractAndCatalogTest.fullPage("7", data));
                if (List.of("tuition-paid-lines", "tuition-due-lines").contains(resource)) {
                    assertThat(data.path("semester_code").asText()).isEqualTo("2521");
                }
                if ("courses".equals(resource)) {
                    assertThat(data.path("project_credits").asText()).isEqualTo("123456789012345678.1234567890");
                }
                if ("rooms".equals(resource)) {
                    assertThat(data.path("lock_flag_source").isIntegralNumber()).isTrue();
                }
                if ("students".equals(resource)) {
                    assertThat(data.path("birth_date").asText()).isEqualTo("2026-11-12");
                }
            }
        }));
    }

    @Test
    void courseSectionsAndProgramFacultyUpgradeConstraintsAndDeltaWorkEndToEnd() throws Exception {
        // 1. Upgrade V9 -> V10 preserves existing Nganh rows with nullable KhoaQLID
        resetAndMigrate("9");
        long legacyProgramId;
        try (var c = open()) {
            legacyProgramId = insertScalar(c, "INSERT dbo.Nganh(MaNganh, TenNganh) VALUES (N'LEG-01', N'Ngành cũ'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
        }
        var upgraded = migrateTo(null);
        assertThat(upgraded.info().current().getVersion().getVersion()).isEqualTo("10");

        long unitId;
        long planId;
        long staffId;
        long courseId;
        long assignedProgramId;
        long sectionWithTeacherId;
        long sectionNullTeacherId;
        try (var c = open()) {
            assertThat(scalarLong(c, "SELECT COUNT(*) FROM dbo.Nganh WHERE ID = " + legacyProgramId + " AND KhoaQLID IS NULL")).isOne();
            unitId = insertScalar(c, "INSERT dbo.DonVi(MaDV, TenDV) VALUES (N'102', N'K. Công nghệ Thông tin'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            assignedProgramId = insertScalar(c,
                    "INSERT dbo.Nganh(MaNganh, TenNganh, KhoaQLID) VALUES (N'1233015_102', N'PFIEV_K2023 (K. CNTT)', ?); SELECT CAST(SCOPE_IDENTITY() AS bigint)",
                    unitId);
            planId = insertScalar(c, "INSERT dbo.KeHoach(MaKH, TenKH) VALUES (N'2510', N'HK1 2025-2026'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            staffId = insertScalar(c, "INSERT dbo.HoSoCanBo(MaHS, DonViID, HoTen) VALUES (N'10342', ?, N'GV A'); SELECT CAST(SCOPE_IDENTITY() AS bigint)", unitId);
            courseId = insertScalar(c, "INSERT dbo.HocPhan(MaHP, TenHP) VALUES (N'1010283', N'Đồ án CAD/CAM'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");

            sectionWithTeacherId = insertScalar(c, """
                    INSERT dbo.LopHocPhan(MaLopHP, TenLopHP, KeHoachID, HoSoCanBoID, HocPhanID, NgayCapNhat, DuLieuGoc)
                    VALUES ('10102832510.01', N'Đồ án CAD/CAM (Nhóm 01)', ?, ?, ?, CAST('2026-12-17T07:00:00+07:00' AS datetimeoffset(7)), N'{"MalopHP":"10102832510.01"}');
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, planId, staffId, courseId);
            sectionNullTeacherId = insertScalar(c, """
                    INSERT dbo.LopHocPhan(MaLopHP, TenLopHP, KeHoachID, HoSoCanBoID, HocPhanID, DuLieuGoc)
                    VALUES ('10102832510.02', N'Đồ án CAD/CAM (Nhóm 02)', ?, NULL, NULL, NULL);
                    SELECT CAST(SCOPE_IDENTITY() AS bigint)
                    """, planId);

            // Runtime constraints: duplicate MaLopHP -> 2627, short/blank MaLopHP -> 547, bad JSON -> 547
            assertRootSqlError(() -> insertScalar(c,
                    "INSERT dbo.LopHocPhan(MaLopHP, KeHoachID) VALUES ('10102832510.01', ?); SELECT CAST(SCOPE_IDENTITY() AS bigint)", planId), 2627);
            assertRootSqlError(() -> insertScalar(c,
                    "INSERT dbo.LopHocPhan(MaLopHP, KeHoachID) VALUES ('SHORT', ?); SELECT CAST(SCOPE_IDENTITY() AS bigint)", planId), 547);
            assertRootSqlError(() -> insertScalar(c,
                    "INSERT dbo.LopHocPhan(MaLopHP, KeHoachID, DuLieuGoc) VALUES ('10102832510.03', ?, N'{bad-json'); SELECT CAST(SCOPE_IDENTITY() AS bigint)", planId), 547);
        }

        var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
        try (var store = new DiskExportStore(spoolRoot.resolve("v10"), Clock.systemUTC())) {
            // Verify programs exports management_unit_source_id (NULL for legacy, unitId for PA-2 row)
            var progBinding = SisResourceMapper.binding("programs");
            var req = new CtRequest(null, null, 500, null);
            var progPage = store.create(progBinding.resource(), "ctsv", req, (m, sink) -> reader.read(progBinding, req, m, sink));
            new CtSchema("programs").validate(progPage);
            assertThat(progPage.path("items")).hasSize(2);
            assertThat(progPage.path("items").get(0).path("data").path("management_unit_source_id").isNull()).isTrue();
            assertThat(progPage.path("items").get(1).path("source_id").asText()).isEqualTo(Long.toString(assignedProgramId));
            assertThat(progPage.path("items").get(1).path("data").path("management_unit_source_id").asText()).isEqualTo(Long.toString(unitId));

            // Verify course-sections full + incremental update/delete
            var secBinding = SisResourceMapper.binding("course-sections");
            var fullPage = store.create(secBinding.resource(), "ctsv", req, (m, sink) -> reader.read(secBinding, req, m, sink));
            new CtSchema("course-sections").validate(fullPage);
            assertThat(fullPage.path("items")).hasSize(2);
            var first = fullPage.path("items").get(0);
            assertThat(first.path("source_id").asText()).isEqualTo(Long.toString(sectionWithTeacherId));
            assertThat(first.path("data").path("course_class_code").asText()).isEqualTo("10102832510.01");
            assertThat(first.path("data").path("staff_source_id").asText()).isEqualTo(Long.toString(staffId));
            assertThat(first.path("data").path("course_source_id").asText()).isEqualTo(Long.toString(courseId));
            assertThat(first.path("data").path("updated_at").asText()).isEqualTo("2026-12-17T00:00:00Z");
            var second = fullPage.path("items").get(1);
            assertThat(second.path("data").path("staff_source_id").isNull()).isTrue();
            assertThat(second.path("data").path("course_source_id").isNull()).isTrue();

            long upperVersion = CtSchema.number(fullPage.path("to_version"));
            try (var c = open(); var st = c.createStatement()) {
                st.execute("UPDATE dbo.LopHocPhan SET HoSoCanBoID = " + staffId + " WHERE ID = " + sectionNullTeacherId);
                st.execute("DELETE FROM dbo.LopHocPhan WHERE ID = " + sectionWithTeacherId);
            }
            var deltaReq = new CtRequest(upperVersion, EPOCH, 500, null);
            var deltaPage = store.create(secBinding.resource(), "ctsv", deltaReq, (m, sink) -> reader.read(secBinding, deltaReq, m, sink));
            new CtSchema("course-sections").validate(deltaPage);
            assertThat(deltaPage.path("items")).hasSize(2);
            assertThat(deltaPage.path("items").get(0).path("source_id").asText()).isEqualTo(Long.toString(sectionWithTeacherId));
            assertThat(deltaPage.path("items").get(0).path("operation").asText()).isEqualTo("delete");
            assertThat(deltaPage.path("items").get(1).path("source_id").asText()).isEqualTo(Long.toString(sectionNullTeacherId));
            assertThat(deltaPage.path("items").get(1).path("operation").asText()).isEqualTo("upsert");
            assertThat(deltaPage.path("items").get(1).path("data").path("staff_source_id").asText()).isEqualTo(Long.toString(staffId));
        }
    }

    @Test
    void replacedCourseAndOriginalCourseAreDifferentSourceFields() throws Exception {
        prepareCleanLatestSchema();
        try (var c = open();
                var s = c.createStatement();
                var row = s.executeQuery("SELECT CAST(11 AS bigint) HocPhanID, CAST(12 AS bigint) HocPhanDuocThayTheID, CAST(NULL AS nvarchar(128)) MaKhung, CAST(NULL AS smallint) HocKy, CAST(NULL AS nvarchar(128)) TuChon, CAST(NULL AS nvarchar(128)) TQDA, CAST(NULL AS nvarchar(128)) DATN")) {
            assertThat(row.next()).isTrue();
            var data = SisResourceMapper.binding("curriculum-items").mapper().data(row);
            assertThat(data.path("course_source_id").asText()).isEqualTo("11");
            assertThat(data.path("replaced_course_source_id").asText()).isEqualTo("12");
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
            long programId = insertScalar(c, "INSERT dbo.Nganh(MaNganh, TenNganh, NganhQGID) VALUES (N'102-CLC', N'CNTT CLC', ?); SELECT CAST(SCOPE_IDENTITY() AS bigint)", qgId);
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
    void classOfficersFullIncrementalUpsertDeleteAndG1NullableForeignKeysWorkCleanly() throws Exception {
        prepareCleanLatestSchema();
        long leaderId;
        long updatedOfficerId;
        long deletedOfficerId;
        try (var c = open()) {
            long planId = insertScalar(c, "INSERT dbo.KeHoach(MaKH, TenKH) VALUES (N'2521', N'HK1 2026-2027'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long courseId = insertScalar(c, "INSERT dbo.HocPhan(MaHP, TenHP) VALUES (N'IT101', N'Lập trình'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            leaderId = insertScalar(c, "INSERT dbo.HoSoSV(MaSV, HoTen) VALUES (N'102220001', N'Lớp Trưởng'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            long classId = insertScalar(c, "INSERT dbo.Lop(MaLop, TenLop) VALUES (N'22T1', N'22T1'); SELECT CAST(SCOPE_IDENTITY() AS bigint)");
            String insert = "INSERT dbo.PhanCongLop(LopID,KeHoachID,HoSoSVID,MaChucVu) VALUES (?,?,?,?); SELECT CAST(SCOPE_IDENTITY() AS bigint)";
            insertScalar(c, insert, classId, planId, leaderId, "LT");
            updatedOfficerId = insertScalar(c, insert, classId, planId, leaderId, "BT");
            deletedOfficerId = insertScalar(c, insert, classId, planId, leaderId, "PBT");
            for (String badCode : List.of("LT", " ", "\t")) {
                assertThatThrownBy(() -> insertScalar(c, insert, classId, planId, leaderId, badCode))
                        .isInstanceOf(SQLException.class);
            }
            assertThatThrownBy(() -> insertScalar(c, insert, classId, planId, -1L, "LT"))
                    .isInstanceOf(SQLException.class);

            // G1: Insert NULL in both relaxed FK columns
            insertScalar(c, "INSERT dbo.KhungCT(MaKhung, HocPhanID, HocPhanDuocThayTheID) VALUES (N'K22', ?, NULL); SELECT CAST(SCOPE_IDENTITY() AS bigint)", courseId);
            insertScalar(c, "INSERT dbo.DiemKyHoc(KeHoachID, HoSoSVID, HocPhanID, HocPhanTuongDuongID) VALUES (?, ?, ?, NULL); SELECT CAST(SCOPE_IDENTITY() AS bigint)", planId, leaderId, courseId);
        }

        var reader = new CtSnapshotReader(dataSource(), EPOCH, Clock.systemUTC());
        try (var store = new DiskExportStore(spoolRoot.resolve("class-officers-g1"), Clock.systemUTC(), 8, 64L * 1048576, Duration.ofMinutes(15))) {
            var officersBinding = SisResourceMapper.binding("class-officers");
            var fullReq = new CtRequest(null, null, 500, null);
            var officersPage = store.create(officersBinding.resource(), "ctsv", fullReq, (m, sink) -> reader.read(officersBinding, fullReq, m, sink));
            new CtSchema("class-officers").validate(officersPage);
            assertThat(officersPage.path("items")).hasSize(3);
            assertThat(officersPage.path("items").get(0).path("data").path("position_code").asText()).isEqualTo("LT");
            assertThat(officersPage.path("items").get(0).path("data").path("student_source_id").asText()).isEqualTo(Long.toString(leaderId));

            long upper = CtSchema.number(officersPage.path("to_version"));
            try (var c = open(); var st = c.createStatement()) {
                st.execute("UPDATE dbo.PhanCongLop SET MaChucVu = N'LP' WHERE ID = " + updatedOfficerId);
                st.execute("DELETE FROM dbo.PhanCongLop WHERE ID = " + deletedOfficerId);
            }
            var deltaReq = new CtRequest(upper, EPOCH, 500, null);
            var deltaOfficers = store.create(officersBinding.resource(), "ctsv", deltaReq, (m, sink) -> reader.read(officersBinding, deltaReq, m, sink));
            new CtSchema("class-officers").validate(deltaOfficers);
            assertThat(deltaOfficers.path("items")).hasSize(2);
            assertThat(deltaOfficers.path("items").get(0).path("source_id").asText()).isEqualTo(Long.toString(updatedOfficerId));
            assertThat(deltaOfficers.path("items").get(0).path("operation").asText()).isEqualTo("upsert");
            assertThat(deltaOfficers.path("items").get(0).path("data").path("position_code").asText()).isEqualTo("LP");
            assertThat(deltaOfficers.path("items").get(1).path("source_id").asText()).isEqualTo(Long.toString(deletedOfficerId));
            assertThat(deltaOfficers.path("items").get(1).path("operation").asText()).isEqualTo("delete");
            assertThat(deltaOfficers.path("items").get(1).path("data").isNull()).isTrue();

            // G1 null FK export checks
            for (var check : List.of(
                    new String[]{"curriculum-items", "replaced_course_source_id"},
                    new String[]{"course-results", "equivalent_course_source_id"})) {
                var b = SisResourceMapper.binding(check[0]);
                var page = store.create(b.resource(), "ctsv", fullReq, (m, sink) -> reader.read(b, fullReq, m, sink));
                new CtSchema(check[0]).validate(page);
                assertThat(page.path("items")).hasSize(1);
                assertThat(page.path("items").get(0).path("data").path(check[1]).isNull()).isTrue();
            }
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
