package pbl6.daotao.sync;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ResourceRegistrationTest {
    @TestConfiguration(proxyBeanMethods=false)
    @ComponentScan(basePackageClasses=CtProviderConfiguration.class,
            excludeFilters=@ComponentScan.Filter(type=FilterType.ANNOTATION, classes=TestComponent.class))
    static class Config {
        @Bean DataSource dataSource(){return mock(DataSource.class);}
        @Bean com.fasterxml.jackson.databind.ObjectMapper objectMapper(){return new com.fasterxml.jackson.databind.ObjectMapper();}
    }

    @Test void productionRegistersAll24ResourcesAndProtectsBothRoutesForEach() throws Exception {
        Path spool=Files.createTempDirectory("p02-resource-registration-");
        new ApplicationContextRunner().withUserConfiguration(Config.class)
            .withPropertyValues("ct26.enabled=true", "sis.ct26.source-epoch=11111111-1111-4111-8111-111111111111",
                "sis.ct26.spool-directory="+spool, "sis.ct26.service-keys.ctsv=test-only",
                "sis.ct26.service-resources.ctsv=ethnicities,staff,class-advisors")
            .run(context->{
                assertThat(context).hasNotFailed();
                var resources=context.getBeansOfType(CtBinding.class).values().stream().map(b->b.resource().resource()).toList();
                assertThat(resources).hasSize(24).doesNotHaveDuplicates()
                    .contains("ethnicities","students","staff","class-advisors","courses","class-officers")
                    .contains("units").doesNotContain("internal-majors","student-progress","recognized-course-results");
                var props=context.getBean(CtProviderProperties.class);
                assertThat(props.spool().maxSlots()).isEqualTo(8);
                assertThat(props.spool().maxBytes()).isEqualTo(536_870_912L);
                assertThat(props.spool().ttl()).isEqualTo(Duration.ofMinutes(15));
                assertThat(props.spool().maxCompletedReceipts()).isEqualTo(1024);
                FilterRegistrationBean<?> filterBean=(FilterRegistrationBean<?>) context.getBean("ctServiceKeyFilter");
                assertThat(filterBean.getUrlPatterns()).hasSize(48)
                    .doesNotContain("/api/dao-tao/nganh-noi-bo", "/api/dao-tao/nganh-noi-bo/exports/*")
                    .contains(
                        "/api/dao-tao/phan-cong-lop","/api/dao-tao/phan-cong-lop/exports/*",
                        "/api/dao-tao/can-bo","/api/dao-tao/can-bo/exports/*",
                        "/api/dao-tao/co-van-lop","/api/dao-tao/co-van-lop/exports/*",
                        "/api/dao-tao/sinh-vien","/api/dao-tao/sinh-vien/exports/*")
                    .contains("/api/dao-tao/don-vi","/api/dao-tao/don-vi/exports/*");
                try (var in = getClass().getResourceAsStream("/contracts/ct26-resources.json")) {
                    for (var entry : new com.fasterxml.jackson.databind.ObjectMapper().readTree(in)) {
                        assertThat(resources).contains(entry.path("resource").asText());
                        var url = entry.path("url").asText();
                        assertThat(filterBean.getUrlPatterns()).contains(url, url + "/exports/*");
                    }
                } catch (java.io.IOException e) {
                    throw new AssertionError(e);
                }
            });
    }
}
