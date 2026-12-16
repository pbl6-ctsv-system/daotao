package pbl6.daotao.sync;

import java.math.BigDecimal;
import java.sql.ResultSet;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TuitionSourceMappingTest {
    @Test void preservesNullableRawPaidForTheConsumerToTreatAsZero() throws Exception {
        var data=SisResourceMapper.binding("tuition-paid-lines").mapper().data(row());
        assertThat(data.path("paid_amount").isNull()).isTrue();
        assertThat(data.path("semester_code").asText()).isEqualTo("2521");
        new CtSchema("tuition-paid-lines").validate(SyncContractAndCatalogTest.fullPage(data));
    }
    private ResultSet row() throws Exception {
        var row=mock(ResultSet.class);
        when(row.getObject("HoSoSVID")).thenReturn(71L);when(row.getLong("HoSoSVID")).thenReturn(71L);
        when(row.getObject("KeHoachID")).thenReturn(1931L);when(row.getLong("KeHoachID")).thenReturn(1931L);
        when(row.getObject("MaHS")).thenReturn("SYN-71");when(row.getString("MaHS")).thenReturn("SYN-71");
        when(row.getObject("IDCode")).thenReturn("2521");when(row.getString("IDCode")).thenReturn("2521");
        return row;
    }
    @Test void exportsSignedPaidAsAnExactRawLineWithoutMergingTheSummerSemester() throws Exception {
        var row=row();var amount=new BigDecimal("-12.1234567890");
        when(row.getObject("HocPhiNop")).thenReturn(amount);when(row.getBigDecimal("HocPhiNop")).thenReturn(amount);
        var data=SisResourceMapper.binding("tuition-paid-lines").mapper().data(row);
        assertThat(data.path("paid_amount").asText()).isEqualTo("-12.1234567890");
        assertThat(data.path("semester_code").asText()).isEqualTo("2521");
        assertThat(data.path("plan_source_id").asText()).isEqualTo("1931");
        assertThat(data.has("due_amount")).isFalse();
    }
    @Test void preservesNullableAndNegativeRawDueForTheConsumerToInterpret() throws Exception {
        var row=row();
        assertThat(SisResourceMapper.binding("tuition-due-lines").mapper().data(row).path("due_amount").isNull()).isTrue();
        when(row.getObject("SoTien")).thenReturn(new BigDecimal("-5"));when(row.getBigDecimal("SoTien")).thenReturn(new BigDecimal("-5"));
        var data=SisResourceMapper.binding("tuition-due-lines").mapper().data(row);
        assertThat(data.path("due_amount").asText()).isEqualTo("-5");
        assertThat(data.path("semester_code").asText()).isEqualTo("2521");
        assertThat(data.has("paid_amount")).isFalse();
    }
}
