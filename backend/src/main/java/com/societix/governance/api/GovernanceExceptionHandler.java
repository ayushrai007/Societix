package com.societix.governance.api;

import com.societix.governance.domain.GovernanceException;
import com.societix.governance.domain.GovernanceRequestException;
import com.societix.governance.domain.MeetingConflictException;
import com.societix.governance.domain.MeetingNotFoundException;
import com.societix.governance.domain.NoticePeriodViolationException;
import com.societix.governance.domain.NoticePolicyRequiredException;
import com.societix.platform.error.ProblemResponse;
import com.societix.platform.error.TraceId;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps governance errors to problem+json. Details name the rule broken, never personal data. */
@Order(0)
@RestControllerAdvice(assignableTypes = {
        MeetingController.class, NoticePolicyController.class, ReceivedNoticeController.class, LiveQuorumController.class,
        CommitteeTermController.class, CommitteeHandoverController.class, CommitteeController.class,
        NoticeController.class, MyNoticeController.class, MinutesController.class, MinutesConfirmersController.class})
public class GovernanceExceptionHandler {

    @ExceptionHandler(GovernanceException.class)
    ResponseEntity<ProblemResponse> governance(GovernanceException exception, HttpServletRequest request) {
        return switch (exception.kind()) {
            case INVALID -> problem(400, "Invalid governance request", exception.getMessage(), "SOC-400-GOVERNANCE", request);
            case FORBIDDEN -> problem(403, "Forbidden", exception.getMessage(), "SOC-403-GOVERNANCE", request);
            case NOT_FOUND -> problem(404, "Not found", exception.getMessage(), "SOC-404-GOVERNANCE", request);
            case CONFLICT -> problem(409, "Governance conflict", exception.getMessage(), "SOC-409-GOVERNANCE", request);
        };
    }

    @ExceptionHandler(GovernanceRequestException.class)
    ResponseEntity<ProblemResponse> badRequest(GovernanceRequestException exception, HttpServletRequest request) {
        return problem(400, "Invalid governance request", exception.getMessage(), "SOC-400-GOVERNANCE", request);
    }

    @ExceptionHandler(MeetingNotFoundException.class)
    ResponseEntity<ProblemResponse> notFound(MeetingNotFoundException exception, HttpServletRequest request) {
        return problem(404, "Meeting not found", exception.getMessage(), "SOC-404-MEETING", request);
    }

    @ExceptionHandler(MeetingConflictException.class)
    ResponseEntity<ProblemResponse> conflict(MeetingConflictException exception, HttpServletRequest request) {
        return problem(409, "Meeting conflict", exception.getMessage(), "SOC-409-MEETING", request);
    }

    @ExceptionHandler(NoticePeriodViolationException.class)
    ResponseEntity<ProblemResponse> noticePeriod(
            NoticePeriodViolationException exception, HttpServletRequest request) {
        return problem(
                422, "Notice period not met", exception.getMessage(), "SOC-422-NOTICE-PERIOD", request);
    }

    @ExceptionHandler(NoticePolicyRequiredException.class)
    ResponseEntity<ProblemResponse> noticePolicyRequired(
            NoticePolicyRequiredException exception, HttpServletRequest request) {
        return problem(
                422,
                "Notice policy not configured",
                exception.getMessage(),
                "SOC-422-NOTICE-POLICY-REQUIRED",
                request);
    }

    private ResponseEntity<ProblemResponse> problem(
            int status, String title, String detail, String code, HttpServletRequest request) {
        ProblemResponse body = new ProblemResponse(
                "https://errors.societix.dev/" + code.toLowerCase(),
                title,
                status,
                detail,
                request.getRequestURI(),
                code,
                TraceId.of(request),
                List.of());
        return ResponseEntity.status(status)
                .contentType(MediaType.valueOf("application/problem+json"))
                .body(body);
    }
}
