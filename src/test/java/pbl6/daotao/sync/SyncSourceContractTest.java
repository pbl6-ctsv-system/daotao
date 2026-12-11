package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** SYNC-02 unit contract & mapper checks: G1 nullable FKs, students.position_code, staff_code non-null, RFC 3339 date-time. */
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
    void studentsPositionCodeSupportsValueNullAndRejectsMissingOrOverflow() throws Exception {
        var validator = new CtSchema("students");

        var withLeader = fixture("students");
        withLeader.put("position_code", "LT");
        validator.validate(fullPage(withLeader));

        var withNull = fixture("students");
        withNull.putNull("position_code");
        validator.validate(fullPage(withNull));

        var missing = fixture("students");
        missing.remove("position_code");
        assertThatThrownBy(() -> validator.validate(fullPage(missing)))
                .isInstanceOf(IllegalArgumentException.class);

        var overflow = fixture("students");
        overflow.put("position_code", "A".repeat(129));
        assertThatThrownBy(() -> validator.validate(fullPage(overflow)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void equivalentAndReplacedCourseForeignKeysAllowNullPerG1Contract() throws Exception {
        var cases = List.of(
                new String[]{"curriculum-items", "replaced_course_source_id"},
                new String[]{"course-results", "equivalent_course_source_id"},
                new String[]{"recognized-course-results", "equivalent_course_source_id"});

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
}
