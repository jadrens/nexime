use std::env;
use std::error::Error;
use std::path::PathBuf;
use std::process::ExitCode;
use std::sync::{atomic::AtomicBool, Arc};

use nexime_daemon::lexicon::Lexicon;
use nexime_daemon::pinyin::utf8_tail;
use nexime_daemon::predict::{Engine, Options};
use nexime_daemon::protocol::{rss_mb, socket, Server};
use signal_hook::consts::{SIGINT, SIGTERM};

fn asset(file: &str, var: &str) -> PathBuf {
    if let Some(value) = env::var_os(var).filter(|v| !v.is_empty()) {
        return value.into();
    }
    let home = env::var_os("XDG_DATA_HOME")
        .filter(|v| !v.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| {
            PathBuf::from(env::var_os("HOME").unwrap_or_else(|| "/tmp".into())).join(".local/share")
        });
    let standard = home.join("nexime").join(file);
    let legacy = home.join("qwen-pinyin").join(file);
    if !standard.exists() && legacy.exists() {
        legacy
    } else {
        standard
    }
}

struct Args {
    lexicon: PathBuf,
    typo: PathBuf,
    socket: PathBuf,
    oneshot: bool,
    options: Options,
}

fn args() -> Result<Args, Box<dyn Error>> {
    let mut args = Args {
        lexicon: asset("pinyin_lexicon.sqlite", "NEXIME_LEXICON_PATH"),
        typo: asset("typo_graph.json", "NEXIME_TYPO_GRAPH_PATH"),
        // Do not replace a running C++ daemon's socket by default.
        socket: env::var_os("XDG_RUNTIME_DIR")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| "/tmp".into())
            .join(format!("nexime-rust-{}.sock", unsafe { libc::getuid() })),
        oneshot: false,
        options: Options::default(),
    };
    let mut input = env::args().skip(1);
    while let Some(arg) = input.next() {
        let mut value = || {
            input
                .next()
                .ok_or_else(|| format!("Missing argument after {arg}"))
        };
        match arg.as_str() {
            "--lexicon" => args.lexicon = value()?.into(),
            "--typo-graph" => args.typo = value()?.into(),
            "--socket" => args.socket = value()?.into(),
            "--oneshot" => args.oneshot = true,
            "--ctx" => args.options.ctx = value()?,
            "--py" => args.options.py = value()?,
            "--scheme" => args.options.scheme = value()?,
            "--top-k" => args.options.top_k = value()?.parse()?,
            "--hint" => args.options.hints.push(value()?),
            "--no-typo" => args.options.typo_tolerant = false,
            "--no-hybrid" => args.options.hybrid = false,
            "--typo-penalty" => args.options.typo_penalty = value()?.parse()?,
            _ => return Err(format!("Unknown flag: {arg}").into()),
        }
    }
    Ok(args)
}

fn run(mut args: Args) -> Result<ExitCode, Box<dyn Error>> {
    let mut engine = Engine::lexicon_only(Lexicon::open(
        (!args.lexicon.as_os_str().is_empty()).then_some(args.lexicon.as_path()),
        &args.typo,
    )?);
    if args.oneshot {
        args.options.ctx = utf8_tail(&args.options.ctx, 140).to_owned();
        let result = engine.predict(&args.options, &|| false);
        let mut wire = serde_json::to_value(&result)?;
        wire["rss_mb"] = rss_mb().into();
        println!("{}", serde_json::to_string_pretty(&wire)?);
        return Ok(if result.ok {
            ExitCode::SUCCESS
        } else {
            ExitCode::FAILURE
        });
    }
    let stop = Arc::new(AtomicBool::new(false));
    for signal in [SIGINT, SIGTERM] {
        signal_hook::flag::register(signal, Arc::clone(&stop))?;
    }
    socket::serve(&args.socket, Arc::new(Server::new(engine, None)), stop)?;
    Ok(ExitCode::SUCCESS)
}

fn main() -> ExitCode {
    match args() {
        Ok(args) => run(args).unwrap_or_else(|e| {
            eprintln!("{e}");
            ExitCode::FAILURE
        }),
        Err(e) => {
            eprintln!("{e}");
            ExitCode::from(2)
        }
    }
}
