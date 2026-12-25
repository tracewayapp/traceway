package com.tracewayapp.traceway.models.oncall;

import java.util.List;

public record PolicyStep(List<StepTarget> targets, int delayMinutes) {}
