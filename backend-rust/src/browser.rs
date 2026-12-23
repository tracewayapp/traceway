use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use serde_json::{Value, json};
use std::{
    env, fs,
    io::{Read, Seek, SeekFrom},
    os::unix::{fs::OpenOptionsExt, process::CommandExt},
    path::{Path, PathBuf},
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant},
};

pub struct Harness {
    root: PathBuf,
    node: PathBuf,
    browsers: PathBuf,
    isolated: bool,
}
fn read_file(dir: &Path, path: &Path, limit: usize) -> Result<Vec<u8>> {
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let meta = file.metadata()?;
    ensure!(
        meta.is_file() && meta.len() <= limit as u64,
        "invalid artifact"
    );
    let actual = fs::read_link(format!(
        "/proc/self/fd/{}",
        std::os::fd::AsRawFd::as_raw_fd(&file)
    ))?;
    ensure!(actual.starts_with(dir), "invalid artifact location");
    let mut bytes = vec![];
    file.take(limit as u64).read_to_end(&mut bytes)?;
    Ok(bytes)
}
impl Harness {
    pub fn load(default: &str) -> Result<Self> {
        let root = PathBuf::from(
            env::var("SYNTHETICS_PLAYWRIGHT_DIR")
                .ok()
                .filter(|dir| !dir.is_empty())
                .unwrap_or_else(|| default.into()),
        )
        .canonicalize()
        .context("missing Playwright harness")?;
        ensure!(
            root.join("node_modules/@playwright/test/cli.js").is_file(),
            "missing @playwright/test in {}",
            root.display()
        );
        let node = env::split_paths(&env::var_os("PATH").unwrap_or_default())
            .map(|p| p.join("node"))
            .find(|p| p.is_file())
            .context("node not on PATH")?
            .canonicalize()?;
        let browsers = env::var_os("PLAYWRIGHT_BROWSERS_PATH")
            .map(PathBuf::from)
            .unwrap_or_else(|| {
                PathBuf::from(env::var_os("HOME").unwrap_or_default()).join(".cache/ms-playwright")
            });
        let mode = env::var("SYNTHETICS_BROWSER_SANDBOX")
            .unwrap_or_default()
            .trim()
            .to_lowercase();
        ensure!(
            matches!(mode.as_str(), "" | "auto" | "off" | "bwrap"),
            "invalid browser sandbox"
        );
        let mut h = Self {
            root,
            node,
            browsers,
            isolated: mode != "off",
        };
        fs::create_dir_all(h.root.join(".runs"))?;
        if h.isolated {
            let probe = tempfile::tempdir_in(h.root.join(".runs"))?;
            let result = h.command(probe.path()).arg("--version").output();
            if !result.is_ok_and(|r| r.status.success()) {
                ensure!(mode != "bwrap", "browser sandbox probe failed");
                h.isolated = false;
            }
        }
        if !h.isolated {
            eprintln!("WARNING: browser checks run without filesystem or process isolation")
        }
        Ok(h)
    }
    fn command(&self, dir: &Path) -> Command {
        let mut c = if self.isolated {
            let mut wrap = Command::new("bwrap");
            wrap.args([
                "--die-with-parent",
                "--new-session",
                "--unshare-user",
                "--unshare-pid",
                "--unshare-ipc",
                "--unshare-uts",
                "--unshare-cgroup-try",
                "--proc",
                "/proc",
                "--dev",
                "/dev",
                "--tmpfs",
                "/tmp",
                "--tmpfs",
                "/dev/shm",
            ]);
            for path in [
                "/usr",
                "/bin",
                "/lib",
                "/sbin",
                "/lib32",
                "/lib64",
                "/sys",
                "/etc/resolv.conf",
                "/etc/hosts",
                "/etc/nsswitch.conf",
                "/etc/ssl",
                "/etc/pki",
                "/etc/ca-certificates",
                "/etc/fonts",
                "/etc/passwd",
                "/etc/group",
                "/etc/machine-id",
                "/etc/localtime",
                "/etc/ld.so.cache",
            ] {
                wrap.args(["--ro-bind-try", path, path]);
            }
            for path in [self.node.parent().unwrap(), &self.browsers, &self.root] {
                if path.is_absolute() && path != Path::new("/") {
                    wrap.arg("--ro-bind-try").arg(path).arg(path);
                }
            }
            wrap.arg("--tmpfs")
                .arg(dir.parent().unwrap())
                .arg("--bind")
                .arg(dir)
                .arg(dir)
                .arg("--chdir")
                .arg(dir)
                .arg(&self.node);
            wrap
        } else {
            Command::new(&self.node)
        };
        // A runner that reports to self-monitoring waits for SIGTERM on a thread of its own; the
        // check script must not inherit that mask.
        // SAFETY: sigemptyset and sigprocmask are async-signal-safe.
        unsafe {
            c.pre_exec(|| {
                let mut set: libc::sigset_t = std::mem::zeroed();
                libc::sigemptyset(&mut set);
                libc::sigprocmask(libc::SIG_SETMASK, &set, std::ptr::null_mut());
                Ok(())
            });
        }
        c.process_group(0)
            .env_clear()
            .env("PATH", env::var_os("PATH").unwrap_or_default())
            .env("HOME", dir.join("home"))
            .env("TMPDIR", dir)
            .env("PLAYWRIGHT_BROWSERS_PATH", &self.browsers)
            .env("PLAYWRIGHT_JSON_OUTPUT_NAME", dir.join("report.json"))
            .current_dir(dir)
            .stdin(Stdio::null());
        c
    }
    pub fn run(&self, job: &Value) -> Value {
        let start = Instant::now();
        let mut out = json!({"status":"down"});
        if let Err(e) = self.execute(job, &mut out) {
            out["errorMessage"] = json!(format!("browser run failed to start: {e}"))
        }
        if out["latencyMs"].as_f64().unwrap_or_default() <= 0. {
            out["latencyMs"] = json!(start.elapsed().as_secs_f64() * 1000.)
        }
        out
    }
    fn execute(&self, job: &Value, out: &mut Value) -> Result<()> {
        let dir = tempfile::tempdir_in(self.root.join(".runs"))?;
        let base = dir.path();
        let timeout = job["timeoutSeconds"]
            .as_u64()
            .filter(|n| (1..=120).contains(n))
            .unwrap_or(60);
        let deadline = Instant::now() + Duration::from_secs(timeout);
        let spec = base.join("spec");
        fs::create_dir(&spec)?;
        fs::create_dir(base.join("home"))?;
        fs::write(
            spec.join("check.spec.ts"),
            job["script"].as_str().context("script missing")?,
        )?;
        let config = base.join("traceway.config.cjs");
        let options = json!({"testDir":spec,"outputDir":base.join("output"),"timeout":if timeout<10{timeout*800}else{(timeout-5)*1000},
            "retries":0,"workers":1,"reporter":[["json"]],"use":{"headless":true,"screenshot":"only-on-failure","launchOptions":{"args":["--no-sandbox","--disable-dev-shm-usage"]}}});
        fs::write(&config, format!("module.exports = {options};"))?;
        let mut cmd = self.command(base);
        let mut log = tempfile::tempfile()?;
        cmd.arg(self.root.join("node_modules/@playwright/test/cli.js"))
            .args(["test", "--config"])
            .arg(&config)
            .stdout(log.try_clone()?)
            .stderr(log.try_clone()?);
        for (k, v) in job["env"].as_object().into_iter().flatten() {
            let name = k.trim();
            if !name.is_empty()
                && !name.contains(['=', '\0'])
                && let Some(s) = v.as_str()
            {
                cmd.env(name, s);
            }
        }
        let mut child = cmd.spawn()?;
        let mut timed_out = false;
        while child.try_wait()?.is_none() {
            if Instant::now() >= deadline {
                // The CLI forks test workers and browsers. Kill the group on deadline.
                unsafe {
                    libc::kill(-(child.id() as i32), libc::SIGKILL);
                }
                let _ = child.wait();
                timed_out = true;
                break;
            }
            thread::sleep(Duration::from_millis(40))
        }
        let offset = log.metadata()?.len().saturating_sub(16384);
        log.seek(SeekFrom::Start(offset))?;
        let mut bytes = vec![];
        log.take(16384).read_to_end(&mut bytes)?;
        let output = String::from_utf8_lossy(&bytes);
        let Ok(raw) = read_file(base, &base.join("report.json"), 16 << 20) else {
            out["errorMessage"] = json!(if timed_out {
                "the test run exceeded its timeout and was killed".to_owned()
            } else {
                format!(
                    "playwright did not produce a report: {}",
                    output.lines().take(5).collect::<Vec<_>>().join("\n")
                )
            });
            out["outputTail"] = json!(output);
            return Ok(());
        };
        let report: Value = serde_json::from_slice(&raw)?;
        out["latencyMs"] = report["stats"]["duration"].clone();
        let mut count = 0;
        let mut passed = true;
        let mut reason = String::new();
        let mut suites = vec![&report];
        while let Some(suite) = suites.pop() {
            suites.extend(suite["suites"].as_array().into_iter().flatten().rev());
            for spec in suite["specs"].as_array().into_iter().flatten() {
                count += 1;
                passed &= spec["ok"] == true;
                for test in spec["tests"].as_array().into_iter().flatten() {
                    for run in test["results"].as_array().into_iter().flatten() {
                        if matches!(run["status"].as_str(), Some("passed" | "skipped")) {
                            continue;
                        }
                        if reason.is_empty() {
                            let error = run["error"]["message"]
                                .as_str()
                                .or_else(|| run["errors"][0]["message"].as_str())
                                .unwrap_or("test failed");
                            reason = format!("{}: {error}", spec["title"].as_str().unwrap_or(""));
                        }
                        for file in run["attachments"].as_array().into_iter().flatten() {
                            if file["contentType"] == "image/png"
                                && out["screenshotBase64"].is_null()
                                && let Some(path) = file["path"].as_str()
                                && let Ok(data) = read_file(base, Path::new(path), 4 << 20)
                            {
                                out["screenshotBase64"] = json!(STANDARD.encode(data));
                            }
                        }
                    }
                }
            }
        }
        if count == 0 {
            passed = false;
            reason = report["errors"][0]["message"]
                .as_str()
                .unwrap_or("the script contains no tests")
                .to_owned()
        }
        if passed {
            out["status"] = json!("up")
        } else {
            let ansi = regex::Regex::new(r"\x1b\[[0-9;]*m")?;
            let message = ansi.replace_all(&reason, "");
            out["errorMessage"] = json!(&message[..message.floor_char_boundary(2000)]);
            if !output.is_empty() {
                out["outputTail"] = json!(output)
            }
        }
        Ok(())
    }
}
