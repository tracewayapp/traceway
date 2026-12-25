package com.tracewayapp.traceway.storage;

import com.tracewayapp.traceway.config.Env;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.Dialer;
import com.tracewayapp.traceway.net.Headers;
import com.tracewayapp.traceway.net.HttpClient;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Credentials for S3: the configured keys, else what the AWS SDK's default chain finds in its order: the environment,
 * a web identity token (EKS), the shared files, the container endpoint (ECS, EKS Pod Identity) and the instance
 * metadata service (EC2). Temporary ones are renewed before they end.
 */
final class AwsCredentials {
    private static final Duration EARLY = Duration.ofMinutes(5);
    private static final Duration LAST_USE = Duration.ofMinutes(1);

    /** {@code ends} is null for keys that do not expire; {@code token} is empty without a session. */
    record Key(String id, String secret, String token, Instant ends) {
        boolean lasts(Duration atLeast) {
            return ends == null || Instant.now().plus(atLeast).isBefore(ends);
        }
    }

    private final Function<String, String> env;
    private Key key;

    AwsCredentials(Key fixed, Function<String, String> env) {
        this.key = fixed;
        this.env = env;
    }

    static AwsCredentials configured(String accessKey, String secretKey) {
        boolean fixed = !accessKey.isEmpty() && !secretKey.isEmpty();
        return new AwsCredentials(fixed ? new Key(accessKey, secretKey, "", null) : null, Env::get);
    }

    /** One caller renews at a time; the others wait for its result. */
    synchronized Key get() throws IOException {
        if (key != null && key.lasts(EARLY)) {
            return key;
        }
        try {
            key = find();
        } catch (IOException e) {
            if (key == null || !key.lasts(LAST_USE)) {
                throw e;
            }
        }
        return key;
    }

    private String setting(String... names) {
        for (String name : names) {
            String value = env.apply(name);
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private Key find() throws IOException {
        String id = setting("AWS_ACCESS_KEY_ID", "AWS_ACCESS_KEY");
        String secret = setting("AWS_SECRET_ACCESS_KEY", "AWS_SECRET_KEY");
        if (!id.isEmpty() && !secret.isEmpty()) {
            return new Key(id, secret, setting("AWS_SESSION_TOKEN"), null);
        }
        String tokenFile = setting("AWS_WEB_IDENTITY_TOKEN_FILE");
        String role = setting("AWS_ROLE_ARN");
        if (!tokenFile.isEmpty() && !role.isEmpty()) {
            return webIdentity(tokenFile, role);
        }
        Key shared = shared();
        if (shared != null) {
            return shared;
        }
        String relative = setting("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI");
        String container = relative.isEmpty() ? setting("AWS_CONTAINER_CREDENTIALS_FULL_URI") : "http://169.254.170.2" + relative;
        if (!container.isEmpty()) {
            return container(container);
        }
        if (!setting("AWS_EC2_METADATA_DISABLED").equalsIgnoreCase("true")) {
            String base = setting("AWS_EC2_METADATA_SERVICE_ENDPOINT");
            try {
                return instance((base.isEmpty() ? "http://169.254.169.254" : base).replaceFirst("/+$", ""));
            } catch (IOException e) {
                throw new IOException("no AWS credentials: set S3_ACCESS_KEY and S3_SECRET_KEY, or give the server a role: "
                        + e.getMessage(), e);
            }
        }
        throw new IOException("no AWS credentials: set S3_ACCESS_KEY and S3_SECRET_KEY, or give the server a role");
    }

    // ---- shared files ----------------------------------------------------------------------------------------

    private Key shared() {
        String profile = setting("AWS_PROFILE", "AWS_DEFAULT_PROFILE");
        if (profile.isEmpty()) {
            profile = "default";
        }
        Map<String, String> values = new HashMap<>();
        // The credentials file wins over the config file.
        values.putAll(section(file("AWS_CONFIG_FILE", "config"), profile));
        values.putAll(section(file("AWS_SHARED_CREDENTIALS_FILE", "credentials"), profile));
        String id = values.get("aws_access_key_id");
        String secret = values.get("aws_secret_access_key");
        return id == null || secret == null ? null : new Key(id, secret, values.getOrDefault("aws_session_token", ""), null);
    }

    private String file(String variable, String name) {
        String path = setting(variable);
        String home = setting("HOME");
        if (path.isEmpty() && home.isEmpty()) {
            return "";
        }
        try {
            return Files.readString(path.isEmpty() ? Path.of(home, ".aws", name) : Path.of(path));
        } catch (IOException e) {
            return "";
        }
    }

    static Map<String, String> section(String text, String profile) {
        Map<String, String> values = new HashMap<>();
        boolean inside = false;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("[") && line.endsWith("]")) {
                String name = line.substring(1, line.length() - 1).trim();
                inside = (name.startsWith("profile ") ? name.substring(8).trim() : name).equals(profile);
                continue;
            }
            int eq = line.indexOf('=');
            if (inside && eq > 0 && !line.startsWith("#") && !line.startsWith(";")) {
                values.put(line.substring(0, eq).trim().toLowerCase(Locale.ROOT), line.substring(eq + 1).trim());
            }
        }
        return values;
    }

    // ---- roles -----------------------------------------------------------------------------------------------

    /** The metadata addresses are link-local: never through a proxy, and quick to answer or absent. */
    private static String metadata(String method, String url, Headers headers) throws IOException {
        HttpClient client = new HttpClient(new HttpClient.Options(false, false, Dialer.DIRECT, null, null));
        return call(client, Duration.ofSeconds(5), method, url, headers, new byte[0]);
    }

    private static String call(HttpClient client, Duration timeout, String method, String url, Headers headers, byte[] body)
            throws IOException {
        HttpClient.Request request = HttpClient.Request.of(method, url, body);
        request.headers().replaceWith(headers);
        try (CallContext ctx = CallContext.withTimeout(timeout);
             HttpClient.Response response = client.send(ctx, request)) {
            String text = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
            if (response.status() / 100 != 2) {
                throw new IOException("the credentials service answered " + response.status());
            }
            return text;
        }
    }

    private static Key parse(String json) throws IOException {
        JsonNode n;
        try {
            n = Json.tree(json.getBytes(StandardCharsets.UTF_8));
        } catch (JacksonException e) {
            throw new IOException("the credentials service answered with something else than JSON", e);
        }
        String id = n.path("AccessKeyId").asString("");
        if (id.isEmpty()) {
            throw new IOException("the credentials service answered without a key");
        }
        String ends = n.path("Expiration").asString("");
        return new Key(id, n.path("SecretAccessKey").asString(""), n.path("Token").asString(""),
                ends.isEmpty() ? null : Json.parseTime(ends).toInstant());
    }

    private Key container(String url) throws IOException {
        Headers headers = new Headers();
        String file = setting("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE");
        String token = file.isEmpty() ? setting("AWS_CONTAINER_AUTHORIZATION_TOKEN") : Files.readString(Path.of(file)).trim();
        if (!token.isEmpty()) {
            headers.set("Authorization", token);
        }
        return parse(metadata("GET", url, headers));
    }

    static Key instance(String base) throws IOException {
        Headers headers = new Headers();
        headers.set("X-Aws-Ec2-Metadata-Token-Ttl-Seconds", "300");
        String session = metadata("PUT", base + "/latest/api/token", headers);
        headers = new Headers();
        headers.set("X-Aws-Ec2-Metadata-Token", session);
        String roles = base + "/latest/meta-data/iam/security-credentials/";
        String role = metadata("GET", roles, headers).split("\n", 2)[0].trim();
        if (role.isEmpty()) {
            throw new IOException("the instance has no role");
        }
        return parse(metadata("GET", roles + role, headers));
    }

    private Key webIdentity(String tokenFile, String role) throws IOException {
        String region = setting("AWS_REGION", "AWS_DEFAULT_REGION", "S3_REGION");
        String url = setting("AWS_ENDPOINT_URL_STS");
        String session = setting("AWS_ROLE_SESSION_NAME");
        Headers headers = new Headers();
        headers.set("Accept", "application/xml");
        headers.set("Content-Type", "application/x-www-form-urlencoded");
        String body = "Action=AssumeRoleWithWebIdentity&Version=2011-06-15&RoleArn=" + form(role)
                + "&RoleSessionName=" + form(session.isEmpty() ? "traceway" : session)
                + "&WebIdentityToken=" + form(Files.readString(Path.of(tokenFile)).trim());
        String answer = call(new HttpClient(HttpClient.Options.DEFAULT), Duration.ofSeconds(10), "POST",
                url.isEmpty() ? "https://sts." + region + ".amazonaws.com" : url, headers, body.getBytes(StandardCharsets.UTF_8));
        return new Key(element(answer, "AccessKeyId"), element(answer, "SecretAccessKey"), element(answer, "SessionToken"),
                Json.parseTime(element(answer, "Expiration")).toInstant());
    }

    private static String form(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String element(String xml, String name) throws IOException {
        Matcher m = Pattern.compile("<" + name + ">([^<]*)</" + name + ">").matcher(xml);
        if (!m.find()) {
            throw new IOException("no " + name + " in the token service's answer");
        }
        return m.group(1).trim();
    }
}
