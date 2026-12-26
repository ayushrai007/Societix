package com.societix.platform.error;

import com.societix.platform.BadRequestException;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.web.StaleVersionException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

/**
 * Turns every exception that reaches MVC into problem+json with a {@link ProblemCode} and a trace ID
 * (docs/api/conventions.md section 5). Module advice classes take precedence for their own
 * controllers; this one runs last.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class GlobalExceptionHandler {

    private static final Logger logger = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ProblemResponse> validation(MethodArgumentNotValidException exception, HttpServletRequest request) {
        List<ProblemResponse.FieldError> errors = exception.getBindingResult().getFieldErrors().stream()
                .sorted(Comparator.comparing(org.springframework.validation.FieldError::getField))
                .map(error -> new ProblemResponse.FieldError(error.getField(), error.getDefaultMessage()))
                .toList();
        return ProblemResponse.entity(ProblemCode.VALIDATION, null, null, "Request validation failed", request, errors);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<ProblemResponse> methodValidation(
            ConstraintViolationException exception, HttpServletRequest request) {
        List<ProblemResponse.FieldError> errors = exception.getConstraintViolations().stream()
                .map(violation -> new ProblemResponse.FieldError(
                        violation.getPropertyPath().toString(), violation.getMessage()))
                .sorted(Comparator.comparing(ProblemResponse.FieldError::field))
                .toList();
        return ProblemResponse.entity(ProblemCode.VALIDATION, null, null, "Request validation failed", request, errors);
    }

    /** Unparsable JSON, a wrong value type, or a field the endpoint does not define (rejected, SOC-50). */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProblemResponse> unreadable(HttpMessageNotReadableException exception, HttpServletRequest request) {
        Throwable cause = exception.getMostSpecificCause();
        if (cause instanceof UnrecognizedPropertyException unknown) {
            String field = path(unknown);
            return ProblemResponse.entity(
                    ProblemCode.VALIDATION,
                    null,
                    null,
                    "The request body has a field this endpoint does not accept",
                    request,
                    List.of(new ProblemResponse.FieldError(field, "unknown field")));
        }
        if (cause instanceof DatabindException binding && !binding.getPath().isEmpty()) {
            return ProblemResponse.entity(
                    ProblemCode.VALIDATION,
                    null,
                    null,
                    "The request body has a value of the wrong type",
                    request,
                    List.of(new ProblemResponse.FieldError(path(binding), "invalid value")));
        }
        return ProblemResponse.entity(
                ProblemCode.VALIDATION, null, null, "The request body is not valid JSON", request);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<ProblemResponse> missingHeader(MissingRequestHeaderException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.VALIDATION,
                null,
                null,
                "Required header " + exception.getHeaderName() + " is missing",
                request,
                List.of(new ProblemResponse.FieldError(exception.getHeaderName(), "required")));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<ProblemResponse> missingParameter(
            MissingServletRequestParameterException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.VALIDATION,
                null,
                null,
                "Required parameter " + exception.getParameterName() + " is missing",
                request,
                List.of(new ProblemResponse.FieldError(exception.getParameterName(), "required")));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ProblemResponse> typeMismatch(MethodArgumentTypeMismatchException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.VALIDATION,
                null,
                null,
                "Parameter " + exception.getName() + " has an invalid value",
                request,
                List.of(new ProblemResponse.FieldError(exception.getName(), "invalid value")));
    }

    @ExceptionHandler(UnauthenticatedException.class)
    ResponseEntity<ProblemResponse> unauthenticated(HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.UNAUTHENTICATED, null, null, "Admin authentication is required", request);
    }

    @ExceptionHandler(ForbiddenException.class)
    ResponseEntity<ProblemResponse> forbidden(HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.FORBIDDEN, null, null, "Platform admin permission is required", request);
    }

    /** Method security refusals keep their 403 instead of falling through to the 500 handler. */
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ProblemResponse> accessDenied(HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.FORBIDDEN, null, null, "The authenticated account is not currently authorized", request);
    }

    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ProblemResponse> authentication(HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.UNAUTHENTICATED, null, null, "A valid Firebase bearer token is required", request);
    }

    @ExceptionHandler(BadRequestException.class)
    ResponseEntity<ProblemResponse> badRequest(BadRequestException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.VALIDATION, exception.suffix(), exception.title(), exception.getMessage(), request);
    }

    /** A multipart upload over Spring's limit, such as an import file (SOC-200). */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ProblemResponse> uploadTooLarge(HttpServletRequest request) {
        return ProblemResponse.entity(
                ProblemCode.PAYLOAD_TOO_LARGE, null, null, "The uploaded file is too large", request);
    }

    @ExceptionHandler(StaleVersionException.class)
    ResponseEntity<ProblemResponse> staleVersion(StaleVersionException exception, HttpServletRequest request) {
        return ProblemResponse.entity(ProblemCode.STALE_VERSION, null, null, exception.getMessage(), request);
    }

    @ExceptionHandler(IdempotentCommands.ConflictException.class)
    ResponseEntity<ProblemResponse> idempotencyConflict(
            IdempotentCommands.ConflictException exception, HttpServletRequest request) {
        return ProblemResponse.entity(exception.code(), null, null, exception.getMessage(), request);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ProblemResponse> responseStatus(ResponseStatusException exception, HttpServletRequest request) {
        int status = exception.getStatusCode().value();
        HttpStatus httpStatus = HttpStatus.resolve(status);
        String title = httpStatus == null ? "Request failed" : httpStatus.getReasonPhrase();
        String detail = exception.getReason() == null ? title : exception.getReason();
        return problemFor(status, title, detail, request);
    }

    /**
     * Anything else. Framework errors that carry their own status (unknown path, wrong method, media
     * type) keep it; every other exception is {@code 500 SOC-500-INTERNAL} with no stack trace, SQL or
     * personal data in the body.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemResponse> unexpected(Exception exception, HttpServletRequest request) {
        if (exception instanceof ErrorResponse framework) {
            int status = framework.getStatusCode().value();
            HttpStatus httpStatus = HttpStatus.resolve(status);
            String title = httpStatus == null ? "Request failed" : httpStatus.getReasonPhrase();
            String detail = framework.getBody().getDetail() == null ? title : framework.getBody().getDetail();
            return problemFor(status, title, detail, request);
        }
        logger.atError()
                .setCause(exception)
                .addKeyValue("traceId", TraceId.of(request))
                .log("Unhandled exception");
        return ProblemResponse.entity(
                ProblemCode.INTERNAL, null, null, "An unexpected error occurred", request);
    }

    private static ResponseEntity<ProblemResponse> problemFor(
            int status, String title, String detail, HttpServletRequest request) {
        ProblemCode code = ProblemCode.forStatus(status);
        if (code.status() == status) {
            return ProblemResponse.entity(code, null, title, detail, request);
        }
        // A status without a catalogue entry keeps its real status (DNC-05) with the closest code.
        return ResponseEntity.status(status)
                .contentType(ProblemResponse.MEDIA_TYPE)
                .body(new ProblemResponse(
                        code.type(),
                        title,
                        status,
                        detail,
                        request.getRequestURI(),
                        "SOC-" + status + "-REQUEST",
                        TraceId.of(request),
                        List.of()));
    }

    private static String path(DatabindException exception) {
        return exception.getPath().stream()
                .map(reference -> reference.getPropertyName() != null
                        ? reference.getPropertyName()
                        : "[" + reference.getIndex() + "]")
                .collect(Collectors.joining("."))
                .replace(".[", "[");
    }
}
