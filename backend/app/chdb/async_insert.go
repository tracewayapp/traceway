package chdb

// AsyncInsertDefault turns ClickHouse async inserts on for every telemetry
// insert (see BatchCtx) when CH_ASYNC_INSERT is not set. An app embedding the
// backend may change it before Run; the value is read on the first insert.
var AsyncInsertDefault = false

// AsyncInsertPoolSize raises the ClickHouse connection pool above PoolSize while
// async inserts are on (see poolSize). An app whose ingest gate admits more
// concurrent requests than PoolSize sets it before Run.
var AsyncInsertPoolSize = 0
