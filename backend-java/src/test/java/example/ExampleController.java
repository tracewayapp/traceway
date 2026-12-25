package example;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.notifications.AlertListener.Alert;
import com.tracewayapp.traceway.web.argument.ClientAddress;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.web.bind.annotation.RequestMethod.DELETE;
import static org.springframework.web.bind.annotation.RequestMethod.GET;
import static org.springframework.web.bind.annotation.RequestMethod.HEAD;
import static org.springframework.web.bind.annotation.RequestMethod.OPTIONS;
import static org.springframework.web.bind.annotation.RequestMethod.PATCH;
import static org.springframework.web.bind.annotation.RequestMethod.POST;
import static org.springframework.web.bind.annotation.RequestMethod.PUT;

/** What an application serves beside the API of the server. */
@RestController
@RequestMapping("/api")
@Anyone
class ExampleController {
    private final Billing billing;
    private final UserRepository userRepository;
    private final HttpClient client = HttpClient.newHttpClient();

    record UsageView(@JsonProperty("EndpointCount") int endpoints, @JsonProperty("ErrorCount") int errors,
                     @JsonProperty("TaskCount") int tasks, @JsonProperty("RecordingCount") int recordings,
                     @JsonProperty("TelemetryBytes") int telemetryBytes, @JsonProperty("RecordingBytes") int recordingBytes) {
        static UsageView of(Billing.Usage usage) {
            return new UsageView(usage.endpoints(), usage.errors(), usage.tasks(), usage.recordings(), usage.telemetryBytes(),
                    usage.recordingBytes());
        }
    }

    record AlertView(@JsonProperty("ProjectID") UUID projectId, @JsonProperty("RuleID") int ruleId,
                     @JsonProperty("DeliveryID") String deliveryId, @JsonProperty("RuleType") String ruleType,
                     @JsonProperty("IssueHash") String issueHash, @JsonProperty("Subject") String subject,
                     @JsonProperty("Body") String body) {
        static AlertView of(Alert alert) {
            return new AlertView(alert.projectId(), alert.ruleId(), alert.deliveryId(), alert.ruleType(), alert.issueHash(),
                    alert.subject(), alert.body());
        }
    }

    record State(List<String> created, List<String> cookies, List<AlertView> alerts, Map<UUID, UsageView> usage, int notes) {}

    record Me(int user, String email) {}

    record Echo(String method, String uri, String host, String ip, Map<String, List<String>> headers, String body) {}

    record SreStatus(int organizationId, boolean on, String state, String slackChannel, List<String> projects, List<String> working,
                     String pageUrl) {}

    ExampleController(Billing billing, UserRepository userRepository) {
        this.billing = billing;
        this.userRepository = userRepository;
    }

    @GetMapping("/example/state")
    State state() {
        return new State(billing.created(), billing.cookies(), billing.alerts().stream().map(AlertView::of).toList(),
                billing.usage().entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, it -> UsageView.of(it.getValue()))),
                billing.notes());
    }

    @PutMapping("/example/state")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void change(@RequestBody Billing.Plan plan) {
        billing.change(plan);
    }

    @GetMapping("/example/me")
    @SignedIn
    Me me(@CurrentUser int userId) {
        return new Me(userId, userRepository.findById(userId).map(User::email).orElseThrow());
    }

    @RequestMapping(path = "/example/echo/**", method = {GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS})
    ResponseEntity<Echo> echo(HttpServletRequest request, @ClientAddress String address) throws IOException {
        Map<String, List<String>> headers = new HashMap<>();
        Collections.list(request.getHeaderNames())
                .forEach(name -> headers.put(name.toLowerCase(Locale.ROOT), Collections.list(request.getHeaders(name))));
        String query = request.getQueryString();
        return ResponseEntity.status(HttpStatus.I_AM_A_TEAPOT)
                .header("X-Example", "one")
                .header(HttpHeaders.SET_COOKIE, "a=1", "b=2")
                .body(new Echo(request.getMethod(), request.getRequestURI() + "?" + (query == null ? "" : query),
                        request.getHeader(HttpHeaders.HOST), address, headers,
                        new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8)));
    }

    /** An application may call the API it is part of. */
    @GetMapping("/example/core")
    ResponseEntity<byte[]> core(@RequestHeader(HttpHeaders.HOST) String host,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String authorization) throws IOException, InterruptedException {
        HttpResponse<byte[]> answer = client.send(HttpRequest.newBuilder(URI.create("http://" + host + "/api/projects"))
                .header(HttpHeaders.AUTHORIZATION, authorization).build(), HttpResponse.BodyHandlers.ofByteArray());
        return ResponseEntity.status(answer.statusCode()).contentType(MediaType.APPLICATION_JSON).body(answer.body());
    }

    @GetMapping("/example/large")
    ResponseEntity<byte[]> large() {
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN)
                .body("traceway ".repeat(100_000).getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/example/redirect")
    ResponseEntity<Void> redirect() {
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create("https://example.com/next?a=b")).build();
    }

    /** Written to the response itself: Spring would hold back what a converter flushes. */
    @GetMapping("/example/stream")
    void stream(HttpServletResponse response) throws InterruptedException {
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        try (OutputStream events = response.getOutputStream()) {
            for (int i = 0; ; i++) {
                events.write(("data: " + i + "\n\n").getBytes(StandardCharsets.UTF_8));
                events.flush();
                Thread.sleep(200);
            }
        } catch (IOException e) {
            billing.leftTheStream();
        }
    }

    @GetMapping("/organizations/{organization}/sre/status")
    @AgentAccess
    @SignedIn
    SreStatus sreStatus(@PathVariable String organization) {
        return new SreStatus(1, true, "on", "#" + organization, List.of(), List.of(), "https://cloud.tracewayapp.com/sre");
    }

    @PostMapping("/organizations/{organizationId}/sre/switch")
    @AgentAccess(write = true)
    @SignedIn
    void sreSwitch() {
        throw ApiException.conflict("Resume AI SRE first");
    }
}
