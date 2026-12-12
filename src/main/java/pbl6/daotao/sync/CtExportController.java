package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = "ct26.enabled", havingValue = "true")
public class CtExportController {

    private final CtExportService service;

    public CtExportController(CtExportService service) {
        this.service = service;
    }

    @GetMapping(value = "/api/dao-tao/{tenTaiNguyen}", produces = "application/json")
    public ResponseEntity<ObjectNode> export(HttpServletRequest request) throws IOException {
        if (service.binding(request.getRequestURI()) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        String caller = requireCaller(request);
        // Inspect body BEFORE getParameterMap() so servlet containers never consume body into parameterMap.
        boolean hasBody = hasRequestBody(request);
        ObjectNode body = service.export(
                request.getRequestURI(),
                request.getParameterMap(),
                hasBody,
                caller);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(body);
    }

    @PostMapping(value = "/api/dao-tao/{tenTaiNguyen}/exports/{exportId}/complete", produces = "application/json")
    public ResponseEntity<ObjectNode> complete(
            @PathVariable("tenTaiNguyen") String tenTaiNguyen,
            @PathVariable("exportId") String exportId,
            HttpServletRequest request) throws IOException {
        String basePath = "/api/dao-tao/" + tenTaiNguyen;
        if (service.binding(basePath) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        String caller = requireCaller(request);
        // Check body BEFORE getParameterMap() so POST application/x-www-form-urlencoded body cannot sneak in as params.
        boolean hasBody = hasRequestBody(request);
        if (hasBody) {
            throw CtApiException.invalidParameter("body");
        }
        ObjectNode body = service.complete(
                basePath,
                exportId,
                request.getParameterMap(),
                false,
                caller);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(body);
    }

    private static boolean hasRequestBody(HttpServletRequest request) throws IOException {
        return request.getContentLengthLong() > 0 || request.getInputStream().read() != -1;
    }

    private static String requireCaller(HttpServletRequest request) {
        String caller = (String) request.getAttribute("ct26.caller");
        if (caller == null || caller.isBlank()) {
            throw new CtApiException(401, "INVALID_SERVICE_KEY");
        }
        return caller;
    }
}
