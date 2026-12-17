package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CourseSectionMappingTest {

    @Test
    void mapsCourseSectionWithUtcTimestampAndNullableTeacherAndCourse() throws Exception {
        var row = mock(ResultSet.class);
        var updatedAt = OffsetDateTime.of(2026, 12, 17, 7, 30, 0, 0, ZoneOffset.ofHours(7));
        when(row.getObject("MaLopHP")).thenReturn("10102832510.01");
        when(row.getString("MaLopHP")).thenReturn("10102832510.01");
        when(row.getObject("TenLopHP")).thenReturn("Đồ án CAD/CAM (Nhóm 01)");
        when(row.getString("TenLopHP")).thenReturn("Đồ án CAD/CAM (Nhóm 01)");
        when(row.getObject("KeHoachID")).thenReturn(16L);
        when(row.getLong("KeHoachID")).thenReturn(16L);
        when(row.getObject("HoSoCanBoID")).thenReturn(null);
        when(row.getObject("HocPhanID")).thenReturn(null);
        when(row.getObject("NgayCapNhat")).thenReturn(updatedAt);
        when(row.getObject("NgayCapNhat", OffsetDateTime.class)).thenReturn(updatedAt);

        var data = SisResourceMapper.binding("course-sections").mapper().data(row);
        assertThat(data.path("course_class_code").asText()).isEqualTo("10102832510.01");
        assertThat(data.path("course_class_name").asText()).isEqualTo("Đồ án CAD/CAM (Nhóm 01)");
        assertThat(data.path("plan_source_id").asText()).isEqualTo("16");
        assertThat(data.path("staff_source_id").isNull()).isTrue();
        assertThat(data.path("course_source_id").isNull()).isTrue();
        assertThat(data.path("updated_at").asText()).isEqualTo("2026-12-17T00:30:00Z");
        assertThat(data.has("DuLieuGoc")).isFalse();
        new CtSchema("course-sections").validate(SyncContractAndCatalogTest.fullPage(data));
    }

    @Test
    void mapsAssignedTeacherCourseAndRejectsShortCourseClassCode() throws Exception {
        var row = mock(ResultSet.class);
        var updatedAt = OffsetDateTime.of(2026, 12, 17, 0, 0, 0, 0, ZoneOffset.UTC);
        when(row.getObject("MaLopHP")).thenReturn("10221302520.02");
        when(row.getString("MaLopHP")).thenReturn("10221302520.02");
        when(row.getObject("TenLopHP")).thenReturn("Lập trình hướng đối tượng (Nhóm 02)");
        when(row.getString("TenLopHP")).thenReturn("Lập trình hướng đối tượng (Nhóm 02)");
        when(row.getObject("KeHoachID")).thenReturn(17L);
        when(row.getLong("KeHoachID")).thenReturn(17L);
        when(row.getObject("HoSoCanBoID")).thenReturn(42L);
        when(row.getLong("HoSoCanBoID")).thenReturn(42L);
        when(row.getObject("HocPhanID")).thenReturn(88L);
        when(row.getLong("HocPhanID")).thenReturn(88L);
        when(row.getObject("NgayCapNhat")).thenReturn(updatedAt);
        when(row.getObject("NgayCapNhat", OffsetDateTime.class)).thenReturn(updatedAt);

        var data = SisResourceMapper.binding("course-sections").mapper().data(row);
        assertThat(data.path("staff_source_id").asText()).isEqualTo("42");
        assertThat(data.path("course_source_id").asText()).isEqualTo("88");
        var schema = new CtSchema("course-sections");
        schema.validate(SyncContractAndCatalogTest.fullPage(data));

        var badCode = ((ObjectNode) data.deepCopy()).put("course_class_code", "SHORT");
        assertThatThrownBy(() -> schema.validate(SyncContractAndCatalogTest.fullPage(badCode)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void programsMapsManagementUnitSourceIdAndPreservesNull() throws Exception {
        var row = mock(ResultSet.class);
        when(row.getObject("MaNganh")).thenReturn("1233003_101");
        when(row.getString("MaNganh")).thenReturn("1233003_101");
        when(row.getObject("TenNganh")).thenReturn("PFIEV_K2020 (K. Cơ khí)");
        when(row.getString("TenNganh")).thenReturn("PFIEV_K2020 (K. Cơ khí)");
        when(row.getObject("KhoaQLID")).thenReturn(1L);
        when(row.getLong("KhoaQLID")).thenReturn(1L);

        var data = SisResourceMapper.binding("programs").mapper().data(row);
        assertThat(data.path("code").asText()).isEqualTo("1233003_101");
        assertThat(data.path("management_unit_source_id").asText()).isEqualTo("1");
        new CtSchema("programs").validate(SyncContractAndCatalogTest.fullPage(data));

        when(row.getObject("KhoaQLID")).thenReturn(null);
        var nullFaculty = SisResourceMapper.binding("programs").mapper().data(row);
        assertThat(nullFaculty.path("management_unit_source_id").isNull()).isTrue();
        new CtSchema("programs").validate(SyncContractAndCatalogTest.fullPage(nullFaculty));
    }
}
