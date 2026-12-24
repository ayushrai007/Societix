package com.societix.platform.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class GlobalExceptionHandlerTest {

    @Test
    void anUnexpectedExceptionIsAnInternalProblemWithoutItsMessage() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/anything");
        request.setAttribute(TraceId.ATTRIBUTE, "abc123");

        var response = new GlobalExceptionHandler()
                .unexpected(new IllegalStateException("select * from secret where phone = '+919876543210'"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo("SOC-500-INTERNAL");
        assertThat(response.getBody().traceId()).isEqualTo("abc123");
        assertThat(response.getBody().detail()).doesNotContain("secret", "+91");
    }

    @Test
    void catalogueCodesAreUniqueAndMatchTheirStatus() {
        assertThat(Arrays.stream(ProblemCode.values()).map(ProblemCode::code).collect(Collectors.toSet()))
                .hasSize(ProblemCode.values().length);
        for (ProblemCode code : ProblemCode.values()) {
            assertThat(code.code()).matches("SOC-" + code.status() + "-[A-Z]+(-[A-Z]+)*");
        }
        assertThat(ProblemCode.NOT_FOUND.code("payout")).isEqualTo("SOC-404-NOT-FOUND-PAYOUT");
        assertThat(ProblemCode.of("SOC-409-INVALID-TRANSITION-VENDOR")).contains(ProblemCode.INVALID_TRANSITION);
        assertThat(ProblemCode.forStatus(409)).isEqualTo(ProblemCode.CONFLICT);
    }

    @Test
    void aValidTraceparentIsReusedAndAnythingElseGetsANewTraceId() {
        assertThat(TraceId.from("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
                .isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(TraceId.from("00-" + "0".repeat(32) + "-00f067aa0ba902b7-01")).hasSize(32).isNotEqualTo("0".repeat(32));
        assertThat(TraceId.from("not a traceparent")).hasSize(32);
    }
}
