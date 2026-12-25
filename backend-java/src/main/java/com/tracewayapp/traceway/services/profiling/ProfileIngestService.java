package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.telemetry.ProfileRepository;
import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import com.tracewayapp.traceway.services.ingest.IngestMetrics.Signal;
import com.tracewayapp.traceway.services.ingest.Stopwatch;
import com.tracewayapp.traceway.services.profiling.pprof.PprofException;
import io.opentelemetry.proto.collector.profiles.v1development.ExportProfilesServiceRequest;
import io.opentelemetry.proto.collector.profiles.v1development.ExportProfilesServiceResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Takes in profiles: pprof files, and the development signal of OTLP. */
@Service
public class ProfileIngestService {
    private final ProfileRepository profileRepository;
    private final IngestMetrics ingestMetrics;
    private final ProfileArchive archive;

    ProfileIngestService(ProfileRepository profileRepository, IngestMetrics ingestMetrics, ProfileArchive archive) {
        this.profileRepository = profileRepository;
        this.ingestMetrics = ingestMetrics;
        this.archive = archive;
    }

    /**
     * @param upload  a pprof file as {@code go tool pprof} reads it
     * @param service what the profile is of, "" for the project itself
     */
    public void storePprof(Project project, byte[] upload, String service, String serverName, String appVersion) {
        IngestContext context = new IngestContext(service.isEmpty() ? project.name() : service, serverName, appVersion,
                Instant.now(), LabelAllowlist.of(project));
        DecodedProfile decoded;
        try {
            decoded = PprofDecoder.decode(context, upload);
        } catch (PprofException e) {
            throw ApiException.badRequest("profiling: parse pprof: " + e.getMessage());
        }
        Stopwatch stopwatch = new Stopwatch();
        ProfileRows rows = ProfileRows.of(project.id(), List.of(decoded));
        boolean archived = archive.enabled() && !rows.profiles().isEmpty();
        String key = archived ? ProfileArchive.key(project.id(), UUID.randomUUID(), context.receivedAt()) : "";
        store(Signal.NATIVE, "profiles", rows.archivedAs(key), stopwatch, upload.length);
        if (archived) {
            archive.write(key, upload);
        }
    }

    /** @param bytes the size of the upload */
    public ExportProfilesServiceResponse store(Project project, ExportProfilesServiceRequest export, int bytes) {
        Stopwatch stopwatch = new Stopwatch();
        IngestContext context = new IngestContext("", "", "", Instant.now(), LabelAllowlist.of(project));
        ProfileRows rows = ProfileRows.of(project.id(), OtlpProfileDecoder.decode(context, export));
        store(Signal.PROFILES, "profiling_samples", rows, stopwatch, bytes);
        return ExportProfilesServiceResponse.getDefaultInstance();
    }

    private void store(Signal signal, String table, ProfileRows rows, Stopwatch stopwatch, int bytes) {
        double convertMillis = stopwatch.lapMillis();
        try {
            rows.store(profileRepository);
        } catch (RuntimeException e) {
            throw new IllegalStateException("error inserting profiles: " + e.getMessage(), e);
        }
        ingestMetrics.stored(new IngestMetrics.Batch(signal, table, convertMillis, stopwatch.lapMillis(), rows.samples().size(),
                bytes));
    }
}
