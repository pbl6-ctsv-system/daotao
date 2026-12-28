package pbl6.daotao;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class DeployProfileTest {
    private static final String SQL = "jdbc:sqlserver://sqlserver:1433;databaseName=sis_demo;"
            + "encrypt=true;trustServerCertificate=false;trustStore=/run/ctsv/sql-trust.p12;trustStoreType=PKCS12";

    private ApplicationContextRunner deployment(Map<String, Object> env) {
        return new ApplicationContextRunner()
                .withUserConfiguration(ProviderDeployment.class)
                .withPropertyValues("spring.profiles.active=deploy")
                .withInitializer(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new SystemEnvironmentPropertySource("systemEnvironment", env)))
                .withInitializer(new ConfigDataApplicationContextInitializer());
    }

    private static Map<String, Object> settings() {
        var env = new HashMap<String, Object>();
        env.put("SPRING_DATASOURCE_URL", SQL);
        env.put("SPRING_DATASOURCE_USERNAME", "sis_runtime");
        env.put("SPRING_DATASOURCE_PASSWORD", "example");
        env.put("SQL_TRUST_PASSWORD", "example-ca");
        env.put("SERVER_PORT", "9443");
        env.put("SERVER_SSL_ENABLED", "true");
        env.put("SERVER_SSL_CERTIFICATE", "file:/run/ctsv/daotao-api.crt");
        env.put("SERVER_SSL_CERTIFICATEPRIVATEKEY", "file:/run/ctsv/daotao-api.key");
        env.put("CT26_ENABLED", "true");
        env.put("SIS_CT26_SPOOLDIRECTORY", "/state/spool");
        env.put("SIS_SOURCE_EPOCH", "12d54784-7370-48a2-9987-98d13e682dcd");
        env.put("SIS_CT26_SERVICEKEYS_CTSV", "example-service");
        env.put("SIS_CT26_SERVICERESOURCES_CTSV", "units,ethnicities");
        return env;
    }

    private static Stream<String> requiredSettings() {
        return settings().keySet().stream();
    }

    @ParameterizedTest
    @MethodSource("requiredSettings")
    void missingSettingsFailBeforeCreatingDataSource(String name) {
        var env = settings();
        env.remove(name);
        rejectBeforeConnecting(env);
    }

    @Test
    void cannotDisableTlsOrUseAnotherDatabaseOrElevatePermissions() {
        var env = settings();
        env.put("SPRING_DATASOURCE_URL", SQL.replace("encrypt=true", "encrypt=false"));
        rejectBeforeConnecting(env);
        env.put("SPRING_DATASOURCE_URL", SQL.replace("sis_demo", "ctsv_demo"));
        rejectBeforeConnecting(env);
        env.put("SPRING_DATASOURCE_URL", SQL);
        env.put("SPRING_DATASOURCE_USERNAME", "sis_migrate");
        rejectBeforeConnecting(env);
    }

    private void rejectBeforeConnecting(Map<String, Object> env) {
        deployment(env)
                .withBean(DataSource.class, () -> { throw new AssertionError("Touched database"); })
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageStartingWith("Invalid SIS deployment")
                            .hasMessageNotContaining("example");
                });
    }

    @Test
    void deployOptsIntoPersistenceWithTrustStoreAndWithoutMigration() {
        deployment(settings()).run(context -> {
            assertThat(context).hasNotFailed();
            var env = context.getEnvironment();
            assertThat(env.getProperty("spring.autoconfigure.exclude")).isEmpty();
            assertThat(env.getProperty("spring.flyway.enabled")).isEqualTo("false");
            assertThat(env.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
            assertThat(env.getProperty("spring.datasource.hikari.data-source-properties.trustStorePassword"))
                    .isEqualTo("example-ca");
        });
    }
}
