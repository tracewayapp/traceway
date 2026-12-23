// The OTLP messages as protobuf-go knows them (go.opentelemetry.io/proto/otlp v1.11.0, profiles v0.3.0), dumped from
// their descriptors: (field number, kind, repeated, message type, name, oneof, enum names).

pub static OPENTELEMETRY_PROTO_COLLECTOR_LOGS_V1_EXPORTLOGSSERVICEREQUEST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_LOGS_V1_RESOURCELOGS), "resource_logs", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_COLLECTOR_METRICS_V1_EXPORTMETRICSSERVICEREQUEST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_RESOURCEMETRICS), "resource_metrics", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_COLLECTOR_PROFILES_V1DEVELOPMENT_EXPORTPROFILESSERVICEREQUEST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_RESOURCEPROFILES), "resource_profiles", "", &[]),
    (2, K::Message, false, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_PROFILESDICTIONARY), "dictionary", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_COLLECTOR_TRACE_V1_EXPORTTRACESERVICEREQUEST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_RESOURCESPANS), "resource_spans", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE: Msg = Msg(&[
    (1, K::String, false, None, "string_value", "opentelemetry.proto.common.v1.AnyValue.value", &[]),
    (2, K::Bool, false, None, "bool_value", "opentelemetry.proto.common.v1.AnyValue.value", &[]),
    (3, K::Int64, false, None, "int_value", "opentelemetry.proto.common.v1.AnyValue.value", &[]),
    (4, K::Double, false, None, "double_value", "opentelemetry.proto.common.v1.AnyValue.value", &[]),
    (5, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ARRAYVALUE), "array_value", "opentelemetry.proto.common.v1.AnyValue.value", &[]),
    (6, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUELIST), "kvlist_value", "opentelemetry.proto.common.v1.AnyValue.value", &[]),
    (7, K::Bytes, false, None, "bytes_value", "opentelemetry.proto.common.v1.AnyValue.value", &[]),
    (8, K::Int32, false, None, "string_value_strindex", "opentelemetry.proto.common.v1.AnyValue.value", &[]),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_ARRAYVALUE: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE), "values", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_ENTITYREF: Msg = Msg(&[
    (1, K::String, false, None, "schema_url", "", &[]),
    (2, K::String, false, None, "type", "", &[]),
    (3, K::String, true, None, "id_keys", "", &[]),
    (4, K::String, true, None, "description_keys", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE: Msg = Msg(&[
    (1, K::String, false, None, "name", "", &[]),
    (2, K::String, false, None, "version", "", &[]),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (4, K::Uint32, false, None, "dropped_attributes_count", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE: Msg = Msg(&[
    (1, K::String, false, None, "key", "", &[]),
    (2, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE), "value", "", &[]),
    (3, K::Int32, false, None, "key_strindex", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUELIST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "values", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_LOGS_V1_LOGRECORD: Msg = Msg(&[
    (1, K::Fixed64, false, None, "time_unix_nano", "", &[]),
    (11, K::Fixed64, false, None, "observed_time_unix_nano", "", &[]),
    (2, K::Enum, false, None, "severity_number", "", &OPENTELEMETRY_PROTO_LOGS_V1_SEVERITYNUMBER),
    (3, K::String, false, None, "severity_text", "", &[]),
    (5, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE), "body", "", &[]),
    (6, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (7, K::Uint32, false, None, "dropped_attributes_count", "", &[]),
    (8, K::Fixed32, false, None, "flags", "", &[]),
    (9, K::Bytes, false, None, "trace_id", "", &[]),
    (10, K::Bytes, false, None, "span_id", "", &[]),
    (12, K::String, false, None, "event_name", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_LOGS_V1_RESOURCELOGS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE), "resource", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_LOGS_V1_SCOPELOGS), "scope_logs", "", &[]),
    (3, K::String, false, None, "schema_url", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_LOGS_V1_SCOPELOGS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE), "scope", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_LOGS_V1_LOGRECORD), "log_records", "", &[]),
    (3, K::String, false, None, "schema_url", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_EXEMPLAR: Msg = Msg(&[
    (7, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "filtered_attributes", "", &[]),
    (2, K::Fixed64, false, None, "time_unix_nano", "", &[]),
    (3, K::Double, false, None, "as_double", "opentelemetry.proto.metrics.v1.Exemplar.value", &[]),
    (6, K::Sfixed64, false, None, "as_int", "opentelemetry.proto.metrics.v1.Exemplar.value", &[]),
    (4, K::Bytes, false, None, "span_id", "", &[]),
    (5, K::Bytes, false, None, "trace_id", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAM: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT), "data_points", "", &[]),
    (2, K::Enum, false, None, "aggregation_temporality", "", &OPENTELEMETRY_PROTO_METRICS_V1_AGGREGATIONTEMPORALITY),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (2, K::Fixed64, false, None, "start_time_unix_nano", "", &[]),
    (3, K::Fixed64, false, None, "time_unix_nano", "", &[]),
    (4, K::Fixed64, false, None, "count", "", &[]),
    (5, K::Double, false, None, "sum", "", &[]),
    (6, K::Sint32, false, None, "scale", "", &[]),
    (7, K::Fixed64, false, None, "zero_count", "", &[]),
    (8, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT_BUCKETS), "positive", "", &[]),
    (9, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT_BUCKETS), "negative", "", &[]),
    (10, K::Uint32, false, None, "flags", "", &[]),
    (11, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXEMPLAR), "exemplars", "", &[]),
    (12, K::Double, false, None, "min", "", &[]),
    (13, K::Double, false, None, "max", "", &[]),
    (14, K::Double, false, None, "zero_threshold", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT_BUCKETS: Msg = Msg(&[
    (1, K::Sint32, false, None, "offset", "", &[]),
    (2, K::Uint64, true, None, "bucket_counts", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_GAUGE: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_NUMBERDATAPOINT), "data_points", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_HISTOGRAM: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_HISTOGRAMDATAPOINT), "data_points", "", &[]),
    (2, K::Enum, false, None, "aggregation_temporality", "", &OPENTELEMETRY_PROTO_METRICS_V1_AGGREGATIONTEMPORALITY),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_HISTOGRAMDATAPOINT: Msg = Msg(&[
    (9, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (2, K::Fixed64, false, None, "start_time_unix_nano", "", &[]),
    (3, K::Fixed64, false, None, "time_unix_nano", "", &[]),
    (4, K::Fixed64, false, None, "count", "", &[]),
    (5, K::Double, false, None, "sum", "", &[]),
    (6, K::Fixed64, true, None, "bucket_counts", "", &[]),
    (7, K::Double, true, None, "explicit_bounds", "", &[]),
    (8, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXEMPLAR), "exemplars", "", &[]),
    (10, K::Uint32, false, None, "flags", "", &[]),
    (11, K::Double, false, None, "min", "", &[]),
    (12, K::Double, false, None, "max", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_METRIC: Msg = Msg(&[
    (1, K::String, false, None, "name", "", &[]),
    (2, K::String, false, None, "description", "", &[]),
    (3, K::String, false, None, "unit", "", &[]),
    (5, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_GAUGE), "gauge", "opentelemetry.proto.metrics.v1.Metric.data", &[]),
    (7, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SUM), "sum", "opentelemetry.proto.metrics.v1.Metric.data", &[]),
    (9, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_HISTOGRAM), "histogram", "opentelemetry.proto.metrics.v1.Metric.data", &[]),
    (10, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAM), "exponential_histogram", "opentelemetry.proto.metrics.v1.Metric.data", &[]),
    (11, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SUMMARY), "summary", "opentelemetry.proto.metrics.v1.Metric.data", &[]),
    (12, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "metadata", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_NUMBERDATAPOINT: Msg = Msg(&[
    (7, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (2, K::Fixed64, false, None, "start_time_unix_nano", "", &[]),
    (3, K::Fixed64, false, None, "time_unix_nano", "", &[]),
    (4, K::Double, false, None, "as_double", "opentelemetry.proto.metrics.v1.NumberDataPoint.value", &[]),
    (6, K::Sfixed64, false, None, "as_int", "opentelemetry.proto.metrics.v1.NumberDataPoint.value", &[]),
    (5, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXEMPLAR), "exemplars", "", &[]),
    (8, K::Uint32, false, None, "flags", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_RESOURCEMETRICS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE), "resource", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SCOPEMETRICS), "scope_metrics", "", &[]),
    (3, K::String, false, None, "schema_url", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SCOPEMETRICS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE), "scope", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_METRIC), "metrics", "", &[]),
    (3, K::String, false, None, "schema_url", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SUM: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_NUMBERDATAPOINT), "data_points", "", &[]),
    (2, K::Enum, false, None, "aggregation_temporality", "", &OPENTELEMETRY_PROTO_METRICS_V1_AGGREGATIONTEMPORALITY),
    (3, K::Bool, false, None, "is_monotonic", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SUMMARY: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SUMMARYDATAPOINT), "data_points", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SUMMARYDATAPOINT: Msg = Msg(&[
    (7, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (2, K::Fixed64, false, None, "start_time_unix_nano", "", &[]),
    (3, K::Fixed64, false, None, "time_unix_nano", "", &[]),
    (4, K::Fixed64, false, None, "count", "", &[]),
    (5, K::Double, false, None, "sum", "", &[]),
    (6, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SUMMARYDATAPOINT_VALUEATQUANTILE), "quantile_values", "", &[]),
    (8, K::Uint32, false, None, "flags", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SUMMARYDATAPOINT_VALUEATQUANTILE: Msg = Msg(&[
    (1, K::Double, false, None, "quantile", "", &[]),
    (2, K::Double, false, None, "value", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_FUNCTION: Msg = Msg(&[
    (1, K::Int32, false, None, "name_strindex", "", &[]),
    (2, K::Int32, false, None, "system_name_strindex", "", &[]),
    (3, K::Int32, false, None, "filename_strindex", "", &[]),
    (4, K::Int64, false, None, "start_line", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_KEYVALUEANDUNIT: Msg = Msg(&[
    (1, K::Int32, false, None, "key_strindex", "", &[]),
    (2, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE), "value", "", &[]),
    (3, K::Int32, false, None, "unit_strindex", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LINE: Msg = Msg(&[
    (1, K::Int32, false, None, "function_index", "", &[]),
    (2, K::Int64, false, None, "line", "", &[]),
    (3, K::Int64, false, None, "column", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LINK: Msg = Msg(&[
    (1, K::Bytes, false, None, "trace_id", "", &[]),
    (2, K::Bytes, false, None, "span_id", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LOCATION: Msg = Msg(&[
    (1, K::Int32, false, None, "mapping_index", "", &[]),
    (2, K::Uint64, false, None, "address", "", &[]),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LINE), "lines", "", &[]),
    (4, K::Int32, true, None, "attribute_indices", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_MAPPING: Msg = Msg(&[
    (1, K::Uint64, false, None, "memory_start", "", &[]),
    (2, K::Uint64, false, None, "memory_limit", "", &[]),
    (3, K::Uint64, false, None, "file_offset", "", &[]),
    (4, K::Int32, false, None, "filename_strindex", "", &[]),
    (5, K::Int32, true, None, "attribute_indices", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_PROFILE: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_VALUETYPE), "sample_type", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_SAMPLE), "samples", "", &[]),
    (3, K::Fixed64, false, None, "time_unix_nano", "", &[]),
    (4, K::Uint64, false, None, "duration_nano", "", &[]),
    (5, K::Message, false, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_VALUETYPE), "period_type", "", &[]),
    (6, K::Int64, false, None, "period", "", &[]),
    (7, K::Bytes, false, None, "profile_id", "", &[]),
    (8, K::Uint32, false, None, "dropped_attributes_count", "", &[]),
    (9, K::String, false, None, "original_payload_format", "", &[]),
    (10, K::Bytes, false, None, "original_payload", "", &[]),
    (11, K::Int32, true, None, "attribute_indices", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_PROFILESDICTIONARY: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_MAPPING), "mapping_table", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LOCATION), "location_table", "", &[]),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_FUNCTION), "function_table", "", &[]),
    (4, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LINK), "link_table", "", &[]),
    (5, K::String, true, None, "string_table", "", &[]),
    (6, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_KEYVALUEANDUNIT), "attribute_table", "", &[]),
    (7, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_STACK), "stack_table", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_RESOURCEPROFILES: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE), "resource", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_SCOPEPROFILES), "scope_profiles", "", &[]),
    (3, K::String, false, None, "schema_url", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_SAMPLE: Msg = Msg(&[
    (1, K::Int32, false, None, "stack_index", "", &[]),
    (2, K::Int32, true, None, "attribute_indices", "", &[]),
    (3, K::Int32, false, None, "link_index", "", &[]),
    (4, K::Int64, true, None, "values", "", &[]),
    (5, K::Fixed64, true, None, "timestamps_unix_nano", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_SCOPEPROFILES: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE), "scope", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_PROFILE), "profiles", "", &[]),
    (3, K::String, false, None, "schema_url", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_STACK: Msg = Msg(&[
    (1, K::Int32, true, None, "location_indices", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_VALUETYPE: Msg = Msg(&[
    (1, K::Int32, false, None, "type_strindex", "", &[]),
    (2, K::Int32, false, None, "unit_strindex", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (2, K::Uint32, false, None, "dropped_attributes_count", "", &[]),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ENTITYREF), "entity_refs", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_RESOURCESPANS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE), "resource", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_SCOPESPANS), "scope_spans", "", &[]),
    (3, K::String, false, None, "schema_url", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_SCOPESPANS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE), "scope", "", &[]),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_SPAN), "spans", "", &[]),
    (3, K::String, false, None, "schema_url", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_SPAN: Msg = Msg(&[
    (1, K::Bytes, false, None, "trace_id", "", &[]),
    (2, K::Bytes, false, None, "span_id", "", &[]),
    (3, K::String, false, None, "trace_state", "", &[]),
    (4, K::Bytes, false, None, "parent_span_id", "", &[]),
    (16, K::Fixed32, false, None, "flags", "", &[]),
    (5, K::String, false, None, "name", "", &[]),
    (6, K::Enum, false, None, "kind", "", &OPENTELEMETRY_PROTO_TRACE_V1_SPAN_SPANKIND),
    (7, K::Fixed64, false, None, "start_time_unix_nano", "", &[]),
    (8, K::Fixed64, false, None, "end_time_unix_nano", "", &[]),
    (9, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (10, K::Uint32, false, None, "dropped_attributes_count", "", &[]),
    (11, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_SPAN_EVENT), "events", "", &[]),
    (12, K::Uint32, false, None, "dropped_events_count", "", &[]),
    (13, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_SPAN_LINK), "links", "", &[]),
    (14, K::Uint32, false, None, "dropped_links_count", "", &[]),
    (15, K::Message, false, Some(&OPENTELEMETRY_PROTO_TRACE_V1_STATUS), "status", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_SPAN_EVENT: Msg = Msg(&[
    (1, K::Fixed64, false, None, "time_unix_nano", "", &[]),
    (2, K::String, false, None, "name", "", &[]),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (4, K::Uint32, false, None, "dropped_attributes_count", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_SPAN_LINK: Msg = Msg(&[
    (1, K::Bytes, false, None, "trace_id", "", &[]),
    (2, K::Bytes, false, None, "span_id", "", &[]),
    (3, K::String, false, None, "trace_state", "", &[]),
    (4, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE), "attributes", "", &[]),
    (5, K::Uint32, false, None, "dropped_attributes_count", "", &[]),
    (6, K::Fixed32, false, None, "flags", "", &[]),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_STATUS: Msg = Msg(&[
    (2, K::String, false, None, "message", "", &[]),
    (3, K::Enum, false, None, "code", "", &OPENTELEMETRY_PROTO_TRACE_V1_STATUS_STATUSCODE),
]);
pub static OPENTELEMETRY_PROTO_LOGS_V1_SEVERITYNUMBER: [(&str, i32); 25] = [
    ("SEVERITY_NUMBER_UNSPECIFIED", 0),
    ("SEVERITY_NUMBER_TRACE", 1),
    ("SEVERITY_NUMBER_TRACE2", 2),
    ("SEVERITY_NUMBER_TRACE3", 3),
    ("SEVERITY_NUMBER_TRACE4", 4),
    ("SEVERITY_NUMBER_DEBUG", 5),
    ("SEVERITY_NUMBER_DEBUG2", 6),
    ("SEVERITY_NUMBER_DEBUG3", 7),
    ("SEVERITY_NUMBER_DEBUG4", 8),
    ("SEVERITY_NUMBER_INFO", 9),
    ("SEVERITY_NUMBER_INFO2", 10),
    ("SEVERITY_NUMBER_INFO3", 11),
    ("SEVERITY_NUMBER_INFO4", 12),
    ("SEVERITY_NUMBER_WARN", 13),
    ("SEVERITY_NUMBER_WARN2", 14),
    ("SEVERITY_NUMBER_WARN3", 15),
    ("SEVERITY_NUMBER_WARN4", 16),
    ("SEVERITY_NUMBER_ERROR", 17),
    ("SEVERITY_NUMBER_ERROR2", 18),
    ("SEVERITY_NUMBER_ERROR3", 19),
    ("SEVERITY_NUMBER_ERROR4", 20),
    ("SEVERITY_NUMBER_FATAL", 21),
    ("SEVERITY_NUMBER_FATAL2", 22),
    ("SEVERITY_NUMBER_FATAL3", 23),
    ("SEVERITY_NUMBER_FATAL4", 24),
];
pub static OPENTELEMETRY_PROTO_METRICS_V1_AGGREGATIONTEMPORALITY: [(&str, i32); 3] = [
    ("AGGREGATION_TEMPORALITY_UNSPECIFIED", 0),
    ("AGGREGATION_TEMPORALITY_DELTA", 1),
    ("AGGREGATION_TEMPORALITY_CUMULATIVE", 2),
];
pub static OPENTELEMETRY_PROTO_TRACE_V1_SPAN_SPANKIND: [(&str, i32); 6] = [
    ("SPAN_KIND_UNSPECIFIED", 0),
    ("SPAN_KIND_INTERNAL", 1),
    ("SPAN_KIND_SERVER", 2),
    ("SPAN_KIND_CLIENT", 3),
    ("SPAN_KIND_PRODUCER", 4),
    ("SPAN_KIND_CONSUMER", 5),
];
pub static OPENTELEMETRY_PROTO_TRACE_V1_STATUS_STATUSCODE: [(&str, i32); 3] = [
    ("STATUS_CODE_UNSET", 0),
    ("STATUS_CODE_OK", 1),
    ("STATUS_CODE_ERROR", 2),
];
