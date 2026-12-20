package com.societix;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.net.URI;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** SOC-54: the generic Location check fails when a 201's Location does not resolve. */
class LocationFollowerTest {

    @RestController
    static class Things {

        @PostMapping("/things/good")
        ResponseEntity<String> good() {
            return ResponseEntity.created(URI.create("/things/1")).body("created");
        }

        @PostMapping("/things/broken")
        ResponseEntity<String> broken() {
            return ResponseEntity.created(URI.create("/things/missing/1")).body("created");
        }

        @PostMapping("/things/no-location")
        ResponseEntity<String> noLocation() {
            return ResponseEntity.status(201).body("created");
        }

        @GetMapping("/things/1")
        String one() {
            return "one";
        }
    }

    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new Things()).build();
    private final ObjectProvider<MockMvc> provider =
            new StaticListableBeanFactory(Map.of("mockMvc", mockMvc)).getBeanProvider(MockMvc.class);

    @Test
    void aLocationThatResolvesPasses() throws Exception {
        MvcResult created = mockMvc.perform(post("/things/good")).andReturn();
        assertThatCode(() -> LocationFollower.follow(created, provider)).doesNotThrowAnyException();
    }

    @Test
    void aLocationThatDoesNotResolveFails() throws Exception {
        MvcResult created = mockMvc.perform(post("/things/broken")).andReturn();
        assertThatThrownBy(() -> LocationFollower.follow(created, provider))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("/things/missing/1")
                .hasMessageContaining("404");
    }

    @Test
    void aCreatedResponseWithoutLocationFails() throws Exception {
        MvcResult created = mockMvc.perform(post("/things/no-location")).andReturn();
        assertThatThrownBy(() -> LocationFollower.follow(created, provider))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("no Location header");
    }
}
