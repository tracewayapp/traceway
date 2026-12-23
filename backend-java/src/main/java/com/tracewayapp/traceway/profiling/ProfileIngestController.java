package com.tracewayapp.traceway.profiling;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.ingest.IngestBody;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.ingest.IngestMetrics.Signal;
import com.tracewayapp.traceway.ingest.IngestMiddleware;
import com.tracewayapp.traceway.ingest.otlp.OtlpHttp;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.profiling.pprof.PprofException;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.telemetry.store.ProfileRepository;
import io.opentelemetry.proto.collector.profiles.v1development.ExportProfilesServiceRequest;
import io.opentelemetry.proto.collector.profiles.v1development.ExportProfilesServiceResponse;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Takes in profiles: pprof files, and the development signal of OTLP. */
public final class ProfileIngestController {
    private final ProfileArchive archive;

    public ProfileIngestController(ProfileArchive archive) {
        this.archive = archive;
    }

    /** {@code POST /api/profiles/ingest}: a pprof file as {@code go tool pprof} reads it. */
    public void pprof(Ctx c) {
        Project project = AuthContext.project(c);
        byte[] upload;
        try {
            upload = IngestBody.of(c).readAll();
        } catch (IOException e) {
            Bodies.rejectIngestBindError(c, e, "failed to read request body");
            return;
        }
        String service = c.query("service");
        IngestContext context = new IngestContext(service.isEmpty() ? project.name() : service, c.query("serverName"),
                c.query("appVersion"), Instant.now(), LabelAllowlist.of(project));
        DecodedProfile decoded;
        try {
            decoded = PprofDecoder.decode(context, upload);
        } catch (PprofException e) {
            c.json(400, GoJson.error("profiling: parse pprof: " + e.getMessage()));
            return;
        }
        long started = System.nanoTime();
        ProfileRows rows = ProfileRows.of(project.id(), List.of(decoded));
        boolean archived = archive.enabled() && !rows.profiles().isEmpty();
        String key = archived ? ProfileArchive.key(project.id(), UUID.randomUUID(), context.receivedAt()) : "";
        if (!store(c, Signal.NATIVE, rows.archivedAs(key), started, upload.length)) {
            return;
        }
        if (archived) {
            archive.write(key, upload);
        }
        c.json(200, Map.of());
    }

    /** {@code POST /api/otel/v1development/profiles}. */
    public void otlp(Ctx c) {
        Project project = AuthContext.project(c);
        OtlpHttp.Decoded<ExportProfilesServiceRequest> export;
        try {
            export = OtlpHttp.decode(c, IngestMiddleware.MAX_OTLP_BYTES, ExportProfilesServiceRequest.getDefaultInstance(), false,
                    "profiling: unmarshal otlp profiles: ");
        } catch (IOException e) {
            OtlpHttp.reject(c, e);
            return;
        }
        long started = System.nanoTime();
        IngestContext context = new IngestContext("", "", "", Instant.now(), LabelAllowlist.of(project));
        ProfileRows rows = ProfileRows.of(project.id(), OtlpProfileDecoder.decode(context, export.request()));
        if (store(c, Signal.PROFILES, rows, started, export.bytes())) {
            OtlpHttp.respond(c, ExportProfilesServiceResponse.getDefaultInstance());
        }
    }

    /** Returns false after answering that the rows could not be stored. */
    private static boolean store(Ctx c, Signal signal, ProfileRows rows, long started, int bytes) {
        long converted = System.nanoTime();
        try {
            rows.store(ProfileRepository.get());
        } catch (RuntimeException e) {
            c.abortWithError(500, new IllegalStateException("error inserting profiles: " + e.getMessage(), e));
            return false;
        }
        IngestMetrics.get().stored(new IngestMetrics.Batch(signal,
                signal == Signal.NATIVE ? "profiles" : "profiling_samples", millis(converted - started),
                millis(System.nanoTime() - converted), rows.samples().size(), bytes));
        return true;
    }

    private static double millis(long nanos) {
        return nanos / 1000 / 1000.0;
    }
}
