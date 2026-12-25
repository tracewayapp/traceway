package com.tracewayapp.traceway.config;

/**
 * Copying traces from the tables of older versions.
 *
 * @param oldest the day to stop at, going back; {@code ""} for all of them
 */
public record MoveOverSettings(boolean enabled, String oldest, int workers) {
    private static final int MAX_WORKERS = 16;

    static MoveOverSettings of(Variables env) {
        return new MoveOverSettings(env.isOn("V2_MOVE_OVER"), env.text("V2_MOVE_OVER_OLDEST").trim(),
                Math.min(env.number("V2_MOVE_OVER_WORKERS", 1, 1), MAX_WORKERS));
    }
}
