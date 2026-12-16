//! Runs benchmark workloads' static `run()` in hfc's interpreter, for Copperbrew's interpreter
//! comparison (bench/run.py). Usage: hfc_bench --image LIB/MODULES --jar A.jar [--jar B.jar] NAME...
//! A NAME without a package is `cb.bench.NAME`.

use hfc_runtime::bridge::FabricBridge;
use std::time::Instant;

fn main() {
    let mut args = std::env::args().skip(1);
    let (mut image, mut jars, mut names) = (None, vec![], vec![]);
    while let Some(a) = args.next() {
        match a.as_str() {
            "--image" => image = args.next(),
            "--jar" => jars.extend(args.next()),
            _ => names.push(a),
        }
    }
    let image = image.expect("--image");
    for name in names {
        let class = if name.contains('.') { name.replace('.', "/") } else { format!("cb/bench/{name}") };
        let mut bridge = FabricBridge::new();
        bridge.add_jimage(&image).expect("jimage");
        for j in &jars {
            bridge.add_jar(j).expect("jar");
        }
        let start = Instant::now();
        let result = bridge.debug_call_static(&class, "run", "()Ljava/lang/String;", u64::MAX / 4);
        let ms = start.elapsed().as_millis();
        println!("=== {name}");
        match result {
            Ok(s) => print!("{}", if s.ends_with('\n') { s } else { s + "\n" }),
            Err(e) => {
                println!("UNCAUGHT {e}");
                eprintln!("missing: {}", bridge.debug_missing().join(", "));
            }
        }
        println!("time_ms={ms}");
    }
}
