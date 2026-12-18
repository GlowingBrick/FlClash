use std::collections::BTreeSet;
use std::io::Write;
use std::process::{Command, Stdio};

use serde::Serialize;

pub const CHAIN_PRE: &str = "MY_CLASH_PRE";
pub const CHAIN_OUT: &str = "MY_CLASH_OUT";
pub const CHAIN_DNS: &str = "MY_CLASH_DNS";
pub const CHAIN_V6: &str = "MY_CLASH_V6";

const BYPASS_CIDRS: &[&str] = &[
    "0.0.0.0/8",
    "10.0.0.0/8",
    "100.64.0.0/10",
    "127.0.0.0/8",
    "169.254.0.0/16",
    "172.16.0.0/12",
    "192.168.0.0/16",
    "224.0.0.0/4",
    "240.0.0.0/4",
];

pub struct ApplyConfig {
    pub uids: Vec<u32>,
    pub tproxy_port: u16,
    pub dns_port: u16,
    pub mark: u32,
    pub fwmark: u32,
    pub table: u32,
    pub pref: u32,
    pub block_quic: bool,
    pub block_ipv6: bool,
}

#[derive(Serialize)]
pub struct NetfilterResult {
    pub ok: bool,
    pub uid_count: usize,
}

fn run_cmd(bin: &str, args: &[&str]) -> Result<(), String> {
    let out = Command::new(bin)
        .args(args)
        .output()
        .map_err(|e| format!("{bin} {}: {e}", args.join(" ")))?;
    if out.status.success() {
        Ok(())
    } else {
        let stderr = String::from_utf8_lossy(&out.stderr);
        Err(format!("{bin} {} failed: {}", args.join(" "), stderr.trim()))
    }
}

fn check_cmd(bin: &str, args: &[&str]) -> bool {
    Command::new(bin)
        .args(args)
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .is_ok_and(|s| s.success())
}

fn run_restore(bin: &str, rules: &str) -> Result<(), String> {
    let mut child = Command::new(bin)
        .arg("--noflush")
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| format!("spawn {bin}: {e}"))?;

    if let Some(mut stdin) = child.stdin.take() {
        stdin
            .write_all(rules.as_bytes())
            .map_err(|e| format!("write {bin} stdin: {e}"))?;
    }

    let out = child
        .wait_with_output()
        .map_err(|e| format!("wait {bin}: {e}"))?;
    if out.status.success() {
        Ok(())
    } else {
        let stderr = String::from_utf8_lossy(&out.stderr);
        Err(format!("{bin} --noflush failed: {}", stderr.trim()))
    }
}

fn ensure_ip_route(fwmark: u32, table: u32, pref: u32) -> Result<(), String> {
    let fw_mask = format!("{fwmark:#x}/{fwmark:#x}");
    let tbl_str = table.to_string();
    let pref_str = pref.to_string();

    let rule_out = Command::new("ip")
        .args(["rule", "list", "pref", &pref_str])
        .output()
        .map_err(|e| format!("ip rule list: {e}"))?;
    let existing = String::from_utf8_lossy(&rule_out.stdout);
    if !existing.contains(&fw_mask) || !existing.contains(&format!("lookup {tbl_str}")) {
        for _ in 0..4 {
            if run_cmd("ip", &["rule", "del", "pref", &pref_str]).is_err() {
                break;
            }
        }
        run_cmd(
            "ip",
            &[
                "rule", "add", "fwmark", &fw_mask, "table", &tbl_str, "pref", &pref_str,
            ],
        )?;
    }

    let route_out = Command::new("ip")
        .args(["route", "show", "table", &tbl_str])
        .output()
        .map_err(|e| format!("ip route show: {e}"))?;
    let route_existing = String::from_utf8_lossy(&route_out.stdout);
    if !route_existing.contains("local default") && !route_existing.contains("local 0.0.0.0/0") {
        run_cmd(
            "ip",
            &[
                "route", "replace", "local", "0.0.0.0/0", "dev", "lo", "table", &tbl_str,
            ],
        )?;
    }
    Ok(())
}

fn ensure_jump(bin: &str, table: &str, parent: &str, target: &str) -> Result<(), String> {
    if !check_cmd(bin, &["-t", table, "-C", parent, "-j", target]) {
        run_cmd(bin, &["-t", table, "-I", parent, "1", "-j", target])?;
    }
    Ok(())
}

fn remove_jumps(bin: &str, table: &str, parent: &str, target: &str) {
    for _ in 0..8 {
        if !check_cmd(bin, &["-t", table, "-C", parent, "-j", target]) {
            break;
        }
        let _ = run_cmd(bin, &["-t", table, "-D", parent, "-j", target]);
    }
}

fn build_v4_restore(cfg: &ApplyConfig) -> String {
    let mut s = String::with_capacity(2048);

    s.push_str("*mangle\n");
    s.push_str(&format!(":{CHAIN_PRE} - [0:0]\n"));
    s.push_str(&format!(":{CHAIN_OUT} - [0:0]\n"));
    s.push_str(&format!("-F {CHAIN_PRE}\n"));
    s.push_str(&format!("-F {CHAIN_OUT}\n"));

    let mark_mask = format!("{:#x}/{:#x}", cfg.mark, cfg.mark);
    let fw_mask = format!("{:#x}/{:#x}", cfg.fwmark, cfg.fwmark);

    s.push_str(&format!("-A {CHAIN_OUT} -m mark --mark {mark_mask} -j RETURN\n"));
    s.push_str(&format!("-A {CHAIN_OUT} -m owner --uid-owner 0 -j RETURN\n"));
    for cidr in BYPASS_CIDRS {
        s.push_str(&format!("-A {CHAIN_OUT} -d {cidr} -j RETURN\n"));
    }
    for &uid in &cfg.uids {
        if cfg.block_quic {
            s.push_str(&format!(
                "-A {CHAIN_OUT} -p udp --dport 443 -m owner --uid-owner {uid} -j DROP\n"
            ));
        }
        s.push_str(&format!(
            "-A {CHAIN_OUT} -p tcp -m owner --uid-owner {uid} -j MARK --set-xmark {fw_mask}\n"
        ));
        s.push_str(&format!(
            "-A {CHAIN_OUT} -p udp -m owner --uid-owner {uid} -j MARK --set-xmark {fw_mask}\n"
        ));
    }

    s.push_str(&format!("-A {CHAIN_PRE} -m mark --mark {mark_mask} -j RETURN\n"));
    for cidr in BYPASS_CIDRS {
        s.push_str(&format!("-A {CHAIN_PRE} -d {cidr} -j RETURN\n"));
    }
    s.push_str(&format!(
        "-A {CHAIN_PRE} -i lo -p tcp -m mark --mark {fw_mask} -j TPROXY --on-port {} --on-ip 127.0.0.1 --tproxy-mark {fw_mask}\n",
        cfg.tproxy_port
    ));
    s.push_str(&format!(
        "-A {CHAIN_PRE} -i lo -p udp -m mark --mark {fw_mask} -j TPROXY --on-port {} --on-ip 127.0.0.1 --tproxy-mark {fw_mask}\n",
        cfg.tproxy_port
    ));
    s.push_str("COMMIT\n");

    s.push_str("*nat\n");
    s.push_str(&format!(":{CHAIN_DNS} - [0:0]\n"));
    s.push_str(&format!("-F {CHAIN_DNS}\n"));
    s.push_str(&format!("-A {CHAIN_DNS} -m mark --mark {mark_mask} -j RETURN\n"));
    s.push_str(&format!("-A {CHAIN_DNS} -m owner --uid-owner 0 -j RETURN\n"));
    for &uid in &cfg.uids {
        s.push_str(&format!(
            "-A {CHAIN_DNS} -p udp --dport 53 -m owner --uid-owner {uid} -j REDIRECT --to-ports {}\n",
            cfg.dns_port
        ));
        s.push_str(&format!(
            "-A {CHAIN_DNS} -p tcp --dport 53 -m owner --uid-owner {uid} -j REDIRECT --to-ports {}\n",
            cfg.dns_port
        ));
    }
    s.push_str("COMMIT\n");
    s
}

fn build_v6_restore(cfg: &ApplyConfig) -> String {
    let mut s = String::with_capacity(512);
    s.push_str("*filter\n");
    s.push_str(&format!(":{CHAIN_V6} - [0:0]\n"));
    s.push_str(&format!("-F {CHAIN_V6}\n"));
    s.push_str(&format!("-A {CHAIN_V6} -o lo -j RETURN\n"));
    s.push_str(&format!(
        "-A {CHAIN_V6} -m mark --mark {:#x}/{:#x} -j RETURN\n",
        cfg.mark, cfg.mark
    ));
    s.push_str(&format!("-A {CHAIN_V6} -m owner --uid-owner 0 -j RETURN\n"));
    for &uid in &cfg.uids {
        s.push_str(&format!(
            "-A {CHAIN_V6} -m owner --uid-owner {uid} -j REJECT\n"
        ));
    }
    s.push_str("COMMIT\n");
    s
}

pub fn apply_rules(cfg: &ApplyConfig) -> Result<NetfilterResult, String> {
    ensure_ip_route(cfg.fwmark, cfg.table, cfg.pref)?;

    let v4_rules = build_v4_restore(cfg);
    run_restore("iptables-restore", &v4_rules)?;
    ensure_jump("iptables", "mangle", "PREROUTING", CHAIN_PRE)?;
    ensure_jump("iptables", "mangle", "OUTPUT", CHAIN_OUT)?;
    ensure_jump("iptables", "nat", "OUTPUT", CHAIN_DNS)?;

    if cfg.block_ipv6 {
        let v6_rules = build_v6_restore(cfg);
        run_restore("ip6tables-restore", &v6_rules)?;
        ensure_jump("ip6tables", "filter", "OUTPUT", CHAIN_V6)?;
    } else {
        remove_jumps("ip6tables", "filter", "OUTPUT", CHAIN_V6);
        let _ = run_cmd("ip6tables", &["-t", "filter", "-F", CHAIN_V6]);
        let _ = run_cmd("ip6tables", &["-t", "filter", "-X", CHAIN_V6]);
    }

    Ok(NetfilterResult {
        ok: true,
        uid_count: cfg.uids.len(),
    })
}

pub fn clean_rules(table: u32, pref: u32) -> Result<NetfilterResult, String> {
    remove_jumps("iptables", "mangle", "PREROUTING", CHAIN_PRE);
    remove_jumps("iptables", "mangle", "OUTPUT", CHAIN_OUT);
    remove_jumps("iptables", "nat", "OUTPUT", CHAIN_DNS);
    remove_jumps("ip6tables", "filter", "OUTPUT", CHAIN_V6);

    for (bin, tbl, chain) in [
        ("iptables", "mangle", CHAIN_PRE),
        ("iptables", "mangle", CHAIN_OUT),
        ("iptables", "nat", CHAIN_DNS),
        ("ip6tables", "filter", CHAIN_V6),
    ] {
        let _ = run_cmd(bin, &["-t", tbl, "-F", chain]);
        let _ = run_cmd(bin, &["-t", tbl, "-X", chain]);
    }

    let pref_str = pref.to_string();
    let tbl_str = table.to_string();
    for _ in 0..4 {
        if !run_cmd("ip", &["rule", "del", "pref", &pref_str]).is_ok() {
            break;
        }
    }
    let _ = run_cmd("ip", &["route", "flush", "table", &tbl_str]);

    Ok(NetfilterResult {
        ok: true,
        uid_count: 0,
    })
}

pub fn has_active_rules() -> bool {
    check_cmd("iptables", &["-t", "mangle", "-C", "OUTPUT", "-j", CHAIN_OUT])
        && check_cmd("iptables", &["-t", "mangle", "-C", "PREROUTING", "-j", CHAIN_PRE])
}

pub fn read_active_uids() -> Vec<u32> {
    let Ok(out) = Command::new("iptables")
        .args(["-t", "mangle", "-S", CHAIN_OUT])
        .output()
    else {
        return Vec::new();
    };
    if !out.status.success() {
        return Vec::new();
    }
    let text = String::from_utf8_lossy(&out.stdout);
    let mut set = BTreeSet::new();
    for line in text.lines() {
        if line.contains("-j RETURN") {
            continue;
        }
        let mut tokens = line.split_whitespace();
        while let Some(tok) = tokens.next() {
            if tok == "--uid-owner" {
                if let Some(val) = tokens.next().and_then(|v| v.parse::<u32>().ok()) {
                    set.insert(val);
                }
            }
        }
    }
    set.into_iter().collect()
}
