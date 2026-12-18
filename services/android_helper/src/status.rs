use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::Path;
use std::time::Duration;

use serde::Serialize;

use crate::{core_proc, netfilter};

#[derive(Serialize)]
pub struct StatusResult {
    pub ok: bool,
    pub core_alive: bool,
    pub controller_ok: bool,
    pub core_pid: Option<u32>,
    pub rules_active: bool,
    pub active_uids: Vec<u32>,
}

fn probe_controller(addr: &str, secret: Option<&str>) -> bool {
    let Ok(sock_addr) = addr.parse::<SocketAddr>() else {
        return false;
    };
    let Ok(mut stream) = TcpStream::connect_timeout(&sock_addr, Duration::from_millis(500)) else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(Duration::from_millis(500)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(500)));

    let auth_header = match secret.filter(|s| !s.is_empty()) {
        Some(sec) => format!("Authorization: Bearer {sec}\r\n"),
        None => String::new(),
    };
    let req = format!(
        "GET /version HTTP/1.1\r\nHost: {addr}\r\n{auth_header}Connection: close\r\n\r\n"
    );
    if stream.write_all(req.as_bytes()).is_err() {
        return false;
    }

    let mut buf = [0u8; 64];
    let Ok(n) = stream.read(&mut buf) else {
        return false;
    };
    let head = String::from_utf8_lossy(&buf[..n]);
    head.starts_with("HTTP/1.1 200") || head.starts_with("HTTP/1.0 200")
}

pub fn get_status(
    pidfile: &Path,
    marker: &str,
    controller: Option<&str>,
    secret: Option<&str>,
) -> StatusResult {
    let core_pid = core_proc::read_pid(pidfile).filter(|&p| core_proc::is_concord_alive(p, marker));
    let core_alive = core_pid.is_some();
    let controller_ok = match controller {
        Some(addr) if core_alive => probe_controller(addr, secret),
        _ => false,
    };
    let rules_active = netfilter::has_active_rules();
    let active_uids = if rules_active {
        netfilter::read_active_uids()
    } else {
        Vec::new()
    };

    StatusResult {
        ok: true,
        core_alive,
        controller_ok,
        core_pid,
        rules_active,
        active_uids,
    }
}
