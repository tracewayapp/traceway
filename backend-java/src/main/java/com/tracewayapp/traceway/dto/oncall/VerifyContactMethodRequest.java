package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.util.Strings;

/** The code that was sent to a phone number. */
public record VerifyContactMethodRequest(String code) {
    public VerifyContactMethodRequest {
        code = Strings.trimSpace(code);
    }
}
