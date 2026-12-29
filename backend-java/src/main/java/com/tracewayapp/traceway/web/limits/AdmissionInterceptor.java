package com.tracewayapp.traceway.web.limits;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.repositories.telemetry.IngestCounters;
import com.tracewayapp.traceway.security.Caller;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.services.ingest.EnvNumber;
import com.tracewayapp.traceway.services.ingest.IngestDrain;
import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import com.tracewayapp.traceway.web.AnswerListener;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.RoutePattern;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.method.HandlerMethod;

/** Makes uploads and polls queue for a place, as the {@link Admission} of their endpoint says. */
@ControllerAdvice
public class AdmissionInterceptor extends AnswerListener {
    private static final String PLACE = AdmissionInterceptor.class.getName();
    private static final int CPUS = Runtime.getRuntime().availableProcessors();

    private final IngestDrain drain;
    private final IngestMetrics ingestMetrics;
    private final BodyPrefetch prefetch = new BodyPrefetch();
    private final long reportMaxBytes;
    private final AdmissionGate telemetry;
    /** Whether an operator set how many uploads there may be, whatever their size. */
    private final boolean countsUploads;
    private final AdmissionGate clientMetrics;
    private final AdmissionGate remoteConfig;
    private final AdmissionGate symbols;

    AdmissionInterceptor(Config config, IngestSlots slots, IngestDrain drain, IngestMetrics ingestMetrics) {
        this.drain = drain;
        this.ingestMetrics = ingestMetrics;
        this.reportMaxBytes = config.server().maxReportBytes();
        int uploads = EnvNumber.positive("INGEST_MAX_CONCURRENT", 0);
        this.countsUploads = uploads > 0;
        int perCpu = slots.orSet(EnvNumber.positive("INGEST_SLOTS_PER_CPU", 0));
        this.telemetry = new AdmissionGate("ingest",
                countsUploads ? uploads : Math.max(CPUS * perCpu, IngestSlots.LARGEST),
                Duration.ofSeconds(EnvNumber.notNegative("INGEST_ADMISSION_WAIT_SECONDS", 5)),
                "ingest saturated, retry later", 2, IngestCounters::ingestRejected);
        // A place costs 64 KB at most and only touches memory, so there are many and none is waited for.
        this.clientMetrics = new AdmissionGate("client_metrics",
                EnvNumber.positive("CLIENT_METRICS_MAX_CONCURRENT", Math.max(CPUS * 64, 256)), Duration.ZERO,
                "metrics ingest is busy", 60, () -> {});
        // A rejected client keeps the configuration it has, so it may wait a minute.
        this.remoteConfig = new AdmissionGate("opamp",
                EnvNumber.positive("OPAMP_MAX_CONCURRENT", Math.max(CPUS * 4, 8)), Duration.ofSeconds(1),
                "remote config is busy, retry later", 60, () -> {});
        this.symbols = new AdmissionGate("upload", EnvNumber.positive("UPLOAD_MAX_CONCURRENT", 4), Duration.ofSeconds(30),
                "upload queue saturated, retry later", 2, () -> {});
    }

    /** What a request holds until it is answered, given back in the reverse order. */
    private final class Place {
        private long prefetched;
        private boolean draining;
        private AdmissionGate gate;
        private int places;
        void giveBack() {
            if (gate != null) {
                if (isIngest(gate)) {
                    ingestMetrics.finished();
                }
                gate.leave(places);
            }
            if (draining) {
                drain.leave();
            }
            prefetch.release(prefetched);
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Admission admission = handler instanceof HandlerMethod endpoint ? endpoint.getMethodAnnotation(Admission.class) : null;
        if (admission == null) {
            return true;
        }
        ApiRequest api = ApiRequest.of(request);
        Place place = new Place();
        boolean admitted = false;
        try {
            admitted = take(place, api, admission);
            return admitted;
        } finally {
            if (admitted) {
                request.setAttribute(PLACE, place);
            } else {
                place.giveBack();
            }
        }
    }

    private boolean take(Place place, ApiRequest request, Admission admission) {
        boolean client = admission.value() == Admission.Queue.METRICS && ClientSide.is(Caller.project(request));
        // The metrics of a phone are small, and their gate is sized for slow phones already.
        if (!client) {
            place.prefetched = switch (admission.prefetch()) {
                case NONE -> 0;
                case OTLP -> prefetch.read(request, UploadBody.OTLP_IDLE, UploadBody.OTLP_TOTAL, UploadBody.MAX_OTLP_BYTES);
                case REPORT -> prefetch.read(request, UploadBody.IDLE, UploadBody.TOTAL, reportMaxBytes);
            };
        }
        AdmissionGate gate = switch (admission.value()) {
            case TELEMETRY -> telemetry;
            // A flood of phones cannot take places from backends, or the reverse.
            case METRICS -> client ? clientMetrics : telemetry;
            case REMOTE_CONFIG -> remoteConfig;
            case SYMBOLS -> symbols;
        };
        if (isIngest(gate)) {
            place.draining = drain.enter(RoutePattern.of(request), request.header(HttpHeaders.AUTHORIZATION));
        }
        int places = gate != telemetry || countsUploads ? 1 : IngestSlots.placesOf(request.body().declaredLength());
        if (!gate.enter(request, places)) {
            return false;
        }
        place.gate = gate;
        place.places = places;
        if (isIngest(gate)) {
            ingestMetrics.started();
        }
        return true;
    }

    private boolean isIngest(AdmissionGate gate) {
        return gate == telemetry || gate == clientMetrics;
    }

    @Override
    protected void answering(HttpServletRequest request, int status) {
        if (request.getAttribute(PLACE) instanceof Place place) {
            request.removeAttribute(PLACE);
            place.giveBack();
        }
    }
}
