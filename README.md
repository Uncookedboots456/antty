<p align="center">
  <img src="docs/assets/logo.svg" width="96" height="96" alt="antty logo">
</p>

<h1 align="center">antty</h1>

<p align="center">
  <b>An agent-native terminal for Android.</b><br>
  Real Debian on your phone. You and your agent share one terminal.<br>
  Anything that touches Android itself waits for your tap.
</p>

<p align="center">
  <a href="https://github.com/Uncookedboots456/antty/releases"><img alt="Release" src="https://img.shields.io/github/v/release/Uncookedboots456/antty?style=flat-square&labelColor=1a1b26&color=39C5BB"></a>
  <img alt="Android 10+" src="https://img.shields.io/badge/Android-10%2B%20·%20arm64-39C5BB?style=flat-square&labelColor=1a1b26&logo=android&logoColor=white">
  <img alt="Debian 13" src="https://img.shields.io/badge/Debian-13%20trixie-39C5BB?style=flat-square&labelColor=1a1b26&logo=debian&logoColor=white">
  <a href="LICENSE"><img alt="License: GPL-3.0-or-later" src="https://img.shields.io/badge/license-GPL--3.0--or--later-39C5BB?style=flat-square&labelColor=1a1b26"></a>
</p>

<p align="center">
  <a href="README.zh-CN.md">简体中文</a> ·
  <a href="#highlights">Highlights</a> ·
  <a href="#install">Install</a> ·
  <a href="#how-approval-works">How approval works</a> ·
  <a href="#for-agents">For agents</a> ·
  <a href="#build-from-source">Build</a>
</p>

<p align="center">
  <img src="docs/assets/hero.svg" width="100%" alt="An agent runs su inside antty's Debian environment and gets exit code 75; the app shows an approval card with Deny and Allow once">
</p>

> [!NOTE]
> antty is in early testing. Expect rough edges, and expect `main` to move faster than the releases.

## Why antty

<table>
<tr>
<td width="33%" valign="top">

**A real Linux, not a port**

Debian 13 slim (glibc, standard paths) ships inside the APK and runs under proot. No root needed.
`apt install` works, and so do the prebuilt binaries your agent downloads.

</td>
<td width="33%" valign="top">

**One terminal, two users**

Run Claude Code, Codex, pi or any other agent in the environment. You watch the same session,
type into it, and step in whenever you want.

</td>
<td width="33%" valign="top">

**Approval at the bridge**

`su` and `adb` inside the environment are thin shims to `antty`. Every request reaches the app and waits
for you, whether a person or an agent typed it. No string filters to slip past.

</td>
</tr>
</table>

## Highlights

Every picture below is a crop from a real phone (OnePlus 12, Android 17).

### Your phone asks you first

<table>
<tr>
<td width="33%" valign="top">

<img src="docs/assets/shots/card-shell.webp" width="100%" alt="Approval card for adb shell getprop, with Deny, Allow & remember and Allow once">

**See exactly what will run**<br>
The full command, who asks, and the identity it will run as.

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/card-root.webp" width="100%" alt="High-risk approval card for su, without a remember button">

**High risk never gets a shortcut**<br>
`su`, installs and reboots are asked every time. There is no "remember" button to hit by accident.

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/agent.webp" width="100%" alt="Terminal: exit code 75, then antty wait prints the result">

**Agents get clear answers**<br>
Fixed exit codes and plain English replies, so an agent knows when to wait and when to stop.

</td>
</tr>
</table>

### Liquid Glass, drawn by the terminal itself

<table>
<tr>
<td width="33%" valign="top">

<img src="docs/assets/shots/glass.webp" width="100%" alt="Settings in Liquid Glass with round glass icons">

**Real refraction**<br>
Tabs, cards and the input bar bend and frost what is behind them. On the main screen, the GPU renderer that draws your text also draws the glass.

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/wallpaper.webp" width="100%" alt="Terminal with a picture behind the text">

**Your own picture behind the text**<br>
Fill, fit or stretch, with sliders for opacity and blur. The picture is re-encoded without metadata and stays out of the environment.

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/themes.webp" width="100%" alt="Theme page: Classic or Liquid Glass, theme color or picture">

**Classic or glass, dark or light**<br>
Two interface styles times twelve color themes. Themes cover the app and the 16 terminal colors together.

</td>
</tr>
</table>

### A modern terminal

<table>
<tr>
<td width="33%" valign="top">

<img src="docs/assets/shots/terminal.webp" width="100%" alt="24-bit gradient, box drawing, CJK alignment, emoji, block and Powerline glyphs">

**Gets the hard parts right**<br>
24-bit color, CJK alignment, color emoji, Nerd Font icons, and box, block and Braille characters drawn to the pixel so lines always join.

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/cursor.webp" width="100%" alt="Cursor settings with live previews">

**A cursor with physics**<br>
Five shapes, spring motion, a trail, optional glow and effects. Every option previews itself live.

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/keyboard.webp" width="100%" alt="Built-in coding keyboard">

**A keyboard for code**<br>
ESC, CTRL, ALT, arrows and symbols without layers. It sends real key events, and one tap switches to your usual input method.

</td>
</tr>
</table>

### Little things

<table>
<tr>
<td width="33%" valign="top">

<img src="docs/assets/shots/menu.webp" width="100%" alt="The + menu with environments and SSH hosts">

**Several systems side by side**<br>
Long-press + to open Debian, an imported distribution, or an SSH host. SSH keys are encrypted with the Android Keystore, where agents cannot read them.

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/doctor.webp" width="100%" alt="Output of antty doctor">

**It can tell you what is wrong**<br>
`antty doctor` checks certificates, DNS, apt, dpkg and the Android limits that kill background work.

</td>
<td width="33%" valign="top">

<img src="docs/assets/shots/snow.webp" width="100%" alt="A red-nosed reindeer printed in the terminal with ASCII snow, and emoji snow below">

**Merry Christmas**<br>
From December 18 to January 2 it snows until you type. Pick snowflakes, emoji or ASCII, or turn it off.

</td>
</tr>
</table>

## Install

Grab the latest APK from [Releases](https://github.com/Uncookedboots456/antty/releases) and install it on an
**arm64-v8a** device running **Android 10 or later**. Builds are debug-signed for now.

- The Linux environment works on any device. Root is not required.
- `adb` from the environment needs Shizuku or a rooted device; `su` needs root. See [Privilege sources](#privilege-sources).
- Pick the APK without `-debug` in its name. Updates install over older versions and keep your environments.

## How approval works

```mermaid
sequenceDiagram
    autonumber
    participant E as You or your agent<br/>(Debian, proot)
    participant C as antty CLI
    participant A as antty app
    participant H as Privileged helper<br/>(root / shell uid)
    E->>C: su -c 'pm list packages -3'
    C->>A: request + caller's stdin/stdout/stderr (SCM_RIGHTS)
    A-->>A: classify risk, check remembered grants
    A->>A: approval card, or a notification when in the background
    Note over A: Deny · Allow once · Allow & remember
    A->>H: run the parsed operation
    H-->>E: output streams straight to the caller's fds
    A-->>C: exit code
```

The rules work like `sudo`:

- **Everything is asked.** It does not matter who typed the command. The bridge token belongs to the terminal
  session and dies with it.
- **Remembering is narrow.** "Allow & remember" covers the exact command, for the current session only.
  For simple `adb shell` commands that are normal or read-only (no `;`, `|`, `$`, quotes or redirections) the card
  can also offer a prefix that reaches at least the subcommand, such as "all `pm list packages …`". A prefix taken from
  a read-only command only covers read-only commands. Remembering globally is a separate setting that is off by default.
- **High risk is never remembered.** `su`, `adb install`, `uninstall`, `reboot` and friends are asked every time.
- **Silence means no.** A request nobody answers is denied on timeout, and the caller is told why.
- **One approval, one run.** An approved request can be claimed once, and only by the session that made it.
- **The environment has no real root.** proot's root is fake. The app process is not dumpable, and a patched PRoot
  keeps the environment away from the app's `/proc` entries, binder nodes and `/dev/socket`.

## Privilege sources

antty itself has no special powers. When you approve a command, it runs through a privilege source you have set up.
Sources are listed in Settings › Permissions & bridge, each with its status and a Connect button:

| Source | How it starts | `su` (root) | `adb` (shell, uid 2000) |
|---|---|:---:|:---:|
| [Shizuku](https://github.com/RikkaApps/Shizuku), started with wireless debugging | you start Shizuku, then tap Connect in antty | – | yes |
| Shizuku started as root, or Sui | same | yes | yes, dropped from root |
| Magisk / KernelSU / APatch | the su manager asks once, the first time antty needs root | yes | yes, dropped from root |
| none | – | exit 69 | exit 69 |

"Prefer" is Automatic (connected sources first, then the next one that works), a single source (used alone, with no
fallback: if it is unavailable, the command gets exit 69), or Off. The approval card shows the identity and source a command
will run with, for example `shell · Shizuku` or `shell · KernelSU · via root`. A bridge request never opens a
Shizuku permission prompt: without a connected source the command gets exit 69 and a hint to connect in Settings.

**Trust boundary.** Shizuku and su managers grant access by app uid, and the environment runs under the same uid as
antty. proot, a patched PRoot and a non-dumpable app process are what keep the two apart. proot is built for
compatibility, not isolation. On a phone without root, anything that escapes the environment has everything you
granted antty, so granting antty Shizuku carries the same weight as granting it to any terminal app. On a rooted
device a su manager set to "always allow" has the same problem today. Running the environment under a separate uid
on rooted devices is on the roadmap.

## For agents

Agents do not need special support. They read `~/AGENTS.md`, run shell commands and check exit codes.

```sh
cat ~/AGENTS.md                      # what this environment is, remembered grants, known limitations
ANTTY_WAIT=0 su -c id; echo $?       # stdin is not a terminal: returns "pending" right away (75)
antty wait 1                         # block until request #1 is answered, then run it
adb shell getprop ro.product.model   # runs on the phone itself as the shell user, after approval
antty doctor                         # checks CA certificates, DNS, apt settings and more
antty --json info                    # machine-readable replies
```

Agents that prefer MCP can use `antty mcp`, a stdio MCP server on the same bridge with the same approvals
(tools `android_shell`, `android_root`, `android_install`, `android_push`, `android_pull`, `approval_wait`, `bridge_info`).
`antty mcp --print-config claude` (or `codex`, `json`) prints the setup. A `pending` result means: call `approval_wait`.
Approval only ever happens in the antty app, never through the MCP client.

| Exit code | Meaning |
|:---:|---|
| `75` | Pending: waiting for the user. Run `antty wait <id>` or continue with other work. |
| `77` | Denied by the user, or timed out. |
| `69` | Bridge unavailable. |
| `64` | Usage error, reported before any approval is requested. |

Everything antty prints for agents is in English, whatever language the app is in. The user's language is passed
separately in `ANTTY_USER_LANG`.

## What's inside

| | |
|---|---|
| **Environment** | Debian 13 (trixie) slim from the official debuerreotype build, pinned by commit and SHA-256. Unpacked offline on first launch. Each environment lives in its own directory, and app updates never touch it. Environment check and repair for dpkg damage. |
| **Bridge** | `su` runs as root through a libsu RootService helper. `adb` is a facade for `shell`, `exec-out`, `install`, `uninstall`, `push`, `pull`, `logcat` and `reboot`, executed on the phone as uid 2000. Streaming, binary-safe, no size limit. |
| **Terminal** | GPU engine built on libghostty-vt, Rust and GLES 3. The classic engine, based on Termux's terminal-view, is still there as a fallback. Built-in SSH client (russh). Shell history is saved after every command, up to 10,000 entries. |
| **Input** | Built-in coding keyboard that sends real key events: function row, symbols, numbers, QWERTY. Hardware keyboards with modifier remapping. |
| **Look** | Tokyo Night (four variants), Titanium, Graphite, Obsidian, Onyx, Mahogany, Light, Alabaster, Birch. Classic and Liquid Glass interface styles, picture backgrounds. Rounded cursor in five shapes, honoring DECSCUSR. |
| **Settings** | All settings live in one JSON file. Edit it with vim, nano or another app; changes apply as soon as you save. Approval settings are kept outside the environment. |
| **Languages** | English, 简体中文, 繁體中文. |

## Roadmap

- [x] Debian environment, offline install, multiple environments
- [x] Approval bridge with session-scoped grants, notifications and fixed exit codes
- [x] Root helper, `adb` facade, risk levels per command and subcommand
- [x] Environment isolation from the app process
- [x] `antty doctor` and a compatibility knowledge base
- [x] Agent toolchains: npm and `bun install` work, the official Claude Code / agy / pi installers work out of the box
- [x] Shizuku (adb without root), privilege source settings, prefix rules
- [x] MCP server (`antty mcp`, stdio; 2026-07-28 and older clients, optional tasks)
- [x] Import other distributions (tar, OCI images, a signed catalog)
- [x] New terminal engine as the default
- [x] SSH sessions (password and key login, host key confirmation)
- [x] Liquid Glass interface style
- [ ] Restore sessions after a restart
- [ ] Join a session from a computer's browser
- [ ] Drop the Termux engine

## Build from source

<details>
<summary>Requirements and commands</summary>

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
```

Tests and tools:

```bash
./gradlew :app:testDebugUnitTest              # unit tests
python3 tools/i18n/check-strings.py           # the three languages have the same strings

tools/terminal/build-libghostty.sh host       # once, for the desktop tests
(cd native && cargo test)                     # new engine tests
tools/terminal/run-desktop.sh                 # new engine desktop sandbox (WSLg / Linux desktop)
```

</details>

## Acknowledgements

antty stands on [PRoot](https://github.com/proot-me/proot), [Debian](https://www.debian.org),
[Termux](https://github.com/termux/termux-app)'s terminal emulator, [libghostty-vt](https://ghostty.org),
[libsu](https://github.com/topjohnwu/libsu) and [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono).
The sandbox setup is adapted from [Mika](https://github.com/wangzan101/mika), and the material and light themes
use colors from [oh-my-pi](https://github.com/can1357/oh-my-pi).
Thanks also to [Animate UI](https://github.com/imskyleen/animate-ui) for ideas behind the icon motion; none of its code is used.
See [NOTICE](NOTICE) for details.

## License

[GPL-3.0-or-later](LICENSE). Parts are adapted from Mika (Apache-2.0); see [NOTICE](NOTICE).
