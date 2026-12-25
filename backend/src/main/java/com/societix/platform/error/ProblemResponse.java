package com.societix.platform.error;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** RFC 9457 problem body. {@code code} comes from {@link ProblemCode}; {@code traceId} finds the logs. */
public record ProblemResponse(
        String type,
        String title,
        int status,
        String detail,
        String instance,
        String code,
        String traceId,
        List<FieldError> errors) {

    public record FieldError(String field, String message) {}

    public static final MediaType MEDIA_TYPE = MediaType.APPLICATION_PROBLEM_JSON;

    public static ProblemResponse of(
            ProblemCode code, String suffix, String title, String detail, HttpServletRequest request,
            List<FieldError> errors) {
        return new ProblemResponse(
                code.type(),
                title == null ? code.title() : title,
                code.status(),
                detail,
                request == null ? null : request.getRequestURI(),
                code.code(suffix),
                TraceId.of(request),
                errors == null ? List.of() : List.copyOf(errors));
    }

    /** A problem+json response with the code's HTTP status. */
    public static ResponseEntity<ProblemResponse> entity(
            ProblemCode code, String suffix, String title, String detail, HttpServletRequest request) {
        return entity(code, suffix, title, detail, request, List.of());
    }

    public static ResponseEntity<ProblemResponse> entity(
            ProblemCode code, String suffix, String title, String detail, HttpServletRequest request,
            List<FieldError> errors) {
        return ResponseEntity.status(code.status())
                .contentType(MEDIA_TYPE)
                .body(of(code, suffix, title, detail, request, errors));
    }
}
