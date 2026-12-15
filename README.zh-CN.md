# antty

[English](README.md)

给 Agent 用的 Android 原生终端：手机里跑一个真正的 Linux 环境，人和 Agent 用同一个终端，
需要碰 Android 本身（su、adb）时，一律经过桥接、由你批准。

> 测试版本，还很粗糙。

## 有什么

- **Linux 环境**：Debian 13（trixie）slim 根文件系统（Debian 官方 debuerreotype 构建，arm64，glibc）随 APK 发布，
  首次启动时离线解压，proot 运行，不需要 Root。用 `apt` 装包。
- **终端**：经典引擎基于 Termux 的 terminal-view / terminal-emulator。新的 GPU 引擎（libghostty-vt + Rust + GLES 3）
  正在做，可以从「+」菜单试用。
- **桥接与审批**：环境里的 `su`、`adb` 都转给 `antty` 命令，再经 Unix 套接字交给 App；App 弹出批准卡片，在后台时发通知。
  Root 设备（Magisk / KernelSU / APatch）上 `su` 经 antty 的 root helper 以 root 执行；`adb` 是常用子命令的门面
  （`shell`、`exec-out`、`install`、`uninstall`、`push`、`pull`、`logcat`、`reboot`），在手机本机以 shell 身份执行。没有 Root 的设备接下来用 Shizuku 支持。
  规则像 sudo：不分是谁敲的，一律要批准；「允许并记住」只在当前会话有效；高风险命令永远不记住；超时自动拒绝。
- **给 Agent**：`~/AGENTS.md` 说明环境和已记住的授权；标准输入不是终端时 `antty` 立即返回「待批准」。
  退出码固定：75 待批准、77 拒绝或超时、69 不可用、64 用法错误。给 Agent 的输出一律英文。
- **输入**：内置编程键盘（功能键行、符号、数字、QWERTY），只发按键事件；支持实体键盘和修饰键重映射。
- **设置**：主题（Tokyo Night 等）、光标形状和动画、字体、会话守护、环境检查与修复。所有设置都在一个 JSON 文件里，可以在环境里直接改。
- **语言**：English、简体中文、繁體中文。

还没有：Shizuku（没有 Root 时的 adb）、中文输入（librime）、SSH、其他发行版、MCP。

## 构建

需要 Android SDK（compileSdk 35）、NDK 28.2.13676358、JDK 17；新终端引擎还要 Rust（[rustup](https://rustup.rs)，
版本由 `native/rust-toolchain.toml` 钉住）和 `cargo install cargo-ndk`。主机目前只支持 Linux x86_64（含 WSL）。

```bash
# 1. 编 proot、载入器和 antty 命令，产物进 app/src/main/jniLibs/arm64-v8a/
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/28.2.13676358
tools/sandbox/build-native.sh

# 2. 下载 Debian 13 slim 根文件系统（按 tools/sandbox/rootfs.lock 钉住的提交和 SHA-256 校验），
#    打成 app/src/main/assets/runtime/rootfs.tar.xz。需要 curl、jq、GNU tar、xz
tools/sandbox/build-rootfs.sh

# 3. 编 APK 并装到手机。Gradle 会先调 tools/terminal/build-engine.sh 编新终端引擎 libantty_engine.so：
#    第一次按 tools/terminal/libghostty.lock 下载 Zig 和 libghostty-vt（核对 SHA-256 和 minisign 签名），要几分钟
./gradlew :app:installDebug

# 单元测试
./gradlew :app:testDebugUnitTest

# 检查三种语言的字符串是否一致
python3 tools/i18n/check-strings.py

# 新终端引擎的测试（桌面上跑；先编一次桌面版 libghostty-vt）
tools/terminal/build-libghostty.sh host
(cd native && cargo test)

# 新终端引擎的桌面沙盒：在 WSLg / Linux 桌面开窗口跑你的 shell
tools/terminal/run-desktop.sh
```

只支持 arm64-v8a 设备。

## 在环境里试一下

```sh
antty info
su -c id                         # 弹出批准；宿主的 su 管理器还会再确认一次
ANTTY_WAIT=0 su -c id; echo $?   # 模拟 Agent：立即返回「待批准」，退出码 75
antty wait 1                     # 等待 1 号请求的结果
cat ~/AGENTS.md                  # 给 Agent 看的环境说明
```

## 设计稿

低保真线框在 Claude 的设计画布里：
https://claude.ai/code/artifact/7dfad420-5f9d-4da9-8e9c-f2601b66d517

## 授权

GPL-3.0-or-later。部分代码改编自 [Mika](https://github.com/wangzan101/mika)（Apache-2.0），
详见 [NOTICE](NOTICE)。
