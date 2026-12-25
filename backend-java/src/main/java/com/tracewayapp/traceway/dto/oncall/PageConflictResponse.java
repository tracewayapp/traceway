package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.json.OmitEmpty;

/**
 * Why a page cannot be acknowledged or resolved: somebody did it before.
 *
 * @param status what the page is now, {@code ""} when it is gone
 */
public record PageConflictResponse(String error, @OmitEmpty String status) {}
