package pbl6.daotao.sync;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice(assignableTypes = CtExportController.class)
public class CtProblemHandler {

    static Map<String, Object> problem(int status, String code, String field, String path) {
        var body = new LinkedHashMap<String, Object>();
        body.put("type", "urn:problem:sis:" + code.toLowerCase(Locale.ROOT).replace('_', '-'));
        body.put("title", HttpStatus.valueOf(status).getReasonPhrase());
        body.put("status", status);
        body.put("detail", "Không thể xử lý yêu cầu đồng bộ.");
        body.put("instance", path);
        body.put("code", code);
        body.put("traceId", UUID.randomUUID().toString());
        if (field != null) {
            body.put("errors", List.of(Map.of("field", field, "code", code, "message", "Giá trị không hợp lệ.")));
        }
        return body;
    }

    @ExceptionHandler(CtApiException.class)
    ResponseEntity<Map<String, Object>> problem(CtApiException e, HttpServletRequest r) {
        return ResponseEntity.status(e.status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .header("Cache-Control", "no-store")
                .body(problem(e.status, e.code, e.field, r.getRequestURI()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Void> missing(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .header("Cache-Control", "no-store")
                .build();
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> sanitized(Exception e, HttpServletRequest r) {
        return ResponseEntity.status(503)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .header("Cache-Control", "no-store")
                .body(problem(503, "SOURCE_UNAVAILABLE", null, r.getRequestURI()));
    }
}
