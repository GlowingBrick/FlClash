mod core_proc;
mod netfilter;
mod status;

use std::env;
use std::path::PathBuf;
use std::process::ExitCode;

use serde::Serialize;

#[derive(Serialize)]
struct ErrorResult {
    ok: bool,
    error: String,
}

fn emit_json<T: Serialize>(val: &T) {
    if let Ok(line) = serde_json::to_string(val) {
        println!("{line}");
    }
}

fn fail(msg: impl Into<String>) -> ExitCode {
    emit_json(&ErrorResult {
        ok: false,
        error: msg.into(),
    });
    ExitCode::FAILURE
}

fn next_val(args: &mut env::Args, flag: &str) -> Result<String, String> {
    args.next()
        .ok_or_else(|| format!("missing value for {flag}"))
}

fn parse_uids(raw: &str) -> Result<Vec<u32>, String> {
    if raw.trim().is_empty() {
        return Ok(Vec::new());
    }
    let mut uids = Vec::new();
    for part in raw.split(',') {
        let trimmed = part.trim();
        if trimmed.is_empty() {
            continue;
        }
        let uid = trimmed
            .parse::<u32>()
            .map_err(|_| format!("invalid uid: {trimmed}"))?;
        uids.push(uid);
    }
    uids.sort_unstable();
    uids.dedup();
    Ok(uids)
}

fn run_start_core(mut args: env::Args) -> Result<(), String> {
    let mut bin: Option<PathBuf> = None;
    let mut config: Option<PathBuf> = None;
    let mut home: Option<PathBuf> = None;
    let mut pidfile: Option<PathBuf> = None;
    let mut log: Option<PathBuf> = None;
    let mut tun_socket: Option<PathBuf> = None;
    let mut tun_uid: Option<u32> = None;

    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--bin" => bin = Some(PathBuf::from(next_val(&mut args, "--bin")?)),
            "--config" => config = Some(PathBuf::from(next_val(&mut args, "--config")?)),
            "--home" => home = Some(PathBuf::from(next_val(&mut args, "--home")?)),
            "--pidfile" => pidfile = Some(PathBuf::from(next_val(&mut args, "--pidfile")?)),
            "--log" => log = Some(PathBuf::from(next_val(&mut args, "--log")?)),
            "--tun-socket" => tun_socket = Some(PathBuf::from(next_val(&mut args, "--tun-socket")?)),
            "--tun-uid" => {
                tun_uid = Some(
                    next_val(&mut args, "--tun-uid")?
                        .parse()
                        .map_err(|_| "invalid --tun-uid")?,
                );
            }
            other => return Err(format!("unknown flag: {other}")),
        }
    }

    let res = core_proc::start_core(
        &bin.ok_or("--bin is required")?,
        &config.ok_or("--config is required")?,
        &home.ok_or("--home is required")?,
        &pidfile.ok_or("--pidfile is required")?,
        log.as_deref(),
        tun_socket.as_deref(),
        tun_uid,
    )?;
    emit_json(&res);
    Ok(())
}

fn run_stop_core(mut args: env::Args) -> Result<(), String> {
    let mut pidfile: Option<PathBuf> = None;
    let mut marker = String::from("concord");

    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--pidfile" => pidfile = Some(PathBuf::from(next_val(&mut args, "--pidfile")?)),
            "--marker" => marker = next_val(&mut args, "--marker")?,
            other => return Err(format!("unknown flag: {other}")),
        }
    }

    let res = core_proc::stop_core(&pidfile.ok_or("--pidfile is required")?, &marker)?;
    emit_json(&res);
    Ok(())
}

fn run_apply(mut args: env::Args) -> Result<(), String> {
    let mut uids = Vec::new();
    let mut tproxy_port: u16 = 7893;
    let mut dns_port: u16 = 1053;
    let mut mark: u32 = 0x2000_0000;
    let mut fwmark: u32 = 0x1000_0000;
    let mut table: u32 = 100;
    let mut pref: u32 = 100;
    let mut block_quic = false;
    let mut block_ipv6 = false;

    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--uids" => uids = parse_uids(&next_val(&mut args, "--uids")?)?,
            "--tproxy-port" => {
                tproxy_port = next_val(&mut args, "--tproxy-port")?
                    .parse()
                    .map_err(|_| "invalid --tproxy-port")?;
            }
            "--dns-port" => {
                dns_port = next_val(&mut args, "--dns-port")?
                    .parse()
                    .map_err(|_| "invalid --dns-port")?;
            }
            "--mark" => {
                mark = next_val(&mut args, "--mark")?
                    .parse()
                    .map_err(|_| "invalid --mark")?;
            }
            "--fwmark" => {
                fwmark = next_val(&mut args, "--fwmark")?
                    .parse()
                    .map_err(|_| "invalid --fwmark")?;
            }
            "--table" => {
                table = next_val(&mut args, "--table")?
                    .parse()
                    .map_err(|_| "invalid --table")?;
            }
            "--pref" => {
                pref = next_val(&mut args, "--pref")?
                    .parse()
                    .map_err(|_| "invalid --pref")?;
            }
            "--block-quic" => block_quic = true,
            "--block-ipv6" => block_ipv6 = true,
            other => return Err(format!("unknown flag: {other}")),
        }
    }

    let res = netfilter::apply_rules(&netfilter::ApplyConfig {
        uids,
        tproxy_port,
        dns_port,
        mark,
        fwmark,
        table,
        pref,
        block_quic,
        block_ipv6,
    })?;
    emit_json(&res);
    Ok(())
}

fn run_clean(mut args: env::Args) -> Result<(), String> {
    let mut table: u32 = 100;
    let mut pref: u32 = 100;

    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--table" => {
                table = next_val(&mut args, "--table")?
                    .parse()
                    .map_err(|_| "invalid --table")?;
            }
            "--pref" => {
                pref = next_val(&mut args, "--pref")?
                    .parse()
                    .map_err(|_| "invalid --pref")?;
            }
            other => return Err(format!("unknown flag: {other}")),
        }
    }

    let res = netfilter::clean_rules(table, pref)?;
    emit_json(&res);
    Ok(())
}

fn run_status(mut args: env::Args) -> Result<(), String> {
    let mut pidfile: Option<PathBuf> = None;
    let mut marker = String::from("concord");
    let mut controller: Option<String> = None;
    let mut secret: Option<String> = None;

    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--pidfile" => pidfile = Some(PathBuf::from(next_val(&mut args, "--pidfile")?)),
            "--marker" => marker = next_val(&mut args, "--marker")?,
            "--controller" => controller = Some(next_val(&mut args, "--controller")?),
            "--secret" => secret = Some(next_val(&mut args, "--secret")?),
            other => return Err(format!("unknown flag: {other}")),
        }
    }

    let res = status::get_status(
        &pidfile.ok_or("--pidfile is required")?,
        &marker,
        controller.as_deref(),
        secret.as_deref(),
    );
    emit_json(&res);
    Ok(())
}

fn main() -> ExitCode {
    let mut args = env::args();
    let _ = args.next();
    let Some(subcmd) = args.next() else {
        return fail("missing subcommand (start-core|stop-core|apply|reload|clean|status)");
    };

    let result = match subcmd.as_str() {
        "start-core" => run_start_core(args),
        "stop-core" => run_stop_core(args),
        "apply" | "reload" => run_apply(args),
        "clean" => run_clean(args),
        "status" => run_status(args),
        other => Err(format!("unknown subcommand: {other}")),
    };

    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(err) => fail(err),
    }
}
