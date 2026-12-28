package pbl6.daotao;

import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import pbl6.daotao.sync.CtCatalog;
import pbl6.daotao.sync.CtProviderProperties;

@Configuration(proxyBeanMethods = false)
@Profile("deploy")
class ProviderDeployment {
    // Only Docker Local Integration runs SIS. Reject a different endpoint before opening the pool.
    private static final String TARGET = "jdbc:sqlserver://sqlserver:1433;databaseName=sis_demo;"
            + "encrypt=true;trustServerCertificate=false;trustStore=/run/ctsv/sql-trust.p12;trustStoreType=PKCS12";

    @Bean
    static BeanFactoryPostProcessor requireIntegrationSettings(Environment env) {
        return factory -> {
            try {
                Binder binder = Binder.get(env);
                require(Set.of(env.getActiveProfiles()).equals(Set.of("deploy")));
                require(TARGET.equals(env.getProperty("spring.datasource.url")));
                require("sis_runtime".equals(env.getProperty("spring.datasource.username")));
                require(!env.getRequiredProperty("spring.datasource.password").isBlank());
                require(!env.getRequiredProperty("SQL_TRUST_PASSWORD").isBlank());
                require("validate".equals(env.getProperty("spring.jpa.hibernate.ddl-auto")));
                require("false".equals(env.getProperty("spring.flyway.enabled")));
                require("9443".equals(env.getProperty("server.port")));
                require("true".equals(env.getProperty("server.ssl.enabled")));
                require("true".equals(env.getProperty("ct26.enabled")));
                require(!env.getRequiredProperty("server.ssl.certificate").isBlank());
                require(!binder.bind("server.ssl.certificate-private-key", String.class).get().isBlank());
                var ct = binder.bind("sis.ct26", CtProviderProperties.class).get();
                UUID epoch = UUID.fromString(env.getRequiredProperty("SIS_SOURCE_EPOCH"));
                require(ct.sourceEpoch() == null || epoch.equals(ct.sourceEpoch()));
                require("/state/spool".equals(ct.spoolDirectory().toString().replace('\\', '/')));
                require(ct.serviceKeys().keySet().equals(Set.of("ctsv")));
                require(ct.serviceResources().keySet().equals(Set.of("ctsv")));
                var resources = ct.serviceResources().get("ctsv");
                require(!resources.isEmpty());
                resources.forEach(new CtCatalog()::resource);
            } catch (RuntimeException invalid) {
                // Binding failures can include credentials. Never propagate the input values.
                throw new IllegalStateException("Invalid SIS deployment settings");
            }
        };
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new IllegalArgumentException();
        }
    }
}
