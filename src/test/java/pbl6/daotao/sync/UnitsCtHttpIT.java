package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** Real loopback HTTP, production controller, service-key filter and SQL Server CT on sis_sync_test. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ct26.enabled=true", "server.address=127.0.0.1", "sis.ct26.spool.max-slots=2"})
@ActiveProfiles("test")
@DirtiesContext
class UnitsCtHttpIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID EPOCH = UUID.randomUUID();
    private static final String KEY = UUID.randomUUID().toString();
    private static final String DENIED = UUID.randomUUID().toString();
    @TempDir static Path temp;
    @LocalServerPort int port;
    @Autowired DiskExportStore store;

    @TestConfiguration(proxyBeanMethods = false)
    static class GuardedDatabase {
        @Bean DataSource testDataSource() throws SQLException {
            return SyncSourceTestDatabase.dataSource();
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry props) {
        props.add("sis.ct26.source-epoch", EPOCH::toString);
        props.add("sis.ct26.spool-directory", () -> temp.resolve("spool").toString());
        props.add("sis.ct26.service-keys.ctsv", () -> KEY);
        props.add("sis.ct26.service-keys.denied", () -> DENIED);
        props.add("sis.ct26.service-resources.ctsv", () -> "units");
        props.add("sis.ct26.service-resources.denied", () -> "students");
    }

    @BeforeEach
    void resetFixtures() throws Exception {
        SyncSourceTestDatabase.prepareCleanLatestSchema();
        assertThat(store.active()).isZero();
    }

    @Test
    void fullReplayCompletionInactiveRawUpdateDeleteAndLineage() throws Exception {
        execute("INSERT dbo.DonVi(MaDV,TenDV,LuuTru,IsUs,dang_hoat_dong) VALUES"
                + "(N'S1',N'Đơn vị',N'raw',N'A',0),(N'S2',NULL,NULL,NULL,1)");
        try (var client = HttpClient.newHttpClient()) {
            request(client, "", null, 401);
            request(client, "", "invalid", 401);
            request(client, "", DENIED, 403);
            request(client, "?limit=501", KEY, 400);
            request(client, "?limit=1&limit=1", KEY, 400);
            request(client, "?bad=1", KEY, 400);
            var first = request(client, "?limit=1", KEY, 200);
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
            var last = request(client, cursor, KEY, 200);
            assertThat(last.at("/items/0/data/is_active").booleanValue()).isTrue();
            assertThat(last.at("/items/0/data/department_code").isNull()).isTrue();
            assertThat(request(client, cursor, KEY, 200)).isEqualTo(last);
            String complete = completion(first);
            request(client, complete, null, 401);
            request(client, complete, DENIED, 403);
            assertThat(store.active()).isOne();
            assertThat(request(client, complete, KEY, 200).path("released").booleanValue()).isTrue();
            assertThat(request(client, complete, KEY, 200).path("status").asText()).isEqualTo("already_completed");
            var delta = request(client, since, KEY, 200);
            assertThat(delta.path("items")).hasSize(2);
            assertThat(delta.at("/items/0/data/archive_status").asText()).isEqualTo("new");
            assertThat(delta.at("/items/0/data/is_active").booleanValue()).isFalse();
            assertThat(delta.at("/items/1/operation").asText()).isEqualTo("delete");
            assertThat(delta.at("/items/1/source_id")).isEqualTo(last.at("/items/0/source_id"));
            assertThat(delta.at("/items/1/data").isNull()).isTrue();
            var empty = request(client, "?since_version=" + delta.path("to_version").asText()
                    + "&source_epoch=" + EPOCH, KEY, 200);
            assertThat(empty.path("items").size()).isZero();
            assertThat(request(client, since.replace(EPOCH.toString(), UUID.randomUUID().toString()), KEY, 409)
                    .path("code").textValue()).isEqualTo("SOURCE_EPOCH_CHANGED");
            assertThat(request(client, "?since_version=" + Long.MAX_VALUE + "&source_epoch=" + EPOCH, KEY, 409)
                    .path("code").textValue()).isEqualTo("SOURCE_LINEAGE_INVALID");
            assertThat(store.active()).isZero();
        }
    }

    @Test
    void sharedSpoolHonoursRowByteAndSlotLimitsWithoutTruncation() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            String since = "?since_version=" + request(client, "", KEY, 200).path("to_version").asText()
                    + "&source_epoch=" + EPOCH;
            execute("""
                    INSERT dbo.DonVi(MaDV)
                    SELECT TOP (10000) CONCAT(N'U',ROW_NUMBER() OVER(ORDER BY (SELECT NULL)))
                    FROM sys.all_objects a CROSS JOIN sys.all_objects b
                    """);
            var full = request(client, "?limit=500", KEY, 200);
            var delta = request(client, since + "&limit=500", KEY, 200);
            assertThat(request(client, "", KEY, 503).path("code").asText()).isEqualTo("EXPORT_CAPACITY_EXCEEDED");
            for (var page : new JsonNode[]{full, delta}) {
                int count = page.path("items").size();
                while (!page.path("next_cursor").isNull()) {
                    page = request(client, "?cursor=" + page.path("next_cursor").asText(), KEY, 200);
                    count += page.path("items").size();
                }
                assertThat(count).isEqualTo(10_000);
                request(client, completion(page), KEY, 200);
            }
            execute("INSERT dbo.DonVi(MaDV) VALUES(N'OVERFLOW')");
            assertThat(request(client, "", KEY, 503).path("code").asText()).isEqualTo("EXPORT_LIMIT_EXCEEDED");
            assertThat(request(client, since, KEY, 503).path("code").asText()).isEqualTo("EXPORT_LIMIT_EXCEEDED");
            execute("DELETE dbo.DonVi WHERE MaDV=N'OVERFLOW'");
            execute("UPDATE dbo.DonVi SET TenDV=REPLICATE(N'ệ',512)");
            assertThat(request(client, "", KEY, 503).path("code").asText()).isEqualTo("EXPORT_LIMIT_EXCEEDED");
            assertThat(store.active()).isZero();
            assertThat(store.bytes()).isZero();
        }
    }

    private static void execute(String sql) throws SQLException {
        try (var c = SyncSourceTestDatabase.open(); var statement = c.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static String completion(JsonNode page) {
        return "/exports/" + page.path("export_id").asText() + "/complete?source_epoch=" + EPOCH;
    }

    private JsonNode request(HttpClient client, String suffix, String key, int expected) throws Exception {
        var url = URI.create("http://127.0.0.1:" + port + "/api/dao-tao/don-vi" + suffix);
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(60));
        if (key != null) request.header("X-Service-Key", key);
        boolean post = suffix.startsWith("/exports/");
        if (post) request.POST(HttpRequest.BodyPublishers.noBody());
        var result = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).as("units %s", post ? "completion" : "export").isEqualTo(expected);
        assertThat(result.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(result.body()).doesNotContain(KEY, DENIED);
        var json = JSON.readTree(result.body());
        if (expected == 200 && !post) new CtSchema("units").validate(json);
        return json;
    }
}
