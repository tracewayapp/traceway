package com.tracewayapp.traceway.dto.setup;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.util.Strings;
import org.jspecify.annotations.Nullable;

/**
 * A project a setup agent proposes, and the files it will write its tokens to.
 *
 * @param envVar             receives the project token, or the connection string when {@code envFormat} asks for it
 * @param envFormat          {@code token}, {@code connectionString}, or {@code ""} for a token
 * @param urlEnvVar          receives the server URL, written only for servers other than Traceway Cloud
 * @param uploadTokenEnvFile {@code ""} for the {@code envFile}
 */
public record PlannedProject(String name, String framework, @OmitEmpty String envFile, @OmitEmpty String envVar,
        @OmitEmpty String envFormat, @OmitEmpty String urlEnvVar, @OmitEmpty String uploadTokenEnvFile,
        @OmitEmpty String uploadTokenEnvVar, @OmitEmpty @Nullable PlannedDeployment deployment) {

    /** Without the spaces around what people read. */
    public PlannedProject trimmed() {
        return new PlannedProject(Strings.trimSpace(name), framework, envFile, envVar, envFormat, urlEnvVar, uploadTokenEnvFile,
                uploadTokenEnvVar, deployment == null ? null : deployment.trimmed());
    }
}
