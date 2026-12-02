fn main() {
    // Rust 侧原本没有任何日志出口，发送路径出问题时只能靠猜（2026-12-02 为此耗掉几个小时）。
    // Android 上直接链 liblog，一行 `debug_log!` 就能进 logcat。
    let target = std::env::var("TARGET").unwrap_or_default();
    if target.contains("android") {
        println!("cargo:rustc-link-lib=log");
    }
}
