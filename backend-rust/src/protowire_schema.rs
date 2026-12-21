// The OTLP messages as protobuf-go knows them (go.opentelemetry.io/proto/otlp v1.11.0, profiles v0.3.0):
// (field number, kind, repeated, message type), dumped from their descriptors.

pub static OPENTELEMETRY_PROTO_COLLECTOR_LOGS_V1_EXPORTLOGSSERVICEREQUEST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_LOGS_V1_RESOURCELOGS)),
]);
pub static OPENTELEMETRY_PROTO_COLLECTOR_METRICS_V1_EXPORTMETRICSSERVICEREQUEST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_RESOURCEMETRICS)),
]);
pub static OPENTELEMETRY_PROTO_COLLECTOR_PROFILES_V1DEVELOPMENT_EXPORTPROFILESSERVICEREQUEST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_RESOURCEPROFILES)),
    (2, K::Message, false, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_PROFILESDICTIONARY)),
]);
pub static OPENTELEMETRY_PROTO_COLLECTOR_TRACE_V1_EXPORTTRACESERVICEREQUEST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_RESOURCESPANS)),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE: Msg = Msg(&[
    (1, K::String, false, None),
    (2, K::Bool, false, None),
    (3, K::Int64, false, None),
    (4, K::Double, false, None),
    (5, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ARRAYVALUE)),
    (6, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUELIST)),
    (7, K::Bytes, false, None),
    (8, K::Int32, false, None),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_ARRAYVALUE: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE)),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_ENTITYREF: Msg = Msg(&[
    (1, K::String, false, None),
    (2, K::String, false, None),
    (3, K::String, true, None),
    (4, K::String, true, None),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE: Msg = Msg(&[
    (1, K::String, false, None),
    (2, K::String, false, None),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (4, K::Uint32, false, None),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE: Msg = Msg(&[
    (1, K::String, false, None),
    (2, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE)),
    (3, K::Int32, false, None),
]);
pub static OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUELIST: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
]);
pub static OPENTELEMETRY_PROTO_LOGS_V1_LOGRECORD: Msg = Msg(&[
    (1, K::Fixed64, false, None),
    (11, K::Fixed64, false, None),
    (2, K::Enum, false, None),
    (3, K::String, false, None),
    (5, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE)),
    (6, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (7, K::Uint32, false, None),
    (8, K::Fixed32, false, None),
    (9, K::Bytes, false, None),
    (10, K::Bytes, false, None),
    (12, K::String, false, None),
]);
pub static OPENTELEMETRY_PROTO_LOGS_V1_RESOURCELOGS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_LOGS_V1_SCOPELOGS)),
    (3, K::String, false, None),
]);
pub static OPENTELEMETRY_PROTO_LOGS_V1_SCOPELOGS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_LOGS_V1_LOGRECORD)),
    (3, K::String, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_EXEMPLAR: Msg = Msg(&[
    (7, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (2, K::Fixed64, false, None),
    (3, K::Double, false, None),
    (6, K::Sfixed64, false, None),
    (4, K::Bytes, false, None),
    (5, K::Bytes, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAM: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT)),
    (2, K::Enum, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (2, K::Fixed64, false, None),
    (3, K::Fixed64, false, None),
    (4, K::Fixed64, false, None),
    (5, K::Double, false, None),
    (6, K::Sint32, false, None),
    (7, K::Fixed64, false, None),
    (8, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT_BUCKETS)),
    (9, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT_BUCKETS)),
    (10, K::Uint32, false, None),
    (11, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXEMPLAR)),
    (12, K::Double, false, None),
    (13, K::Double, false, None),
    (14, K::Double, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAMDATAPOINT_BUCKETS: Msg = Msg(&[
    (1, K::Sint32, false, None),
    (2, K::Uint64, true, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_GAUGE: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_NUMBERDATAPOINT)),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_HISTOGRAM: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_HISTOGRAMDATAPOINT)),
    (2, K::Enum, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_HISTOGRAMDATAPOINT: Msg = Msg(&[
    (9, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (2, K::Fixed64, false, None),
    (3, K::Fixed64, false, None),
    (4, K::Fixed64, false, None),
    (5, K::Double, false, None),
    (6, K::Fixed64, true, None),
    (7, K::Double, true, None),
    (8, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXEMPLAR)),
    (10, K::Uint32, false, None),
    (11, K::Double, false, None),
    (12, K::Double, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_METRIC: Msg = Msg(&[
    (1, K::String, false, None),
    (2, K::String, false, None),
    (3, K::String, false, None),
    (5, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_GAUGE)),
    (7, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SUM)),
    (9, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_HISTOGRAM)),
    (10, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXPONENTIALHISTOGRAM)),
    (11, K::Message, false, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SUMMARY)),
    (12, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_NUMBERDATAPOINT: Msg = Msg(&[
    (7, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (2, K::Fixed64, false, None),
    (3, K::Fixed64, false, None),
    (4, K::Double, false, None),
    (6, K::Sfixed64, false, None),
    (5, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_EXEMPLAR)),
    (8, K::Uint32, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_RESOURCEMETRICS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SCOPEMETRICS)),
    (3, K::String, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SCOPEMETRICS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_METRIC)),
    (3, K::String, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SUM: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_NUMBERDATAPOINT)),
    (2, K::Enum, false, None),
    (3, K::Bool, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SUMMARY: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SUMMARYDATAPOINT)),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SUMMARYDATAPOINT: Msg = Msg(&[
    (7, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (2, K::Fixed64, false, None),
    (3, K::Fixed64, false, None),
    (4, K::Fixed64, false, None),
    (5, K::Double, false, None),
    (6, K::Message, true, Some(&OPENTELEMETRY_PROTO_METRICS_V1_SUMMARYDATAPOINT_VALUEATQUANTILE)),
    (8, K::Uint32, false, None),
]);
pub static OPENTELEMETRY_PROTO_METRICS_V1_SUMMARYDATAPOINT_VALUEATQUANTILE: Msg = Msg(&[
    (1, K::Double, false, None),
    (2, K::Double, false, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_FUNCTION: Msg = Msg(&[
    (1, K::Int32, false, None),
    (2, K::Int32, false, None),
    (3, K::Int32, false, None),
    (4, K::Int64, false, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_KEYVALUEANDUNIT: Msg = Msg(&[
    (1, K::Int32, false, None),
    (2, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ANYVALUE)),
    (3, K::Int32, false, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LINE: Msg = Msg(&[
    (1, K::Int32, false, None),
    (2, K::Int64, false, None),
    (3, K::Int64, false, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LINK: Msg = Msg(&[
    (1, K::Bytes, false, None),
    (2, K::Bytes, false, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LOCATION: Msg = Msg(&[
    (1, K::Int32, false, None),
    (2, K::Uint64, false, None),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LINE)),
    (4, K::Int32, true, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_MAPPING: Msg = Msg(&[
    (1, K::Uint64, false, None),
    (2, K::Uint64, false, None),
    (3, K::Uint64, false, None),
    (4, K::Int32, false, None),
    (5, K::Int32, true, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_PROFILE: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_VALUETYPE)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_SAMPLE)),
    (3, K::Fixed64, false, None),
    (4, K::Uint64, false, None),
    (5, K::Message, false, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_VALUETYPE)),
    (6, K::Int64, false, None),
    (7, K::Bytes, false, None),
    (8, K::Uint32, false, None),
    (9, K::String, false, None),
    (10, K::Bytes, false, None),
    (11, K::Int32, true, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_PROFILESDICTIONARY: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_MAPPING)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LOCATION)),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_FUNCTION)),
    (4, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_LINK)),
    (5, K::String, true, None),
    (6, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_KEYVALUEANDUNIT)),
    (7, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_STACK)),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_RESOURCEPROFILES: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_SCOPEPROFILES)),
    (3, K::String, false, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_SAMPLE: Msg = Msg(&[
    (1, K::Int32, false, None),
    (2, K::Int32, true, None),
    (3, K::Int32, false, None),
    (4, K::Int64, true, None),
    (5, K::Fixed64, true, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_SCOPEPROFILES: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_PROFILE)),
    (3, K::String, false, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_STACK: Msg = Msg(&[
    (1, K::Int32, true, None),
]);
pub static OPENTELEMETRY_PROTO_PROFILES_V1DEVELOPMENT_VALUETYPE: Msg = Msg(&[
    (1, K::Int32, false, None),
    (2, K::Int32, false, None),
]);
pub static OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE: Msg = Msg(&[
    (1, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (2, K::Uint32, false, None),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_ENTITYREF)),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_RESOURCESPANS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_RESOURCE_V1_RESOURCE)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_SCOPESPANS)),
    (3, K::String, false, None),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_SCOPESPANS: Msg = Msg(&[
    (1, K::Message, false, Some(&OPENTELEMETRY_PROTO_COMMON_V1_INSTRUMENTATIONSCOPE)),
    (2, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_SPAN)),
    (3, K::String, false, None),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_SPAN: Msg = Msg(&[
    (1, K::Bytes, false, None),
    (2, K::Bytes, false, None),
    (3, K::String, false, None),
    (4, K::Bytes, false, None),
    (16, K::Fixed32, false, None),
    (5, K::String, false, None),
    (6, K::Enum, false, None),
    (7, K::Fixed64, false, None),
    (8, K::Fixed64, false, None),
    (9, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (10, K::Uint32, false, None),
    (11, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_SPAN_EVENT)),
    (12, K::Uint32, false, None),
    (13, K::Message, true, Some(&OPENTELEMETRY_PROTO_TRACE_V1_SPAN_LINK)),
    (14, K::Uint32, false, None),
    (15, K::Message, false, Some(&OPENTELEMETRY_PROTO_TRACE_V1_STATUS)),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_SPAN_EVENT: Msg = Msg(&[
    (1, K::Fixed64, false, None),
    (2, K::String, false, None),
    (3, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (4, K::Uint32, false, None),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_SPAN_LINK: Msg = Msg(&[
    (1, K::Bytes, false, None),
    (2, K::Bytes, false, None),
    (3, K::String, false, None),
    (4, K::Message, true, Some(&OPENTELEMETRY_PROTO_COMMON_V1_KEYVALUE)),
    (5, K::Uint32, false, None),
    (6, K::Fixed32, false, None),
]);
pub static OPENTELEMETRY_PROTO_TRACE_V1_STATUS: Msg = Msg(&[
    (2, K::String, false, None),
    (3, K::Enum, false, None),
]);
