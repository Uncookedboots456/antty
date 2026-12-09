// 静态链接 tools/terminal/build-libghostty.sh 编出来的 libghostty-vt.a。
// 目录可以用环境变量 ANTTY_LIBGHOSTTY_DIR 指定（里面要有 lib/libghostty-vt.a）。
use std::env;
use std::path::PathBuf;

fn main() {
    let os = env::var("CARGO_CFG_TARGET_OS").unwrap();
    let arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap();
    let flavor = match (os.as_str(), arch.as_str()) {
        ("android", "aarch64") => "android",
        ("linux", "x86_64") => "host",
        _ => panic!("libghostty-vt 只编了 aarch64-android 和 x86_64-linux，不支持 {arch}-{os}"),
    };
    println!("cargo:rerun-if-env-changed=ANTTY_LIBGHOSTTY_DIR");
    let dir = match env::var_os("ANTTY_LIBGHOSTTY_DIR") {
        Some(d) => PathBuf::from(d),
        None => PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap())
            .join("../../../build/terminal/libghostty-vt")
            .join(flavor),
    };
    let lib = dir.join("lib");
    if !lib.join("libghostty-vt.a").is_file() {
        panic!(
            "找不到 {}/libghostty-vt.a，先运行 tools/terminal/build-libghostty.sh {flavor}",
            lib.display()
        );
    }
    println!("cargo:rerun-if-changed={}", dir.join("stamp").display());
    println!("cargo:rustc-link-search=native={}", lib.display());
    println!("cargo:rustc-link-lib=static=ghostty-vt");
    println!("cargo:rustc-link-lib=m");
}
