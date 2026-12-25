package com.societix.governance.api;

import com.societix.governance.domain.VoteException;
import com.societix.platform.error.ProblemResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Resolution and ballot failures as catalogue codes with the {@code RESOLUTION} or {@code BALLOT} suffix. */
@Order(0)
@RestControllerAdvice(assignableTypes = ResolutionController.class)
public class ResolutionExceptionHandler {

    @ExceptionHandler(VoteException.class)
    ResponseEntity<ProblemResponse> vote(VoteException exception, HttpServletRequest request) {
        return ProblemResponse.entity(
                exception.problem(), exception.suffix(), exception.title(), exception.getMessage(), request);
    }
}
