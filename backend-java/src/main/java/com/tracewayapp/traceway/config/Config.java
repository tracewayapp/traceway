package com.tracewayapp.traceway.config;

import java.util.function.UnaryOperator;

/**
 * The settings of the server, read once from the environment variables that {@code dev-docs/environment.md} describes.
 *
 * @param cloudMode whether this is Traceway Cloud, where everybody may create an organization
 */
public record Config(Storage storage, boolean cloudMode, ServerSettings server, SecuritySettings security, DatabaseSettings database,
        FileSettings files, RetentionSettings retention, WorkerSettings workers, MoveOverSettings moveOver, SymbolSettings symbols,
        SyntheticsSettings synthetics, SsoSettings sso, SmtpSettings smtp, TwilioSettings twilio) {
    /** @param environment answers {@code ""} for a variable that is not set */
    public Config(Storage storage, UnaryOperator<String> environment) {
        this(storage, new Variables(environment));
    }

    private Config(Storage storage, Variables env) {
        this(storage, env.isTrue("CLOUD_MODE"), ServerSettings.of(env), SecuritySettings.of(env), DatabaseSettings.of(storage, env),
                FileSettings.of(env), RetentionSettings.of(env), WorkerSettings.of(env), MoveOverSettings.of(env), SymbolSettings.of(env),
                SyntheticsSettings.of(env), SsoSettings.of(env), SmtpSettings.of(env), TwilioSettings.of(env));
    }

    /** From the environment of the process and the {@code .env} file, see {@link Env}. */
    public static Config fromEnv(Storage storage) {
        return new Config(storage, Env::get);
    }
}
