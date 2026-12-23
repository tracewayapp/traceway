package com.tracewayapp.traceway.telemetry.model;

import java.time.Instant;

/** Why a session was recorded: the trigger that started its replay. */
public record SessionRecordingReason(String triggerId, String name, String sequence, String revision, Instant firedAt) {}
