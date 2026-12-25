package com.tracewayapp.traceway.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class AnswerListenerTest {
    private final Listener listener = new Listener();
    private final MockMvc server = MockMvcBuilders.standaloneSetup(new Endpoints()).addInterceptors(listener)
            .setControllerAdvice(listener, new Refusals()).build();

    /** Notes the status and how much of the answer was on its way to the client. */
    @ControllerAdvice
    static class Listener extends AnswerListener {
        final List<String> calls = new ArrayList<>();

        @Override
        protected void answering(HttpServletRequest request, int status) {
            ServletRequestAttributes current = (ServletRequestAttributes) RequestContextHolder.currentRequestAttributes();
            MockHttpServletResponse response = (MockHttpServletResponse) current.getResponse();
            calls.add(status + (response.isCommitted() ? " sent" : " not sent"));
        }
    }

    @ControllerAdvice
    static class Refusals {
        @ExceptionHandler
        ResponseEntity<String> refused(IllegalStateException error) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(error.getMessage());
        }
    }

    /** An inner class, which the scan for the endpoints of the server leaves out. */
    @RestController
    class Endpoints {
        @GetMapping("/created")
        @ResponseStatus(HttpStatus.CREATED)
        String created() {
            return "made";
        }

        @GetMapping("/refused")
        String refused() {
            throw new IllegalStateException("no");
        }

        @GetMapping("/stream")
        void stream(HttpServletResponse response) throws IOException {
            response.getOutputStream().write('a');
            response.flushBuffer();
        }
    }

    private List<String> callsFor(String path) throws Exception {
        listener.calls.clear();
        server.perform(get(path));
        return List.copyOf(listener.calls);
    }

    @Test
    void isToldBeforeTheClient() throws Exception {
        assertEquals("201 not sent", callsFor("/created").getFirst());
        assertEquals("409 not sent", callsFor("/refused").getFirst());
    }

    @Test
    void isToldOfAStreamAtItsEnd() throws Exception {
        assertEquals(List.of("200 sent"), callsFor("/stream"));
    }
}
