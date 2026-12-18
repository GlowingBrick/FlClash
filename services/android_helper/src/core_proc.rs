use std::fs::{self, OpenOptions};
use std::io;
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

use serde::Serialize;

#[derive(Serialize)]
pub struct StartResult {
    pub ok: bool,
    pub pid: u32,
    pub already_running: bool,
}

#[derive(Serialize)]
pub struct StopResult {
    pub ok: bool,
    pub stopped: bool,
    pub pid: Option<u32>,
}

pub fn read_pid(pidfile: &Path) -> Option<u32> {
    let text = fs::read_to_string(pidfile).ok()?;
    text.trim().parse::<u32>().ok().filter(|&p| p > 1)
}

pub fn is_concord_alive(pid: u32, expected_marker: &str) -> bool {
    let proc_dir = Path::new("/proc").join(pid.to_string());
    if !proc_dir.exists() {
        return false;
    }
    let Ok(cmdline) = fs::read(proc_dir.join("cmdline")) else {
        return false;
    };
    let joined = String::from_utf8_lossy(&cmdline);
    joined.contains(expected_marker) || joined.contains("concord")
}

fn write_pid_atomic(pidfile: &Path, pid: u32) -> io::Result<()> {
    if let Some(parent) = pidfile.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = pidfile.with_extension("pid.tmp");
    fs::write(&tmp, format!("{pid}\n"))?;
    fs::rename(&tmp, pidfile)
}

pub fn start_core(
    bin: &Path,
    config: &Path,
    home: &Path,
    pidfile: &Path,
    log_path: Option<&Path>,
    tun_socket: Option<&Path>,
    tun_uid: Option<u32>,
) -> Result<StartResult, String> {
    let marker = bin
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("concord");

    if let Some(existing) = read_pid(pidfile) {
        if is_concord_alive(existing, marker) {
            return Ok(StartResult {
                ok: true,
                pid: existing,
                already_running: true,
            });
        }
        let _ = fs::remove_file(pidfile);
    }

    if !bin.exists() {
        return Err(format!("core binary not found: {}", bin.display()));
    }
    if !config.exists() {
        return Err(format!("config not found: {}", config.display()));
    }
    fs::create_dir_all(home).map_err(|e| format!("create home dir: {e}"))?;

    let (stdout_cfg, stderr_cfg) = match log_path {
        Some(path) => {
            if let Some(parent) = path.parent() {
                let _ = fs::create_dir_all(parent);
            }
            let file = OpenOptions::new()
                .create(true)
                .write(true)
                .truncate(true)
                .open(path)
                .map_err(|e| format!("open log file: {e}"))?;
            let err = file.try_clone().map_err(|e| format!("clone log fd: {e}"))?;
            (Stdio::from(file), Stdio::from(err))
        }
        None => (Stdio::null(), Stdio::null()),
    };

    let mut cmd = Command::new(bin);
    cmd.arg("run")
        .arg("-c")
        .arg(config)
        .arg("-d")
        .arg(home);
    if let Some(sock) = tun_socket {
        cmd.arg("--tun-socket").arg(sock);
    }
    if let Some(uid) = tun_uid {
        cmd.arg("--tun-uid").arg(uid.to_string());
    }
    cmd.stdin(Stdio::null())
        .stdout(stdout_cfg)
        .stderr(stderr_cfg);

    // Detach from the caller's process group and session so app kills leave the core running.
    // SAFETY: `setsid` is async-signal-safe in POSIX.
    unsafe {
        cmd.pre_exec(|| {
            if libc::setsid() == -1 {
                return Err(io::Error::last_os_error());
            }
            Ok(())
        });
    }

    let mut child = cmd.spawn().map_err(|e| format!("spawn core: {e}"))?;
    let pid = child.id();

    thread::sleep(Duration::from_millis(120));
    if let Ok(Some(status)) = child.try_wait() {
        return Err(format!("core exited immediately with {status}"));
    }

    write_pid_atomic(pidfile, pid).map_err(|e| format!("write pidfile: {e}"))?;
    std::mem::forget(child);

    Ok(StartResult {
        ok: true,
        pid,
        already_running: false,
    })
}

pub fn stop_core(pidfile: &Path, marker: &str) -> Result<StopResult, String> {
    let Some(pid) = read_pid(pidfile) else {
        let _ = fs::remove_file(pidfile);
        return Ok(StopResult {
            ok: true,
            stopped: false,
            pid: None,
        });
    };

    if !is_concord_alive(pid, marker) {
        let _ = fs::remove_file(pidfile);
        return Ok(StopResult {
            ok: true,
            stopped: false,
            pid: Some(pid),
        });
    }

    // SAFETY: `pid` was just verified against `/proc/<pid>/cmdline`.
    let rc = unsafe { libc::kill(pid as libc::pid_t, libc::SIGTERM) };
    if rc != 0 {
        let err = io::Error::last_os_error();
        if err.raw_os_error() == Some(libc::ESRCH) {
            let _ = fs::remove_file(pidfile);
            return Ok(StopResult {
                ok: true,
                stopped: false,
                pid: Some(pid),
            });
        }
        return Err(format!("kill SIGTERM failed: {err}"));
    }

    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        if !is_concord_alive(pid, marker) {
            let _ = fs::remove_file(pidfile);
            return Ok(StopResult {
                ok: true,
                stopped: true,
                pid: Some(pid),
            });
        }
        thread::sleep(Duration::from_millis(50));
    }

    // SAFETY: `pid` is still our verified core process.
    unsafe {
        libc::kill(pid as libc::pid_t, libc::SIGKILL);
    }
    thread::sleep(Duration::from_millis(100));
    let _ = fs::remove_file(pidfile);

    Ok(StopResult {
        ok: true,
        stopped: true,
        pid: Some(pid),
    })
}
