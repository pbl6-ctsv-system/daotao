package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ct26.enabled", havingValue = "true")
@EnableConfigurationProperties(CtProviderProperties.class)
public class CtProviderConfiguration {

    private static final Pattern STRICT_CT26_PATH = Pattern.compile(
            "^(/api/dao-tao/[a-z0-9-]+)(?:/exports/([^/]+)/complete)?$");

    @Bean
    CtSnapshotReader ctSnapshotReader(DataSource ds, CtProviderProperties p, Environment e) {
        return new CtSnapshotReader(ds, epoch(p, e), Clock.systemUTC());
    }

    private static UUID epoch(CtProviderProperties p, Environment e) {
        return p.sourceEpoch() != null ? p.sourceEpoch() : UUID.fromString(e.getRequiredProperty("SIS_SOURCE_EPOCH"));
    }

    @Bean(destroyMethod = "close")
    DiskExportStore ctDiskStore(CtProviderProperties p) {
        if (p.spoolDirectory() == null) {
            throw new IllegalArgumentException("Private CT spool directory required");
        }
        CtProviderProperties.Spool spool = p.spool();
        return new DiskExportStore(
                p.spoolDirectory(),
                Clock.systemUTC(),
                spool.maxSlots(),
                spool.maxBytes(),
                spool.ttl(),
                spool.maxCompletedReceipts());
    }

    @Bean
    CtExportService ctExportService(
            CtSnapshotReader reader,
            DiskExportStore store,
            CtProviderProperties p,
            Environment e) {
        return new CtExportService(SisResourceMapper.allBindings(), reader, store, epoch(p, e));
    }

    @Bean
    FilterRegistrationBean<OncePerRequestFilter> ctServiceKeyFilter(
            CtExportService service,
            CtProviderProperties p,
            ObjectMapper mapper) {
        return createServiceKeyFilter(service.bindings(), p, mapper);
    }

    FilterRegistrationBean<OncePerRequestFilter> createServiceKeyFilter(
            Collection<CtCatalog.Binding> bindings,
            CtProviderProperties p,
            ObjectMapper mapper) {
        var resourceByBasePath = new LinkedHashMap<String, String>();
        var patterns = new ArrayList<String>(bindings.size() * 2);
        for (CtCatalog.Binding b : bindings) {
            String url = b.resource().url();
            resourceByBasePath.put(url, b.resource().resource());
            patterns.add(url);
            patterns.add(url + "/exports/*");
        }

        var filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                    throws ServletException, IOException {
                String uri = req.getRequestURI();
                String basePath = findRegisteredBasePath(uri, resourceByBasePath.keySet());
                if (basePath == null) {
                    chain.doFilter(req, res);
                    return;
                }

                String caller = authenticateCaller(req, p);
                if (caller == null) {
                    writeProblem(res, mapper, 401, "INVALID_SERVICE_KEY", null, uri);
                    return;
                }
                String resource = resourceByBasePath.get(basePath);
                if (!p.serviceResources().getOrDefault(caller, Set.of()).contains(resource)) {
                    writeProblem(res, mapper, 403, "SERVICE_FORBIDDEN", null, uri);
                    return;
                }
                if (!isValidNormalizedPath(uri, basePath)) {
                    writeProblem(res, mapper, 400, "INVALID_PARAMETER", "path", uri);
                    return;
                }

                req.setAttribute("ct26.caller", caller);
                res.setHeader("Cache-Control", "no-store");
                chain.doFilter(req, res);
            }
        };
        var result = new FilterRegistrationBean<OncePerRequestFilter>(filter);
        result.setEnabled(!bindings.isEmpty());
        result.setUrlPatterns(patterns);
        return result;
    }

    private static String findRegisteredBasePath(String uri, Set<String> basePaths) {
        if (uri == null) {
            return null;
        }
        for (String base : basePaths) {
            if (uri.equals(base) || uri.startsWith(base + "/") || uri.startsWith(base + ";")) {
                return base;
            }
        }
        return null;
    }

    private static boolean isValidNormalizedPath(String uri, String expectedBasePath) {
        if (uri == null || uri.contains(";") || uri.contains("..") || uri.contains("//")) {
            return false;
        }
        var matcher = STRICT_CT26_PATH.matcher(uri);
        return matcher.matches() && expectedBasePath.equals(matcher.group(1));
    }

    private static String authenticateCaller(HttpServletRequest req, CtProviderProperties p) {
        var headers = Collections.list(req.getHeaders("X-Service-Key"));
        String supplied = headers.size() == 1 ? headers.getFirst() : null;
        if (supplied == null) {
            return null;
        }
        byte[] suppliedBytes = supplied.getBytes(StandardCharsets.UTF_8);
        String caller = null;
        for (var entry : p.serviceKeys().entrySet()) {
            if (MessageDigest.isEqual(suppliedBytes, entry.getValue().getBytes(StandardCharsets.UTF_8))) {
                caller = entry.getKey();
            }
        }
        return caller;
    }

    private static void writeProblem(
            HttpServletResponse res,
            ObjectMapper mapper,
            int status,
            String code,
            String field,
            String uri) throws IOException {
        res.setStatus(status);
        res.setContentType("application/problem+json");
        res.setHeader("Cache-Control", "no-store");
        mapper.writeValue(res.getOutputStream(), CtProblemHandler.problem(status, code, field, uri));
    }
}
