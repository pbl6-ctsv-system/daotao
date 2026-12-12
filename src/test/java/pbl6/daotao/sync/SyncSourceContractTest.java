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
                "foundation-resources.json", "f728e59c1c955d8b449d97c5041c04b6e3b6882900a5feedeb9875144bbde0d1",
                "sis-ct26.schema.json", "e69f5d0ea05b0be2ba4d23c6d7ba27ba476f0081abdeae646d12fbd90693e696",
                "sis-units.schema.json", "d7438b307551469d5b804aaeebdf1cdc6d9cf23b2e0f6034d5f59c2fcba8ca8d");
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
