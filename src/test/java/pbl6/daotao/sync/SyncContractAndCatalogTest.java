package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unified unit tests for the 27-resource CT-26 catalog, pinned JSON contracts, strict schema
 * validation, Spring bean/filter registration, field mappers, and credit-ratio normalization.
 */
class SyncContractAndCatalogTest {

    static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID EPOCH = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final Pattern SCHEMA_DECIMAL = Pattern.compile("^-?(?:0|[1-9][0-9]{0,17})(?:\\.[0-9]{1,10})?$");

    @TestConfiguration(proxyBeanMethods = false)
    @ComponentScan(
            basePackageClasses = CtProviderConfiguration.class,
            excludeFilters = @ComponentScan.Filter(type = FilterType.ANNOTATION, classes = TestComponent.class))
    static class RegistrationConfig {
        @Bean DataSource dataSource() { return mock(DataSource.class); }
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
    }

    static ObjectNode fixture(String resource) throws Exception {
        return (ObjectNode) JSON.readTree(
                        SyncContractAndCatalogTest.class.getResourceAsStream("/fixtures/p02/wire-data.json"))
                .path("data")
                .path(resource)
                .deepCopy();
    }

    static List<String> resources() throws Exception {
        var result = new ArrayList<String>();
        JSON.readTree(SyncContractAndCatalogTest.class.getResourceAsStream("/fixtures/p02/wire-data.json"))
                .path("data")
                .fieldNames()
                .forEachRemaining(result::add);
        return result;
    }

    static ObjectNode fullPage(String sourceId, JsonNode data) {
        var page = JSON.createObjectNode()
                .put("mode", "full")
                .put("source_epoch", EPOCH.toString())
                .put("export_id", UUID.randomUUID().toString())
                .put("to_version", "12")
                .put("as_of", "2026-11-12T00:00:00Z");
        page.putNull("from_version");
        page.putNull("next_cursor");
        var item = page.putArray("items")
                .addObject()
                .put("source_id", sourceId)
                .put("operation", "upsert");
        item.putNull("change_version");
        item.set("data", data);
        return page;
    }

    static ObjectNode fullPage(JsonNode data) {
        return fullPage("1", data);
    }

    @Test
    void catalogMappingsAndContractHashesArePinnedAcrossRepositories() throws Exception {
        try (var input = getClass().getResourceAsStream("/contracts/ct26-resources.json")) {
            assertThat(input).as("approved resource catalog").isNotNull();
            var rows = JSON.readTree(input);
            assertThat(rows.size()).isEqualTo(27);
            assertThat(rows.findValuesAsText("resource")).doesNotHaveDuplicates()
                    .contains("units", "ethnicities", "class-officers", "course-sections");
            for (var row : rows) {
                assertThat(row.path("primaryKey").asText()).isNotBlank();
                assertThat(row.path("url").asText()).startsWith("/api/dao-tao/");
            }
        }
        assertThat(getClass().getResource("/contracts/sis-ct26.schema.json")).isNotNull();

        try (var in = getClass().getResourceAsStream("/contracts/foundation-resources.json")) {
            var resources = JSON.readTree(in);
            assertThat(resources.size()).isEqualTo(27);
            var names = new HashSet<String>();
            for (var resource : resources) {
                String name = resource.path("resource").asText();
                assertThat(names.add(name)).as(name).isTrue();
                new CtSchema(name).validate(fullPage(fixture(name)));
                if ("programs".equals(name)) {
                    var program = fixture(name);
                    assertThat(program.has("national_major_source_id")).isTrue();
                    assertThat(program.has("management_unit_source_id")).isTrue();
                    assertThat(program.has("internal_major_source_id")).isFalse();
                    program.put("internal_major_source_id", "17");
                    assertThatThrownBy(() -> new CtSchema(name).validate(fullPage(program)))
                            .isInstanceOf(IllegalArgumentException.class);
                }
            }
            assertThat(names).contains("units", "class-officers", "course-sections");
        }

        var expected = Map.of(
                "ct26-resources.json", "94b0b7c2fc7febb3f39e7fc901613132e923383e2ce5dcb3327b9347d5c826c7",
                "foundation-resources.json", "dcf7ac93faa8d4d9ccfe2a5ada8dab0a9107f3e8ccfc504089ec846e7460eebc",
                "sis-ct26.schema.json", "742e883637c786f8493d7234dc9545b3f24086ca9b701b9319f6a226f361a1c6");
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

    @Test
    void productionRegistersAll27ResourcesAndProtectsBothRoutesForEach(@TempDir Path spool) {
        new ApplicationContextRunner().withUserConfiguration(RegistrationConfig.class)
                .withPropertyValues(
                        "ct26.enabled=true",
                        "sis.ct26.source-epoch=" + EPOCH,
                        "sis.ct26.spool-directory=" + spool,
                        "sis.ct26.service-keys.ctsv=test-only",
                        "sis.ct26.service-resources.ctsv=ethnicities,staff,class-advisors")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var registered = context.getBean(CtExportService.class).bindings().stream()
                            .map(b -> b.resource().resource()).toList();
                    assertThat(registered).hasSize(27).doesNotHaveDuplicates()
                            .contains("units", "ethnicities", "students", "staff", "class-advisors", "courses",
                                    "class-officers", "course-sections")
                            .doesNotContain("internal-majors", "student-progress", "recognized-course-results");
                    var props = context.getBean(CtProviderProperties.class);
                    assertThat(props.spool().maxSlots()).isEqualTo(8);
                    assertThat(props.spool().maxBytes()).isEqualTo(536_870_912L);
                    assertThat(props.spool().ttl()).isEqualTo(Duration.ofMinutes(15));
                    assertThat(props.spool().maxCompletedReceipts()).isEqualTo(1024);
                    FilterRegistrationBean<?> filterBean = (FilterRegistrationBean<?>) context.getBean("ctServiceKeyFilter");
                    assertThat(filterBean.getUrlPatterns()).hasSize(54)
                            .doesNotContain("/api/dao-tao/nganh-noi-bo", "/api/dao-tao/nganh-noi-bo/exports/*")
                            .contains(
                                    "/api/dao-tao/don-vi", "/api/dao-tao/don-vi/exports/*",
                                    "/api/dao-tao/phan-cong-lop", "/api/dao-tao/phan-cong-lop/exports/*",
                                    "/api/dao-tao/can-bo", "/api/dao-tao/can-bo/exports/*",
                                    "/api/dao-tao/co-van-lop", "/api/dao-tao/co-van-lop/exports/*",
                                    "/api/dao-tao/sinh-vien", "/api/dao-tao/sinh-vien/exports/*",
                                    "/api/dao-tao/lop-hoc-phan", "/api/dao-tao/lop-hoc-phan/exports/*");
                    try (var in = getClass().getResourceAsStream("/contracts/ct26-resources.json")) {
                        for (var entry : JSON.readTree(in)) {
                            assertThat(registered).contains(entry.path("resource").asText());
                            var url = entry.path("url").asText();
                            assertThat(filterBean.getUrlPatterns()).contains(url, url + "/exports/*");
                        }
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                });
    }

    @Test
    void unitsRequireBooleanPresenceUtcTimestampsAndUtf16ColumnLimits() throws Exception {
        var schema = new CtSchema("units");
        var data = fixture("units");
        schema.validate(fullPage(data));
        schema.validate(fullPage(data.deepCopy().put("is_active", true).putNull("unit_name")
                .putNull("department_code").put("updated_at", "2026-11-12T01:02:03+00:00")));
        for (String field : List.of("unit_code", "department_code", "archive_status", "unit_classification")) {
            schema.validate(fullPage(data.deepCopy().put(field, "😀".repeat(64))));
            assertThatThrownBy(() -> schema.validate(fullPage(data.deepCopy().put(field, "😀".repeat(64) + "A"))))
                    .as(field).isInstanceOf(IllegalArgumentException.class);
        }
        for (var bad : List.of(
                data.deepCopy().put("is_active", "0"),
                data.deepCopy().put("is_active", 1),
                data.deepCopy().putNull("is_active"),
                data.deepCopy().putNull("unit_code"),
                data.deepCopy().put("unit_name", "😀".repeat(257)),
                data.deepCopy().put("updated_at", "2026-11-12T01:02:03+07:00"))) {
            assertThatThrownBy(() -> schema.validate(fullPage(bad))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void allValidatorsCoexistWithoutMixingResourceConstraints() throws Exception {
        var validators = new LinkedHashMap<String, CtSchema>();
        for (String resource : resources()) {
            validators.put(resource, new CtSchema(resource));
        }
        assertThat(validators).hasSize(27);
        for (var entry : validators.entrySet()) {
            var data = fixture(entry.getKey());
            entry.getValue().validate(fullPage(data));
            var invalid = fullPage(data.deepCopy().put("unexpected_field", true));
            assertThatThrownBy(() -> entry.getValue().validate(invalid))
                    .as(entry.getKey()).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new CtSchema("unregistered")).isInstanceOf(IllegalArgumentException.class);
    }

    @TestFactory
    Stream<DynamicTest> perResourceContractChecks() throws Exception {
        var definitions = JSON.readTree(getClass().getResourceAsStream("/contracts/sis-ct26.schema.json")).path("$defs");
        return resources().stream().flatMap(resource -> Stream.of(
                DynamicTest.dynamicTest(resource + ": valid, empty and nullable", () -> {
                    var validator = new CtSchema(resource);
                    var p = fullPage(fixture(resource));
                    validator.validate(p);
                    p.withArray("items").removeAll();
                    validator.validate(p);
                    var data = fixture(resource);
                    var props = definitions.path(resource + "_ct_data").path("properties");
                    for (var name : new ArrayList<>(data.properties().stream().map(Map.Entry::getKey).toList())) {
                        if (props.path(name).path("anyOf").isArray()) {
                            data.putNull(name);
                        }
                    }
                    validator.validate(fullPage(data));
                }),
                DynamicTest.dynamicTest(resource + ": missing, extra and wrong shape", () -> {
                    var validator = new CtSchema(resource);
                    var d = fixture(resource);
                    for (var key : new ArrayList<>(d.properties().stream().map(Map.Entry::getKey).toList())) {
                        var bad = d.deepCopy();
                        bad.remove(key);
                        assertThatThrownBy(() -> validator.validate(fullPage(bad)))
                                .isInstanceOf(IllegalArgumentException.class);
                    }
                    assertThatThrownBy(() -> validator.validate(fullPage(d.deepCopy().put("unexpected", 1))))
                            .isInstanceOf(IllegalArgumentException.class);
                    var bad = fullPage(d);
                    bad.put("to_version", "9223372036854775808");
                    assertThatThrownBy(() -> validator.validate(bad)).isInstanceOf(RuntimeException.class);
                }),
                DynamicTest.dynamicTest(resource + ": delta/delete/window", () -> {
                    var validator = new CtSchema(resource);
                    var p = fullPage(fixture(resource)).put("mode", "incremental").put("from_version", "10");
                    var item = (ObjectNode) p.path("items").get(0);
                    item.put("change_version", "11");
                    validator.validate(p);
                    item.put("operation", "delete").putNull("data");
                    validator.validate(p);
                    item.put("change_version", "10");
                    assertThatThrownBy(() -> validator.validate(p)).isInstanceOf(IllegalArgumentException.class);
                }),
                DynamicTest.dynamicTest(resource + ": SQL text/number boundary", () -> {
                    var props = definitions.path(resource + "_ct_data").path("properties");
                    String field = null;
                    int max = 0;
                    for (var entry : props.properties()) {
                        for (var branch : entry.getValue().path("anyOf")) {
                            if (branch.has("maxLength")) {
                                field = entry.getKey();
                                max = branch.path("maxLength").asInt();
                                break;
                            }
                        }
                    }
                    var d = fixture(resource);
                    if (field != null) {
                        d.put(field, "😀".repeat(max / 2 + 1));
                    } else {
                        String first = d.fieldNames().next();
                        d.put(first, true);
                    }
                    var validator = new CtSchema(resource);
                    assertThatThrownBy(() -> validator.validate(fullPage(d)))
                            .isInstanceOf(IllegalArgumentException.class);
                })));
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
        assertThat(Instant.parse(data.path("updated_at").textValue())).isEqualTo(date.toInstant());
        assertThat(data.path("archive_status").textValue()).isEqualTo("raw");
        assertThat(data.path("unit_classification").isNull()).isTrue();
        new CtSchema("units").validate(fullPage(data));
    }

    @Test
    void staffCodeMustBeNonNullInSchema() throws Exception {
        var validator = new CtSchema("staff");
        validator.validate(fullPage(fixture("staff")));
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
        for (var entry : List.of(
                new String[]{"curriculum-items", "replaced_course_source_id"},
                new String[]{"course-results", "equivalent_course_source_id"})) {
            var data = fixture(entry[0]);
            data.putNull(entry[1]);
            new CtSchema(entry[0]).validate(fullPage(data));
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
    void sisResourceMapperNormalizesAcademicResultsCreditRatioHalfUpWithoutRoundingOtherDecimals() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("TCTyle")).thenReturn(new BigDecimal("0.9473684210526315"));
        when(rs.getBigDecimal("TCTyle")).thenReturn(new BigDecimal("0.9473684210526315"));

        JsonNode data = SisResourceMapper.binding("academic-results").mapper().data(rs);
        assertThat(data.path("credit_ratio").asText()).isEqualTo("0.9473684211");
        new CtSchema("academic-results").validate(fullPage("627430", data));

        ResultSet other = mock(ResultSet.class);
        when(other.getObject("DiemTBHT10")).thenReturn(new BigDecimal("8.123456789012"));
        when(other.getBigDecimal("DiemTBHT10")).thenReturn(new BigDecimal("8.123456789012"));
        JsonNode otherData = SisResourceMapper.binding("academic-results").mapper().data(other);
        assertThat(otherData.path("study_average_10").asText()).isEqualTo("8.123456789012");
        assertThatThrownBy(() -> new CtSchema("academic-results").validate(fullPage("627431", otherData)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void creditRatioNormalizerHandlesBoundariesHalfUpTiesAndDeliveredHocVuSamples() {
        assertThat(CreditRatioNormalizer.normalize(null)).isNull();
        assertThat(CreditRatioNormalizer.toWireString(null)).isNull();
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("0.12345678905"))).isEqualTo("0.1234567891");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("-0.12345678905"))).isEqualTo("-0.1234567891");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("-0.00000000004"))).isEqualTo("0");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("1E-12"))).isEqualTo("0");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("1E+2"))).isEqualTo("100");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("123456789012345678.1234567890")))
                .isEqualTo("123456789012345678.1234567890");
        assertThat(CreditRatioNormalizer.toWireString(new BigDecimal("0.75"))).isEqualTo("0.75");
        assertThatThrownBy(() -> CreditRatioNormalizer.normalize(new BigDecimal("1000000000000000000")))
                .isInstanceOf(IllegalArgumentException.class);

        var samples = List.of(
                new String[]{"0", "0"},
                new String[]{"1", "1"},
                new String[]{"0.9473684210526315", "0.9473684211"},
                new String[]{"0.5789473684210527", "0.5789473684"},
                new String[]{"0.9444444444444444", "0.9444444444"},
                new String[]{"0.7777777777777778", "0.7777777778"},
                new String[]{"0.3333333333333333", "0.3333333333"},
                new String[]{"0.6666666666666666", "0.6666666667"},
                new String[]{"0.8571428571428571", "0.8571428571"},
                new String[]{"1.0526315789473684", "1.0526315789"},
                new String[]{"0.05555555555555555", "0.0555555556"});
        for (String[] pair : samples) {
            BigDecimal normalized = CreditRatioNormalizer.normalize(new BigDecimal(pair[0]));
            assertThat(normalized).isNotNull();
            assertThat(normalized.scale()).isBetween(0, CreditRatioNormalizer.MAX_SCALE);
            assertThat(normalized.precision() - normalized.scale())
                    .isLessThanOrEqualTo(CreditRatioNormalizer.MAX_INTEGER_DIGITS);
            String wire = normalized.toPlainString();
            assertThat(wire).isEqualTo(pair[1]);
            assertThat(SCHEMA_DECIMAL.matcher(wire).matches()).isTrue();
        }
    }

    @Nested
    class SyncSourceTestDatabaseGuardTests {

        @AfterEach
        void clearSystemFlag() {
            System.clearProperty("sync.test.enabled");
        }

        @Test
        void resolvePortAcceptsValidPortAndRejectsMissingOrInjectedValues() {
            assertThat(SyncSourceTestDatabase.resolvePort("61300", null)).isEqualTo("61300");
            assertThat(SyncSourceTestDatabase.resolvePort("", "61300")).isEqualTo("61300");

            assertThatThrownBy(() -> SyncSourceTestDatabase.resolvePort(null, null))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> SyncSourceTestDatabase.resolvePort("0", null))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> SyncSourceTestDatabase.resolvePort("65536", null))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> SyncSourceTestDatabase.resolvePort("61300;databaseName=sis_dev", null))
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        void guardRefusesWhenOptInFlagIsMissing() throws Exception {
            System.clearProperty("sync.test.enabled");
            var connection = mockIdentityConnection(
                    true, "sis_sync_test", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1");
            assertThatThrownBy(() -> SyncSourceTestDatabase.guard(connection))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("-Dsync.test.enabled=true");
        }

        @Test
        void guardAcceptsExactVerifiedTargetAndRefusesEverySingleInvariantMismatch() throws Exception {
            System.setProperty("sync.test.enabled", "true");

            var valid = mockIdentityConnection(
                    true, "sis_sync_test", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1");
            SyncSourceTestDatabase.guard(valid);

            assertRefused(mockIdentityConnection(false, null, null, 0, 0, 0, null, null));
            assertRefused(mockIdentityConnection(
                    true, "sis_dev", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
            assertRefused(mockIdentityConnection(
                    true, "ctsv_dev", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
            assertRefused(mockIdentityConnection(
                    true, "sis_sync_test", "MSSQLSERVER", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
            assertRefused(mockIdentityConnection(
                    true, "sis_sync_test", "DEV2022", 0, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
            assertRefused(mockIdentityConnection(
                    true, "sis_sync_test", "DEV2022", 1, 0, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
            assertRefused(mockIdentityConnection(
                    true, "sis_sync_test", "DEV2022", 1, 1, 150, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
            assertRefused(mockIdentityConnection(
                    true, "sis_sync_test", "DEV2022", 1, 1, 160, "SQL_Latin1_General_CP1_CI_AS", "ctsv-sync-test-v1"));
            assertRefused(mockIdentityConnection(
                    true, "sis_sync_test", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", null));
            assertRefused(mockIdentityConnection(
                    true, "sis_sync_test", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "wrong-marker"));
        }

        private static void assertRefused(Connection connection) {
            assertThatThrownBy(() -> SyncSourceTestDatabase.guard(connection))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("mismatch");
        }

        private static Connection mockIdentityConnection(
                boolean hasRow,
                String dbName,
                String instance,
                int isOwner,
                int isDbOwner,
                int compatLevel,
                String collation,
                String marker) throws Exception {
            var connection = mock(Connection.class);
            var statement = mock(Statement.class);
            var rows = mock(ResultSet.class);
            when(connection.createStatement()).thenReturn(statement);
            when(statement.executeQuery(anyString())).thenReturn(rows);
            when(rows.next()).thenReturn(hasRow);
            when(rows.getString(1)).thenReturn(dbName);
            when(rows.getString(2)).thenReturn(instance);
            when(rows.getInt(3)).thenReturn(isOwner);
            when(rows.getInt(4)).thenReturn(isDbOwner);
            when(rows.getInt(5)).thenReturn(compatLevel);
            when(rows.getString(6)).thenReturn(collation);
            when(rows.getString(7)).thenReturn(marker);
            return connection;
        }
    }
}
