# antty

[简体中文](README.zh-CN.md)

An agent-native terminal for Android. A real Linux environment runs on the phone, people and agents share the
same terminal, and anything that touches Android itself (`su`, `adb`) goes through a bridge that you approve.

> Early test builds. Expect rough edges.

## What's in it

- **Linux environment**: a Debian 13 (trixie) slim root filesystem (official debuerreotype build, arm64, glibc)
  ships inside the APK, is unpacked offline on first launch and runs under proot. No root needed. Install packages with `apt`.
- **Terminal**: the classic engine is based on Termux's terminal-view / terminal-emulator. A new GPU engine
  (libghostty-vt + Rust + GLES 3) is in progress and can be tried from the "+" menu.
- **Bridge and approval**: `su` and `adb` inside the environment forward to the `antty` command, which talks to the
  app over a Unix socket. The app shows an approval card, or a notification when it is in the background.
  On a rooted device (Magisk / KernelSU / APatch) `su` runs as root through antty's root helper, and `adb` is a facade
  for the common commands (`shell`, `exec-out`, `install`, `uninstall`, `push`, `pull`, `logcat`, `reboot`) that run
  on the phone itself as the shell user. Shizuku support for devices without root is next.
  Rules work like sudo: everything needs approval no matter who typed it, "Allow & remember" only lasts for the
  current session, high-risk commands are never remembered, and unanswered requests are denied on timeout.
- **For agents**: `~/AGENTS.md` describes the environment and the remembered grants. `antty` returns immediately with
  "pending" when stdin is not a terminal. Exit codes are fixed: 75 pending, 77 denied or timed out, 69 unavailable, 64 usage error.
  Everything antty prints for agents is in English.
- **Input**: a built-in coding keyboard (function row, symbols, numbers, QWERTY) that sends key events, plus
  hardware keyboard support with modifier remapping.
- **Settings**: themes (Tokyo Night and more), cursor shapes and animation, fonts, session daemon,
  environment check and repair. All settings live in a JSON file you can edit from inside the environment.
- **Languages**: English, Simplified Chinese, Traditional Chinese.

Not yet: Shizuku (adb without root), Chinese input (librime), SSH, other distributions, MCP.

## Build

You need the Android SDK (compileSdk 35), NDK 28.2.13676358 and JDK 17. The new terminal engine also needs Rust
([rustup](https://rustup.rs); the version is pinned in `native/rust-toolchain.toml`) and `cargo install cargo-ndk`.
Only Linux x86_64 hosts (including WSL) are supported for now.

```bash
# 1. Build proot, its loader and the antty command into app/src/main/jniLibs/arm64-v8a/
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/28.2.13676358
tools/sandbox/build-native.sh

# 2. Download the Debian 13 slim root filesystem (checked against the commit and SHA-256 pinned in
#    tools/sandbox/rootfs.lock) and pack it as app/src/main/assets/runtime/rootfs.tar.xz. Needs curl, jq, GNU tar, xz
tools/sandbox/build-rootfs.sh

# 3. Build the APK and install it. Gradle first runs tools/terminal/build-engine.sh to build libantty_engine.so;
#    the first run downloads Zig and libghostty-vt per tools/terminal/libghostty.lock (SHA-256 and minisign checked)
./gradlew :app:installDebug

# Unit tests
./gradlew :app:testDebugUnitTest

# Check that the three languages have the same strings
python3 tools/i18n/check-strings.py

# New engine tests (desktop; build the host libghostty-vt once first)
tools/terminal/build-libghostty.sh host
(cd native && cargo test)

# New engine desktop sandbox: opens a window running your shell (WSLg / Linux desktop)
tools/terminal/run-desktop.sh
```

arm64-v8a devices only.

## Try it in the environment

```sh
antty info
su -c id                         # shows an approval card; your root manager asks again after that
ANTTY_WAIT=0 su -c id; echo $?   # what an agent sees: returns "pending" right away, exit code 75
antty wait 1                     # wait for the result of request #1
cat ~/AGENTS.md                  # the environment notes for agents
```

## Design

Low-fidelity wireframes on a Claude design canvas:
https://claude.ai/code/artifact/7dfad420-5f9d-4da9-8e9c-f2601b66d517

## License

GPL-3.0-or-later. Parts are adapted from [Mika](https://github.com/wangzan101/mika) (Apache-2.0);
see [NOTICE](NOTICE).
