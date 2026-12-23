package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.util.List;

/** Whether the spans beside it are the whole graph, and which limit was hit when they are not. */
record SpanGraphStatus(
        String state,
        @OmitEmpty List<String> reasons,
        @OmitEmpty long omittedAttributes) {}
