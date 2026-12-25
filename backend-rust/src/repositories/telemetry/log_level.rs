//! How bad a log record is.

/// The level the dashboard's badge shows: the severity text when it names one, else the number's range.
pub const LEVEL_SQL: &str = "CASE WHEN UPPER(severity_text) IN ('FATAL','CRITICAL') THEN 6 WHEN UPPER(severity_text)='ERROR' THEN 5 WHEN UPPER(severity_text) IN ('WARN','WARNING') THEN 4 WHEN UPPER(severity_text)='INFO' THEN 3 WHEN UPPER(severity_text)='DEBUG' THEN 2 WHEN UPPER(severity_text)='TRACE' THEN 1 WHEN severity_number>=21 THEN 6 WHEN severity_number>=17 THEN 5 WHEN severity_number>=13 THEN 4 WHEN severity_number>=9 THEN 3 WHEN severity_number>=5 THEN 2 WHEN severity_number>=1 THEN 1 ELSE 0 END";
