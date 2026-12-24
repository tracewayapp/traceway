//! Starting and stopping the server.

use super::*;
use crate::app::Known;
#[cfg(not(feature = "pgch"))]
use crate::database::{connect, migrate};

// Go's goroutine stacks grow to 1 GB, so nesting Go reads (10000-deep JSON, a 16 KB query of
// parentheses) never overflows it. Every thread here gets room for the same.
pub const STACK: usize = 256 << 20;

// A request holds a thread while it waits for a database, so there are more of them than ClickHouse
// connections and the statements waiting for one: pages that need no ClickHouse keep answering.
const BLOCKING: usize = 4096;

/// Half of what the cgroup allows is left to the threads that requests start and to its other processes.
fn blocking_threads() -> usize {
    let own = std::fs::read_to_string("/proc/self/cgroup").unwrap_or_default();
    let own = own.lines().find_map(|l| l.strip_prefix("0::/"));
    std::path::Path::new("/sys/fs/cgroup")
        .join(own.unwrap_or_default())
        .ancestors()
        .filter_map(|dir| std::fs::read_to_string(dir.join("pids.max")).ok())
        .filter_map(|limit| limit.trim().parse::<usize>().ok())
        .fold(BLOCKING, |n, limit| n.min(limit / 2))
        .max(1)
}

// glibc keeps what the threads of finished requests freed, under load more than the server uses.
#[cfg(target_env = "gnu")]
fn return_freed_memory() -> std::io::Result<()> {
    std::thread::Builder::new()
        .name("freed-memory".into())
        .spawn(|| {
            loop {
                std::thread::sleep(Duration::from_secs(10));
                // SAFETY: no arguments to get wrong, and it locks each heap it works on.
                unsafe { libc::malloc_trim(0) };
            }
        })?;
    Ok(())
}

pub fn run(extensions: Extensions) -> anyhow::Result<()> {
    // SAFETY: no other thread exists yet.
    unsafe { dotenv::load() };
    if env::var("RUST_MIN_STACK")
        .ok()
        .and_then(|v| v.parse::<usize>().ok())
        .is_none_or(|n| n < STACK)
    {
        // Safety: no other thread exists yet.
        unsafe { env::set_var("RUST_MIN_STACK", STACK.to_string()) }
    }
    let startup = ext::install(extensions);
    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .thread_stack_size(STACK)
        .max_blocking_threads(blocking_threads())
        .build()?
        .block_on(run_async(startup))
}
async fn run_async(startup: Vec<ext::PostStartupHook>) -> anyhow::Result<()> {
    let reporter = monitoring::Reporter::start();
    let result = serve(reporter, startup).await;
    if let Err(e) = &result
        && monitoring::enabled()
    {
        // Go's exitOnMisconfiguration: the reason reaches self-monitoring before the exit.
        monitoring::fatal(&format!("FATAL: {e}"));
        monitoring::stop(Duration::from_secs(5));
    }
    result
}
/// An empty SQLITE_PATH is an unset one, as in the environment reference. SQLite itself takes it for a
/// temporary database, deleted at exit.
#[cfg(not(feature = "pgch"))]
pub fn sqlite_path() -> String {
    env::var("SQLITE_PATH")
        .ok()
        .filter(|path| !path.is_empty())
        .unwrap_or_else(|| "traceway.db".into())
}
async fn serve(
    reporter: Option<monitoring::Reporter>,
    startup: Vec<ext::PostStartupHook>,
) -> anyhow::Result<()> {
    let proxies = proxies::Proxies::from_env()?;
    symbols::check_settings()?;
    let secret = env::var("JWT_SECRET").map_err(|_| {
        anyhow::anyhow!("JWT_SECRET is required: set a unique value of at least 32 bytes")
    })?;
    monitoring::blocking(storage::init).await??;
    anyhow::ensure!(
        secret.len() >= 32
            && !matches!(
                hex::encode(Sha256::digest(&secret)).as_str(),
                "87710a3651ef56a2d43bfaafce1ee73dc8228c3c071788c8165bcf313e873127"
                    | "e7e45a50bcc0f78bf9cf470d4600937c1eeb0bda41d7eba67e3951a536f39221"
            ),
        "JWT_SECRET must be unique and at least 32 bytes"
    );
    #[cfg(not(feature = "pgch"))]
    let path = sqlite_path();
    let ports = env::var("PORTS")
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or("80,8082".into());
    let mut reserved = vec![];
    for value in ports.split(',').map(str::trim).filter(|s| !s.is_empty()) {
        let Ok(port) = value.parse::<u16>() else {
            monitoring::log(&format!("WARNING: not listening on :{value}: invalid port"));
            continue;
        };
        match http::reserve(port) {
            Ok(socket) => reserved.push(socket),
            Err(e) => monitoring::log(&format!("WARNING: not listening on :{port}: {e}")),
        }
    }
    anyhow::ensure!(
        !reserved.is_empty(),
        "could not listen on any port in PORTS"
    );
    let port = reserved[0]
        .local_addr()?
        .as_socket()
        .map_or(0, |address| address.port());
    let expected = if cfg!(feature = "pgch") {
        "postgres"
    } else {
        "sqlite"
    };
    if let Ok(kind) = env::var("DB_TYPE") {
        anyhow::ensure!(
            kind.is_empty() || kind == expected,
            "This binary requires DB_TYPE={expected}"
        );
    }
    let heartbeat = systemd::migrations();
    #[cfg(feature = "pgch")]
    let (main_db, telemetry_db) = monitoring::blocking(remote::open).await??;
    #[cfg(not(feature = "pgch"))]
    let mut main_db = connect(&path, false)?;
    #[cfg(not(feature = "pgch"))]
    let mut telemetry_db = telemetry::open_store(&path)?;
    #[cfg(not(feature = "pgch"))]
    {
        migrate(&mut main_db, "sqlite", SQLITE)?;
        telemetry::migrate(&mut telemetry_db)?;
    }
    let (slo_wake, wakeups) = std::sync::mpsc::sync_channel(1);
    let (progress, start_progress) = sdk::progress::Progress::new();
    let (recordings, uploads) = recordings::Queue::new();
    let app = App {
        proxies,
        reporter,
        draining: Arc::default(),
        recordings,
        executor: monitor::Executor::default(),
        client_metrics: Mutex::default(),
        client_flush: Mutex::default(),
        client_logs: Mutex::default(),
        client_slots: admission::Admission::client_slots(),
        progress,
        providers: monitoring::blocking(sso::providers).await?,
        health: overview::Health::default(),
        slo_publish: Mutex::default(),
        slo_wake,
        local: format!("http://127.0.0.1:{port}"),
        mcp: mcp::Sessions::default(),
        gate: admission::Admission::from_env(),
        upload_gate: admission::Admission::uploads(),
        polls: admission::Admission::polls(),
        report_limit: env::var("REPORT_MAX_BODY_MB")
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .filter(|v| *v > 0)
            .and_then(|v| v.checked_mul(1024 * 1024))
            .unwrap_or(64 * 1024 * 1024),
        main: Mutex::new(main_db),
        #[cfg(feature = "pgch")]
        readers: remote::readers(),
        #[cfg(feature = "pgch")]
        lookups: remote::lookups(),
        #[cfg(not(feature = "pgch"))]
        views: views::open(&telemetry_db, &path)?,
        #[cfg(feature = "duckdb")]
        log_writers: ingest::Writers::new(&telemetry_db)?,
        telemetry: Mutex::new(telemetry_db),
        secret,
        url: origin::configured(),
        limits: Default::default(),
        issue_cooldowns: Mutex::default(),
        late_events: Default::default(),
        histograms: Mutex::default(),
        rotations: Default::default(),
        registered: Default::default(),
        known: Known::default(),
    };
    let app = Arc::new(app);
    auth::start_touches(&app);
    backfill::run(&app)?;
    drop(heartbeat);
    bootstrap::apply(&app)?;
    #[cfg(feature = "pgch")]
    unwind::connection(&app.main).share()?;
    let mut listeners = vec![];
    for socket in reserved {
        let addr = socket.local_addr()?.as_socket();
        match http::listen(socket) {
            Ok(listener) => listeners.push(listener),
            Err(e) => monitoring::log(&format!("WARNING: not listening on {addr:?}: {e}")),
        }
    }
    anyhow::ensure!(
        !listeners.is_empty(),
        "could not listen on any port in PORTS"
    );
    // Before the workers take leases and claim runs, which only a clean stop hands back.
    let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
    let mut interrupt = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::interrupt())?;
    monitor::runner::start(&app)?;
    start_progress(&app);
    monitoring::log(if env::var("SMTP_ENABLED").as_deref() == Ok("true") {
        "Email service initialized with SMTP"
    } else {
        "Email service initialized in log-only mode (SMTP disabled)"
    });
    monitor::start(&app);
    ingest::Registry::start(&app);
    slo::start(&app, wakeups);
    retention::start(&app);
    #[cfg(target_env = "gnu")]
    return_freed_memory()?;
    moveover::start(&app);
    let recordings = recordings::start(&app, uploads);
    client_metrics::start(&app);
    monitoring::start(&app);
    for hook in startup {
        hook(ext::Context(app.clone()));
    }
    let weak = Arc::downgrade(&app);
    tokio::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(60)).await;
            let Some(app) = weak.upgrade() else { break };
            unwind::tick(|| app.mcp.prune());
        }
    });
    let router = http::router(app.clone());
    let mut servers = tokio::task::JoinSet::new();
    let (shutdown, stop) = tokio::sync::watch::channel(false);
    for listener in listeners.iter().skip(1).chain(listeners.first()) {
        if let Ok(addr) = listener.local_addr() {
            monitoring::log(&format!("Starting server on {addr}"));
        }
    }
    for listener in listeners {
        servers.spawn(http::serve(listener, router.clone(), stop.clone()));
    }
    systemd::ready();
    let signal = tokio::select! {
        _=term.recv()=>Some(libc::SIGTERM),
        _=interrupt.recv()=>Some(libc::SIGINT),
        Some(result)=servers.join_next()=>{result?; None}
    };
    let seconds = env::var("SHUTDOWN_TIMEOUT_SECONDS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|s| (1..=3600).contains(s))
        .unwrap_or(25);
    let deadline = Instant::now() + Duration::from_secs(seconds);
    let stopping = app.clone();
    // The listeners stay open meanwhile: this instance may be its own OTLP collector.
    monitoring::blocking(move || shut_down(&stopping, deadline, recordings)).await?;
    let _ = shutdown.send(true);
    let _ = tokio::time::timeout(Duration::from_secs(1), servers.join_all()).await;
    if let Some(signal) = signal {
        // End exactly as the signal would have without a handler.
        unsafe {
            libc::signal(signal, libc::SIG_DFL);
            libc::raise(signal);
        }
        std::thread::sleep(Duration::from_secs(1));
        std::process::exit(1);
    }
    Ok(())
}

// Go's cmd.Shutdown: hand SLO shards and claimed monitor runs back and save the
// client metric cells, all under one deadline. Self-monitoring keeps exporting
// throughout, with a snapshot halfway, and shuts down last.
fn shut_down(app: &Arc<App>, deadline: Instant, recordings: Option<tokio::task::JoinHandle<()>>) {
    type Work = fn(&App);
    let drain: Work = |app| {
        if let Err(e) = client_metrics::flush(app) {
            monitoring::capture_error("client metrics flush failed", &e.message())
        }
    };
    let (done, finished) = std::sync::mpsc::channel::<()>();
    let start = |work: Box<dyn FnOnce(&App) + Send>| {
        let (app, done) = (app.clone(), done.clone());
        std::thread::spawn(move || {
            work(&app);
            let _ = done.send(());
        });
    };
    #[cfg_attr(not(feature = "pgch"), allow(unused_mut))]
    let mut workers: Vec<Work> = vec![drain, |app| {
        if let Err(e) = app.executor.stop(app) {
            monitoring::capture_error("monitor handoff failed", &e.message())
        }
    }];
    #[cfg(feature = "pgch")]
    workers.push(|app| {
        if let Err(e) = slo::shards::release(app) {
            monitoring::capture_error("SLO handoff failed", &e.message())
        }
    });
    let runtime = tokio::runtime::Handle::current();
    start(Box::new(move |app| {
        *runtime.block_on(app.draining.write()) = true;
        app.recordings.close();
        // The uploads run on Tokio while extensions flush their usage.
        ext::shut_down();
        if let Some(task) = recordings
            && let Err(e) = runtime.block_on(task)
        {
            monitoring::capture(format!("recording batcher failed during shutdown: {e}"));
        }
    }));
    let mut pending = workers.len() + 1;
    for work in workers {
        start(Box::new(work));
    }
    let mut midpoint = app
        .reporter
        .is_some()
        .then(|| Instant::now() + deadline.saturating_duration_since(Instant::now()) / 2);
    let mut final_drain = true;
    while pending > 0 {
        let until = midpoint.unwrap_or(deadline).min(deadline);
        match finished.recv_timeout(until.saturating_duration_since(Instant::now())) {
            Ok(()) => {
                pending -= 1;
                // Ingest can still buffer cells during the handoffs.
                if pending == 0 && final_drain && Instant::now() < deadline {
                    final_drain = false;
                    pending += 1;
                    start(Box::new(drain));
                }
            }
            Err(_) if Instant::now() < deadline && midpoint.take().is_some() => {
                pending += 1;
                start(Box::new(move |app: &App| {
                    if let Some(reporter) = &app.reporter {
                        reporter.flush(deadline.saturating_duration_since(Instant::now()))
                    }
                }));
            }
            Err(_) => {
                monitoring::log("ERROR: shutdown deadline expired with unfinished work");
                break;
            }
        }
    }
    if let Some(reporter) = &app.reporter {
        reporter.stop(deadline.saturating_duration_since(Instant::now()))
    }
}
