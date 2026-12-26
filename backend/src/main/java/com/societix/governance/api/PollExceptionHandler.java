package com.societix.governance.api;

import com.societix.governance.domain.PollException;
import com.societix.platform.error.ProblemResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Poll failures as catalogue codes with the {@code POLL} suffix where the code allows one. */
@Order(0)
@RestControllerAdvice(assignableTypes = PollController.class)
public class PollExceptionHandler {

    @ExceptionHandler(PollException.class)
    ResponseEntity<ProblemResponse> poll(PollException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                exception.problem(), exception.suffix(), exception.title(), exception.getMessage(), request);
    }
}
