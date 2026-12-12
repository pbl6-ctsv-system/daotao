package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** SYNC-02 unit contract & mapper checks: G1 nullable FKs, class-officers.position_code, staff_code non-null, RFC 3339 date-time. */
class SyncSourceContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode fixture(String resource) throws Exception {
        return (ObjectNode) JSON.readTree(
                        SyncSourceContractTest.class.getResourceAsStream("/fixtures/p02/wire-data.json"))
                .path("data")
                .path(resource)
                .deepCopy();
    }

    private static ObjectNode fullPage(JsonNode data) {
        var page = JSON.createObjectNode()
                .put("mode", "full")
                .put("source_epoch", "11111111-1111-4111-8111-111111111111")
                .put("export_id", UUID.randomUUID().toString())
                .put("to_version", "12")
                .put("as_of", "2026-11-12T00:00:00Z");
        page.putNull("from_version");
        page.putNull("next_cursor");
        var item = page.putArray("items")
                .addObject()
                .put("source_id", "1")
                .put("operation", "upsert");
        item.putNull("change_version");
        item.set("data", data);
        return page;
    }

    @Test
    void all25ResourcesHaveSharedCt26MappingsAndSchemas() throws Exception {
        try (var in = getClass().getResourceAsStream("/contracts/foundation-resources.json")) {
            var resources = JSON.readTree(in);
            assertThat(resources.size()).isEqualTo(25);
            var names = new java.util.HashSet<String>();
            for (var resource : resources) {
                String name = resource.path("resource").asText();
                assertThat(names.add(name)).as(name).isTrue();
                new CtSchema(name).validate(fullPage(fixture(name)));
            }
            assertThat(names).contains("units", "class-officers");
        }
    }

    @Test
    void unitsMapBitRawTextAndUtcWithoutStringCoercion() throws Exception {
        var row = mock(ResultSet.class);
        var date = OffsetDateTime.parse("2026-11-12T08:02:03.4567891+07:00");
        when(row.getObject("MaDV")).thenReturn("102");
        when(row.getString("MaDV")).thenReturn("102");
        when(row.getObject("thoi_diem_cap_nhat")).thenReturn(date);
        when(row.getObject("thoi_diem_cap_nhat", OffsetDateTime.class)).thenReturn(date);
        when(row.getObject("dang_hoat_dong")).thenReturn(false);
        when(row.getObject("LuuTru")).thenReturn("raw");
        when(row.getString("LuuTru")).thenReturn("raw");
        var data = SisResourceMapper.binding("units").mapper().data(row);
        assertThat(data.size()).isEqualTo(7);
        assertThat(data.path("is_active").isBoolean()).isTrue();
        assertThat(data.path("is_active").booleanValue()).isFalse();
        assertThat(data.path("updated_at").asText()).isEqualTo("2026-11-12T01:02:03.456789100Z");
        assertThat(java.time.Instant.parse(data.path("updated_at").textValue())).isEqualTo(date.toInstant());
        assertThat(data.path("archive_status").textValue()).isEqualTo("raw");
        assertThat(data.path("unit_classification").isNull()).isTrue();
        new CtSchema("units").validate(fullPage(data));
    }

    @Test
    void staffCodeMustBeNonNullInSchema() throws Exception {
        var validator = new CtSchema("staff");
        var valid = fixture("staff");
        validator.validate(fullPage(valid));

        var nullCode = fixture("staff");
        nullCode.putNull("staff_code");
        assertThatThrownBy(() -> validator.validate(fullPage(nullCode)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void classOfficersRequireThreeParentsAndANonblankPositionSeparateFromStudents() throws Exception {
        var students = new CtSchema("students");
        var student = fixture("students");
        students.validate(fullPage(student));
        assertThatThrownBy(() -> students.validate(fullPage(student.put("position_code", "LT"))))
                .isInstanceOf(IllegalArgumentException.class);

        var schema = new CtSchema("class-officers");
        var officer = fixture("class-officers");
        schema.validate(fullPage(officer));
        for (String key : List.of("class_source_id", "plan_source_id", "student_source_id", "position_code")) {
            var missing = officer.deepCopy();
            missing.remove(key);
            assertThatThrownBy(() -> schema.validate(fullPage(missing))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> schema.validate(fullPage(officer.deepCopy().putNull(key))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String value : List.of("", "  ", "\t", "A".repeat(65))) {
            assertThatThrownBy(() -> schema.validate(fullPage(officer.deepCopy().put("position_code", value))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void equivalentAndReplacedCourseForeignKeysAllowNullPerG1Contract() throws Exception {
        var cases = List.of(
                new String[]{"curriculum-items", "replaced_course_source_id"},
                new String[]{"course-results", "equivalent_course_source_id"});

        for (var entry : cases) {
            String resource = entry[0];
            String field = entry[1];
            var data = fixture(resource);
            data.putNull(field);
            new CtSchema(resource).validate(fullPage(data));
        }
    }

    @Test
    void classAdvisorsMapperFormatsZeroSecondDatetimeOffsetAsValidRfc3339Utc() throws Exception {
        var row = mock(ResultSet.class);
        var assignedAt = OffsetDateTime.of(2026, 11, 12, 7, 0, 0, 0, ZoneOffset.ofHours(7));
        when(row.getObject("LopID")).thenReturn(10L);
        when(row.getLong("LopID")).thenReturn(10L);
        when(row.getObject("KeHoachID")).thenReturn(20L);
        when(row.getLong("KeHoachID")).thenReturn(20L);
        when(row.getObject("HoSoCanBoID")).thenReturn(30L);
        when(row.getLong("HoSoCanBoID")).thenReturn(30L);
        when(row.getObject("NgayGan")).thenReturn(assignedAt);
        when(row.getObject("NgayGan", OffsetDateTime.class)).thenReturn(assignedAt);
        when(row.getObject("NguoiGan")).thenReturn("admin");
        when(row.getString("NguoiGan")).thenReturn("admin");
        when(row.getObject("HoSoGVCNID")).thenReturn(40L);
        when(row.getLong("HoSoGVCNID")).thenReturn(40L);

        var data = SisResourceMapper.binding("class-advisors").mapper().data(row);
        assertThat(data.path("assigned_at").asText()).isEqualTo("2026-11-12T00:00:00Z");
        assertThat(data.path("staff_source_id").asText()).isEqualTo("30");
        assertThat(data.path("homeroom_staff_source_id").asText()).isEqualTo("40");
        new CtSchema("class-advisors").validate(fullPage(data));
    }

    @Test
    void contractBytesArePinnedAcrossRepositories() throws Exception {
        var expected = Map.of(
                "ct26-resources.json", "8889bfc9cce7b053ae36a9eb32d73c38888d786e62f99710bd9a389657171cc6",
                "foundation-resources.json", "a6b1b7adb8392ccf261f8df5e9d47ab09f71acd7e5fdb379abe46231e8a829b0",
                "sis-ct26.schema.json", "0a74f71e1d9df63af32b70f57ea45fe967a06a562bb80199cb1776bf4f8ceb3f");
        var utf8 = StandardCharsets.UTF_8;
        for (var entry : expected.entrySet()) {
            try (var in = getClass().getResourceAsStream("/contracts/" + entry.getKey())) {
                assertThat(in).as(entry.getKey()).isNotNull();
                byte[] bytes = new String(in.readAllBytes(), utf8).replace("\r\n", "\n").getBytes(utf8);
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
                assertThat(HexFormat.of().formatHex(digest)).as(entry.getKey()).isEqualTo(entry.getValue());
            }
        }
    }
}
