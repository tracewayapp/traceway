//! Starting and stopping the server.

pub mod bootstrap;
pub mod connection;
mod shutdown;
pub mod systemd;

use std::{
    env, fs, io,
    path::Path,
    sync::{Arc, Mutex, mpsc},
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, bail, ensure};
use sha2::{Digest, Sha256};
use socket2::Socket;
use tokio::{
    net::TcpListener,
    signal::unix::{Signal, SignalKind, signal},
    sync::{mpsc::Receiver, watch},
    task::{JoinHandle, JoinSet},
    time,
};

use crate::{
    Connection, Extensions,
    app::App,
    backfill::{self, source_maps},
    client_metrics,
    config::dotenv,
    controllers::{self, public_status},
    ext, files, ingest,
    memory::Shared,
    middleware::{admission::Admission, proxies::Proxies},
    monitoring, moveover, notifications, recordings, retention, sdk,
    services::{origin, sso::provider, token_usage},
    slo, storage, symbols, synthetics, unwind,
};
#[cfg(not(feature = "pgch"))]
use crate::{
    SQLITE,
    db::{
        embedded::{connect, migrate},
        telemetry,
        together::Together,
        views,
    },
};

const DATABASE: &str = if cfg!(feature = "pgch") {
    "postgres"
} else {
    "sqlite"
};
/// Secrets that were once public, by their SHA-256.
const LEAKED_SECRETS: [&str; 2] = [
    "87710a3651ef56a2d43bfaafce1ee73dc8228c3c071788c8165bcf313e873127",
    "e7e45a50bcc0f78bf9cf470d4600937c1eeb0bda41d7eba67e3951a536f39221",
];
/// A request holds a thread while it waits for a database, so there are more of them than ClickHouse
/// connections and the statements waiting for one: pages that need no ClickHouse keep answering.
const MAX_BLOCKING_THREADS: usize = 4096;
const DEFAULT_REPORT_MB: usize = 64;

/// Runs the server until it is told to stop.
pub fn run(extensions: Extensions) -> anyhow::Result<()> {
    if let Err(error) = files::raise_limit() {
        monitoring::log(&format!("WARNING: the limit of open files stays: {error}"));
    }
    dotenv::load_if_single_threaded();
    let startup = ext::install(extensions);
    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .max_blocking_threads(blocking_threads())
        .build()?
        .block_on(async {
            let reporter = monitoring::Reporter::start();
            let result = serve(reporter, startup).await;
            if let Err(error) = &result
                && monitoring::enabled()
            {
                // The reason reaches self-monitoring before the process exits.
                monitoring::fatal(&format!("FATAL: {error:#}"));
                monitoring::stop(Duration::from_secs(5));
            }
            result
        })
}

/// Half of what the cgroup allows is left to the threads that requests start and to its other processes.
fn blocking_threads() -> usize {
    let own = fs::read_to_string("/proc/self/cgroup").unwrap_or_default();
    let own = own.lines().find_map(|line| line.strip_prefix("0::/"));
    Path::new("/sys/fs/cgroup")
        .join(own.unwrap_or_default())
        .ancestors()
        .filter_map(|dir| fs::read_to_string(dir.join("pids.max")).ok())
        .filter_map(|limit| limit.trim().parse::<usize>().ok())
        .fold(MAX_BLOCKING_THREADS, |threads, limit| {
            threads.min(limit / 2)
        })
        .max(1)
}

async fn serve(
    reporter: Option<monitoring::Reporter>,
    startup: Vec<ext::PostStartupHook>,
) -> anyhow::Result<()> {
    let proxies = Proxies::from_env()?;
    symbols::check_settings()?;
    let secret = secret()?;
    monitoring::blocking(storage::init).await??;
    let reserved = reserve_ports()?;
    let port = reserved[0].local_addr()?.as_socket();
    let port = port.map_or(0, |address| address.port());
    if let Ok(kind) = env::var("DB_TYPE") {
        ensure!(
            kind.is_empty() || kind == DATABASE,
            "This binary requires DB_TYPE={DATABASE}"
        );
    }

    let heartbeat = systemd::migrations();
    #[cfg(feature = "pgch")]
    let telemetry_db = monitoring::blocking(|| {
        let (mut main_db, telemetry_db) = crate::db::remote::open()?;
        prepare(&mut main_db)?;
        anyhow::Ok(telemetry_db)
    })
    .await??;
    #[cfg(not(feature = "pgch"))]
    let path = sqlite_path();
    #[cfg(not(feature = "pgch"))]
    let (mut main_db, telemetry_db) = open(&path)?;
    #[cfg(not(feature = "pgch"))]
    prepare(&mut main_db)?;
    drop(heartbeat);
    let (slo_wake, wakeups) = mpsc::sync_channel(1);
    let (progress, start_progress) = sdk::progress::Progress::new();
    let (recordings, uploads) = recordings::Queue::new();
    let app = Arc::new(App {
        proxies,
        reporter,
        draining: Arc::default(),
        recordings,
        executor: crate::synthetics::lifecycle::Executor::default(),
        client_metrics: Mutex::default(),
        client_flush: Mutex::default(),
        client_logs: Mutex::default(),
        client_slots: Admission::client_metrics(),
        progress,
        providers: monitoring::blocking(provider::providers).await?,
        health: Default::default(),
        slo_publish: Mutex::default(),
        slo_wake,
        local: format!("http://127.0.0.1:{port}"),
        mcp: Default::default(),
        gate: Admission::ingest(),
        upload_gate: Admission::uploads(),
        polls: Admission::polls(),
        report_limit: report_limit(),
        #[cfg(not(feature = "pgch"))]
        main: Mutex::new(main_db),
        #[cfg(feature = "pgch")]
        writers: crate::db::remote::writers(),
        #[cfg(feature = "pgch")]
        readers: crate::db::remote::readers(),
        #[cfg(feature = "pgch")]
        lookups: crate::db::remote::lookups(),
        #[cfg(not(feature = "pgch"))]
        views: views::open(&telemetry_db, &path)?,
        #[cfg(not(feature = "pgch"))]
        appends: Together::new(telemetry::writers()),
        #[cfg(feature = "duckdb")]
        appenders: telemetry::Writers::new(&telemetry_db)?,
        telemetry: Mutex::new(telemetry_db),
        secret,
        url: origin::configured(),
        limits: Default::default(),
        rules: Default::default(),
        late_events: Default::default(),
        histograms: Mutex::default(),
        rotations: Default::default(),
        registered: Default::default(),
        known: Default::default(),
        status_pages: Shared::new(public_status::HOLDS),
    });
    token_usage::start_touches(&app);
    source_maps::start(&app);

    let listeners = listen(reserved)?;
    // Before the workers take leases and claim runs, which only a clean stop hands back.
    let mut signals = Signals::new()?;
    synthetics::browser::start(&app)?;
    start_progress(&app);
    let served = app.clone();
    let recordings =
        monitoring::blocking(move || start_workers(&served, wakeups, uploads)).await??;
    for hook in startup {
        hook(ext::Context(app.clone()));
    }
    prune_mcp_sessions(&app);

    let router = controllers::router(app.clone());
    let (stop, stopped) = watch::channel(false);
    let mut servers = JoinSet::new();
    for listener in listeners {
        if let Ok(address) = listener.local_addr() {
            monitoring::log(&format!("Starting server on {address}"));
        }
        servers.spawn(connection::serve(listener, router.clone(), stopped.clone()));
    }
    systemd::ready();
    let signal = tokio::select! {
        signal = signals.next() => Some(signal),
        Some(ended) = servers.join_next() => { ended?; None }
    };

    let deadline = Instant::now() + shutdown_timeout();
    // The listeners stay open meanwhile: this instance may be its own OTLP collector.
    monitoring::blocking(move || shutdown::finish_work(&app, deadline, recordings)).await?;
    let _ = stop.send(true);
    let drain = deadline
        .saturating_duration_since(Instant::now())
        .max(Duration::from_secs(1));
    let _ = time::timeout(drain, servers.join_all()).await;
    if let Some(signal) = signal {
        end_by(signal);
    }
    Ok(())
}

/// What must be done before the first request.
fn prepare(main: &mut Connection) -> anyhow::Result<()> {
    backfill::run(main)?;
    bootstrap::apply(main)
}

/// Most of them read a store first, which must not hold up a thread of the runtime.
fn start_workers(
    app: &Arc<App>,
    wakeups: mpsc::Receiver<()>,
    uploads: Receiver<recordings::Job>,
) -> anyhow::Result<Option<JoinHandle<()>>> {
    log_email_mode();
    notifications::start(app);
    ingest::Registry::start(app);
    slo::start(app, wakeups);
    retention::start(app);
    #[cfg(target_env = "gnu")]
    return_freed_memory()?;
    moveover::start(app);
    let recordings = recordings::start(app, uploads);
    client_metrics::start(app);
    monitoring::start(app);
    Ok(recordings)
}

fn secret() -> anyhow::Result<String> {
    let secret = env::var("JWT_SECRET")
        .context("JWT_SECRET is required: set a unique value of at least 32 bytes")?;
    let hash = hex::encode(Sha256::digest(&secret));
    ensure!(
        secret.len() >= 32 && !LEAKED_SECRETS.contains(&hash.as_str()),
        "JWT_SECRET must be unique and at least 32 bytes"
    );
    Ok(secret)
}

/// Takes the ports before anything else is started. One that is taken is no reason to stop.
fn reserve_ports() -> anyhow::Result<Vec<Socket>> {
    let ports = env::var("PORTS").ok().filter(|ports| !ports.is_empty());
    let ports = ports.unwrap_or_else(|| "80,8082".into());
    let mut reserved = vec![];
    for value in ports.split(',').map(str::trim).filter(|s| !s.is_empty()) {
        let Ok(port) = value.parse::<u16>() else {
            monitoring::log(&format!("WARNING: not listening on :{value}: invalid port"));
            continue;
        };
        match connection::reserve(port) {
            Ok(socket) => reserved.push(socket),
            Err(error) => {
                monitoring::log(&format!("WARNING: not listening on :{port}: {error}"));
            }
        }
    }
    if reserved.is_empty() {
        bail!("could not listen on any port in PORTS");
    }
    Ok(reserved)
}

fn listen(reserved: Vec<Socket>) -> anyhow::Result<Vec<TcpListener>> {
    let mut listeners = vec![];
    for socket in reserved {
        let address = socket.local_addr()?.as_socket();
        match connection::listen(socket) {
            Ok(listener) => listeners.push(listener),
            Err(error) => {
                monitoring::log(&format!("WARNING: not listening on {address:?}: {error}"));
            }
        }
    }
    if listeners.is_empty() {
        bail!("could not listen on any port in PORTS");
    }
    Ok(listeners)
}

/// An empty SQLITE_PATH is an unset one, as in the environment reference. SQLite itself takes it for a
/// temporary database, deleted at exit.
#[cfg(not(feature = "pgch"))]
pub fn sqlite_path() -> String {
    let path = env::var("SQLITE_PATH").ok().filter(|path| !path.is_empty());
    path.unwrap_or_else(|| "traceway.db".into())
}

#[cfg(not(feature = "pgch"))]
fn open(path: &str) -> anyhow::Result<(crate::Connection, telemetry::Connection)> {
    let mut main = connect(path, false)?;
    let mut store = telemetry::open_store(path)?;
    migrate(&mut main, "sqlite", SQLITE)?;
    telemetry::migrate(&mut store)?;
    Ok((main, store))
}

/// The most bytes a report of an SDK may have.
fn report_limit() -> usize {
    let megabytes = env::var("REPORT_MAX_BODY_MB").ok();
    megabytes
        .and_then(|megabytes| megabytes.parse::<usize>().ok())
        .filter(|megabytes| *megabytes > 0)
        .and_then(|megabytes| megabytes.checked_mul(1 << 20))
        .unwrap_or(DEFAULT_REPORT_MB << 20)
}

fn shutdown_timeout() -> Duration {
    let seconds = env::var("SHUTDOWN_TIMEOUT_SECONDS").ok();
    let seconds = seconds
        .and_then(|seconds| seconds.parse().ok())
        .filter(|seconds| (1..=3600).contains(seconds));
    Duration::from_secs(seconds.unwrap_or(25))
}

fn log_email_mode() {
    let smtp = env::var("SMTP_ENABLED").is_ok_and(|enabled| enabled == "true");
    monitoring::log(if smtp {
        "Email service initialized with SMTP"
    } else {
        "Email service initialized in log-only mode (SMTP disabled)"
    });
}

/// glibc keeps what the threads of finished requests freed, under load more than the server uses.
#[cfg(target_env = "gnu")]
#[expect(unsafe_code)]
fn return_freed_memory() -> io::Result<()> {
    let thread = thread::Builder::new().name("freed-memory".into());
    thread.spawn(|| {
        loop {
            thread::sleep(Duration::from_secs(10));
            // SAFETY: no arguments to get wrong, and it locks each heap it works on.
            unsafe { libc::malloc_trim(0) };
        }
    })?;
    Ok(())
}

fn prune_mcp_sessions(app: &Arc<App>) {
    let app = Arc::downgrade(app);
    tokio::spawn(async move {
        loop {
            time::sleep(Duration::from_secs(60)).await;
            let Some(app) = app.upgrade() else { break };
            unwind::tick(|| app.mcp.prune());
        }
    });
}

/// What asks the server to stop.
struct Signals {
    terminate: Signal,
    interrupt: Signal,
}

impl Signals {
    fn new() -> io::Result<Self> {
        Ok(Self {
            terminate: signal(SignalKind::terminate())?,
            interrupt: signal(SignalKind::interrupt())?,
        })
    }

    async fn next(&mut self) -> SignalKind {
        tokio::select! {
            _ = self.terminate.recv() => SignalKind::terminate(),
            _ = self.interrupt.recv() => SignalKind::interrupt(),
        }
    }
}

/// Ends the process as `signal` would have without a handler, which its parent can tell.
#[expect(unsafe_code)]
fn end_by(signal: SignalKind) -> ! {
    let signal = signal.as_raw_value();
    // SAFETY: both take a valid signal, and the default action needs no handler.
    unsafe {
        libc::signal(signal, libc::SIG_DFL);
        libc::raise(signal);
    }
    thread::sleep(Duration::from_secs(1));
    std::process::exit(1)
}
