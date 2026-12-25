<p align="center">
  <img src="docs/assets/logo.svg" width="96" height="96" alt="antty 图标">
</p>

<h1 align="center">antty</h1>

<p align="center">
  <b>给 Agent 用的 Android 原生终端。</b><br>
  手机里跑真正的 Debian，你和 Agent 用同一个终端；<br>
  凡是要碰 Android 本身的操作，都等你点头。
</p>

<p align="center">
  <a href="https://github.com/Uncookedboots456/antty/releases"><img alt="Release" src="https://img.shields.io/github/v/release/Uncookedboots456/antty?style=flat-square&labelColor=1a1b26&color=39C5BB"></a>
  <img alt="Android 10+" src="https://img.shields.io/badge/Android-10%2B%20·%20arm64-39C5BB?style=flat-square&labelColor=1a1b26&logo=android&logoColor=white">
  <img alt="Debian 13" src="https://img.shields.io/badge/Debian-13%20trixie-39C5BB?style=flat-square&labelColor=1a1b26&logo=debian&logoColor=white">
  <a href="LICENSE"><img alt="License: GPL-3.0-or-later" src="https://img.shields.io/badge/license-GPL--3.0--or--later-39C5BB?style=flat-square&labelColor=1a1b26"></a>
</p>

<p align="center">
  <a href="README.md">English</a> ·
  <a href="#亮点">亮点</a> ·
  <a href="#安装">安装</a> ·
  <a href="#审批怎么工作">审批怎么工作</a> ·
  <a href="#给-agent">给 Agent</a> ·
  <a href="#从源码构建">构建</a>
</p>

<p align="center">
  <img src="docs/assets/hero.svg" width="100%" alt="Agent 在 antty 的 Debian 环境里执行 su，拿到退出码 75；App 弹出批准卡片，可以拒绝或允许一次">
</p>

> [!NOTE]
> antty 还在早期测试，会有粗糙的地方；`main` 分支比发布版走得快。

## 为什么是 antty

<table>
<tr>
<td width="33%" valign="top">

**真正的 Linux，不是移植版**

Debian 13 slim（glibc、标准路径）随 APK 发布，proot 运行，不需要 Root。
`apt install` 能用，Agent 下载的预编译程序也能直接跑。

</td>
<td width="33%" valign="top">

**一个终端，两个人用**

在环境里跑 Claude Code、Codex、pi 或别的 Agent。你看着同一个会话，
随时可以敲字、随时接手。

</td>
<td width="33%" valign="top">

**审批在桥接入口**

环境里的 `su`、`adb` 只是转给 `antty` 的小脚本。每个请求都到 App 等你批准，
不管是人敲的还是 Agent 调的。不靠字符串过滤，也就没有绕过去的写法。

</td>
</tr>
</table>

## 亮点

下面的图都是真机截图的局部（一加 12，Android 17）。

### 手机先问你

<table>
<tr>
<td width="33%" valign="top">

<img src="docs/assets/shots/card-shell-zh.webp" width="100%" alt="adb shell getprop 的批准卡片：拒绝、允许并记住、允许一次">

**看清楚要跑什么**<br>
完整命令、谁在请求、会以什么身份执行，都写在卡片上。

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/card-root-zh.webp" width="100%" alt="su 的高风险批准卡片，没有「记住」按钮">

**高风险没有捷径**<br>
`su`、安装、重启每次都问，卡片上没有「记住」，不会误点。

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/agent.webp" width="100%" alt="终端：先得到退出码 75，antty wait 后打印结果">

**Agent 得到明确的答复**<br>
退出码固定，回复是简单的英文，Agent 知道什么时候该等、什么时候该停。

</td>
</tr>
</table>

### Liquid Glass，由终端自己画出来

<table>
<tr>
<td width="33%" valign="top">

<img src="docs/assets/shots/glass-zh.webp" width="100%" alt="Liquid Glass 的设置页，图标是圆玻璃片">

**真的有折射**<br>
标签、卡片、输入行会弯曲、磨砂后面的内容。主屏上，画字和画玻璃的是同一个 GPU 渲染器。

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/wallpaper.webp" width="100%" alt="文字后面铺着图片的终端">

**自己的图片当背景**<br>
填充、适应、拉伸三种铺法，不透明度和模糊用滑条调。图片会去掉元数据重新编码，不进 Linux 环境。

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/themes.webp" width="100%" alt="主题页：Classic 或 Liquid Glass，主题底色或图片">

**Classic 或玻璃，深色或浅色**<br>
两种界面样式，十二套配色。配色同时管界面和终端的 16 色。

</td>
</tr>
</table>

### 现代终端

<table>
<tr>
<td width="33%" valign="top">

<img src="docs/assets/shots/terminal.webp" width="100%" alt="24 位渐变色、框线、中文对齐、emoji、方块和 Powerline 字符">

**难画的都画对**<br>
24 位颜色、中文对齐、彩色 emoji、Nerd Font 图标；框线、方块和盲文字符按像素画，线条总能接上。

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/cursor-zh.webp" width="100%" alt="光标设置，选项带动态预览">

**有物理感的光标**<br>
五种形状，弹簧移动，带拖尾，可加光晕和特效。每个选项都有会动的预览。

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/keyboard.webp" width="100%" alt="内置编程键盘">

**写代码用的键盘**<br>
ESC、CTRL、ALT、方向键和符号都在面上，发的是真正的按键事件；点一下就能换到你常用的输入法。

</td>
</tr>
</table>

### 小地方

<table>
<tr>
<td width="33%" valign="top">

<img src="docs/assets/shots/menu-zh.webp" width="100%" alt="「+」菜单：环境和 SSH 主机">

**几个系统放在一起**<br>
长按「+」新开 Debian、导入的发行版或 SSH 主机。SSH 私钥用 Android Keystore 加密，Agent 读不到。

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/doctor.webp" width="100%" alt="antty doctor 的输出">

**出问题能说清楚**<br>
`antty doctor` 检查证书、DNS、apt、dpkg，还有会杀掉后台任务的 Android 限制。

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/snow.webp" width="100%" alt="终端里的红鼻子驯鹿和 ASCII 雪花，下面是 emoji 雪花">

**圣诞快乐**<br>
12 月 18 日到 1 月 2 日会下雪，敲下第一个字符就停。可以选雪花、emoji 或 ASCII，也能关掉。

</td>
</tr>
</table>

## 安装

到 [Releases](https://github.com/Uncookedboots456/antty/releases) 下载最新的 APK，装在 **arm64-v8a**、
**Android 10 及以上**的设备上。目前是 debug 签名。

- Linux 环境任何设备都能用，不需要 Root。
- 环境里的 `adb` 需要 Shizuku 或 Root 设备，`su` 需要 Root，见[权限来源](#权限来源)。
- 下载名字里不带 `-debug` 的 APK。新版可以直接覆盖安装，环境都会保留。

## 审批怎么工作

```mermaid
sequenceDiagram
    autonumber
    participant E as 你或你的 Agent<br/>（Debian，proot）
    participant C as antty 命令
    participant A as antty App
    participant H as 特权 helper<br/>（root / shell uid）
    E->>C: su -c 'pm list packages -3'
    C->>A: 请求 + 调用方的 stdin/stdout/stderr（SCM_RIGHTS）
    A-->>A: 判断风险、查已记住的授权
    A->>A: 批准卡片；App 在后台时发通知
    Note over A: 拒绝 · 允许一次 · 允许并记住
    A->>H: 执行解析后的操作
    H-->>E: 输出直接写到调用方的 fd
    A-->>C: 退出码
```

规则和 `sudo` 一样：

- **一律要批准。** 不分是谁敲的。桥接令牌跟着终端会话走，会话关掉就作废。
- **记住的范围很窄。** 「允许并记住」只记这一条完整命令，只在当前会话有效。普通或只读的简单 `adb shell` 命令
  （没有 `;`、`|`、`$`、引号、重定向）还可以记成前缀，至少要到子命令，比如「所有 `pm list packages …`」；
  从只读命令记下的前缀只放行只读命令。记成全局是单独的设置，默认关闭。
- **高风险永远不记住。** `su`、`adb install`、`uninstall`、`reboot` 等每次都问。
- **没人回应就是拒绝。** 超时自动拒绝，并告诉调用方原因。
- **批一次，用一次。** 批准过的请求只能领取一次，也只能由发出它的会话领取。
- **环境里没有真 root。** proot 的 root 是假的；App 进程不可 dump，打过补丁的 PRoot 让环境碰不到 App 的
  `/proc` 条目、binder 设备节点和 `/dev/socket`。

## 权限来源

antty 自己没有特权。你批准的命令经你准备好的特权来源执行。设置 › 权限与桥接里列出所有来源，每个有状态和「连接」按钮：

| 来源 | 怎么起来 | `su`（root） | `adb`（shell，uid 2000） |
|---|---|:---:|:---:|
| [Shizuku](https://github.com/RikkaApps/Shizuku)，用无线调试启动 | 你启动 Shizuku，再在 antty 里点「连接」 | – | 能 |
| 以 root 启动的 Shizuku，或 Sui | 同上 | 能 | 能，经 root 降权 |
| Magisk / KernelSU / APatch | antty 第一次要 root 时 su 管理器问一次 | 能 | 能，经 root 降权 |
| 都没有 | – | 退出码 69 | 退出码 69 |

「优先使用」可以选自动（已连上的优先，不行再试下一个）、某一个来源（只用它、不回退：它不可用时返回 69），或者关闭。批准卡片上写明命令会以什么身份、经哪个来源执行，比如 `shell · Shizuku`、
`shell · KernelSU · 经 root 降权`。桥接请求不会弹 Shizuku 授权：没有连上的来源时返回 69，提示去设置里连接。

**信任边界。** Shizuku 和 su 管理器都按 App 的 uid 授权，环境和 antty 是同一个 uid，把两边隔开的只有 proot、
打过补丁的 PRoot 和不可 dump 的 App 进程。proot 的设计目标是兼容，不是隔离。在没有 Root 的手机上，从环境里逃出来的东西
就拿到了你给 antty 的全部授权，所以给 antty 授权 Shizuku 的分量和给任何一个终端 App 一样。Root 设备上，su 管理器设成
「永久允许」时今天也有同样的问题。以后在 Root 设备上让环境跑在单独的 uid 下。

## 给 Agent

Agent 不需要专门适配：读 `~/AGENTS.md`、跑 shell 命令、看退出码就够了。

```sh
cat ~/AGENTS.md                      # 环境说明、已记住的授权、已知限制
ANTTY_WAIT=0 su -c id; echo $?       # 标准输入不是终端：立即返回「待批准」（75）
antty wait 1                         # 等 1 号请求有结果，批准后执行
adb shell getprop ro.product.model   # 批准后在手机本机以 shell 身份执行
antty doctor                         # 检查 CA 证书、DNS、apt 设置等
antty --json info                    # 机器可读的回复
```

想用 MCP 的 Agent 可以用 `antty mcp`：一个 stdio MCP 服务器，走同一个桥接、同样要批准
（工具 `android_shell`、`android_root`、`android_install`、`android_push`、`android_pull`、`approval_wait`、`bridge_info`）。
`antty mcp --print-config claude`（或 `codex`、`json`）打印配置方法。结果是 `pending` 时调 `approval_wait`。
批准只能在 antty 的界面上点，MCP 客户端批准不了。

| 退出码 | 含义 |
|:---:|---|
| `75` | 待批准：在等用户。执行 `antty wait <编号>`，或者先做别的事。 |
| `77` | 被用户拒绝，或超时。 |
| `69` | 桥接不可用。 |
| `64` | 用法错误，在发出审批请求之前就返回。 |

`antty` 给 Agent 的输出一律英文，不跟 App 语言走；用户的语言另外写在环境变量 `ANTTY_USER_LANG` 里。

## 里面有什么

| | |
|---|---|
| **环境** | Debian 13（trixie）slim，Debian 官方 debuerreotype 构建，按提交和 SHA-256 钉住；首次启动离线解压。每个环境一个目录，App 升级不动它。自带环境检查与修复（dpkg 损坏）。 |
| **桥接** | `su` 经 libsu RootService helper 以 root 执行；`adb` 是 `shell`、`exec-out`、`install`、`uninstall`、`push`、`pull`、`logcat`、`reboot` 的门面，在手机本机以 uid 2000 执行。流式、二进制安全、没有大小上限。 |
| **终端** | GPU 引擎，用 libghostty-vt、Rust 和 GLES 3 做成；基于 Termux terminal-view 的经典引擎留作备用。内置 SSH 客户端（russh）。命令历史每执行一条就存盘，最多 10000 条。 |
| **输入** | 内置编程键盘，发真正的按键事件：功能键行、符号、数字、QWERTY。支持实体键盘和修饰键重映射。 |
| **外观** | Tokyo Night（四个变体）、Titanium、Graphite、Obsidian、Onyx、Mahogany、Light、Alabaster、Birch。界面有 Classic 和 Liquid Glass 两种样式，可以用图片做背景。圆角光标五种形状，跟随 DECSCUSR。 |
| **设置** | 所有设置都在一个 JSON 文件里，可以用 vim、nano 或其他应用改，保存即生效。审批相关的设置放在环境外面。 |
| **语言** | English、简体中文、繁體中文。 |

## 路线图

- [x] Debian 环境、离线安装、多环境
- [x] 审批桥接：按会话记住、通知、固定退出码
- [x] Root helper、`adb` 门面、按「命令 + 子命令」分风险
- [x] 环境和 App 进程隔离
- [x] `antty doctor` 和适配知识库
- [x] Agent 工具链：npm、`bun install` 能用，Claude Code / agy / pi 的官方安装器装完就能用
- [x] Shizuku（没有 Root 时的 adb）、特权来源设置、前缀规则
- [x] MCP 服务器（`antty mcp`，stdio；支持 2026-07-28 和老客户端，可选 tasks）
- [x] 导入其他发行版（tar、OCI 镜像、签名的发行版目录）
- [x] 新终端引擎成为默认
- [x] SSH 会话（密码和密钥登录、主机公钥确认）
- [x] Liquid Glass 界面
- [ ] 重启后恢复会话
- [ ] 从电脑浏览器接入会话
- [ ] 去掉 Termux 引擎

## 从源码构建

<details>
<summary>环境要求和命令</summary>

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
```

测试和工具：

```bash
./gradlew :app:testDebugUnitTest              # 单元测试
python3 tools/i18n/check-strings.py           # 检查三种语言的字符串是否一致

tools/terminal/build-libghostty.sh host       # 第一次跑桌面测试前编一次
(cd native && cargo test)                     # 新终端引擎的测试
tools/terminal/run-desktop.sh                 # 新终端引擎的桌面沙盒（WSLg / Linux 桌面）
```

</details>

## 致谢

antty 建立在 [PRoot](https://github.com/proot-me/proot)、[Debian](https://www.debian.org)、
[Termux](https://github.com/termux/termux-app) 的终端模拟器、[libghostty-vt](https://ghostty.org)、
[libsu](https://github.com/topjohnwu/libsu) 和 [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono) 之上。
沙盒的做法改编自 [Mika](https://github.com/wangzan101/mika)，材质和浅色主题的色值来自
[oh-my-pi](https://github.com/can1357/oh-my-pi)。图标动效的思路参考了
[Animate UI](https://github.com/imskyleen/animate-ui)（没有使用它的代码），在此感谢。详见 [NOTICE](NOTICE)。

## 授权

[GPL-3.0-or-later](LICENSE)。部分代码改编自 Mika（Apache-2.0），详见 [NOTICE](NOTICE)。
