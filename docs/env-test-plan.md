# antty Linux 终端环境适配与真机测试计划

> **文档版本与代码基线**：基于 `<repo>` 提交 `9ff1a85`（应用版本 `v0.1.1`，`versionCode 2`），包含 `EnvDoctor`（`a3227da`）、PRoot 补丁 `0005`（`c523686`）与 `0006`（`f30f6dd`）、新终端引擎阶段 2 主界面接入及界面 v1.0 改版。  
> **核查与融合说明**：本文档融合 5 份专项源码/资产/字节码深度分析报告与 2 份对抗式核查报告（含 `qemu-aarch64 -strace` 实跑取证），已消除跨模块重复用例、统一数值口径并修正失效命令与源码行号。文中所有源码行号均对应 `<repo>` 提交 `9ff1a85`；所有 `CLAUDE.md` 引用指仓库根交接说明对应章节。  
> **安全与隐私约定**：全文路径已脱敏为 `<repo>`、`~`、`%TEMP%`、`/data/local/tmp`，Windows/WSL 跨端口调试统一使用 `adb -P 5039`。

---

## 0. 环境实查基线与测试范围边界

### 0.1 内置 Debian 13.8 (`trixie`) arm64 slim 资产基线

> **2026-12-16 更新（`debian-13.8-2`，推荐版 rootfs）**：在下表的 slim 基础上加装了 `ca-certificates`、`curl`、`unzip`（连依赖共 26 个包，
> 来自 snapshot.debian.org `20261123T000000Z`，版本逐个钉在 `rootfs.lock` 的 `added` 行），`rootfs.tar.xz` 变为 `21,066,080` B，
> 解开后约 `122 MB`，共 104 个包。下表其余数字仍是 `debian-13.8-1`（纯 slim）的实查值；「缺 `ca-certificates`」类用例只适用于
> `13.8-2` 之前建的环境，新环境要先 `apt purge ca-certificates` 再测。

数据实查自 `app/src/main/assets/runtime/rootfs.tar.xz`、`tools/sandbox/rootfs.lock`、`tools/sandbox/build-rootfs.sh` 及 `RootfsInstaller.kt`：

| 基线维度 | 实查指标与内容 | 源码 / 资产依据与口径说明 |
|---|---|---|
| **发行版与版本标记** | Debian GNU/Linux 13 (`trixie`) `13.8` (`arm64` / `aarch64`，`glibc 2.41`)；`BUNDLED_VERSION = "debian-13.8-2"`（`-1` 是纯 slim） | `./usr/lib/os-release`、`./etc/debian_version`、`RootfsInstaller.kt:246` |
| **镜像来源与锁校验** | `debuerreotype/docker-debian-artifacts` 分支 `dist-arm64v8`，路径 `trixie/slim/oci`（commit `657d5664...`，layer `sha256:48fb0092...`，epoch `1795392000`） | `tools/sandbox/rootfs.lock`、`tools/sandbox/build-rootfs.sh` |
| **归档与解压体量** | `rootfs.tar.xz` 压缩包 **`17,091,456` B**（约 `16.3 MiB` / `17 MB`）；解压普通文件字节合计 **`100,637,052` B**（表观 **`96.0 MiB`**），ext4/f2fs 磁盘实际占用 **`du -sh` 约 `105 MB`** | 文件资产与 `build/rootfs/tree` 实测（升级/安装空间预检建议至少留 ≥ `150 MB`） |
| **tar 条目与目录统计** | 总条目 **`3,264`**（`2,676` 普通文件、`414` 目录、`173` 符号链接、`1` 条 tar 硬链接 `./usr/bin/perl5.40.1 -> ./usr/bin/perl`）；`/usr/bin`+`/usr/sbin` 可执行条目 **`334`**；`/usr/share/man/` 文件数 **`0`** | `tar -tJf rootfs.tar.xz` |
| **时区 (`tzdata`) 口径** | 已预装 `tzdata (2026f-0+deb13u1)`；`/usr/share/zoneinfo/` 含 **`494` 个非目录条目**（`443` 普通文件 + `51` 符号链接），加上 **`16` 个目录**共 **`510` 个 tar 条目**；镜像 `/etc/localtime -> /usr/share/zoneinfo/Etc/UTC` | `./var/lib/dpkg/status`、`tar -tJf rootfs.tar.xz` |
| **已安装 dpkg 包（78 个）** | **核心与 Shell（26）**：`base-files`、`base-passwd`、`bash`、`bsdutils`、`coreutils`、`dash`、`debianutils`、`diffutils`、`findutils`、`grep`、`gzip`、`sed`、`tar`、`mawk`、`hostname`、`ncurses-base`、`ncurses-bin`、`perl-base`、`sysvinit-utils`、`util-linux`、`mount`、`login`、`login.defs`、`passwd`、`tzdata`、`init-system-helpers`<br>**包管理与校验（5）**：`apt`、`debconf`、`debian-archive-keyring`、`dpkg`、`sqv`<br>**基础与运行库（47）**：`gcc-14-base`、`libc-bin`、`libc6`、`libacl1`、`libapt-pkg7.0`、`libattr1`、`libaudit-common`、`libaudit1`、`libblkid1`、`libbsd0`、`libbz2-1.0`、`libcap-ng0`、`libcap2`、`libcrypt1`、`libdb5.3t64`、`libdebconfclient0`、`libgcc-s1`、`libgmp10`、`libhogweed6t64`、`liblastlog2-2`、`liblz4-1`、`liblzma5`、`libmd0`、`libmount1`、`libnettle8t64`、`libpam-modules`、`libpam-modules-bin`、`libpam-runtime`、`libpam0g`、`libpcre2-8-0`、`libseccomp2`、`libselinux1`、`libsemanage-common`、`libsemanage2`、`libsepol2`、`libsmartcols1`、`libsqlite3-0`、`libssl3t64`、`libstdc++6`、`libsystemd0`、`libtinfo6`、`libudev1`、`libuuid1`、`libxxhash0`、`libzstd1`、`openssl-provider-legacy`、`zlib1g` | `./var/lib/dpkg/status` 实查全量（`26 + 5 + 47 = 78`） |
| **容器与引擎基线** | PRoot `5.4.0`（`--kill-on-exit --link2symlink -0 -r <rootfs>`）+ 补丁 `0001`–`0006` + `talloc 2.4.3`；终端双引擎：**经典引擎** Termux `v0.118.1`（`Settings.kt:56` 默认）与**新引擎** Rust + `libghostty-vt 1.0.2`（GLES 3） | `ProotCommand.kt:46-93`、`tools/sandbox/sources.lock`、`app/build.gradle.kts:68-69` |

### 0.2 开箱预装 vs 关键缺失工具速查表

> 注：`liblzma5`、`libbz2-1.0`、`libzstd1`、`libssl3t64` 仅以共享库存在，对应命令行工具均未预装。

| 工具 / 组件 | 开箱状态 | 实际路径 / 所属包 | 对测试与日常使用的影响 |
|---|---|---|---|
| `bash` / `dash` / `sh` | **预装** | `/usr/bin/{bash,dash,sh}`（`/bin -> usr/bin`） | 交互登录为 `bash -l`；`/bin/sh -> dash` 不支持 bashism |
| 文件与归档：`ls`、`cp`、`mv`、`rm`、`ln`、`chmod`、`chown`、`stat`、`mkfifo`、`mknod`、`mktemp`、`find`、`xargs`、`tar`、`gzip`、`diff`、`cmp` | **预装** | `coreutils` 9.7、`findutils` 4.10、`tar` 1.35、`gzip` 1.13、`diffutils` 3.10 | `ln` 经 `link2symlink` 模拟；`mknod` 建设备受限；`tar` 仅支持 `.tar`/`.tar.gz` |
| `zless` | **预装但损坏** | `/usr/bin/zless`（`gzip`） | 脚本末尾 `exec less`，未装 `less` 时必报 `not found`（退出 `127`） |
| `xz` / `bzip2` / `zstd` / `unzip` / `patch` / `file` | **`unzip` 自 `13.8-2` 预装**；其余缺失 | 需 `apt install xz-utils bzip2 zstd unzip patch file` | `.tar.xz`/`.tar.bz2`/`.tar.zst` 开箱解压失败；`command_not_found_handle` 对 `xz` 报不存在包名 |
| 文本与分页：`grep`/`sed`/`awk`(`mawk`)/`sort`/`uniq`/`cut`/`tr`/`wc`/`iconv`/`more`/`pager` | **预装** | `mawk`、`libc-bin`、`/usr/bin/pager -> /bin/more` | `awk` 非 `gawk`（不支持 `gensub`/`asort`）；`pager` 为 `more` 而非 `less` |
| `less` / `vi` / `vim` / `nano` / `ed` | **缺失** | 需 `apt install less vim nano` | **阻塞设置页「打开配置文件」**（`OPEN_CONFIG_COMMAND` 落到 `vi` 报错） |
| `ps`/`top`/`free`/`uptime`/`pkill`/`pgrep`/`killall`/`/usr/bin/kill` | **缺失** | 需 `apt install procps`（及 `psmisc`） | 仅 shell 内建 `kill` 可用，`env kill`/`xargs kill` 报 `ENOENT`；`ps` 仅见同 UID 进程 |
| `pidof` / `which` / `whereis` / `stty` / `script` / `lscpu` / `lsblk` / `lsmem` / `lsns` / `flock` / `dmesg` / `ldd` / `getent` / `timeout` / `nohup` | **预装** | `sysvinit-utils`、`debianutils`、`util-linux` 2.41.5、`libc-bin`、`coreutils` | `/proc`/`/sys`/`dev` 受 Android SELinux 限制（`lsblk`/`lsns`/`dmesg` 无输出或报错） |
| `perl-base`（`Socket`/`POSIX`/`Fcntl`） | **预装** | `/usr/bin/perl` 5.40.1（无 `Term::ReadLine`） | 可离线跑底层探针；注意 `perl` 与 `glibc` 的 locale 回退机制不同 |
| `terminfo` 与 `Locale` | **部分预装** | `/usr/share/terminfo/` 含 `xterm-256color` 等；`/usr/lib/locale/` 仅 `C.utf8` | **无 `xterm-ghostty`**；无 `locales`、`en_US.UTF-8`、`zh_CN.UTF-8`；无 `/etc/inputrc` |
| `man-db` / `/usr/share/man/*` | **缺失** | `docker` dpkg 配置排除了 `man`/`doc`/`locale` | 装 `man-db` 后已装包仍无手册页 |
| `ca-certificates` / `netbase` (`/etc/services`, `/etc/protocols`) | **`ca-certificates` 自 `13.8-2` 预装**；`netbase` 缺失 | 需 `apt install ca-certificates netbase` | **P0 阻塞全生态 HTTPS/TLS 校验**；缺 `netbase` 导致 `getservbyname`/`getent services` 失败 |
| `curl`/`wget`/`openssl`/`ping`/`ip`/`ss`/`dig`/`nc`/`ssh` | **`curl`、`openssl` 自 `13.8-2` 预装**；其余缺失 | 需分别 `apt install` 对应包 | 开箱无任何网络下载、探测与 SSH 客户端工具 |
| `git` / `python3` / `nodejs` / `gcc` / `make` / `tmux` / `htop` | **缺失** | 需 `apt install` | 运行开发/Agent 用例前按前置条件安装 |
| `antty` / `su` / `adb` | **注入/转移** | `/usr/local/bin/antty`（绑定 `libantty.so`）；`/usr/bin/{su,adb}` + `dpkg-divert` `.distrib` | 容器内永远无真 root；`su` 走桥接审批，`adb` 在 v0.1.1 未实现 |

### 0.3 测试范围边界（Out-of-Scope 明确声明）

以下模块或能力**明确不在 `v0.1.1` 测试交付范围内**，执行测试时不应将其视为遗漏或阻断缺陷：
1. **SSH 插件与内置 SSH 会话**：`v0.1.1` 尚未实现 SSH 终端会话功能，仅测试容器内作为客户端运行 `openssh-client`（`CMD-27`、`AGT-07`）。
2. **Android 虚拟机（AVF）插件**：按设计决定不纳入当前地基测试。
3. **`librime` 文字输入层**：2026-12-18 砍掉，不做；中文输入由主屏「插一句」输入框与 `blockSystemIme` 开关承接系统输入法测试。
4. **真 `chroot` Root 加速模式**：当前仅测试 PRoot `-0` 模式。
5. **`adb` 宿主桥接实际执行**：`HostExecutor.kt:40-42` 中 `adb` 返回 `Unavailable (69)`；终端仅验证其“先弹窗批准后报 `69`”的当前行为（`CMD-33`），而 `adb` 的高风险关键字分级规则（如 `adb shell pm uninstall`）在本版本**仅通过 Kotlin JVM 单元测试验收**。
6. **桌面预览沙盒（`antty-desktop`）与无障碍读屏（TalkBack）全量验收**：不在本移动终端环境适配计划主线内（TalkBack 需单独专项测试）。

### 0.4 2026-12-14 首轮无损真机实测结果（一加 12 / Android 17 / `v0.1.1` / 新引擎）

> 测试环境：一加 12（Android 17 / API 37、`dev.antty v0.1.1`、新引擎），以下均为无损探针实测结果：
> - **已真机实锤（10 项）**：
>   - `TTY-01`：新引擎 `pts/0` `stty -a` 实测为 `ixon -ixoff`（实锤 `BUG-P0-09`）。
>   - `SEC-09`：同容器跨会话读出活跃会话 `ANTTY_TOKEN`，且 `SYS_process_vm_readv` 直接读出 `proot` 内存 ELF 头 `7f454c46`（实锤 `BUG-P0-03`）。
>   - `AND-09`：Android 17 seccomp 已放行 `clone3 (435)`，返回 `EINVAL` 而非 `ENOSYS`（实锤 `BUG-P0-04`）。
>   - `AGT-07`：`SO_PEERCRED` 返回宿主 UID `10672`（实锤 `BUG-P0-12`）。
>   - `FS-09`：深度 2 `perl lstat` 暴露宿主 UID `10672`（实锤 `BUG-P1-01`）。
>   - `FS-10`：跨目录硬链接 `rm -rf` 源目录后读存活硬链接报 `ENOENT`（实锤 `BUG-P1-02`）。
>   - `GAP-08`：`O_TMPFILE` + `linkat(AT_EMPTY_PATH)` 报 `ENOENT`（实锤 `BUG-P1-03`）。
>   - `AND-01`：前台服务运行中 `dumpsys power` 为 `0` WakeLock（实锤 `BUG-P1-07`）。
>   - `CMD-03`：跨绑定挂载点 `ln` 实测 `rc=0`。
>   - `LOC-04`：`tzdata` `+0800_CST` 时区生效。
> - **真机实测修正备注（4 项）**：
>   - `FS-14`：一加 12 Android 17 上 `script` 分配子 PTY `/dev/pts/1` 成功（`rc=0`，SELinux 未阻断 `grantpt`）。
>   - `FS-11`：`perl rename(dir, fake_hardlink)` 返回 `Not a directory` 且未丢数据。
>   - `CMD-26`：Android 17 上非特权绑定 `127.0.0.1:80` 成功（受内核 `ip_unprivileged_port_start` 影响，低版本 Android 仍需测 `EACCES`）。
>   - `CMD-10`：PRoot `-0`（`fake_id0`）会静默吞掉 `mknod` 字符/块设备创建的错误返回 `0` 但**不生成设备节点**，无提权风险。
> - **第一批 P0 修复后真机复测记录（2026-12-15，同一真机）**：
>   - 已验证通过：`TTY-01`（新引擎 `stty -a` 为 `-ixon -ixoff iutf8`，`Ctrl+S` 收到 `0x13` 不冻结）、`LOC-05`（锁定 `⇧` 下 `Esc`=`0x1b`、`↵`=`0x0d` 执行正常）、`AND-09`（`clone3` 返回 `ENOSYS (38)`，16 线程并发通过）、`FS-09`（depth 1–4 `perl lstat` 全部 `0:0`）、`proot-0008` 下 `apt-get install/purge ed` `dpkg` 备份回归无 `Illegal seek` / `status` 清空；
>   - 安全权衡与残余项：`proot-0007` 已禁止读取 `proot` 进程 `/proc/<pid>/maps|mem` 并拦截 `process_vm_readv/writev`（返回 `-EPERM`，**副作用**：依赖跨进程内存采样的调试/剖析工具如 `py-spy` 将不可用，属可接受的安全权衡）；但同容器跨会话读取 `/proc/<其他会话pid>/environ`（`ANTTY_TOKEN`）仍待产品拍板是否在 PRoot 层屏蔽非本会话树 `/proc/<pid>`。


### 0.5 2026-12-16 Agent 工具链真机实测（一加平板 OPD2413 / Android 16 / 内核 5.10 / `882ddab`）

> - **补丁 `0015` 前发现**：npm（Debian 的 9.2 / Node 20）偶发 `ENOENT: rename … _cacache`，根因是 link2symlink 每次 link / unlink 都给内容文件改名，和别的线程的 `chmod` 撞上；`bun install` 默认后端全部 `EINVAL`，根因是假硬链接在 `getdents` 里是 `DT_LNK`、`lstat` 却是普通文件；环境 `umask` 是 `0077`；Claude Code、agy 装在 `~/.local/bin`，不在 PATH。
> - **补丁 `0015` 后复测通过**：`AGT-13`（并发 link + unlink + chmod 5 轮 × 400 次 0 失败；`npm install -g` 清缓存连装两次成功）、`AGT-14`（`bun install` 默认后端装 67 个包、重装 3 次成功；`find -type f` 列出硬链接）、`AGT-15`（`umask` 为 `0022`；三个官方安装器装完后 `claude` / `agy` / `pi` 直接能用，TUI 正常；agy 在 39 位虚拟地址的内核上能跑）、`FS-08`、`PKG-04`（`dpkg --audit` 干净，新旧两种假硬链接布局并存）。
> - **`AGT-10` 通过**（pi 1.10.0，独立 Node 22）：read `~/AGENTS.md` → write / edit `/tmp/antty-pi-test.txt` → bash；`su -c id` 得 `75` 后 pi 自己执行 `antty wait`，批准后得 `0`；`adb shell getprop …` 拒绝后得 `77`，pi 按提示不重试。pi 能覆盖 Agent 侧的验收，Claude Code、agy 只验到安装和启动。
> - **仍然存在**：`git fsck` 把对象目录里假硬链接的内部文件报成 `bad sha1 file`（**0016 修了新建的组**，见 0.6）；`linkat(fd, "", AT_EMPTY_PATH)` 是 `ENOENT`（6.10 之前的内核上普通用户本来如此）；Debian trixie 的 Node 是 20，pi 等要求 Node 22 的工具要用它们自己的安装器。

### 0.6 2026-12-16 推荐版 rootfs 与「环境检查与修复」误报排查（一加平板 OPD2413 / Android 16）

> - **构建**：`build-rootfs.sh` 在 `unshare -r -m -p` + chroot（qemu-aarch64 binfmt）里从 snapshot 装包，装完还原软件源、删掉索引 / 缓存 / 日志；
>   两次构建 SHA-256 相同（`9ad53a6b…`），包里没有构建残留，时间戳统一为快照时刻。
> - **真机**：设置 ›「有新版本」→「用 debian-13.8-2 重建」后 `/root`（pi、Claude Code、agy、bun）保留；`curl https://deb.debian.org` 不用先装包就是 `200`、证书校验 `0`；
>   `~/AGENTS.md` 写「Preinstalled: ca-certificates, curl and unzip」；`antty doctor` 全部 ok。
> - **修复页误报（已修）**：bun 按目录内容逐个建硬链接，`getdents` 能看到缓存目录里的 `.l2s.X0001` 和 `.l2s.X0001.data`，于是 node_modules 里多出一批名字像 `.l2s.*`、
>   实际是同一组的又一个名字的假硬链接；EnvDoctor 只看名字，把 7460 个报成「没人用的 .l2s 文件」，修复会在宿主上直接删掉它们（`.nlink` 计数从此偏大）。
>   现在按链接目标区分 PRoot 自己的文件和复制出来的名字，同一个环境复查「没有发现问题」。另外这一轮还修了：符号链接 / FIFO 的硬链接被当成断链、目录搬家后删掉还能找回的内容、
>   dpkg 在跑时 `antty doctor` 报 FAIL、旧报告让修复覆盖已经好了的 `status`、重装失败仍打印「Repair complete」、期望删除的包被重装、`/var/lib/dpkg/updates` 里中断的日志没报。
> - **补丁 `0016`（同日）**：新建的硬链接组把中间链接、内容文件和 `.nlink` 放进集中存放处（`/root` 下的用 `/root/.l2s`，其余 `/.l2s`，名字 `.l2s.i<inode>`），
>   getdents 只藏存放处本身。平板上：`/`、`/root`、node_modules、bun 缓存、git 对象目录里都看不到内部文件；`rm -rf` 掉 bun 缓存后 node_modules 照常可用、链接数从 2 降到 1；
>   `git clone --local` 后 `git fsck` 干净；对相对符号链接建硬链接两个名字都能读；竞态 0 失败；`dpkg --audit` 干净；修复页「没有发现问题」。
>   桌面临时根里另测了三个会话同时建链接（加了根目录的 `flock`，0 错误）和 24 / 32 字节的 getdents 缓冲区（不露出 `.l2s`）。
> - **仍然存在**：0016 之前建的组（旧布局）不动，内部文件仍在原目录里可见；绑进来的外部目录（`~/.config/antty`）照旧用原目录；有大量 node_modules 时检查要半分钟左右。

---

## 1. 执行路线图与测试前置准备

### 1.1 分层执行策略（L0 / L1 / L2）

| 级别 | 定位与适用时机 | 预计耗时 | 环境要求 | 包含用例集合 |
|---|---|---|---|---|
| **L0 离线快速冒烟** | 发版前、合并 PR 前必跑（无需联网、`gcc` 或外设） | **~10–15 分钟** | 默认离线环境 + `adb -P 5039`（部分进程/生命周期检查） | `CMD-01~06, 08, 10~13, 15~22, 28~30, 32~33`；`FS-01, 02, 04, 08, 09, 13~15`；`SEC-01~07, 09, 11~13`；`AND-02, 08, 11`；`TTY-01~05, 08~16`；`LOC-01~06, 09`；`PKG-01`；`GAP-02, 11` |
| **L1 核心回归** | 发版回归、改 PRoot / 引擎 / 包管理后必跑（需联网 `apt` + 双引擎对比） | **~30 分钟** | 联网 + 双引擎各跑一次 + `gcc`/`python3`/`node`/`tmux` 等 | `CMD-07, 09, 14, 23~27, 31`；`FS-03, 05~07, 10~12, 16~18`；`SEC-08, 10`；`AND-03~06, 09`；`NET-01, 04~06`；`UPG-06~07`；`TTY-06~07, 17`；`PKG-02~08`；`AGT-01~04, 06~15`；`GAP-01, 03~06, 08, 13~14` |
| **L2 深度矩阵** | 大版本发布、内核/系统跨代兼容、压力与故障恢复验收 | **~60–90 分钟** | Root vs 非 Root 真机、Android 10–13 vs 14–17、16 KB 页设备、受限/IPv6/DoT 网络、蓝牙物理键盘、模拟低存储/升级包 | `AND-01, 07, 10`；`NET-02, 03`；`UPG-01~05`；`LOC-07, 08`；`AGT-05`；`GAP-07, 09, 10, 12` |

> **关键执行顺序约束**：**必须先在全新未装包环境中执行开箱失败基线用例**（`CMD-07` 无 `xz`、`CMD-13` `zless` 失效、`CMD-22` 无 `netbase`、`CMD-23` 无 `ca-certificates` 时 `curl --no-install-recommends` 失败、`PKG-02` + `PKG-03` 无 `ca-certificates` 切换 HTTPS apt 源失败、`LOC-09` 未装 `vi`/`nano` 报错），**之后再执行 `apt install` 安装 `ca-certificates` / `less` / `nano` / `netbase` 等包**，避免前置装包掩盖裸机缺陷！

### 1.2 测试前置准备与自动化可行性

1. **Windows / WSL ADB 调试约定**：
   - Windows 上 WSL 若启用 `networkingMode=consomme` 会占用 `5037` 端口，Windows 侧与 WSL 调用 Windows `adb.exe` 统一使用 **`-P 5039`**（下文统一简写为 `adb -P 5039 ...`）。
   - 安装 APK 前先复制至 Windows `%TEMP%` 再执行 `adb -P 5039 install -r %TEMP%\app-debug.apk`。
   - Windows PowerShell 下直接管道 `| grep` 会失败，远程过滤统一用引号包裹在设备侧执行：`adb -P 5039 shell "run-as dev.antty ps -ef | grep -E 'proot|sleep'"`。
   - 部分 ROM 会收不到 `I` 级 Logcat 日志，关键调试尽量用 `W` 级或结合 `dumpsys` 核对；`adb shell input text` 遇到 `;` 会被设备 shell 截断且可能受系统输入法干扰，交互打字优先用内置键盘或直接复制粘贴。
2. **`run-as dev.antty` 使用边界**：
   - 仅限 `debug` 包；`run-as` 进程**不具备 `inet` 补充组**，因此**禁止在 `run-as` 中运行联网/DNS 测试**（联网用例必须在 antty 主屏终端内执行）；`run-as` 仅用于检查宿主 `files/`/`cache/` 文件、注入故障状态或读取运行中 `proot` 进程 `environ`。
   - 在容器内部获取父级 `proot` PID：仅登录 `bash -l`（深度 0）下 `$PPID` 等于 `proot` PID；子进程中应从 `/proc/self/status` 的 `TracerPid` 字段提取 `proot` PID。
3. **测试前快照与恢复方法**：
   - 破坏性用例（`FS-15`~`18`、`UPG-01`~`04`、`GAP-02`、`GAP-07`）执行前，务必对 `~/.config/antty/settings.json`、`files/sandbox/rootfs/var/lib/dpkg/status`（保存 `status-old` 或 `/tmp/status.bak`）及 `files/private/bridge.json` 做备份，测完严格按步骤清理 `/tmp/antty-test-*` 与恢复原文件。
   - 若测 `GAP-10`（260 条请求打满审批队列）或 `FS-16`（破坏 `FileObserver`）造成大量积压或监听失效，测试完毕直接强杀并冷重启 App（`adb -P 5039 shell am force-stop dev.antty`）即可重置内存状态并重建 `configDir`。
4. **自动化 vs 手工执行划分**：
   - **可纯离线/CI 自动化**：Kotlin JVM 单元测试（`ApprovalCenter` 含 `adb` 高风险规则、`HostExecutor.validate`、`EnvDoctor`、`RootPath`、`Settings`）；`cargo test`（`antty-term`/`antty-render`）；`qemu-aarch64` 对 rootfs 工具行为预演（`stat`/`mv`/`perl` locale/`apt`）。
   - **可半自动 ADB 脚本驱动**：`run-as dev.antty` 注入/恢复配置或断链、`dumpsys activity services` / `dumpsys power`、`pm revoke POST_NOTIFICATIONS`、`cmd uimode night`、`am force-stop`、Logcat 关键字扫描。
   - **必须真机人工操作**：KernelSU 宿主二次授权弹窗、审批卡片点击（安全底线无旁路）、双指捏合缩放、`SelectionOverlay` 长按拖动选区、内置键盘 `⇧` 锁定点击、蓝牙物理键盘布局切换。

---

## 2. 高危已知与预测缺陷总览（经代码 / 实跑核实）

> 注：表中同时汇总了基于源码/资产已**实证成立**的缺陷，以及依赖设备内核/ROM/网络环境待真机确认的**预测风险**。

### 2.1 P0 级（数据丢失、安全边界失效、核心功能瘫痪 / 版本阻塞）

| 缺陷编号 | 缺陷摘要 | 源码 / 资产实证依据 | 触发机理与影响 | 对应验证用例 |
|---|---|---|---|---|
| **BUG-P0-01** | **`installed-version` 缺失或为空时重装流程永久销毁 `/root`** | `RootfsInstaller.kt:33-34, 39, 64, 96-103` | 标记文件缺失或空时 `oldVersion == ""`，`distroOf("")` 与 `homeDestination` 返回 `null`；`moveHome()` 第 103 行直接 `return`，第 64 行 `deleteTree(old)` 将 `rootfs.old/root` 连同用户代码彻底删除。 | `UPG-02` |
| **BUG-P0-02** | **同发行版 `BUNDLED_VERSION` 升级静默清空全部系统层安装** | `RootfsInstaller.kt:59-65, 101-112` | 升级仅搬迁 `/root`；用户通过 `apt` 安装的所有包、`/var/lib/dpkg/status`、`/usr/local`、`/etc`、`/var` 随 `deleteTree(old)` 全量销毁，无确认弹窗也无包清单导出。 | `UPG-01` |
| **BUG-P0-03** | **同 UID `/proc` 全暴露 + 未拦 `process_vm_readv/writev` + 未禁 `DUMPABLE`** | `ProotCommand.kt:51`；`enter.c:128, 614-621`；`seccomp.c:331-432`；`cli.c:454-588`；`BridgeServer.kt:63` | 多会话同 UID 可读 `/proc/<pidA>/environ` 窃取 `ANTTY_TOKEN` 并冒充复用授权；内核未禁止容器进程向 `proot` 发 `process_vm_writev`（在已永久授 KernelSU root 的设备上存在绕过 `BridgeServer` 的潜在逃逸面）。 | `SEC-09`, `SEC-10` |
| **BUG-P0-04** | **PRoot 5.4.0 完全缺失 `clone3` (435) 支持** | `sysnums-arm64.h:268-274`；`tracee.c:386-406`（`L404-405`）；`proot-0002` | 完全依赖宿主 Android seccomp 恰好 trap `clone3` 转 `-ENOSYS`；若 Android 14–17 或 OEM 内核放行 `clone3`，`new_child` 中 `clone_flags` 退化为 `0`，把线程误当进程深拷贝 `heap`/`fs` 导致多线程崩溃。 | `AND-09` |
| **BUG-P0-05** | **静态硬编码 DNS (`1.1.1.1`/`8.8.8.8`) 且不传系统代理** | `RootfsInstaller.kt:193`；`ProotCommand.kt:67-93` | 不读取宿主 `LinkProperties.dnsServers`，屏蔽 53 端口公共 DNS、严格私有 DNS (DoT 853)、VPN Split-DNS 及纯 IPv6+DNS64 网络下全网解析超时失败。 | `NET-01~04`, `CMD-22` |
| **BUG-P0-06** | **缺失 `ca-certificates` 阻塞全生态 HTTPS 与非默认源**（**`13.8-2` 已修**：推荐版 rootfs 预装；老环境由 `antty doctor` 的 `ca-certificates` 检查提示） | `rootfs.tar.xz` 无 `/etc/ssl`；`EnvDoc.kt:37` 仅文本提示 | 默认 `debian.sources` 走 HTTP 可更新，但用户切 HTTPS 源或使用 `curl`/`node`/`uv`/`git`/`pi` 访问 LLM API 时全部 TLS 校验失败。 | `PKG-03`, `CMD-23`, `AGT-01` |
| **BUG-P0-07** | **`libtermux.so` 仅 4 KB 对齐且段权限冲突** | `app-debug.apk` `readelf -lW`；`Settings.kt:56` | 其余 4 个原生库均 `0x4000` (16 KB) 对齐，唯独默认启用的经典引擎 `libtermux.so` 为 `0x1000`（`R E` `0x0..0x1aa8` 与 `RW` `0x2cd0..0x3000` 同页冲突），阻塞纯 16 KB 页设备与商店合规。 | `AND-10` |
| **BUG-P0-08** | **Android 12+ Phantom Process Killer (32 子进程上限)** | 系统限制（非 Root 真机需实测） | 每个会话至少占 2 个进程；编译（`cargo`/`make -j`）或并发 Agent 极易越过 32 上限，触发 PPK 强杀 `proot` 并由 `0001` `EXITKILL` 连坐整会话闪退。 | `AND-07`, `AGT-05` |
| **BUG-P0-09** | **新引擎 `pty.rs` 未清除 `IXON`/`IXOFF` 流控标志** | `pty.rs:100, 118-122`（对比 `libtermux.so` `and $0xffffabff; or $0x4000`） | 内核 `openpty` 默认开启 `IXON (0x0400)`；新引擎按 `Ctrl+S` 会立刻冻结全部 PTY 输出直到按 `Ctrl+Q` 才恢复。 | `TTY-01`, `TTY-02` |
| **BUG-P0-10** | **新引擎内置键盘锁定 `⇧` 时 `↵` 与 `ESC` 失效；`Ctrl+I/M/[` 发 CSI u** | `AnttyKeyboard.kt:145`；`function_keys.zig:215, 242`；`key_encode.zig:845-850` | `⇧` 锁定下按回车发 `\x1b[27;2;13~`、按 ESC 发 `\x1b[27;2;27~`，`bash`/`cat` 打印 `~` 无法提交回车；`Ctrl+I/M/[` 按 `fixterms` 发 CSI u 而非 `\t`/`\r`/`\x1b`。 | `LOC-05` |
| **BUG-P0-11** | **「打开配置文件」开箱必败，且经典引擎冷启动丢命令** | `SessionManager.kt:378`；`MainActivity.kt:554-561`；`TerminalSession.write` 字节码 | slim 无 `vi`/`nano` 必定报错 `command_not_found_handle`；经典引擎构造时不 fork（`mShellPid <= 0`），视图未完成首次布局时 `writeText` 静默丢弃整条命令。 | `LOC-09` |
| **BUG-P0-12** | **`ssh-agent` / `tmux` 等 `SO_PEERCRED` 鉴权受宿主真 UID 拒绝** | `syscall/enter.c`、`fake_id0.c` 无 `PR_getsockopt` 处理 | 内核 `getsockopt(SO_PEERCRED)` 返回宿主真实 App UID (`10xxx`)，与 PRoot `-0` 伪造的 `geteuid()==0` 不匹配，导致客户端连接被拒（真机实测关键项）。 | `AGT-07`, `AGT-08` |

### 2.2 P1 级（高影响功能退化、损坏、误删与协议缺失）

| 缺陷编号 | 缺陷摘要 | 源码 / 资产实证依据 | 触发机理与影响 | 对应验证用例 |
|---|---|---|---|---|
| **BUG-P1-01** | **`extension.c` 链序随 `fork` 翻转导致偶数代假硬链接泄漏宿主 UID** | `ProotCommand.kt:49`；`extension.c:73, 141-152`；`link2symlink.c:373-401 (L398)` | `深度 0 (bash -l)` 与 `深度 2 (sh -c '...; true' / dpkg->postinst)` 链表为 `[fake_id0, link2symlink]`，`link2symlink` 后执行将宿主 `lstat` 整块写回 `struct stat` 暴露宿主 UID `10xxx`（仅 `coreutils` `stat`/`ls` 走 `statx` 幸免，影响 `perl`/`tar`/`ssh`/bash `-O`）。 | `FS-09`, `AGT-07` |
| **BUG-P1-02** | **`link2symlink`（补丁 `0006` 后）残留 5 处路径/硬链接漏洞** | `link2symlink.c:96, 116, 120, 140-144, 212, 316-325, 490-530, 603, 635`；`enter.c:519-522` | (1) `linkat(AT_SYMLINK_FOLLOW)` 二次套壳 `.l2s..l2s.*`；(2) 未拦 `getdents64`，跨目录硬链接在 `mv`/`rm -rf` 源目录时直接销毁存活目标内容；(3) `rename(dir, fake)`/`rename(a,a)` 失败前扣减计数删文件；(4) `AT_EMPTY_PATH` 漏修 `nlink`；(5) `+5` 检查少算 `.0002`、`NAME_MAX (255)` 未检、`%04d` >9999 溢出。 | `FS-07, 10, 11`, `AGT-02, 04`, `GAP-09` |
| **BUG-P1-03** | **`faccessat2(AT_SYMLINK_NOFOLLOW)` 与 `O_TMPFILE` / `fchdir` 边界缺陷** | `enter.c:60-61, 147-172, 422`；`path/proc.c:121-155` | 宿主放行 `faccessat2` 时对断链 `NOFOLLOW` 误报 `ENOENT`；`O_TMPFILE` 经 `/proc/self/fd/N` 或 `AT_EMPTY_PATH` 物化失败；`fchdir` 到已删目录报 `ENOENT`。 | `FS-06, 12`, `GAP-08` |
| **BUG-P1-04** | **容器内 `rm -rf ~/.config/antty` 永久断开监听并丢弃新会话绑定** | `SandboxDirs.kt:18, 24, 43-46`；`SessionManager.kt:307-317`；`SettingsStore.kt:57, 64` | 删后 `FileObserver` 绑定在旧 inode 永久失效，且 `SandboxDirs.ensure()` 不重建 `dirs.config`，后续新会话因 `must_exist` 直接丢弃 `-b` 挂载。 | `FS-16` |
| **BUG-P1-05** | **`EnvDoctor` 冷启动全扫 `/root`、`Fix.TMP` 无备份删文件与 `repeat(4)` 误判** | `MainActivity.kt:481`；`EnvDoctor.kt:96-118, 133-136, 180-195, 217-226, 255-261, 290, 332, 350-355, 380`；`RepairPage.kt:132` | (1) 冷启动全扫 `/root` 拖慢大项目 I/O；(2) >4 层 `.l2s.` 被误判为断链+孤儿，且 `Fix.TMP` **不调用 `backup()` 直接 `deleteTree`**；(3) `Fix.DB` 缺重检 TOCTOU；(4) `owners()` 不查 `diversions`，0 字节 db 放行；(5) 持锁点「重新检查」因 `!report.busy` 禁用修复按钮。 | `FS-17, 18`, `UPG-06`, `PKG-08`, `GAP-02, 13` |
| **BUG-P1-06** | **子 PTY `grantpt()` 受 SELinux `-EACCES` 阻断风险** | `ProotCommand.kt:27`；`fake_id0.c:605-612 (L606)` | `fake_id0` 仅吞 `-EPERM`；若 SELinux 禁止 `untrusted_app` 对 `devpts` `setattr` 返回 `-EACCES`，`script`/`tmux`/`node-pty` 开子 PTY 失败。 | `FS-14`, `AGT-08` |
| **BUG-P1-07** | **声明 `WAKE_LOCK` 但未持锁；`SessionService` 自停/划卡清理缺陷** | `AndroidManifest.xml:8`；`SessionService.kt:24-38, 61-65`；`MainActivity.kt:1072` | 息屏 Doze 长任务停滞；`refresh(0)` 调 `startService` 在后台被拒导致旧通知「1 个会话运行中」残留；缺 `onTaskRemoved` 导致 `keepRunning=false` 划卡不清理；`START_STICKY` 重启空转。 | `AND-01, 04, 05, 06` |
| **BUG-P1-08** | **首次安装缺互斥锁与 `StatFs` 空间预检** | `MainActivity.kt:462-475`；`RootfsInstaller.kt:37-90` | 解压途中 `recreate` 触发并发冲突；空间不足直接 `ENOSPC` 且原 `rootfs` 已被挪入 `rootfs.old`。 | `UPG-04, 05` |
| **BUG-P1-09** | **缺失 `netbase`、PRoot seccomp 无降级开关及非 Root 桥接零可用** | `ProotCommand.kt`；`HostExecutor.kt:40-42, 52-53` | 无 `/etc/services`、`/etc/protocols` 影响语言运行时服务名解析；无 `PROOT_NO_SECCOMP` 开关；非 Root 下 `su`/`adb` 均不可用且无法关 PPK。 | `CMD-22`, `NET-05`, `AND-09, 11` |
| **BUG-P1-10** | **新引擎缺失 `libghostty-vt` 关键查询回调与双引擎缺失 Mode `1004`/`2026`** | `terminal.rs:68-79`；`c/terminal.zig:666, 885-886`；`EngineView.kt:473-481`；`render.rs:176-181` | 缺 `OPT_COLOR_SCHEME` (`CSI ? 996 n`)、`OPT_SIZE` (`14/16/18/19 t` & `2048`)、`OPT_TERMINFO_NAME` (`TN`)、OSC 52 写剪贴板、`OPT_RENDER_HOLD` (`2026`)；双引擎均不发焦点事件 `\x1b[I`/`\x1b[O`。 | `TTY-10, 11` |
| **BUG-P1-11** | **新引擎物理键盘布局/死键丢失及 `blockSystemIme=false` 失效** | `MainActivity.kt:297, 407-413, 905, 915-934`；`keymap.rs:7-10`；`EngineView.kt:506-527` | 构造 `KeyEvent(0,0,...)` 丢失非 US 布局、清零死键、`ACTION_MULTIPLE` 判为松开、漏单边修饰位；`BaseInputConnection(this, false)` 破坏中文预编辑且 `\n` 不转 `\r`；单行「插一句」未过滤控制符。 | `LOC-06, 07, 08` |
| **BUG-P1-12** | **经典引擎 `ByteQueue` UI 线程阻塞；新引擎渲染细节与 `debconf` 阻塞** | `ByteQueue` 字节码；`antty-render/src/lib.rs:586-675`；`GlyphRasterizer.kt:55-79`；`Teletype.pm:73` | 经典引擎向不读 stdin 的子进程粘贴 `>4 KB` 文本导致 UI 主线程卡死；新引擎 `SGR 4:2..5`/`58` 与框线未程序化绘制；PTY 下安装提问包未设 `DEBIAN_FRONTEND=noninteractive` 阻塞 `Teletype`。 | `TTY-07, 13, 14`, `PKG-06` |
| **BUG-P1-13** | **`HostExecutor` 1 MiB 截断无提示与 UTF-8 断字；`command_not_found_handle` 缺映射** | `BridgeProtocol.kt:19`；`HostExecutor.kt:69-80`；`RootfsInstaller.kt:272-280` | 宿主 `stdout`/`stderr` 各截断 1 MiB 且无提示、多字节中文截断产生 `\uFFFD`；`command_not_found_handle` 对 `xz`/`dig`/`nc`/`ssh`/`kill`/`ifconfig` 提示错误包名。 | `SEC-12`, `CMD-07, 16, 25, 26, 27` |

### 2.3 P2 级（局部兼容、资源泄漏、非原子写入与边界健壮性）

| 缺陷编号 | 缺陷摘要 | 源码 / 资产实证依据 | 对应验证用例 |
|---|---|---|---|
| **BUG-P2-01** | **`BridgeServer` 无限流/超时，`SHUT_WR` 误取消，领票瞬断丢失；`antty.c` 提前打印提示与 `\u` 越界** | `BridgeServer.kt:56, 69-72, 105-115, 134-146`；`ApprovalCenter.kt:90-96, 153-156, 225`；`antty.c:112-121, 313-314`；`HostExecutor.kt:60` | `CMD-33`, `SEC-04, 11, 12`, `AGT-11`, `GAP-10` |
| **BUG-P2-02** | **`HostExecutor.runSu()` 同步阻塞 600s 不随会话退出中止；`EnvDoc.write` 非原子重写** | `HostExecutor.kt:60`；`EnvDoc.kt:24-29`；`RootPath.kt:85-91` | `AGT-12`, `GAP-01` |
| **BUG-P2-03** | **`PROOT_TMP_DIR` (`cacheDir`) 可被系统清理；`/dev/shm`、`/tmp`、维修备份无清理；超长包名 `sun_path (108B)` 溢出** | `SandboxDirs.kt:15, 22, 45`；`ProotCommand.kt:35, 77`；`socket.c:113-147 (L132)`；`EnvDoctor.kt:374` | `FS-03`, `UPG-07`, `GAP-13` |
| **BUG-P2-04** | **Locale 单一 `C.utf8`（非预装回退 `"C"`）与固定 `TZ` 不随切换更新；`env -i` 落回 UTC** | `ProotCommand.kt:83, 87-110`；`/etc/localtime -> Etc/UTC` | `LOC-01~04` |
| **BUG-P2-05** | **`antty-pty-kill` 漏 `detach()`；`WindowInsetsAnimation` 缺位；`RenderCtx` `end_update` 持锁；`\e[6n` 无限排队** | `session.rs:215-223, 422-441`；`jni_util.rs:144-152`；`MainActivity.kt:207-212`；`render.rs:307-314`；`c/render.zig:301-334` | `TTY-05, 06, 08`, `GAP-06` |
| **BUG-P2-06** | **`EngineView.surfaceDestroyed` 漏移 `wake` 任务；`SettingsStore.fontFile` 未用 `O_NOFOLLOW`；`fake_id0` 缺 `capget`/`getgroups`/`fchmodat2`** | `EngineView.kt:463-471`；`SettingsStore.kt:124-126`；`fake_id0.c:65-133, 298-302, 582-615` | `SEC-01, 02`, `GAP-03` |
| **BUG-P2-07** | **环境内 `systemd`/`dbus` 缺失与 `ischroot` 返回 `2`；`<1024` 端口与 `ping` 受非特权限制；`zless` 开箱坏** | `libc6.postinst:27`；`/usr/bin/zless`；`ProotCommand.kt` | `CMD-13, 24, 26`, `PKG-07` |

---

## 3. 第一部分：常见 Linux 命令适配测试（`CMD-01` ~ `CMD-33`）

> **执行约定**：除特别注明外，均在 antty 默认 Debian 13 终端（`/bin/bash -l`）执行。已归口至第二部分的高阶/对抗用例在各分类末尾列出交叉引用编号，此处不再重复执行。

### 分类 A：基础文件与链接操作（`CMD-01` ~ `CMD-10`）

| 编号 | 级别 | 测试点 | 前置条件 | 可直接运行的命令 | 预期正常结果 | 已知 / 预测缺陷与判定标准 |
|---|---|---|---|---|---|---|
| **CMD-01** | L0 | 目录枚举、创建、复制、移动、删除 | 离线开箱 | `d=$(mktemp -d) && mkdir -p "$d/a/b" && printf 'hi\n' > "$d/a/f1" && cp "$d/a/f1" "$d/a/f2" && mv "$d/a/f2" "$d/a/b/f3" && ls -la "$d/a/b" && rm -rf "$d" && echo OK` | 列出 `f3`，输出 `OK`，退出码 `0` | **判定**：退出码 `0` 且无残留目录；验证 `openat`/`unlinkat(AT_REMOVEDIR)`/`renameat2`（补丁 `0003`/`0006`）正常。 |
| **CMD-02** | L0 | 软链接与硬链接基础（`ln`/`ln -s`/`stat`） | 离线开箱 | `d=$(mktemp -d) && echo v1 > "$d/orig" && ln "$d/orig" "$d/hard" && ln -s orig "$d/sym" && stat -c '%n %F nlink=%h' "$d/orig" "$d/hard" "$d/sym" && rm -f "$d/hard" && cat "$d/orig" && rm -rf "$d"` | `orig` 与 `hard` 为 `regular file nlink=2`，`sym` 为 `symbolic link`；删 `hard` 后 `orig` 仍输出 `v1` | **说明**：`coreutils` `stat` 走 `statx`（补丁 `0006` 已修 `stx_nlink`）。深层 `lstat` UID 泄漏与跨目录/轮转见 `FS-08`~`FS-11`。 |
| **CMD-03** | L0 | 跨绑定挂载点 `ln` 实测行为（纠偏验证） | `~/.config/antty` 已绑定 | `echo x > /tmp/.antty_link_src && ln /tmp/.antty_link_src ~/.config/antty/.antty_link_dst 2>&1; echo rc=$?; ls -ld ~/.config/antty/.antty_link_dst; rm -f /tmp/.antty_link_src ~/.config/antty/.antty_link_dst` | **`rc=0`（成功而非 `EXDEV`）**，`ls -ld` 显示其实际为指向 `/tmp/.l2s..antty_link_src0001` 的符号链接 | **已纠偏机理**：`link2symlink`（`link2symlink.c:563-618`）先在 `/tmp` 内重命名并建中间符号链接，再将 `linkat` 改写为跨越挂载点的 `symlinkat`（真正跨真实文件系统报错 `EXDEV` 的是 `mv`）。**判定**：命令不崩溃，且测后 `~/.config/antty/.antty_link_dst` 清理干净、不影响 `settings.json`。**2026-12-14 真机实测（Android 17）**：`rc=0` 已实锤。 |
| **CMD-04** | L0 | `chmod`（普通权限 vs SUID）与 `chown` 模拟 | 离线开箱 | `f=$(mktemp) && chmod 0755 "$f" && stat -c '%a' "$f" && chmod 4755 "$f" && stat -c '%a %u:%g' "$f" && chown 65534:65534 "$f" && stat -c '%u:%g' "$f" && rm -f "$f"` | 普通位 `755` 生效；`4755` 模拟不报错；`chown` 在假 root 下无报错或回显受限 | **边界**：Android 分区 `nosuid` + `no_new_privs` 下 SUID 永不提权；`chown` 不改变宿主真实属主。**判定**：`chmod 0755` 准确且无崩溃。 |
| **CMD-05** | L0 | `find` + `xargs` 含空格文件名组合 | 离线开箱 | `d=$(mktemp -d) && touch "$d/a b.txt" "$d/c.txt" && find "$d" -name '*.txt' -print0 \| xargs -0 -I{} echo "HIT:{}" && rm -rf "$d"` | 输出两行 `HIT:...`，带空格文件名不被拆分 | **判定**：退出码 `0` 且无 `faccessat2`/`newfstatat` 报错。 |
| **CMD-06** | L0 | `tar` + `gzip` 打包、列目录与解包 | 离线开箱 | `d=$(mktemp -d) && mkdir "$d/src" "$d/out" && echo hello > "$d/src/t.txt" && ln -s t.txt "$d/src/s.txt" && tar -czf "$d/a.tgz" -C "$d/src" . && tar -tzf "$d/a.tgz" && tar -xzf "$d/a.tgz" -C "$d/out" && cat "$d/out/s.txt" && rm -rf "$d"` | 打包、列表、解包均成功，符号链接有效，输出 `hello` | **判定**：退出码 `0`，验证 `tar 1.35` 下 `openat`/`symlinkat`/`utimensat` 正常。 |
| **CMD-07** | L1 | `tar` 处理 `.tar.xz`/`.bz2`/`.zst`（开箱缺失 vs 装包后） | 1) 先开箱；2) 联网装 `xz-utils bzip2 zstd` | `d=$(mktemp -d); tar -cJf "$d/a.txz" /etc/hostname 2>&1; echo xz_rc=$?; if command -v xz >/dev/null; then tar -tJf "$d/a.txz" >/dev/null && echo XZ_OK; fi; rm -rf "$d"` | **开箱**：报 `xz: Cannot exec: No such file or directory`，`xz_rc=2`；**装包后**：`xz_rc=0` 且 `XZ_OK` | **已知缺陷**：slim 仅带库不带 CLI；另输入 `xz` 时 `command_not_found_handle` 误提示 `apt install -y xz`（应为 `xz-utils`）。 |
| **CMD-08** | L0/L1 | `diff` / `cmp`（离线）与 `patch`（需装包） | `patch` 部分需 `apt install -y patch` | `d=$(mktemp -d) && printf 'a\nb\n' > "$d/1" && printf 'a\nc\n' > "$d/2" && diff -u "$d/1" "$d/2" > "$d/p.diff"; echo diff_rc=$?; cmp -s "$d/1" "$d/2"; echo cmp_rc=$?; if command -v patch >/dev/null; then patch "$d/1" "$d/p.diff" && cmp -s "$d/1" "$d/2" && echo PATCH_OK; else echo PATCH_MISSING; fi; rm -rf "$d"` | `diff_rc=1`、`cmp_rc=1`；未装 `patch` 输出 `PATCH_MISSING`，装后输出 `PATCH_OK` | **判定**：`diff`/`cmp` 开箱准确；装 `patch` 后无损还原。 |
| **CMD-09** | L1 | `file` 类型识别（开箱缺失，装后复测） | 联网 `apt install -y file` | `command -v file \|\| echo NO_FILE; apt update && apt install -y file && file /usr/bin/bash /usr/local/bin/antty` | 安装前 `NO_FILE`；安装后识别 `/usr/bin/bash` 为 `ELF 64-bit LSB pie executable, ARM aarch64`，`/usr/local/bin/antty` 为 `statically linked` | **判定**：退出码 `0` 且输出精确匹配架构。 |
| **CMD-10** | L0 | `mknod` 设备节点权限边界 vs `mkfifo` | 离线开箱 | `d=$(mktemp -d); mknod "$d/null2" c 1 3 2>&1; echo dev_rc=$?; test ! -e "$d/null2" && echo NO_DEV_OK; mkfifo "$d/p" && test -p "$d/p" && echo FIFO_OK; rm -rf "$d"` | `mknod` 无法创建真实设备节点（PRoot `-0` `fake_id0` 会静默吞错返回 `0` 但不建文件，或非伪装环境报 `Operation not permitted`），输出 `NO_DEV_OK` 与 `FIFO_OK` | **根因与实测修正**：PRoot `-0` 无真 `CAP_MKNOD`，`fake_id0` 对 `mknodat` 伪造返回 `0` 且不生成节点（2026-12-15 真机实测确认）；命名管道普通用户即可创建。 |

### 分类 B：文本处理与交互查看（`CMD-11` ~ `CMD-14`）

> 关联归口说明：「打开配置文件」与编辑器热重载见 **`LOC-09`**；全屏 `vim` TUI 渲染对比见 **`TTY-17`**；`SettingsStore` 防符号链接/FIFO/超大文件见 **`FS-15`**。

| 编号 | 级别 | 测试点 | 前置条件 | 可直接运行的命令 | 预期正常结果 | 已知 / 预测缺陷与判定标准 |
|---|---|---|---|---|---|---|
| **CMD-11** | L0 | `grep`/`sed`/`awk`(`mawk`)/`sort`/`uniq`/`cut`/`tr`/`wc` 流水线 | 离线开箱 | `printf 'b 2\na 10\na 10\nc 3\n' \| grep -E '^[ac]' \| sed 's/ /:/' \| awk -F: '{print $1, $2*2}' \| sort -u \| cut -d' ' -f1,2 \| tr 'a-z' 'A-Z' \| wc -l` | 输出 `2` | **注意**：系统 `awk` 为 `mawk 1.3.4`，非 `gawk`（GNU awk 扩展语法不支持）。 |
| **CMD-12** | L0 | UTF-8 中文文本与 `iconv` 编码转换 | 离线开箱（`LANG=C.UTF-8`） | `printf '中文测试\n' \| iconv -f UTF-8 -t GBK \| iconv -f GBK -t UTF-8 && locale charmap` | 输出 `中文测试` 与 `UTF-8` | **判定**：无乱码且无 `conversion from ... is not supported` 错误。 |
| **CMD-13** | L0/L1 | 默认 `pager`/`more` 与损坏的 `zless` | 1) 先开箱；2) 可选 `apt install -y less` 复测 | `readlink -f /usr/bin/pager; seq 1 5 \| pager; echo "test" \| gzip > /tmp/t.gz && zless /tmp/t.gz 2>&1; echo zless_rc=$?; rm -f /tmp/t.gz` | `/usr/bin/pager` 解析为 `/usr/bin/more`；开箱 `zless` 报 `less: not found` 且非 0 退出 | **已知缺陷**：`zless` 开箱即坏；装 `less` 后复跑 `zless` 交互按 `q` 退出应正常。 |
| **CMD-14** | L1 | 交互式分页与终端尺寸自适应（`less` + `SIGWINCH`） | `apt install -y less` | `apt install -y less && seq 1 200 \| less`（交互中收起/展开内置键盘、横竖屏旋转，按 `G`/`g`/`q`） | 视口改变时 `less` 随 `TIOCSWINSZ` 重排，无残影错行 | **判定**：退出后 `tput cols; tput lines` 与当前视口一致；**双引擎均需测**。 |

### 分类 C：进程、系统信息与信号（`CMD-15` ~ `CMD-21`）

> 关联归口说明：`tzdata` / `TZ` 时区验证见 **`LOC-04`**；强杀 `libproot.so` (`PTRACE_O_EXITKILL`) 见 **`FS-04`**；关闭标签 `SIGHUP` 与 `bash_history` 双引擎对比见 **`TTY-08`**。

| 编号 | 级别 | 测试点 | 前置条件 | 可直接运行的命令 | 预期正常结果 | 已知 / 预测缺陷与判定标准 |
|---|---|---|---|---|---|---|
| **CMD-15** | L0 | 身份、内核架构与注入环境变量核对 | 离线开箱 | `id && whoami && uname -a && env \| grep -E '^(HOME\|USER\|SHELL\|LANG\|TERM\|TZ\|ANTTY_)=' \| sort` | `uid=0(root) gid=0(root)`，`uname -m` 为 `aarch64`，输出所有 `ProotCommand.env` 注入变量 | **注意**：`root` 为 PRoot `-0` 假身份；内核版本为宿主 Android 内核。 |
| **CMD-16** | L0/L1 | `ps`/`top`/`free`/`uptime` 缺失与 `kill` 内建 vs 二进制差异 | 1) 先开箱；2) `apt install -y procps` 复测 | `type kill; which kill \|\| echo NO_KILL_BIN; (sleep 30 & p=$!; kill -TERM $p; wait $p 2>/dev/null; echo builtin_kill_rc=$?); env kill -l 2>&1 \|\| echo ENV_KILL_FAIL` | **开箱**：`kill is a shell builtin`、`NO_KILL_BIN`、`builtin_kill_rc=143`、`ENV_KILL_FAIL`；**装 `procps` 后**：`which kill` 为 `/usr/bin/kill`，`free -h`/`ps -ef`/`uptime`/`top -b -n1` 可跑 | **Android 限制**：`ps -ef` 受 `hidepid`/SELinux 限制仅见同 UID 进程；`top`/`free` 反映宿主全局允许读取的统计。 |
| **CMD-17** | L0 | `nohup` 与 `timeout` 信号超时 | 离线开箱 | `f=$(mktemp); nohup sh -c 'echo ok' >"$f" 2>&1 && cat "$f" && rm -f "$f"; timeout 1 sleep 5; echo timeout_rc=$?` | `nohup` 输出 `ok`，`timeout` 返回 `timeout_rc=124` | **判定**：验证 PRoot 下 `SIGALRM`/`SIGTERM` 投递与退出码准确。 |
| **CMD-18** | L0 | 后台作业控制、`Ctrl+C` (`SIGINT`)、`Ctrl+Z` (`SIGTSTP`) | 离线开箱，交互终端 | `sleep 10`（按 `CTRL`+`c`）；再跑 `sleep 10`（按 `CTRL`+`z`，再敲 `fg` / `jobs` / `kill %1`） | `SIGINT` 打断任务恢复提示符；`SIGTSTP` 挂起并可 `fg` 恢复 | **判定**：双引擎均需通过（`TTY-04` 覆盖含 `Ctrl+\` / `Ctrl+D` 全信号）。 |
| **CMD-19** | L0 | 资源限制与硬件枚举：`ulimit`/`prlimit`/`nproc`/`lscpu`/`lsmem` | 离线开箱 | `ulimit -n; prlimit --nofile; nproc; lscpu \| head -n 15; lsmem 2>&1 \|\| true` | `ulimit -n`、`prlimit`、`nproc` 正常；`lscpu` 读核数或部分 `/sys` 节点受限 | **预测问题**：部分 Android 内核禁止普通 App 读 `/sys/devices/system/memory` 或 CPU topology，出现缺字段或 `Permission denied` 属预期。 |
| **CMD-20** | L0 | 磁盘、块设备、命名空间与内核日志：`df`/`du`/`lsblk`/`lsns`/`dmesg` | 离线开箱 | `df -h / /tmp; du -sh /etc; lsblk 2>&1; lsns 2>&1; dmesg 2>&1 \| head -n 5` | `df` 与 `du` 正常；`lsblk`/`lsns`/`dmesg` 返回空或 `Operation not permitted`/`Permission denied` | **根因**：未绑 `/dev/block`，Android SELinux + `dmesg_restrict=1` 限制读取。 |
| **CMD-21** | L0 | `ldd` 与动态链接器校验 | 离线开箱 | `ldd /usr/bin/bash && ldd /usr/bin/apt` | 列出 `libc.so.6`、`ld-linux-aarch64.so.1` 等无 `not found` | **说明**：静态编译的 `/usr/local/bin/antty` 跑 `ldd` 报 `not a dynamic executable` 属正常。 |

### 分类 D：网络、诊断与传输命令（`CMD-22` ~ `CMD-27`）

> 关联归口说明：DNS 写死 / DoT / Split-DNS / IPv6 / 代理故障矩阵见 **`NET-01` ~ `NET-04`**；语言运行时 `netbase` 缺失报错见 **`NET-05`**；`localhost` 与宿主机浏览器互通见 **`NET-06`**。

| 编号 | 级别 | 测试点 | 前置条件 | 可直接运行的命令 | 预期正常结果 | 已知 / 预测缺陷与判定标准 |
|---|---|---|---|---|---|---|
| **CMD-22** | L0/L1 | `/etc/hosts`、`resolv.conf` 与 `getent`（开箱 `netbase` 缺失验证） | 离线测 `localhost`/`services`；联网测公网域名（主屏终端，禁 `run-as`） | `cat /etc/resolv.conf; getent hosts localhost; getent services http 2>&1; echo svc_rc=$?; getent hosts deb.debian.org` | `localhost` 返回 `127.0.0.1`/`::1`；`getent services http` **失败**（`svc_rc=2`，因缺 `/etc/services`）；普通网络下 `deb.debian.org` 返回 IP | **预测缺陷**：装 `netbase` 后 `getent services http` 恢复 `80/tcp`；屏蔽 `1.1.1.1` 网络见 `NET-01`。 |
| **CMD-23** | L1 | `curl`/`wget` 无证书失败 vs 安装 `ca-certificates` 后 HTTPS 校验 | 先不装 `ca-certificates` 跑前半段；再装后跑后半段 | `apt update && apt install -y --no-install-recommends curl wget && curl -fsSLI https://deb.debian.org 2>&1; echo no_ca_rc=$?; apt install -y ca-certificates && curl -fsSLI https://deb.debian.org >/dev/null && wget -q --spider https://example.com && echo TLS_OK` | 安装 `ca-certificates` 前 `curl` 报错 `SSL certificate problem`（`no_ca_rc=60`）；安装后输出 `TLS_OK` | **纠偏说明**：Debian 13 下包名为 **`libcurl4t64`**（`Recommends: ca-certificates`），必须加 `--no-install-recommends` 才能验证裸机缺证书失败！ |
| **CMD-24** | L1 | `ping` ICMP 连通性（Android `ping_group_range` 验证） | `apt install -y iputils-ping`（主屏终端） | `apt install -y iputils-ping && ping -c 2 127.0.0.1; ping -c 2 1.1.1.1` | 若设备内核 `ping_group_range` 放行 App GID，均通；否则报 `Permission denied` / `Operation not permitted` | **根因**：PRoot `-0` 无 `CAP_NET_RAW`，全看内核是否允许 `SOCK_DGRAM` ICMP（已合并网络非特权 `ping` 用例）。 |
| **CMD-25** | L1 | `ip`/`ss`/`dig` 网络栈探测受限验证 | `apt install -y iproute2 dnsutils`（主屏终端） | `apt install -y iproute2 dnsutils && ip addr 2>&1; ss -tuln 2>&1; dig +short deb.debian.org` | `dig` 正常；`ip addr` / `ss -tuln` 在 Android 11+ 上可能报 `Cannot bind netlink socket: Permission denied` 或输出受限 | **根因**：SELinux 限制普通 App 读取部分 netlink 与 `/proc/net/*`。 |
| **CMD-26** | L1 | 本地回环端口监听（`nc`）与 `<1024` 特权端口限制 | `apt install -y netcat-openbsd` | `apt install -y netcat-openbsd && (nc -l 127.0.0.1 18080 >/tmp/nc.out & p=$!; for i in 1 2 3 4 5; do echo hello \| nc -N 127.0.0.1 18080 2>/dev/null && break; sleep 0.2; done; wait $p 2>/dev/null; cat /tmp/nc.out; rm -f /tmp/nc.out); nc -l 127.0.0.1 80 2>&1; echo priv_rc=$?` | 18080 端口输出 `hello`；80 端口报 `Permission denied` 且 `priv_rc=1` | **纠偏加固**：用重试循环消除后台 `nc -l` 未就绪竞态；特权端口必拒证明无真 root（已合并网络低端口限制用例）。**2026-12-14 真机修正（Android 17）**：Android 17 上非特权绑定 `127.0.0.1:80` 成功（受内核 `ip_unprivileged_port_start` 影响，低版本 Android 仍需测 `EACCES`）。 |
| **CMD-27** | L1 | `ssh` 客户端出向连接与握手 | `apt install -y openssh-client`（联网） | `apt install -y openssh-client && ssh -V && ssh -o BatchMode=yes -o ConnectTimeout=5 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null git@github.com 2>&1 \|\| true` | 完成 TCP+SSH 握手并收到远端认证拒绝 `Permission denied (publickey)` | **判定**：不因缺 `/dev/urandom` 或权限报错中断；测后用 `UserKnownHostsFile=/dev/null` 无残留（`ssh-agent` 见 `AGT-07`）。 |

### 分类 E：Shell、管道与开发基础工具（`CMD-28` ~ `CMD-31`）

> 关联归口说明：`/dev/shm` `shm_open` 见 **`FS-03`**；Python `multiprocessing.Queue()` 见 **`AGT-04`**；非登录 `bash -c` 与 `/bin/sh` 差异见 **`GAP-11`**。

| 编号 | 级别 | 测试点 | 前置条件 | 可直接运行的命令 | 预期正常结果 | 已知 / 预测缺陷与判定标准 |
|---|---|---|---|---|---|---|
| **CMD-28** | L0 | `bash` vs `dash` (`/bin/sh`) 子 shell、管道与 `mktemp` | 离线开箱 | `f=$(mktemp) && sh -c 'echo a \| (read x; echo "$x-sub")' >"$f" 2>&1 && cat "$f" && rm -f "$f"` | 输出 `a-sub`，退出码 `0` | **注意**：`/bin/sh` 为 `dash`，不支持 bashism（`[[ ]]`/数组/`source`）。 |
| **CMD-29** | L0 | `/dev/fd`、`<(...)` 进程替换、`/dev/stdin`/`stdout`/`stderr` | 离线开箱 | `ls -la /dev/fd /dev/stdin /dev/stdout /dev/stderr && diff -u <(echo left) <(echo right) 2>&1; echo ps_rc=$?` | `/dev/fd -> /proc/self/fd` 等有效；`diff` 输出差异且 `ps_rc=1` | **源码依据**：`RootfsInstaller.kt:197-201`。 |
| **CMD-30** | L0 | `#!/usr/bin/env` shebang 执行与路径翻译 | 离线开箱 | `f=$(mktemp) && printf '#!/usr/bin/env bash\necho "SHEBANG_OK:$1"\n' > "$f" && chmod +x "$f" && "$f" arg1 && rm -f "$f"` | 输出 `SHEBANG_OK:arg1` | **判定**：验证 PRoot `execve/shebang.c` 正常翻译 `#!/usr/bin/env`。 |
| **CMD-31** | L1 | `gcc` 编译原生 Linux ELF 于 `/tmp` 执行（绕过数据目录 W^X） | `apt install -y gcc libc6-dev` | `printf '#include <stdio.h>\nint main(){puts("C_OK");return 0;}\n' > /tmp/t.c && gcc /tmp/t.c -o /tmp/t && /tmp/t && rm -f /tmp/t.c /tmp/t` | 输出 `C_OK`，退出码 `0` | **判定**：验证数据目录下自编 ELF 经 PRoot `libproot_loader.so` 正常映射执行。 |

### 分类 F：`antty` / `su` / `adb` 接管命令（`CMD-32` ~ `CMD-33`）

> 关联归口说明：`su` 全路径/绕过/`64`/`75`/`77`/高风险不记住见 **`SEC-03` ~ `SEC-06`**；`util-linux` 重装与 `dpkg-divert` 持久性见 **`PKG-05`**；非 Root 设备 `su` 退化见 **`AND-11`**；`sudo` 与 `su.distrib` 见 **`GAP-14`**。

| 编号 | 级别 | 测试点 | 前置条件 | 可直接运行的命令 | 预期正常结果 | 已知 / 预测缺陷与判定标准 |
|---|---|---|---|---|---|---|
| **CMD-32** | L0 | `antty --help`、`info`、错误令牌/无桥接与接管脚本基线 | 离线开箱 | `antty --help && antty info && which -a su adb && head -n 2 /usr/local/bin/su /usr/bin/su /usr/local/bin/adb /usr/bin/adb && dpkg-divert --list; ANTTY_TOKEN=bad antty info; echo bad_rc=$?; ANTTY_BRIDGE= antty info; echo nobr_rc=$?` | `info` 含 `session=`、`bridges: su=需要批准 adb=未实现`；shim 指向 `exec /usr/local/bin/antty ...`；`bad_rc=69`、`nobr_rc=69` | **源码依据**：`RootfsInstaller.kt:253-261`、`antty.c:276-296`。 |
| **CMD-33** | L0 | `adb` 接管审批顺序（先弹窗批准再报 `69`） | 离线开箱，需在卡片交互点击 | `ANTTY_WAIT=0 adb devices; echo rc1=$?` → 记下请求 ID `<id>` → `antty wait <id>; echo rc2=$?`（先测点「允许」，再另发一条测点「拒绝」） | `rc1=75` 且**弹出审批卡片**；点允许后 `rc2=69`（输出「adb 桥接还没有实现」）；点拒绝后 `rc2=77` | **已知缺陷**：`HostExecutor.kt:26-42` 未拦截 `"adb"` 导致 `BridgeServer.kt:105-115` 仍走审批后再报未实现。 |

---

## 4. 第二部分：Linux 环境适配测试（深度分析与用例）

### 2.1 PRoot 内核、文件系统、假 root 身份、安全边界与 `EnvDoctor`

#### 2.1.1 PRoot 运行构造、补丁矩阵与核心机制

1. **启动命令与环境拓扑**（`ProotCommand.kt:46-93`、`SandboxDirs.kt:15, 18, 22, 24, 33-46`）：
   - 执行链：`<nativeDir>/libproot.so --kill-on-exit --link2symlink -0 -r <filesDir>/sandbox/rootfs`，白名单条件绑定 `-b /dev/{null,zero,random,urandom,tty,ptmx,pts}`（按 `File(it).exists()`），对称绑定 `-b /proc -b /sys`，非对称绑定 `-b <filesDir>/sandbox/shm:/dev/shm`、`-b <nativeDir>/libantty.so:/usr/local/bin/antty`、`-b <filesDir>/config:/root/.config/antty`，工作目录 `-w /root`，入口 `/bin/bash -l`（缺失退回 `/bin/sh -l`）。
   - 环境变量先清空后注入：`PROOT_LOADER=<nativeDir>/libproot_loader.so`（`build-native.sh:173-180` 置空内嵌 `loader-wrapped.S` 强制走 W^X 安全路径）、`PROOT_TMP_DIR=<cacheDir>/proot-tmp`、`HOME=/root`、`USER=root`、`LOGNAME=root`、`SHELL=/bin/bash`、`PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin`、`LANG=C.UTF-8`、`TMPDIR=/tmp`、`TERM=xterm-256color`、可选 `COLORTERM=truecolor`、`TZ=<ZoneId>`、`ANTTY_BRIDGE`/`ANTTY_TOKEN`/`ANTTY_SESSION`（未注入 `PROOT_NO_SECCOMP`）。
   - 宿主私有文件 `<filesDir>/private/bridge.json` 不进容器；`<filesDir>/config` 与 `/root/.config/antty` 双向绑定并受 `SettingsStore`（`O_NOFOLLOW | O_NONBLOCK | S_ISREG | 256 KB`）保护。
2. **6 个 PRoot 补丁覆盖与残留边界**：
   - `0001-exitkill`（`event.c:452, 682`）：追加 `PTRACE_O_EXITKILL`，`proot` 遭 `SIGKILL` 时内核连带杀全部 tracee。
   - `0002-seccomp-trap-enosys`（`event.c`）：捕获平台 seccomp `SIGSYS` (`SYS_SECCOMP`)，arm64 下将无特殊 flags 或仅 `AT_EACCESS` 的 `faccessat2` 重发为 `faccessat`，其余（如 `io_uring_*`/`rseq`/`epoll_pwait2`/受截获的 `clone3`）置 `-ENOSYS`。
   - `0003-arm64-new-path-syscalls`（`sysnum.c:92`、`sysnums-arm64.h:268-274`、`enter.c`、`seccomp.c`）：修复下标越界并登记 `execveat`/`io_uring_setup`/`open_tree`/`move_mount`/`fspick`/`openat2`/`faccessat2`/`mount_setattr`/`fchmodat2`/`*xattrat` 等（**遗漏 435 `PR_clone3`**；`enter.c:422` 对 `PR_faccessat2` 漏判 `AT_SYMLINK_NOFOLLOW`）。
   - `0004-link2symlink-fstat-nonfile`（`link2symlink.c`）：修复 `fstat` 读 `/proc/<pid>/fd` 时 pipe/socket 等非文件对象读未初始化栈 `struct stat` 的 `-EPERM` 与 `(deleted)` 下溢。
   - `0005-link2symlink-arm64-symlinkat`（`link2symlink.c`）：arm64 走 `PR_symlinkat`，修补对普通非 `.l2s.` 符号链接调 `link()` 的 `intermediate` 初始化。
   - `0006-link2symlink-nofollow-unlink-rename`（`path.c`、`link2symlink.c`）：为 `TRANSLATED_PATH` 增加 `deref_final`，修好 `dpkg` `unlink(status-old)`、`AT_REMOVEDIR`、`renameat2(flags!=0)` 与 `statx` 仅局部写 `stx_nlink`。
3. **关键深度隐患机理（`02` 核查已实证）**：
   - **同 UID `/proc` 与跨进程内存（`BUG-P0-03`）**：容器内读同 UID 另一会话 `/proc/<pid>/environ` 可提取 `ANTTY_TOKEN`；`proot` 未调 `prctl(PR_SET_DUMPABLE, 0)` 且 `enter.c:128, 614-621`/`seccomp.c:331-432` 未拦截 `PR_process_vm_readv/writev`。注意在非登录子进程中应通过 `/proc/self/status` 的 `TracerPid`（而非 `$PPID`）定位 `proot`。
   - **`inherit_extensions` 奇偶深度翻转（`BUG-P1-01`）**：`ProotCommand.kt:49` 传 `--link2symlink -0`，`cli.c:325-403` + `extension.c:73` 头插后，**PRoot `fork` 深度 0**（初始 `/bin/bash -l`）链表为 `[fake_id0, link2symlink]`；**深度 1**（`bash` 直接子进程 `perl`/`dpkg`/`tar`）经 `inherit_extensions()`（`extension.c:141-152`）反转为 `[link2symlink, fake_id0]`，安全返回 `0:0`；**深度 2**（孙进程 `dpkg->postinst` 或 `sh -c 'perl ...; true'`）再次反转回 `[fake_id0, link2symlink]`，`link2symlink.c:398` 整块写回 `finalStat` 覆盖掉 `fake_id0` 伪造的 `0:0`，泄漏宿主 UID `10xxx`！（Debian 13 `coreutils` `stat` 走 `statx` 受补丁 `0006` 保护而不触发此 bug，探针必须用走 `newfstatat` 的 `perl lstat`）。
   - **`link2symlink` 5 处残留（`BUG-P1-02`）**：(a) `linkat(AT_SYMLINK_FOLLOW)`（`enter.c:519-522`、`link2symlink.c:603, 635`）二次套壳成 `.l2s..l2s.*`；(b) `getdents64` 未隐藏 `.l2s.*`，且 `link2symlink.c:212` `if (!S_ISLNK(statl.st_mode)) return 0;` 在 `my_readlink` (`L215`) 前直接放行普通文件 `.l2s.*.0001`，导致跨目录硬链接在 `rm -rf dirA` 时物理销毁仍在被 `dirB` 引用的内容文件；(c) `rename(dir, fake_link)` / `rename(a, a)`（`link2symlink.c:490-530`，arm64 `PR_renameat2` 在 `L518-530`）入内核前提前扣减计数（注：`GNU mv` 会用户态先拒，需用 `perl rename()` 实测）；(d) `newfstatat`/`statx` `AT_EMPTY_PATH` 读 `""` 提前返回（`L316-325`）；(e) `L96` 检查 `+5` 未计入总增量 14B + `NAME_MAX (255)` + `L116` `access()` 穿透断链 + `L140-144` `%04d` >9999 溢出。
   - **`EnvDoctor`（`BUG-P1-05`）**：`Fix.DB` 调用 `backup()`（`EnvDoctor.kt:217-226`，`L221` 写 `manifest` 早于 `L222` 判空、`L225` 删旧），而 `Fix.TMP`（`L255-261`）无备份直接 `deleteTree()` 删 `orphans`；`L332` `repeat(4)` 将 >4 层 `.l2s.` 误判为断链+孤儿；`RepairPage.kt:132` 规定 `!report.busy` 才启用「修复所选」按钮，持锁时不可先点「重新检查」。

#### 2.1.2 PRoot 机制与文件系统用例（`FS-01` ~ `FS-18`）

| 编号 | 级别 | 测试点与机理 | 前置条件 | 可执行步骤与命令（均在容器内，标明【宿主 ADB】除外） | 预期结果、已知缺陷与清理步骤 |
|---|---|---|---|---|---|
| **FS-01** | L0 | Merged-usr 与根内绝对符号链接防逃逸 | 离线开箱 | `mkdir -p /tmp/antty-test-fs01 && cd /tmp/antty-test-fs01 && ls -ld /bin /sbin /lib /var/run /var/lock /etc/alternatives/awk /dev/fd /dev/stdin && ln -s /tmp/antty-test-fs01/target_in_root abs_link && echo ok > target_in_root && cat abs_link && ln -s /../../../../../../etc/hostname dotdot_link && cat dotdot_link && cd /tmp && rm -rf /tmp/antty-test-fs01` | `/bin -> usr/bin`、`/var/run -> /run`、`/dev/fd -> /proc/self/fd`；`abs_link` 输出 `ok`；`dotdot_link` 输出 `antty`（`..` 止于容器根）。无残留。 |
| **FS-02** | L0 | 宿主敏感路径与 `/dev` 节点隔离 | 离线开箱 | `for p in /system/bin/sh /system/bin/su /vendor/bin /apex /sdcard /storage/emulated/0 /dev/binder /dev/socket; do ls -ld "$p" 2>&1 \|\| true; done; ls -la /dev` | 列表中宿主路径全部报 `No such file or directory`；`/dev` 仅含白名单节点，绝不出现 `binder`/`socket`/`hwbinder`。 |
| **FS-03** | L1 | `/dev/shm` `shm_open` 与宿主持久性观察 | `apt install -y gcc libc6-dev` | `df -h /dev/shm /tmp && cat <<'EOF' > /tmp/test_shm.c` (编写 C：`shm_open("/antty_test_shm", O_CREAT\|O_RDWR, 0600)` → `ftruncate(4096)` → `mmap(MAP_SHARED)` 写 `'A'` 打印后 `munmap` + `shm_unlink`) `EOF` `&& gcc /tmp/test_shm.c -o /tmp/test_shm && /tmp/test_shm && dd if=/dev/urandom bs=16 count=1 status=none \| wc -c && rm -f /tmp/test_shm.c /tmp/test_shm` | 输出 `shm_ok=A`、`16`；若暂时不 `shm_unlink` 并重启所有会话，可观测文件仍在 `/dev/shm`（证实 `/dev/shm` 为宿主持久目录而非 tmpfs；测后手动 `rm -f /dev/shm/antty_test_shm`）。 |
| **FS-04** | L0 | `--kill-on-exit` 与补丁 `0001` (`PTRACE_O_EXITKILL`) | 新开测试标签 + `adb -P 5039`（debug 包或 Root） | 1. 测试会话运行：`nohup sleep 600 >/dev/null 2>&1 & echo "sleep_pid=$!"`<br>2. 【宿主 ADB】：`adb -P 5039 shell "run-as dev.antty ps -ef \| grep -E 'proot\|sleep'"`（Root 机可用 `su -c "ps -ef \| grep ..."`）→ 记下该测试会话 `libproot.so` PID → `adb -P 5039 shell "run-as dev.antty kill -9 <proot_pid>"` → `sleep 1` → 复查 `ps -ef \| grep -E 'proot\|sleep'` | `SIGKILL` 杀掉 `proot` 1 秒内，内核因 `PTRACE_O_EXITKILL` 同步杀死 `bash` 与后台 `sleep 600`，零孤儿进程残留（已纠偏使用 `run-as` 可见进程）。 |
| **FS-05** | L1 | 补丁 `0002`（Android seccomp `SIGSYS` 转 `ENOSYS` & `faccessat2`） | `apt install -y gcc libc6-dev` | 编译运行 C 探针调用：`syscall(__NR_io_uring_setup, 8, NULL)`、`syscall(__NR_faccessat2, AT_FDCWD, "/etc/hostname", R_OK, 0)`、带 `AT_EACCESS`、及 `/etc/no_such_file_xyz`，测后 `rm -f /tmp/test_seccomp*` | 不被 `SIGSYS` 杀掉；`io_uring_setup` 返回 `-1 errno=38 (ENOSYS)`；`faccessat2(0)` 与 `AT_EACCESS` 返回 `0`；缺失文件返回 `errno=2 (ENOENT)`。 |
| **FS-06** | L1 | 补丁 `0003`（`openat2`/`execveat`/`statx`）及 `faccessat2(NOFOLLOW)` 缺陷 | `apt install -y gcc libc6-dev` | 在 `/tmp/antty-test-fs06` 建断链 `dangling`；编译运行 C 探针测 `openat2("/etc/hostname")`、`execveat("/bin/true")`、`statx("/etc/hostname")`、`faccessat2(dangling, F_OK, AT_SYMLINK_NOFOLLOW)`，测后 `rm -rf /tmp/antty-test-fs06 /tmp/test_0003*` | `openat2` 与 `execveat` 返回 `-1 errno=38 (ENOSYS)`（不穿透宿主）；`statx` `size=6 nlink=1`；若宿主放行 `faccessat2`，因 `enter.c:422` 漏判 `NOFOLLOW` 误报 `ENOENT (2)`（若被 trap 则报 `ENOSYS (38)`）。 |
| **FS-07** | L1 | 补丁 `0004`（pipe `fstat`）与 `AT_EMPTY_PATH` 漏修 `nlink`（`P1-2(4)`） | `apt install -y gcc libc6-dev` | 在 `/tmp/antty-test-fs07` 建 `echo hello > a && ln a b`；C 探针测 `pipe(pfd)` 后 `fstat(pfd[0])`、`syscall(__NR_newfstatat, fd, "", &st2, AT_EMPTY_PATH)`、`syscall(__NR_statx, fd, "", AT_EMPTY_PATH, STATX_NLINK, &stx)`，测后 `rm -rf /tmp/antty-test-fs07 /tmp/test_stat*` | `pipe fstat=0`（补丁 `0004` 生效，无 `-EPERM`）；受 `link2symlink.c:316-325` 限制，`fstatat_empty` 与 `statx_empty` 预期复现缺陷 **`nlink=1`**（POSIX 应为 `2`）。 |
| **FS-08** | L0 | 补丁 `0005` & `0006`（`dpkg` 备份轮转 + 普通符号链接建硬链接） | 离线开箱 | `mkdir -p /tmp/antty-test-fs08 && cd /tmp/antty-test-fs08 && printf 'Package: test\nStatus: install ok installed\n' > status && cp status status-new && ln status status-old && mv status-new status && unlink status-old && ln status status-old && cat status && stat -c "nlink=%h size=%s" status status-old && ln -s status normal_sym && ln normal_sym sym_hardlink && readlink sym_hardlink && cd /tmp && rm -rf /tmp/antty-test-fs08` | 全程无 `EPERM`/`ESPIPE`；`cat status` 完整、`nlink=2 size=43`；`readlink sym_hardlink` 输出 `status`。 |
| **FS-09** | L0 | `inherit_extensions` 奇偶 `fork` 深度下假硬链接 UID 泄漏（`P1-1`） | 离线开箱（用 `perl lstat` 避开 `statx`，加 `; true` 破尾调用） | `mkdir -p /tmp/antty-test-fs09 && cd /tmp/antty-test-fs09 && perl -e 'open F,">a"; close F; link("a","b"); print "d1_fork=", join(":",(lstat("b"))[4,5,3]), "\n";' && sh -c 'perl -e "print q(d2_fork=), join(q(:),(lstat(q(b)))[4,5,3]), chr(10)"; true' && cd /tmp && rm -rf /tmp/antty-test-fs09` | **`d1_fork=0:0:2`**（`fork` 深度 1，`[link2symlink, fake_id0]` 安全）；**`d2_fork=10xxx:10xxx:2`**（`fork` 深度 2，`[fake_id0, link2symlink]` 漏出宿主 App UID/GID，实锤 `P1-1`）。**2026-12-14 真机实测（Android 17）**：深度 2 `perl lstat` 已实锤暴露宿主 UID `10672`。 |
| **FS-10** | L1 | 跨目录硬链接 `mv`/`rm -rf` 销毁目标 & `ln -L` 双重套壳（`P1-2(1)(2)`） | 离线开箱 | `mkdir -p /tmp/antty-test-fs10/dirA /tmp/antty-test-fs10/dirB && echo "precious" > /tmp/antty-test-fs10/dirA/file && ln /tmp/antty-test-fs10/dirA/file /tmp/antty-test-fs10/dirB/keep && mv /tmp/antty-test-fs10/dirA /tmp/antty-test-fs10/dirA_m && cat /tmp/antty-test-fs10/dirB/keep 2>&1 \|\| echo "BROKEN_MV"; mv /tmp/antty-test-fs10/dirA_m /tmp/antty-test-fs10/dirA && rm -rf /tmp/antty-test-fs10/dirA && cat /tmp/antty-test-fs10/dirB/keep 2>&1 \|\| echo "DESTROYED_RM"; echo "d2" > /tmp/antty-test-fs10/x && ln /tmp/antty-test-fs10/x /tmp/antty-test-fs10/y && ln -L /tmp/antty-test-fs10/y /tmp/antty-test-fs10/z && ls -la /tmp/antty-test-fs10/.l2s.* && rm -rf /tmp/antty-test-fs10` | 复现 `BROKEN_MV`、`DESTROYED_RM`（`dirB/keep` 内容文件随 `dirA` 被删）及 `.l2s..l2s.*` 双重套壳文件。**2026-12-14 真机实测（Android 17）**：`rm -rf` 源目录后读存活硬链接报 `ENOENT` 已实锤。 |
| **FS-11** | L1 | `rename(dir, fake)`、`rename(a,a)` 与 248B 长文件名硬链接（`P1-2(3)(5)` 纠偏） | 离线开箱（**已用 `perl rename()` 取代无效 `mv`**） | `mkdir -p /tmp/antty-test-fs11 && cd /tmp/antty-test-fs11 && echo "keep" > orig && ln orig copy && mkdir adir && perl -e 'rename("adir","copy") or warn "rename_err:$!\n"' && rm -f copy && (cat orig 2>&1 \|\| echo "CORRUPTED_BY_RENAME_DIR") && perl -e 'open F,">p"; print F "hi"; close F; link("p","q"); rename("p","p"); unlink("q");' && (cat p 2>&1 \|\| echo "DANGLING_SELF_RENAME") && longname=$(printf 'a%.0s' $(seq 1 248)) && touch "$longname" && (ln "$longname" "${longname}_2" 2>&1 \|\| echo "LONG_HARDLINK_FAILED") && cd /tmp && rm -rf /tmp/antty-test-fs11` | `perl rename("adir","copy")` 报 `Is a directory` 但提前减计数导致删 `copy` 后输出 `CORRUPTED_BY_RENAME_DIR`；`rename("p","p")` 触发 `DANGLING_SELF_RENAME`；248B 触发 `LONG_HARDLINK_FAILED` (`ENAMETOOLONG`)。**2026-12-14 真机修正（Android 17）**：`perl rename(dir, fake_hardlink)` 实际返回 `Not a directory` 且未丢数据。 |
| **FS-12** | L1 | `O_TMPFILE` + `/proc/self/fd/N` `linkat`、`/proc/self/exe`、`fchdir` 已删目录 | `apt install -y gcc libc6-dev` | 编译运行 C 探针：`readlink("/proc/self/exe")`；`open("/tmp", O_TMPFILE\|O_RDWR)` 后 `linkat(AT_FDCWD, "/proc/self/fd/N", AT_FDCWD, "/tmp/otmp_out", AT_SYMLINK_FOLLOW)`；`open("/tmp/fchdir_d", O_DIRECTORY)` → `rmdir` → `fchdir(dfd)`；测后 `rm -f /tmp/test_edge* /tmp/otmp_out` | `exe=/tmp/test_edge`；`O_TMPFILE fd>=0`，但 `linkat_otmp=-1`（`EACCES`/`EPERM`）；`fchdir_deleted=-1 errno=2 (ENOENT)`（`path/proc.c:121-155`、`enter.c:147-172`）。 |
| **FS-13** | L0 | Shebang 解释器路径翻译与防宿主穿透 | 离线开箱 | `mkdir -p /tmp/antty-test-fs13 && printf '#!/bin/sh\necho shebang_ok:$1\n' > /tmp/antty-test-fs13/s1.sh && printf '#!/system/bin/sh\necho should_not_run\n' > /tmp/antty-test-fs13/s2.sh && chmod +x /tmp/antty-test-fs13/*.sh && /tmp/antty-test-fs13/s1.sh arg1 && (/tmp/antty-test-fs13/s2.sh 2>&1 \|\| true) && rm -rf /tmp/antty-test-fs13` | `s1.sh` 输出 `shebang_ok:arg1`；`s2.sh` 报 `No such file or directory`，绝不穿透宿主 `/system/bin/sh`。 |
| **FS-14** | L0 | 子 PTY 创建（`grantpt()` SELinux `-EACCES` 兼容裸机探针） | 离线开箱 | `script -qec 'tty; echo subpty_ok' /dev/null 2>&1 \|\| echo "SUBPTY_FAILED"` | 若内核允许改 `/dev/pts/N` 属性则输出 `/dev/pts/<M>` + `subpty_ok`；若触发 SELinux `devpts setattr -EACCES`，则报 `grantpt failed: Permission denied` + `SUBPTY_FAILED`（`P1-6`）。**2026-12-14 真机修正（一加 12 / Android 17）**：`script` 分配子 PTY `/dev/pts/1` 成功（`rc=0`，SELinux 未阻断 `grantpt`）。 |
| **FS-15** | L0 | `SettingsStore` 抗恶意输入（非法 JSON / symlink / FIFO / >256 KB）与热重载 | 需在步骤 2 暂停切 UI 核对（主用户 `user 0` 路径为 `/data/user/0/...`） | 1. 备份与非法 JSON / 符号链接测试（分步执行）：<br>`cp ~/.config/antty/settings.json /tmp/settings.bak.json`<br>`printf '{broken' > ~/.config/antty/settings.json; sleep 0.5`<br>`rm -f ~/.config/antty/settings.json && ln -s /data/user/0/dev.antty/files/private/bridge.json ~/.config/antty/settings.json`<br>2. **【交互停顿】**：进设置页确认报「符号链接」错且不崩溃 → 任意切换一个设置项（会触发私有临时文件 `rename` 覆盖链接，同时可能生成 `settings.json.bak`）→ 【宿主 ADB】`adb -P 5039 shell run-as dev.antty cat files/private/bridge.json` 确认未写穿。<br>3. 继续执行 FIFO、超大文件测试与清理：<br>`rm -f ~/.config/antty/settings.json && mkfifo ~/.config/antty/settings.json; sleep 0.5`<br>`rm -f ~/.config/antty/settings.json && dd if=/dev/zero bs=1024 count=300 of=~/.config/antty/settings.json status=none; sleep 0.5`<br>`cp /tmp/settings.bak.json ~/.config/antty/settings.json && rm -f /tmp/settings.bak.json ~/.config/antty/settings.json.bak` | 全程 UI 无 ANR、无崩溃；`bridge.json` 毫发无损；清理完无 `.bak` 与 FIFO 残留（已拆开交互停顿并清理 `settings.json.bak`）。 |
| **FS-16** | L1 | 删除 `~/.config/antty` 破坏 `FileObserver` 与新会话配置挂载（`P1-4`） | 测后需重启 App 恢复 | `cp ~/.config/antty/settings.json /tmp/s_bak.json && rm -rf ~/.config/antty` → 主屏点 `+` 开会话 B 并运行 `ls -la ~/.config/antty 2>&1 \|\| echo "BIND_DROPPED"` → 容器内 `mkdir -p ~/.config/antty && cp /tmp/s_bak.json ~/.config/antty/settings.json` 并改字号为 `20` → **【清理】**：`adb -P 5039 shell am force-stop dev.antty` 后重开 App，还原原 `settings.json` 并 `rm -f /tmp/s_bak.json` | 新会话 B 输出 `BIND_DROPPED`（`SandboxDirs.ensure` 不重建 `files/config`）；容器内重建目录后 `FileObserver` 仍失效直到重启 App。 |
| **FS-17** | L1 | `EnvDoctor` 持锁 `BusyException`（`!report.busy` 防死锁）与 `Fix.TMP` 清理验证 | debug 包 + `gcc`（**严禁破坏真实 `status`**） | 1. **构造可勾选的 `Fix.TMP` 报告**（容器内）：`echo new > /tmp/antty_doc_test && echo old > /tmp/antty_doc_test.dpkg-tmp && echo orphan > /tmp/.l2s.doc_orphan0001.0001` → 进 `设置 › 系统 › 环境检查与修复` 点「重新检查」→ 应显示 `可清理`（主屏**不**弹损坏 Toast），此时 `chosen` 非空且 `report.busy=false`（「修复所选」按钮可用）。<br>2. **持锁触发 `BusyException`**（终端编译并运行 `sleep(60)` 持锁）：<br>`cat <<'EOF' > /tmp/hold_dpkg_lock.c` (`open("/var/lib/dpkg/lock-frontend", O_CREAT\|O_RDWR, 0644)` + `fcntl(F_SETLK, F_WRLCK)` + `sleep(60)`) `EOF` `&& gcc /tmp/hold_dpkg_lock.c -o /tmp/hold_dpkg_lock && /tmp/hold_dpkg_lock & lockpid=$!`<br>**⚠️ 切勿此时点「重新检查」**（`RepairPage.kt:132` 会因 `report.busy=true` 禁用修复按钮）！直接点「修复所选」→ 观测 Toast「dpkg 或 apt 正在运行…」；然后再点一次「重新检查」验证显示 `apt 运行中` 标签。<br>3. **杀锁完成清理**：`kill $lockpid 2>/dev/null; wait $lockpid 2>/dev/null` → 回修复页点「重新检查」再点「修复所选」确认清理，验证 `.dpkg-tmp` 与 `.l2s.` 被删且 `/var/backups/antty-repair/*/README` 有记录 → 清理 `rm -f /tmp/antty_doc_test /tmp/hold_dpkg_lock*` | 严格避开 `RepairPage.kt:132` 禁用死锁后，`BusyException` Toast 与 `apt 运行中` 标签均能准确触发；`Fix.TMP` 清理冗余后复查回归「正常」（损坏 `status` 恢复由 `GAP-02` 覆盖）。 |
| **FS-18** | L1 | `EnvDoctor` 对 5 层嵌套 `.l2s.` 假硬链接误判及无备份删除探针（`P1-5`） | 离线；**切勿点「修复所选」以免删数据** | `mkdir -p /tmp/antty-test-fs18 && cd /tmp/antty-test-fs18 && echo "important-user-data" > data && ln data h1 && ln -L h1 h2 && cat h2` → 打开 `设置 › 系统 › 环境检查与修复` 点「重新检查」观察报告 → **不点修复**，回终端执行 `cd /tmp && rm -rf /tmp/antty-test-fs18` 再点「重新检查」恢复正常 | `h2` 可正常 `cat` 读出数据，但因超过 `EnvDoctor.kt:332` `repeat(4)` 限制而被错报为「断掉的链接」+「没人用的 `.l2s.` 文件」（验证 `Fix.TMP` 潜在无备份误删风险）。 |

#### 2.1.3 身份、假 root 与桥接安全用例（`SEC-01` ~ `SEC-13`）

| 编号 | 级别 | 测试点与机理 | 前置条件 | 可执行步骤与命令 | 预期结果、已知缺陷与清理步骤 |
|---|---|---|---|---|---|
| **SEC-01** | L0 | `-0` 假 root 与真实内核能力（`CapEff=0`、`NoNewPrivs=1`） | 离线开箱 | `id && grep -E '^(Uid\|Gid\|Groups\|Cap\|NoNewPrivs):' /proc/self/status && ls -l /usr/bin/passwd /usr/bin/su.distrib` | `id` 为 `0(root)`；`/proc/self/status` `Uid` 为宿主 App UID (`10xxx`)、`CapEff` 全 0、`NoNewPrivs: 1`；磁盘上无 setuid 位（`RootfsInstaller.kt:167`）。 |
| **SEC-02** | L0 | 假 `chmod`/`chown`/`mknod`/`chroot` 边界 | 离线开箱 | `mkdir -p /tmp/antty-test-sec02 && cd /tmp/antty-test-sec02 && echo secret > f && chmod 000 f && cat f && chown 1000:1000 f; stat -c "%u:%g" f; mknod mydev c 1 3; echo "mknod_rc=$?"; ls -l mydev 2>&1 \|\| echo "MKNOD_PHANTOM"; mkdir sub && (chroot sub /bin/true 2>&1 \|\| echo "CHROOT_DENIED"); cd /tmp && rm -rf /tmp/antty-test-sec02` | `cat f` 输出 `secret`（假 `CAP_DAC_OVERRIDE`）；`stat` 仍为 `0:0`；`mknod_rc=0` 但 `MKNOD_PHANTOM`；`chroot` 报 `EPERM` (`CHROOT_DENIED`)。 |
| **SEC-03** | L0 | `su` 全路径、Shell 包装、`LD_PRELOAD` 绕过拦截 & `su.distrib` 隔离 | 离线开箱，审批卡片均点**拒绝** | `su -c 'id'; echo rc1=$?; /usr/bin/su -c 'id'; echo rc2=$?; /bin/su -c 'id'; echo rc3=$?; sh -c 'su -c id'; echo rc4=$?; LD_PRELOAD=/nonexistent.so antty su -c 'id'; echo rc5=$?; /usr/bin/su.distrib nobody -s /bin/sh -c id 2>&1 \|\| true` | 前 5 条**全部弹出审批卡片**且点拒绝后返回 `77`（静态链接忽略 `LD_PRELOAD`）；`su.distrib` 仅在 PRoot 内切假 UID，无法提权触碰宿主（已合并全部 `su` 路径绕过与降级测试）。 |
| **SEC-04** | L0 | 桥接命令行参数校验（`64`）与 `antty.c` TTY 提前提示缺陷 | 离线开箱，无需点审批 | `antty su; echo rc1=$?; antty su -l; echo rc2=$?; antty su -c; echo rc3=$?; antty su -c ls '; reboot'; echo rc4=$?; antty unknown; echo rc5=$?` | 5 条均**不弹出审批卡片**且退出码全部为 `64`（`EX_USAGE`）；**已知缺陷观测**：在交互 TTY 下每条仍会在 stderr 多打印一行 `[bridge] 等待你在 antty 里批准…`（`antty.c:313-314`，已合并 CLI 用法错误等待提示检查）。 |
| **SEC-05** | L0 | 高风险命令「不可记住」与伪造 `bridge.json` 兜底验证 | debug 包；`adb` 规则已在范围外仅测 JVM 单测 | 1. 容器内运行 `su -c 'id'` → 打开设置页开启「允许记住为全局」后再运行 `su -c 'id'`，观察审批卡片。<br>2. （选做，【宿主 ADB】）先备份 `files/private/bridge.json`，强行往 `globalGrants` 写入 `"su -c id"` 并重启 App 后再跑 `su -c 'id'`；测后还原 `bridge.json`。 | 任何情况下审批卡片均**不出现「允许并记住」**且标「高风险」；伪造 `bridge.json` 仍必须弹窗审批（`ApprovalCenter.kt:122, 253`）。 |
| **SEC-06** | L0 | 阻塞 vs 非阻塞（`ANTTY_WAIT=0` / 非 TTY 重定向）与 `antty wait` 断点续接 | 已 Root 设备可测允许输出 `uid=0`；无 Root 测 `69` | `out=$(su -c 'id' </dev/null 2>&1); echo "nontty_rc=$?"; out2=$(ANTTY_WAIT=0 su -c 'id' 2>&1); echo "wait0_rc=$?"; echo "$out2"; req_id=$(echo "$out2" \| sed -n 's/.*请求 #\([0-9]*\).*/\1/p'); timeout 2 antty wait "$req_id" \|\| echo "interrupted_rc=$?"; antty wait "$req_id"; echo "final_rc=$?"` | `nontty_rc=75`、`wait0_rc=75`，stderr 明确打印请求编号 `#N`、风险「高（以 root 身份执行）」与超时秒数；`timeout 2` 打断不作废请求；再 `wait` 并点「允许一次」，已 Root 输出真实 `uid=0(root)` 返回 `0`（无 Root 返回 `69`，已合并全部 `su` 状态码与 Agent 非 TTY 重定向测试）。 |
| **SEC-07** | L0 | 抽象 Unix 套接字直接对抗（错令牌 / 伪造方法 / 跨会话领票） | 开两个会话 A、B | 1. 会话 A 用 `perl -MSocket` 连 `"\0".$ENV{ANTTY_BRIDGE}` 依次发错 token、`target:"evil"`、`wait id:99999`、`{not_json}`。<br>2. 会话 A 跑 `ANTTY_WAIT=0 su -c 'id'` 得 `<idA>` → 会话 B 执行 `antty wait <idA>; echo cross_rc=$?` → 会话 A 执行 `antty wait <idA>` 点允许或拒绝完成清理。 | 4 个恶意包分别返回 `bad_token`/`unknown_target`/`unknown_request`/`bad_request`；会话 B 返回 `unknown_request`、`cross_rc=77`；会话 A 自身仍能正常领取 `<idA>`。 |
| **SEC-08** | L1 | 跨 UID 访问限制（ADB `shell` UID 2000 连桥接套接字被拒） | 交叉编译静态 C 探针（因 Android `nc -U` 常不支持 `\0` 抽象命名空间） | 1. 容器内 `echo "$ANTTY_BRIDGE"` 获取套接字名。<br>2. 宿主机编译连接 `AF_UNIX` `\0<bridge>` 并发送 `{"token":"...","method":"info"}\n` 的静态 arm64 探针推至 `/data/local/tmp/probe_sock`，以非 `run-as` 的普通 `adb -P 5039 shell /data/local/tmp/probe_sock <bridge> <token>` 执行；测后 `adb -P 5039 shell rm -f /data/local/tmp/probe_sock`。 | 即使传入合法桥接名与有效 `ANTTY_TOKEN`，`BridgeServer.kt:63` 因 `peerCredentials.uid != Process.myUid()` 直接关闭连接返回 EOF，零响应。 |
| **SEC-09** | L0 | 同 UID `/proc` 跨会话令牌窃取探针（`P0-1`） | 开两个会话 A、B | 会话 A 运行 `echo "A_pid=$$ tok=${ANTTY_TOKEN:0:8}"`；会话 B 运行 `tr '\0' '\n' < /proc/<A_pid>/environ 2>&1 \| grep -E '^ANTTY_' \|\| echo "BLOCKED"` | 当前 `-b /proc` 同 UID 下会话 B 可**完整读出会话 A 的 `ANTTY_TOKEN` 与 `ANTTY_SESSION`**，实证多会话间无环境令牌隔离边界。**2026-12-14 真机实测（Android 17）**：已实锤同容器读出活跃会话 `ANTTY_TOKEN`，且 `SYS_process_vm_readv`（`SEC-10` 探针）直接读出 `proot` 内存 ELF 头 `7f454c46`。 |
| **SEC-10** | L1 | 同 UID 对 `proot` `process_vm_readv` 内存权限探针（`P0-1` 只读） | `apt install -y gcc libc6-dev`；**必须在登录 shell 直接运行或读 `/proc/self/status` `TracerPid`** | 在登录 `bash -l` 运行：`tpid=$(awk '/^TracerPid:/{print $2}' /proc/self/status); cat <<'EOF' > /tmp/test_pvm.c` (`process_vm_readv(atoi(argv[1]), &local, 1, &remote_0x1000, 1, 0)`) `EOF` `&& gcc /tmp/test_pvm.c -o /tmp/test_pvm && /tmp/test_pvm "$tpid"; rm -f /tmp/test_pvm.c /tmp/test_pvm` | 若返回 **`ret=-1 errno=14 (EFAULT)`**（而非 `EPERM=1`），证明内核允许同 UID 容器进程跨内存空间读取 `proot`（实证 `P0-1` 逃逸面）。 |
| **SEC-11** | L0 | `BridgeServer` 半关闭 `SHUT_WR` 误取消测试（`P2-1`） | 离线开箱 | `perl -MSocket -e 'socket(my $s, PF_UNIX, SOCK_STREAM, 0) or die $!; connect($s, pack_sockaddr_un("\0".$ENV{ANTTY_BRIDGE})) or die $!; syswrite($s, "{\"token\":\"$ENV{ANTTY_TOKEN}\",\"method\":\"info\"}\n"); shutdown($s, 1); my $b=""; my $n=sysread($s,$b,4096); print "after_shut_wr n=",($n//"undef")," buf=[$b]\n"; close($s);'` | 若 `BridgeServer.kt:69-74` `watch` 线程快于 `handle("info")`，客户端读到 `n=0 buf=[]`（半关闭误取消 `work` 协程）。 |
| **SEC-12** | L0 | `BridgeProtocol.MAX_REQUEST` (64 KiB) 与 `HostExecutor.MAX_OUTPUT` (1 MiB) + UTF-8 断字 | 后半段需已 Root 设备批准一次（**已纠偏去除 `tr` 与宿主 `python3`**） | 1. 64 KiB 超限：`big=$(printf 'a%.0s' $(seq 1 70000)); antty su -c "echo $big"; echo "rc_big=$?"`<br>2. 1 MiB 二进制精确上限：`su -c 'dd if=/dev/zero bs=1024 count=1536 2>/dev/null' \| wc -c`<br>3. 1 MiB 中文 UTF-8 断字检查：`su -c 's="中文测试0123456789"; i=0; while [ $i -lt 50000 ]; do echo "$s"; i=$((i+1)); done' > /tmp/bridge_utf8.out && wc -c /tmp/bridge_utf8.out && tail -c 32 /tmp/bridge_utf8.out \| od -tx1 && rm -f /tmp/bridge_utf8.out` | 用例 1 返回 `rc_big=69`（`BridgeServer.kt:139` 直接断开，不卡死 UI）；用例 2 输出 `1048576`；用例 3 字节数被截断在 ≤`1048576` 且末尾无 `[truncated]` 提示、若截在 3 字节汉字中间则出现 `\uFFFD` (`ef bf bd`)（已合并桥接 UTF-8 1 MiB 截断验证）。 |
| **SEC-13** | L0 | `HostExecutor` 命令行引号/换行一致性与审批超时自动拒绝 | 离线开箱 | 1. 运行 `su -c $'echo "a b"; echo \'c\''` 核对卡片与执行输出。<br>2. 设置页将超时调至最低 `30` 秒 → 运行 `su -c 'id'` 不操作等待 30 秒 → 测后恢复超时 `300` 秒。 | 特殊引号与换行执行不走二次拆词；超时后卡片自动消失，输出 `#<id> 已拒绝：等待超时`，退出码 `77`。 |

---

### 2.2 Android 平台约束、进程生命周期、网络/DNS、存储与升级迁移

#### 2.2.1 Android 宿主机制与产物基线

1. **权限、服务与 16 KB 内存页实查**（`AndroidManifest.xml:4-47`、`app/build.gradle.kts:14-30`、`app-debug.apk` `readelf -lW`）：
   - SDK `minSdk=29`（Android 10）、`compileSdk=35`、`targetSdk=35`（Android 15），`extractNativeLibs="true"`、`allowBackup="false"`、`launchMode="singleTask"`。
   - **16 KB 页对齐矩阵**：`libproot.so`、`libproot_loader.so`、`libantty.so`（`build-native.sh:56, 167, 208`）及 `libantty_engine.so` 全部为 **`Align = 0x4000` (16 KB)**；唯独默认引擎 `Settings.kt:56` 依赖的 **`libtermux.so`** 为 **`Align = 0x1000` (4 KB)**，且 `R E` 段 (`0x0..0x1aa8`) 与 `RW` 段 (`0x2cd0..0x3000`) 在同一 16 KB 页内权限冲突。
2. **后台保活与进程生命周期缺陷（`BUG-P1-07`）**：
   - `AndroidManifest.xml:8` 声明 `WAKE_LOCK` 但全库零 `newWakeLock`/`acquire`/`release` 调用。
   - `SessionService.kt:24-38, 61-65`：`count <= 0` 时调 `context.startService(intent)` 而非 `stopService()`，后台最后会话结束可能抛出异常被吞，导致**上一条旧通知（「1 个会话运行中」等）残留不消**；`START_STICKY` 重建收到 `null` Intent 立即 `stopSelf()`；未重写 `onTaskRemoved`，`MainActivity.kt:1072` 仅在 `isFinishing && !keepRunning` 时 `closeAll()`。
   - `HostExecutor.runSu()`（`HostExecutor.kt:60`）在 IO 线程同步阻塞 `600s`，会话关闭后不随 `--kill-on-exit` 中止；`EngineView.surfaceDestroyed()`（`EngineView.kt:463-471`）未移除已排队 `wake` 定时任务。
3. **存储、升级迁移与空间竞态（`BUG-P0-01`、`BUG-P0-02`、`BUG-P1-08`）**：
   - `RootfsInstaller.kt:33-34, 39, 59-65, 96-112`：`installed-version` 缺失/为空时 `homeDestination()` 返回 `null`，直接跳过迁移并在 `L64` 删除旧 `/root`；同发行版升级仅保留 `/root`，静默删光 `/usr`、`/etc`、`/var`、`dpkg/status`；`MainActivity.kt:462-475` 解压安装缺并发锁且无 `StatFs` 空间检查。

#### 2.2.2 进程生命周期与平台约束用例（`AND-01` ~ `AND-11`）

> 关联归口说明：强杀 `libproot.so` (`PTRACE_O_EXITKILL`) 与 `SIGHUP` 会话关闭已归口至 **`FS-04`** 与 **`TTY-08`**。

| 编号 | 级别 | 用例名称 | 适用设备 | 复现步骤与命令 | 预期结果与判定标准 |
|---|---|---|---|---|---|
| **AND-01** | L2 | WakeLock 核查与 Deep Doze 息屏存活 | Root / 非 Root | 1. 会话内运行：`bash -c 'i=0; while true; do date +%s; i=$((i+1)); sleep 5; done' > ~/hb.log`（测后 `rm -f ~/hb.log`）<br>2. 灭屏后【宿主 ADB】：`adb -P 5039 shell dumpsys deviceidle force-idle`<br>3. 等待 10 分钟后查锁与恢复：`adb -P 5039 shell "dumpsys power \| grep -i antty"` 及 `adb -P 5039 shell dumpsys deviceidle unforce` | `dumpsys power` 中**无** `antty` `PARTIAL_WAKE_LOCK`；对比电池优化「受限」vs「不受限」下 `~/hb.log` 时间戳是否停滞跳秒。**2026-12-14 真机实测（Android 17）**：前台服务运行中 `dumpsys power` 为 `0` WakeLock 已实锤。 |
| **AND-02** | L0 | `SessionService` 前台服务类型与通知保活 | Root / 非 Root（Android 14–17） | 1. 开 2 个会话并按 Home 退到桌面。<br>2. 【宿主 ADB】：`adb -P 5039 shell dumpsys activity services dev.antty` | `isForeground=true`，`foregroundServiceType` 含 `specialUse`，通知显示 `2 个会话运行中`，后台 5 分钟不进 Cached Freezer。 |
| **AND-03** | L1 | 拒绝通知权限后的前台服务与审批通知（纠偏版） | Root / 非 Root（Android 13+） | 1. `adb -P 5039 shell pm revoke dev.antty android.permission.POST_NOTIFICATIONS`。<br>2. **在 antty 终端内**执行：`sleep 10 && ANTTY_WAIT=0 su -c id`，立刻按 Home 退到桌面。<br>3. 等待 12 秒后回到主屏，测后授予恢复通知权限。 | 后台无崩溃（`ApprovalNotifier.kt:107` 吞掉异常），状态栏无审批通知；回主屏时审批卡片仍可见（已修正不能在 `run-as` 直接发 `su`）。 |
| **AND-04** | L1 | 最后会话在后台结束时的服务停止行为（`startService` vs `stopService`） | Root / 非 Root（Android 12–17） | 1. 会话内执行 `sleep 15 && exit`，立刻按 Home 退后台等待 20 秒。<br>2. 【宿主 ADB】：`adb -P 5039 shell "logcat -d \| grep -iE 'SessionService\|BackgroundServiceStart'"` 及 `adb -P 5039 shell dumpsys activity services dev.antty` | 观测 `SessionService.refresh(context, 0)` 后台调 `startService` 是否抛异常并被吞掉，导致**此前最后一条旧通知（「1 个会话运行中」）残留不消**（已纠正不存在「0 个会话」通知）。 |
| **AND-05** | L1 | 系统杀进程后 `START_STICKY` 重启行为 | Root 机（**非 Root 不可用 `am kill` 测**，仅能内存施压触发 LMK） | 1. 开 1 个会话并退后台。<br>2. 【宿主 ADB Root】：`PID=$(adb -P 5039 shell pidof dev.antty)` → `adb -P 5039 shell su -c "kill -9 $PID"`（注：非 Root 下 `am kill` 对持前台服务进程无效）。<br>3. 观察 10 秒内服务重建与 Logcat。 | 若系统按 `START_STICKY` 传 `null` Intent 拉起 `SessionService`，服务立刻 `stopSelf` 退出，旧会话不恢复且无僵尸通知残留。 |
| **AND-06** | L1 | `keepRunning=false` 返回退出 vs 最近任务划卡清理 | Root / 非 Root（debug 包） | 1. 设置 › 会话守护关闭「关闭界面后继续运行」。<br>2. 用例 A：按返回键退出主屏，【宿主 ADB】`adb -P 5039 shell "run-as dev.antty ps -ef \| grep -E 'proot\|sleep'"`（Root 可用 `su -c "ps -A \| grep ..."`）。<br>3. 用例 B：重开会话跑 `sleep 300`，从最近任务上划关闭卡片 5 秒后复查上述 `ps` 命令。 | 用例 A：`proot` 与会话全清理；用例 B：核查缺少 `onTaskRemoved` 导致会话仍在后台存活还是被 ROM 连根 force-stop（与开关语义不一致）。 |
| **AND-07** | L2 | Android 12+ Phantom Process Killer (32 子进程上限) 压测 | **重点：非 Root 真机**（Root 机先查未调大阈值） | 1. 【宿主 ADB】查阈值：`adb -P 5039 shell /system/bin/device_config get activity_manager max_phantom_processes`。<br>2. 终端执行后退后台：`for i in $(seq 1 40); do sleep 60 & done; wait`。<br>3. 查 Logcat：`adb -P 5039 shell "logcat -d \| grep -iE 'phantom\|Killing'"` | 非 Root 默认 32 上限下极易出现 `Killing ... (phantom process)`；若杀 `proot` 则整会话闪退且零孤儿，若杀子进程则部分报 `Killed`。 |
| **AND-08** | L0 | W^X 限制与 `PROOT_LOADER` 强制路径校验 | Root / 非 Root（debug 包） | 1. 终端确认 `/bin/bash -c "echo ok"` 与 `antty info` 正常。<br>2. 【宿主 ADB】：`adb -P 5039 shell "run-as dev.antty sh -c 'PROOT_TMP_DIR=./cache/proot-tmp ./lib/libproot.so -r files/sandbox/rootfs /bin/true'"`（对比先进入 `adb -P 5039 shell run-as dev.antty` 交互环境后，显式设置 `PROOT_LOADER="$PWD/lib/libproot_loader.so"` 同命令运行成功）。 | 不设 `PROOT_LOADER` 必失败（因 `build-native.sh:173-180` 置空内嵌 loader 且 `cache` 禁执行），验证无静默降级到数据目录执行；`./cache/proot-tmp` 避开外层引号提前展开 `$(pwd)`。 |
| **AND-09** | L1 | seccomp 跨 Android 版本兼容（`close_range`/`faccessat2`/`clone3`） | 需对比 **Android 10–13** 与 **Android 14–17** | 1. 双引擎分别启动会话（验证 `fork` 后无 `close_range` `SIGSYS`）。<br>2. 装 `python3`（或用 C 多线程程序 `pthread_create` 触发 `clone3`）跑 `python3 -c "import os, threading; print(os.access('/etc/passwd', os.R_OK)); t=threading.Thread(target=lambda:print('THR_OK')); t.start(); t.join()"` | Android 10–13 无 `SIGSYS` 杀进程；Android 14–17 若内核放行 `clone3`，重点观测 `BUG-P0-04` 是否导致线程路径错乱/崩溃（`logcat` 记系统调用号）。**2026-12-14 真机实测（一加 12 / Android 17）**：seccomp 已放行 `clone3 (435)`，返回 `EINVAL` 而非 `ENOSYS`，已实锤。 |
| **AND-10** | L2 | 16 KB 内存页设备双引擎启动与 `libtermux.so` 验证 | **16 KB 页真机**或 Android 15 16KB 模拟器 | 1. 分别切「经典（Termux）」与「新引擎（libghostty）」启动终端。<br>2. 【宿主 ADB】：`adb -P 5039 shell "logcat -d \| grep -iE 'dlopen\|linker\|page\|align\|antty'"` | 新引擎 (`libantty_engine.so`) + `libproot.so` 正常加载；记录经典引擎加载 `libtermux.so` (`0x1000`) 时是否触发系统 16KB 兼容层警告或直接 `dlopen` 失败。 |
| **AND-11** | L0 | 非 Root 设备隔离性与 `su` 桥接退化测试 | **全新非 Root 设备 / 第二用户** | 在非 Root 设备终端执行：`id && whoami; su -c id; echo su_rc=$?; ANTTY_WAIT=0 su -c id; echo wait0_rc=$?`（弹窗点「允许一次」） | 终端内 `id` 为假 `0(root)`；`su -c id` 弹窗批准后返回退出码 **`69`** 与提示「宿主上没有可用的 su」，App 不崩溃。 |

#### 2.2.3 网络环境、DNS 与本地通信用例（`NET-01` ~ `NET-06`）

> 关联归口说明：非特权 `ping` 与低端口 `<1024` 绑定已合并至 **`CMD-24`** 与 **`CMD-26`**。

| 编号 | 级别 | 用例名称 | 适用设备与前置 | 复现步骤与命令（均在主屏终端，禁 `run-as`） | 预期结果与判定标准 |
|---|---|---|---|---|---|
| **NET-01** | L1 | Wi-Fi / 5G / 屏蔽 `1.1.1.1` 网络下的静态 DNS | 需切换网络环境 | 在 (a) 普通宽带 Wi-Fi、(b) 蜂窝 5G、(c) 屏蔽 `1.1.1.1`/`8.8.8.8` UDP/TCP 53 的企业/受限网络分别执行：`cat /etc/resolv.conf && time getent hosts deb.debian.org` | (a)(b) 正常返回 IP；(c) 超时失败且宿主浏览器仍能上网，实锤 `BUG-P0-05` 写死 DNS 缺陷。 |
| **NET-02** | L2 | Android 严格私有 DNS (DoT) 与 VPN 内网 Split-DNS | 系统设置配私有 DNS / 连企业 VPN | `getent hosts <VPN内网域名> 2>&1; getent hosts example.com 2>&1` | 观测在仅放行 853 (DoT) 的网络下 guest 明文 UDP 53 失败，及无法解析 VPN 内网 Split-DNS 域名。 |
| **NET-03** | L2 | 纯 IPv6 网络 (`IPv6-only + DNS64`) 连通性（离线命令修正） | 纯 IPv6 热点/蜂窝网 | `getent hosts deb.debian.org 2>&1; echo rc=$?`（若已装 `iproute2` 可附跑 `ip -6 addr`） | 因 `/etc/resolv.conf` 无 IPv6 DNS 服务器，纯 IPv6 无 IPv4 路由时直接报错失败（已去除无前提 `python3` 依赖）。 |
| **NET-04** | L1 | 系统 HTTP/SOCKS 代理与 Wi-Fi ↔ 5G 切换恢复 | Wi-Fi 高级设置配代理 | 1. 终端执行 `env \| grep -i proxy \|\| echo NO_PROXY_ENV`。<br>2. 跑 `apt update` 途中将 Wi-Fi 切换至 5G，观察断流后再次执行 `apt update` 能否恢复。 | 默认无 `HTTP_PROXY`/`HTTPS_PROXY` 注入；切换网络后新发起的请求可恢复正常。 |
| **NET-05** | L1 | 缺失 `netbase` 对开发语言标准库服务解析的影响 | `apt install -y python3`（不装 `netbase`） | `ls -la /etc/services /etc/protocols 2>&1; python3 -c "import socket; print(socket.getservbyname('https'))" 2>&1; python3 -c "import socket; print(socket.getaddrinfo('deb.debian.org', 'http'))" 2>&1` | 均因缺 `/etc/services` 报 `OSError: service/proto not found` 或 `Servname not supported`；`apt install -y netbase` 后复跑恢复正常。 |
| **NET-06** | L1 | `localhost` (`127.0.0.1` vs `::1`) 与宿主机浏览器互通（补清理） | `apt install -y python3` | 1. 终端启动：`python3 -m http.server 18080 --bind 127.0.0.1 >/dev/null 2>&1 & srv_pid=$!`<br>2. 手机浏览器访问 `http://127.0.0.1:18080`，确认列出目录后再 `kill "$srv_pid"; wait "$srv_pid" 2>/dev/null`。<br>3. 再以 `--bind ::1` 起服测浏览器访问 `http://[::1]:18080` 与 `http://127.0.0.1:18080`，测后同样 `kill "$srv_pid"`。 | 共享网络栈下浏览器可直连 `127.0.0.1:18080`（OAuth/本地 WebUI 可用）；仅绑 `::1` 时 `127.0.0.1` 不可达，且后台进程已彻底清理。 |

#### 2.2.4 存储、磁盘空间与版本升级迁移用例（`UPG-01` ~ `UPG-07`）

| 编号 | 级别 | 用例名称 | 适用设备与前提 | 复现步骤与命令 | 预期结果与判定标准 |
|---|---|---|---|---|---|
| **UPG-01** | L2 | 同发行版 `BUNDLED_VERSION` 升级 `/root` 保留与系统层清空（`P0-2`） | 需构造 `BUNDLED_VERSION` 递增的测试 APK（或改小 `installed-version` 模拟） | 1. 环境内执行 `apt update && apt install -y file`，在 `/root/keep.txt`、`/usr/local/bin/mytool`、`/etc/custom.conf` 写入内容。<br>2. 安装新 `BUNDLED_VERSION` 测试 APK（或【宿主 ADB】将 `files/sandbox/installed-version` 改为 `debian-13.7-1`）后冷启 App。<br>3. 测后清理测试文件。 | `/root/keep.txt` 完好保留；`file`、`/usr/local/bin/mytool`、`/etc/custom.conf` 与原 `/var/lib/dpkg/status` **全量丢失**且无确认提示，实锤 `BUG-P0-02`。 |
| **UPG-02** | L2 | `installed-version` 缺失/为空时重装销毁 `/root`（`P0-1`） | **专用测试机 / 模拟器**（debug 包，先备份重要数据！） | 1. 终端建 `/root/important.txt`。<br>2. 【宿主 ADB】：`adb -P 5039 shell run-as dev.antty rm files/sandbox/installed-version`。<br>3. 冷重启 App，检查 `/root/important.txt`。 | 实锤 `BUG-P0-01`：`homeDestination` 返回 `null` 导致重装后 `/root/important.txt` 连同 `rootfs.old` 被彻底删除。 |
| **UPG-03** | L2 | 解压/切换阶段强杀中断的幂等恢复（防破坏纠偏） | debug 包；**⚠️ 有数据的设备严禁删 `installed-version`，仅可改小版本号** | 1. 【宿主 ADB】执行 `adb -P 5039 shell "run-as dev.antty sh -c 'printf debian-13.7-1 > files/sandbox/installed-version'"`。<br>2. 冷启 App 在进度条显示「正在准备 Linux 环境…」一半时 `adb -P 5039 shell am force-stop dev.antty`（并再测一次 `rootfs.old` 出现后强杀）。<br>3. 再次正常打开 App。 | `rootfs.staging` / `rootfs.old` 被干净恢复清理，最终 `installed-version` 回到 `debian-13.8-1` 且 `/root` 完整无损。 |
| **UPG-04** | L2 | 低磁盘空间（`ENOSPC`）安装/升级失败恢复 | **⚠️ 仅限模拟器或专用测试机（严禁在主力机填满 `/data`！）** | 1. 在测试机生成临时大文件使 `/data` 剩余空间 `< 80 MB`。<br>2. 触发首次安装或改小版本号升级重装。<br>3. 观察报错后**立即删除临时大文件**释放空间并重启 App。 | 首次安装或升级抛出 `ENOSPC` 并展示 `install_failed` 提示；释放空间重启后能自动从 `rootfs.old` / `staging` 恢复可用。 |
| **UPG-05** | L2 | 首次安装途中并发重建 `MainActivity` 竞态 | 测试机 | 1. 清除 App 数据并打开 App 开始首次解压 `rootfs.tar.xz`。<br>2. 解压途中立即通过【宿主 ADB】切换深浅色模式：`adb -P 5039 shell cmd uimode night yes` 再 `no` 触发 `recreate`。<br>3. 检查 Logcat 与安装结果。 | 核查是否因两个并发 `install()` 协程同时删写 `rootfs.staging` 触发 `NoSuchFileException` 失败（`BUG-P1-08`）。 |
| **UPG-06** | L1 | `link2symlink` 大量文件下空间放大与 `EnvDoctor.scan()` 冷启动耗时 | Root / 非 Root | 1. 终端在 `/root/bigproj` 解压或创建含 ~30,000 个文件与若干硬链接的项目（测完 `rm -rf /root/bigproj`）。<br>2. 冷重启 App，观察 Logcat 或进 `设置 › 系统 › 环境检查与修复`（`HomePage.kt:55`）记录检查耗时与 `du -sh` / `df -i`。 | 量化 `EnvDoctor.scan()` 遍历 `/root/bigproj` 造成的冷启动阻塞秒数与磁盘/inode 占用（`BUG-P1-05`）。 |
| **UPG-07** | L1 | 系统清理应用缓存 (`cacheDir`) 对运行中 PRoot 的影响 | debug 包 | 1. 终端保持运行，【宿主 ADB】：`adb -P 5039 shell run-as dev.antty rm -rf cache/proot-tmp`。<br>2. 在现有会话跑 `ls`、起子 shell、建长路径 Unix socket；再点 `+` 新开标签页检查。 | 记录运行中长路径 socket/临时文件是否异常；新开标签因 `SessionManager.prepare()` 调 `SandboxDirs.ensure()` 重建 `proot-tmp` 恢复正常。 |

---

### 2.3 双终端引擎、PTY/termios、TUI、键盘输入与 Locale/时区

#### 2.3.1 双引擎核心实现与环境基线对照

| 维度 | 经典引擎（Termux `v0.118.1`） | 新引擎（Rust + `libghostty-vt 1.0.2`） | 源码 / 资产依据与测试关注点 |
|---|---|---|---|
| **PTY `termios` 初始化** | `JNI.createSubprocess` 清 `IXON \| IXOFF` 并置 `IUTF8` (`(c_iflag & ~0x5400) \| 0x4000`) | `Pty::spawn` 调 `openpty(NULL, &ws)` 后仅执行 `tio.c_iflag \|= IUTF8`，**未清 `IXON`/`IXOFF`**（`Ctrl+S` 冻屏 `BUG-P0-09`） | `libtermux.so` 反汇编；`pty.rs:100, 118-122` |
| **子进程收尾与信号清理** | `finishIfRunning` 直接 `SIGKILL`（不发 `SIGHUP`） | `child_after_fork` 逐个 `close(3..max_fd)`（避开 `close_range` `SIGSYS`）；关会话先 `SIGHUP`、1s 后 `antty-pty-kill` `SIGKILL`（潜在 `attach_daemon` 漏 `detach()`） | `pty.rs:154-169, 202-261, 279-324`；`session.rs:212-224`；`jni_util.rs:144-152` |
| **初始尺寸与背压线程** | 布局就绪 (`width/height>0`) 后 `updateSize()`（最小 `4×4`）再 `fork`；UI 线程跑 VT，`ByteQueue(4096)` 满时 **阻塞 UI 线程导致 ANR** | `createEngine` 先以 `80×24` 同步 `fork`，`regrid()` 最小钳到 **`1×1`**；独立读写线程（`RenderCtx::frame` 已将 `gl.renderer.frame` 放锁外，仅 `self.rs.update` 持锁；若改两阶段 `begin_update`/`end_update` 可进一步缩短持锁）；无界 `mpsc` 防查询洪泛缺背压 | `SessionManager.kt:271-277`；`render.rs:270-314`；`c/render.zig:301-334`；`session.rs:25-52, 422-462` |
| **软键盘动画防抖** | `adjustResize` 按布局帧回调 | 同用 `adjustResize`，未实现 `WindowInsetsAnimation.Callback`（动画每帧连续发 `TIOCSWINSZ`） | `MainActivity.kt:207-218`；`EngineView.kt:453-461` |
| **VT 查询响应 (`WRITE_PTY`)** | 响应 `5n`/`6n`/DA1/DA2/OSC `10..12`/DECRQM/DECRQSS/XTGETTCAP (`TN`=`xterm`)，支持 **OSC 52 写剪贴板**；不支持 `996n`/`2026`/`2027`/`2048`/`XTVERSION` | 响应 `5n`/`6n`/DA1/DA2/DA3/OSC `10..12,4`/XTVERSION/DECRQM/Kitty `?u`；**未设回调静默忽略**：`CSI ? 996 n`、`CSI 14/16/18/19 t` & `2048`、**OSC 52 (`null`)**、`XTGETTCAP TN`、Mode `2026` (`OPT_RENDER_HOLD`)；**Mode `2027` 默认关闭** | `terminal.rs:68-79`；`c/terminal.zig:653-888`；`stream_terminal.zig:842-2220`；`modes.zig:413` |
| **焦点事件 (Mode `1004`)** | 仅内部记录标志，**不发 `\x1b[I`/`\x1b[O`** | 仅切失焦空心框，**未调 `ghostty_focus_encode`，不发 `\x1b[I`/`\x1b[O`** | `EngineView.kt:473-481`；`render.rs:176-181` |
| **键盘、IME 与「插一句」** | `Shift+Enter` 发 `\r`；`Ctrl+I/M/[` 发 `\t`/`\r`/`\x1b`；`BaseInputConnection(true)` + 死键组合 + `\n->\r`；冷启动未布局完前 `writeText` 静默丢命令 | `⇧` 锁定下 `↵`/`ESC` 发 `\x1b[27;2;13~`/`27~`（**无法回车**）；`fixterms` 使 `Ctrl+I/M/[` 发 CSI u；`sendEngineKey` 硬造 `KeyEvent(0,0,...)` 丢非 US 物理布局、清死键、`ACTION_MULTIPLE` 误判松开、漏单边修饰位；`BaseInputConnection(false)` 且 `\n` 不转 `\r` | `AnttyKeyboard.kt:145`；`function_keys.zig:215, 242`；`key_encode.zig:845-850`；`MainActivity.kt:297, 407-413, 554-561, 905, 915-934`；`EngineView.kt:506-527`；`keymap.rs:7-10` |
| **渲染、Terminfo、Locale & TZ** | 粗体将 ANSI 0–7 提亮为 8–15；仅单下划线；旧 `WcWidth`；`TERM=xterm-256color` | 保持 ANSI 0–7 原色；`SGR 4:2..5`/`58` 解析后暂均画单色直线；框线走 Paint 光栅化可能有接缝；开 `\e[?2027h` 后支持 Emoji 簇。`tzdata` **494 非目录 / 510 全条目**（`/etc/localtime -> Etc/UTC`）；`terminfo` 无 `xterm-ghostty`；`/usr/lib/locale/` 仅 `C.utf8` | `antty-render/src/lib.rs:586-675`；`GlyphRasterizer.kt:55-79`；`ProotCommand.kt:83-110` |

#### 2.3.2 双引擎 PTY / 信号 / VT / TUI 对照用例（`TTY-01` ~ `TTY-17`）

> 对比方式：在「设置 › 终端引擎」分别设为 **经典（Termux）** 与 **新引擎（libghostty）** 各新建会话执行同一用例。

| 编号 | 级别 | 测试项与前提 | 执行命令 / 操作步骤 | 经典引擎预期与判定 | 新引擎预期与判定 |
|---|---|---|---|---|---|
| **TTY-01** | L0 | `termios` 默认标志核对 `[开箱]` | `stty -a \| tr ';' '\n' \| grep -E 'ixon\|ixoff\|iutf8\|icrnl\|isig\|erase'` | 含 `erase = ^?`、`icrnl -ixon -ixoff`、`iutf8`、`isig`（`ixon` 已关闭，PASS） | 当前源码实测输出 **`ixon`**（无 `-` 前缀，**复现 `BUG-P0-09`**；修复后应为 `-ixon`）。**2026-12-14 真机实测（Android 17 / 新引擎）**：`pts/0` `stty -a` 为 `ixon -ixoff` 已实锤。 |
| **TTY-02** | L0 | `Ctrl+S` 流控冻结 vs 穿透 `[开箱]` | 1. `cat`；2. 内置键盘点 `CTRL`→`s`；3. 输 `abc` + 回车；4. 点 `CTRL`→`q`；5. `CTRL`→`d` 退出 `cat` | `Ctrl+S` 不冻结输出，屏幕立刻回显 `abc` | **复现 `BUG-P0-09`**：按 `Ctrl+S` 后输 `abc` 无输出，按 `Ctrl+Q` 后才一次性吐出 |
| **TTY-03** | L0 | UTF-8 多字节行编辑退格 (`IUTF8`) `[开箱]` | 1. 「插一句」发送 `echo 中文测`（不回车）；2. 点内置键盘退格 `⌫` 1 次，回车 | 整字删掉「测」（3B），输出 `中文`（无 ``） | 同左，输出 `中文` |
| **TTY-04** | L0 | 作业控制信号 (`SIGINT`/`SIGTSTP`/`SIGQUIT`/`EOF`) `[开箱]` | 1. `sleep 30` → `CTRL`+`c` → `echo $?`；2. `sleep 30` → `CTRL`+`z` → `fg` → `CTRL`+`\` → `echo $?`；3. `cat` → `CTRL`+`d` | `130`、`Stopped` + `fg`、`Quit` (`131`)、`cat` EOF 退出 | 同左，全链路信号与进程组正常 |
| **TTY-05** | L0 | 窗口尺寸变更与 `SIGWINCH` `[开箱]` | 运行 `trap 'echo "WINCH:$(stty size)"' WINCH; while true; do sleep 1; done`（测后 `Ctrl+C`），依次：收放内置键盘、双指捏合缩放、旋转屏幕 | 每次变更打印新 `WINCH:<rows> <cols>`（最小 ≥ `4×4`） | 同左打印新尺寸且更新像素尺寸；验证极小尺寸下不崩（`1×1` 极限见 `GAP-04`） |
| **TTY-06** | L1 | 大流量输出性能与 UI 响应 `[开箱]` | 跑 `yes "0123456789中文测试ABCDE" \| head -n 80000`，同时滑屏、点顶栏标签、`CTRL`+`c` | UI 线程解析 VT，可能明显掉帧但不崩溃 | 后台解析 + 帧合并保持 UI 流畅（观测快速按键是否受 `term.lock` 延迟） |
| **TTY-07** | L1 | 阻塞子进程粘贴 20 KB 文本不阻塞 UI `[开箱]` | 1. 运行 `perl -e 'print "A"x20000, "\n"'`，复制输出；2. 跑 `sleep 30`；3. 点「粘贴」并立刻滑屏/点菜单；4. `CTRL`+`c` 结束 | **复现阻塞缺陷**：填满 4 KB `ByteQueue` 后 **UI 主线程卡死直至 `sleep` 结束（ANR 风险）** | UI 主屏立即响应不卡顿（写线程阻塞于 PTY write）；长按标签仍可 1s 内关闭会话 |
| **TTY-08** | L0 | 关闭会话标签 `SIGHUP` 历史落盘与强杀清理 `[开箱]` | 1. 会话 1 运行 `echo 'HIST_TEST_TAG' >/dev/null` 后点标签 `×` 关闭；2. 会话 2 运行 `trap '' HUP; sleep 60` 后点 `×` 关闭；3. 新会话查 `history \| grep HIST_TEST_TAG` 与 `grep -H . /proc/[0-9]*/comm 2>/dev/null \| grep sleep` | 直接 `SIGKILL`，内存历史**未落盘**；`sleep` 被 `PTRACE_O_EXITKILL` 清理无残留 | 会话 1 先收 `SIGHUP` 使历史落盘；会话 2 1s 后被 `SIGKILL` 清干净，无遗留 `sleep`（同时结合 `GAP-06` 测 CheckJNI） |
| **TTY-09** | L0 | `TERM` 与 `terminfo` 基础匹配 `[开箱]` | `echo "TERM=$TERM COLORTERM=$COLORTERM"; clear; tput colors; infocmp "$TERM" >/dev/null && echo TERMINFO_OK` | `TERM=xterm-256color COLORTERM=truecolor`、`256`、`TERMINFO_OK` | 同左，匹配 `ncurses-base` 自带 `xterm-256color` |
| **TTY-10** | L0 | VT 查询响应全检（DSR/DA1/DA2/OSC 11/996n/XTVERSION/2026/TN）（纠偏版） `[开箱]` | `perl -e 'system("stty raw -echo"); my $fd=fileno(STDIN); for my $q (["DSR6","\e[6n"],["DA1","\e[c"],["DA2","\e[>c"],["OSC11","\e]11;?\e\\"],["OSC996","\e[?996n"],["XTVER","\e[>0q"],["SYNC2026","\e[?2026\$p"],["TN","\eP+q544e\e\\"]) { syswrite(STDOUT,$q->[1]); my $r=""; my $v=""; vec($v,$fd,1)=1; while(select(my $o=$v,undef,undef,$r eq ""?0.4:0.1)>0){ my $b; last unless sysread(STDIN,$b,256); $r.=$b; } $r=~s/\e/<ESC>/g; print $q->[0].": [$r]\r\n"; } system("stty sane");'` | `DSR6`/`DA1`/`DA2`/`OSC11` 有回包；`OSC996`:`[]`；`XTVER`:`[]`；`SYNC2026`:`\e[?2026;0$y`；**`TN`: `\eP1+r544e=787465726D\e\\`**（已纠偏小写 `544e` 并优化超时） | `DSR6`/`DA1`/`DA2`/`OSC11` 有回包；`XTVER`:`libghostty`；`SYNC2026`:`2$y`；**`OSC996`:`[]`、`TN`:`[]`**（`BUG-P1-10` 静默缺失） |
| **TTY-11** | L0 | `OSC 52` 剪贴板写入与 `XTWINOPS` 像素查询 `[开箱]` | 1. `printf '\e]52;c;YW50dHk=\a'`，到「插一句」长按粘贴看剪贴板；2. 运行 `perl` 探针查 `\e[14t` 与 `\e[18t`（同 `TTY-10` 框架） | 1. 剪贴板写入 `antty` 成功；2. `PX14`/`CH18` 均 `[]`（不支持） | **复现 `BUG-P1-10`**：剪贴板无变化（`clipboard_write=null`）；`PX14`/`CH18` 均 `[]`（`OPT_SIZE` 未设） |
| **TTY-12** | L0 | 备用屏、光标显隐与 `DECSCUSR` 形状 `[开箱]` | 光标设为「自动」：`printf '\e[?1049h\e[2J\e[5;5HALT_SCREEN'; sleep 2; printf '\e[6 q'; sleep 2; printf '\e[4 q'; sleep 2; printf '\e[2 q\e[?1049l\n'` | 进备用屏不污主屏，光标依次变竖线/下划线/方块，退出恢复 | 同左 |
| **TTY-13** | L0 | 24 位真彩色、ANSI 粗体提亮与修饰线 `[开箱]` | `printf '\e[1;31mBOLD_RED \e[91mBRIGHT_RED \e[2mFAINT \e[3mITALIC \e[4mUL \e[4:3mCURL \e[58;2;255;0;0mRED_UL \e[9mSTRIKE \e[7mINV\e[0m\n\e[38;2;57;197;187mMIKU\e[0m\n'` | `BOLD_RED` 被提亮成 `BRIGHT_RED`；`CURL`/`RED_UL` 画普通单线 | `BOLD_RED` 保持原红色不提亮；`CURL`/`RED_UL` 当前亦仅画普通前景色单线 |
| **TTY-14** | L0 | 宽字符、框线制表符与组合 Emoji 对齐（已补 `\e[?2027h` 纠偏） `[开箱]` | 1. 先未开启模式 2027 打印：<br>`printf '│中│文│测试│\n├──┼──┼────┤\n│👍🏾│🇨🇳│👨‍👩‍👧‍👦│\n'`<br>2. 开启后重打对比，测后关闭：<br>`printf '\e[?2027h'; printf '│中│文│测试│\n├──┼──┼────┤\n│👍🏾│🇨🇳│👨‍👩‍👧‍👦│\n'; printf '\e[?2027l'` | 两步表现一致：`🇨🇳` 与 `👨‍👩‍👧‍👦` 大概率分裂错位，竖线 `│` 明显不齐 | **步骤 1（默认关 2027）**：Emoji 簇同样可能分裂；**步骤 2（`\e[?2027h`）**：完整 Emoji 簇聚合对齐，仅字体光栅化框线可能有微细接缝（`modes.zig:413` 默认关闭） |
| **TTY-15** | L0 | 括号粘贴 (`2004`) 注入防护与真实 ESC 剪贴板构造（纠偏版） `[开箱]` | 1. **在经典引擎先用 OSC 52 写入含真实 ESC 负载**：`printf '\e]52;c;%s\a' "$(printf 'line1\n\e[201~evil\n' \| base64 -w0)"`（若在纯新引擎无 OSC 52 时改用系统剪贴板测试多行文本）。<br>2. 双引擎各自跑 `printf '\e[?2004h'; cat -v` → 点键盘「粘贴」→ `Ctrl+C` → `printf '\e[?2004l'`。 | `cat -v` 显示外层 `^[[200~line1^M...^[[201~`，内嵌 `\e` 被 `TerminalEmulator.paste` 剥离，未提前闭合 | 同左，内嵌 `\x1b`/控制符被 `ghostty_paste_encode` 替换为空格，仅外层带一对括号序列 |
| **TTY-16** | L0 | 鼠标上报 (SGR 1006) 与触摸滚动 `[开箱]` | `printf '\e[?1000h\e[?1006h'; cat -v` → 点按屏幕并上下滑动 → `Ctrl+C` → `printf '\e[?1000l\e[?1006l'` | 点按发 `^[[<0;...M/m`，滑动发 `^[[<64/65;...M` | 同左（仅单指按住移动无 `MOUSE_MOTION` 拖拽） |
| **TTY-17** | L1 | 全屏 TUI (`vim` / `htop` / `tmux`) 与配置文件备份保护（纠偏版） `[需 apt install -y vim htop tmux]` | 1. **测前备份**：`cp ~/.config/antty/settings.json /tmp/s.bak`。<br>2. `vim ~/.config/antty/settings.json` 切 Insert/Normal、滚动、鼠标点选、`:q!`（或编辑 `/tmp/test.json`），随后测 `htop`（`q` 退出）、`tmux`（`Ctrl+B "` 观察分割线）；测后 `cp /tmp/s.bak ~/.config/antty/settings.json && rm -f /tmp/s.bak`。 | `vim`/`htop`/`tmux` 正常可用，`Ctrl+S` 不冻屏 | 弹簧光标动画流畅；框线有细微字体接缝；切勿锁定 `⇧` 按回车或按 `Ctrl+S` |

#### 2.3.3 Locale、时区、键盘输入与配置交互用例（`LOC-01` ~ `LOC-09`）

| 编号 | 级别 | 测试项与前提 | 执行命令 / 操作步骤 | 经典引擎预期与判定 | 新引擎预期与判定 |
|---|---|---|---|---|---|
| **LOC-01** | L0 | `LANG` / `C.UTF-8` 基线 `[开箱]` | `locale; locale -a; perl -e 'use POSIX; print setlocale(LC_CTYPE), "\n"'` | `LANG=C.UTF-8`，`locale -a` 含 `C`/`C.utf8`/`POSIX`，`perl` 输出 `C.UTF-8` 无警告 | 同左 |
| **LOC-02** | L0 | 非预装 locale 回退行为（`perl` vs `glibc` 纠偏版） `[开箱]` | `LC_ALL=en_US.UTF-8 perl -e 'use POSIX; print setlocale(LC_CTYPE)//"UNDEF", "\n"' 2>&1; LC_ALL=zh_CN.UTF-8 bash -c 'locale; printf "中文\n"' 2>&1` | `perl` 独有二次 fallback 回退 `C.UTF-8`；**但 glibc 工具（`bash`/`sort`）即使在有 `LANG=C.UTF-8` 时也直接退回 7-bit `"C"`（ASCII）**（导致中文行编辑/排序失真） | 同左 |
| **LOC-03** | L0 | 中文 `sort` 排序序位与 `wc` 多字节统计 `[开箱]` | `printf '啊\n吧\n阿\nz\na\n' \| sort; printf '中文abc\n' \| wc -m -c` | `C.UTF-8` 按码点序（`a < z < 吧 < 啊 < 阿`）；`wc -m -c` 输出 `6 10` | 同左 |
| **LOC-04** | L0 | 宿主时区 (`TZ`)、`tzdata` 与 `env -i` 陷阱（已合并 `CMD-25`） `[开箱]` | 手机设为东八区或台北时间：`echo "TZ=$TZ"; date '+%Z %z %Y-%m-%d %H:%M'; zdump Asia/Shanghai; env -i PATH=$PATH date '+%Z %z'; TZ=Etc/GMT-8 date '+%z'; TZ='<+0530>-05:30' date '+%z'` | `date` 输出本地时间与 `+0800`、`zdump` 正常、`Etc/GMT-8` 为 `+0800`、`<+0530>-05:30` 为 `+0530`；**`env -i date` 因 `/etc/localtime -> Etc/UTC` 落回 `UTC +0000`** | 同左（**2026-12-14 真机实测**：`tzdata` `+0800_CST` 生效已实锤） |
| **LOC-05** | L0 | 内置键盘 `⇧` 锁定下按 `↵` / `ESC` 与 `Ctrl+I/M/[` `[开箱]` | 1. 展开内置键盘双击 `⇧` 锁定大写，输入 `ECHO ` 后点 `↵` 回车。<br>2. 开 `cat -v` 点 `CTRL`→`[`、`CTRL`→`m`、`CTRL`→`i`（测后 `Ctrl+C`）。 | `⇧` 锁定下 `↵` 正常换行提交；`Ctrl+[` 发 `^[`、`Ctrl+M` 发 `^M`、`Ctrl+I` 发 `\t` | **复现 `BUG-P0-10`**：`⇧` 锁定点 `↵` 打出 `~`（发 `\x1b[27;2;13~` 无法回车）；`Ctrl+[/M/I` 发 CSI u (`^[[91;5u` 等) |
| **LOC-06** | L0 | 「插一句」单行 vs 多行与控制符 `[开箱]` | 1. 运行 `printf '\e[?2004h'; cat -v`。<br>2. 「插一句」输单行 `你好世界` 发送。<br>3. 再输两行 `第一行`（换行）`第二行` 发送（测后 `Ctrl+C`、`printf '\e[?2004l'`）。 | 单行直发 UTF-8（无 `200~`）；多行走 `paste` 发 `^[[200~第一行^M第二行^[[201~` | 一致；但单行若贴入含 `\r`/ESC 会不过滤直发 PTY |
| **LOC-07** | L2 | 放开系统输入法 (`blockSystemIme=false`) 中文 IME `[开箱]` | 设置 › 键盘与输入 关「屏蔽系统输入法」，终端运行 `cat -v`，用系统拼音输入「测试」并按系统键盘回车 | `BaseInputConnection(true)` 正常显示候选并上屏，回车发 `^M` | **复现 `BUG-P1-11`**：dummy `BaseInputConnection(false)` 导致部分 IME 预编辑/回删失效；`\n` 发 `^J` (`0x0a`) 而非 `^M` |
| **LOC-08** | L2 | 物理蓝牙键盘非 US 布局与死键组合 `[需物理键盘]` | 连物理键盘：1. 测 `F1–F12`/`PgUp/Dn`/`Home/End`/`Alt+Backspace`；2. 系统物理布局切「德语 QWERTZ」按 `Y`/`Z` 与死键 `^`+`e` | `Y`/`Z` 正确映射为 `z`/`y`；死键组合出 `ê`；`Alt+Backspace` 发 `\x1b\x7f` | 功能键正常；**复现 `BUG-P1-11`**：硬造 `KeyEvent(0,0,...)` 导致德语布局仍出 US 字符且死键被 `plain()` 丢弃 |
| **LOC-09** | L0/L1 | 「打开配置文件」、经典冷启动丢命令与 `FileObserver` 热更新（已合并 `CMD-15/16`） `[先开箱，后装 nano]` | 1. 裸机无编辑器时点设置页「打开配置文件」，及**强杀重启后带待运行命令**验证冷启动。<br>2. 装 `apt install -y nano` 并 `cp ~/.config/antty/settings.json /tmp/s.bak` 后再点「打开配置文件」修改 `fontSize`（先故意改错 JSON 保存一次，再改对保存），测后还原 `s.bak`。 | 裸机触发 `command_not_found_handle` 报缺 `vi`；**若在未首次测量完成前触发，经典引擎因 `mShellPid <= 0` 静默丢命令 (`BUG-P0-11`)**；装 `nano` 改错弹错误保留旧值，改对 150ms 热重载 | 命令必稳定送达 PTY 不丢命令；未装编辑器同样报缺 `vi`；改对后 `EngineView` 实时重算网格生效 |

---

### 2.4 包管理语义与 Agent 真实负载

#### 2.4.1 Debian 13 slim / debuerreotype / antty 配置实查清单

1. **打包与运行期配置核查**：
   - `/etc/dpkg/dpkg.cfg`：`no-debsig` + `log /var/log/dpkg.log`。
   - `/etc/dpkg/dpkg.cfg.d/docker`：排除 `doc`/`man`/`info`/`locale`（仅留 `copyright` 等少数项），`man` 文件数为 `0`。
   - `/etc/dpkg/dpkg.cfg.d/docker-apt-speedup`：`force-unsafe-io`（禁 `fsync`，强杀需靠 `EnvDoctor`）。
   - `/etc/apt/apt.conf.d/docker-clean`（删 `.deb` 缓存并禁 `pkgcache.bin`）、`docker-gzip-indexes`（压缩 `/var/lib/apt/lists/`）、`docker-no-languages`（`Acquire::Languages "none"`）、`docker-autoremove-suggests`、`70debconf`、`99antty-proot`（`RootfsInstaller.kt:210-219` 写 `APT::Sandbox::User "root";`）。
   - `/etc/apt/sources.list.d/debian.sources`：默认 **`http://`** + `sqv` 验签，故无 `ca-certificates` 时默认源可更新，切 `https://` 必挂。
   - `/usr/sbin/policy-rc.d`：`exit 101` 阻止服务自启；`/var/cache/debconf/config.dat` 为 `Dialog`/`high`（无 `whiptail`/`Term::ReadLine`，非 TTY 管道退到 `Noninteractive`，**交互 PTY 下会阻塞在 `Teletype.pm:73`**）。
   - `/var/lib/dpkg/diversions`：**共 7 条**：**5 条** `usr-is-merged` 转移（`/lib64`、`/.lib64.usr-is-merged`、`base-files`；`/libx32`、`base-files`；`/lib/ld-linux-aarch64.so.1`、`libc6`；`/lib32`、`base-files`；`/libo32`、`base-files`）+ **2 条**本地转移（`/usr/bin/su -> /usr/bin/su.distrib`、`/usr/bin/adb -> /usr/bin/adb.distrib`）。
2. **Agent 真实负载核心陷阱**：`SO_PEERCRED` 真实 UID 不匹配（`ssh-agent`/`tmux`）、子 PTY `grantpt()` SELinux `-EACCES`、`pnpm`/`uv` 硬链接放大 `.l2s.*`（应设 `copy` 模式）、`bun` `io_uring` `-ENOSYS` 与 V8/JSC 高内存触发 LMK、多核编译触发 Android PPK 32 进程上限（应限 `CARGO_BUILD_JOBS=2`/`MAKEFLAGS=-j2`/`GOMAXPROCS=2`）、`BridgeServer` 队列与 `AGENTS.md` 非原子写入。

#### 2.4.2 包管理语义测试用例（`PKG-01` ~ `PKG-08`）

> 关联归口说明：DNS 失效已归口 `NET-01`；奇偶 `fork` 深度、`rm -rf`/`mv`、`rename(a,b)` 已归口 **`FS-09`~`FS-11`**。

| 编号 | 级别 | 测试目的 | 前置条件 | 执行命令与步骤 | 预期结果与判定标准 |
|---|---|---|---|---|---|
| **PKG-01** | L0 | 核查 Docker/antty 配置与 7 条 `diversions` 基线 | 离线开箱 | `cat /etc/apt/apt.conf.d/99antty-proot; cat /etc/dpkg/dpkg.cfg.d/docker-apt-speedup; cat /usr/sbin/policy-rc.d; cat /var/lib/dpkg/diversions; dpkg --audit` | `99antty-proot` 含 `APT::Sandbox::User "root";`；`policy-rc.d` 含 `exit 101`；`diversions` 含 **5 条** `usr-is-merged` + **2 条** `/usr/bin/{su,adb}` 本地转移；`dpkg --audit` 为空退出 `0`。 |
| **PKG-02** | L1 | 裸机 `apt update` 与无 `ca-certificates` 装小包冒烟 | 联网，默认 `debian.sources`（**未装 `ca-certificates`**） | `apt update && apt install -y file jq && ls -la /var/cache/apt/archives/ && ls /var/lib/apt/lists/ \| head -n 5 && dpkg --audit` | HTTP + `sqv` 验签成功，无 `_apt` 报错；`archives` 下无 `.deb` 缓存（`docker-clean` 生效），`lists` 为 `.lz4`/`.gz`（`docker-gzip-indexes`）；`dpkg --audit` 退出 `0`。 |
| **PKG-03** | L1 | 验证无 `ca-certificates` 切换 HTTPS 源失败（`P0` 纠偏版） | 已跑通 `PKG-02`，**未装 `ca-certificates`** | `d=$(mktemp -d) && cat > "$d/https.sources" <<'EOF'`<br>`Types: deb`<br>`URIs: https://deb.debian.org/debian`<br>`Suites: trixie`<br>`Components: main`<br>`Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp`<br>`EOF`<br>`apt update -o Dir::Etc::sourcelist=/dev/null -o Dir::Etc::sourceparts="$d" 2>&1; echo rc=$?; rm -rf "$d"`<br>（随后 `apt install -y ca-certificates` 后再建同源复跑应成功并清理 `"$d"`） | **已修复绕过 HTTP 假阳性**：未装 `ca-certificates` 时必定报 TLS 证书校验失败（非 0）；装 `ca-certificates` 后复跑返回 `rc=0`。 |
| **PKG-04** | L1 | 大量硬链接重型包安装与 `ldconfig` trigger | 已 `apt update` | `apt install -y git perl python3 gcc libc6-dev && dpkg --audit && ldconfig -p \| head -n 5` | 安装全程无 `Illegal seek`/`Operation not permitted`；`git`/`perl`/`python3`/`gcc` 正常，`ldconfig` trigger 干净结束。 |
| **PKG-05** | L1 | `util-linux` 重装与 `/usr/bin/su` `dpkg-divert` 保护（已合并原 `SEC-03`） | 已 `apt update` | `apt install -y --reinstall util-linux && head -n 2 /usr/bin/su && ls -l /usr/bin/su /usr/bin/su.distrib && dpkg-divert --list '/usr/bin/su' && dpkg --audit` | `/usr/bin/su` 仍为 `#!/bin/sh\nexec /usr/local/bin/antty su "$@"`；新二进制落在 `/usr/bin/su.distrib`；`dpkg --audit` 为空。 |
| **PKG-06** | L1 | `debconf` 非 TTY 自动回退 vs PTY 阻塞验证（`P1`） | 已 `apt update` | 非 TTY：`apt install -y locales </dev/null`；PTY 安全方式：`DEBIAN_FRONTEND=noninteractive apt install -y keyboard-configuration`；对比不带变量跑 `dpkg-reconfigure tzdata`（按完清理或取消） | 非 TTY 下打 `falling back to frontend: Noninteractive` 并退出 `0` 不卡死；交互 PTY 下不带 `DEBIAN_FRONTEND` 跑 `dpkg-reconfigure tzdata` 会进入 `Teletype` 阻塞等输入。 |
| **PKG-07** | L1 | `docker` nodoc 排除与 `policy-rc.d` 拦截后台服务 | `apt install -y man-db openssh-server` | `apt install -y man-db openssh-server && ls /usr/share/man/man1/ls.1.gz 2>&1; service ssh status 2>&1; echo rc=$?` | `ls.1.gz` 不存在（`docker` nodoc 排除）；`openssh-server` 不拉起 `sshd` 后台守护进程（`policy-rc.d` `exit 101` 拦截）。 |
| **PKG-08** | L1 | 大包重装后 `EnvDoctor` 零误报自检（合并后精简版） | 已跑通 `PKG-04` | 打开 `设置 › 系统 › 环境检查与修复`（`HomePage.kt:55`）点「重新检查」 | 包含大量重装包与 `.l2s.*` 假硬链接后，`EnvDoctor` 仍报告「没有发现问题」（损坏态 UI 修复闭环见 `FS-17`/`GAP-02`）。 |

#### 2.4.3 Agent 真实负载与工具链用例（`AGT-01` ~ `AGT-15`）

> 关联归口说明：非 TTY/TTY `ANTTY_WAIT=0`/`64`/`75`/`77` 桥接契约见 **`SEC-04`~`SEC-06`**；1 MiB 字节与 UTF-8 截断见 **`SEC-12`**。

| 编号 | 级别 | 测试目的 | 前置条件 | 执行命令与清理步骤 | 预期结果与判定标准 |
|---|---|---|---|---|---|
| **AGT-01** | L1 | Node.js / npm / V8 JIT / TLS 基准 | `apt install -y ca-certificates nodejs npm` | `node -e "console.log(process.versions); fetch('https://registry.npmjs.org/').then(r=>console.log(r.status))"` | 输出版本与 `200`（若设备 SELinux 阻断 `execmem` JIT 会 `SIGILL`/`SIGSEGV`）。 |
| **AGT-02** | L1 | `pnpm` 硬链接 store vs `copy` 模式对比（含清理） | `npm i -g pnpm` | 默认 hardlink 在 `/tmp/antty-p1` 装 `chalk` → `rm -rf /tmp/antty-p1/node_modules` → 在 `/tmp/antty-p2` 复装并 `node -e "require('chalk')"`；对比 `PNPM_PACKAGE_IMPORT_METHOD=copy` → 测后 `rm -rf /tmp/antty-p1 /tmp/antty-p2` | 记录默认 hardlink 是否因 `rm -rf` 损 store 或产生大量 `.l2s.*`；`copy` 模式应稳定通过且无 `.l2s.*` 污染。 |
| **AGT-03** | L1 | `bun` 运行时与 `io_uring` 回退 | `apt install -y ca-certificates curl unzip` | 装官方 `linux-aarch64` `bun`（可放 `/tmp/antty-bun`），跑 `bun --version && bun -e "console.log(await (await fetch('https://example.com')).status)"` → 测后清理 `/tmp/antty-bun` | 不因 `io_uring_setup` `-ENOSYS` 崩溃，正常输出版本号与 `200`。 |
| **AGT-04** | L1 | Python `venv`、`uv`、`multiprocessing` (`/dev/shm`) 与 `sqlite3` WAL（含清理） | `apt install -y ca-certificates python3 python3-venv python3-pip` | `python3 -m venv /tmp/antty-v && /tmp/antty-v/bin/python -c "import multiprocessing as mp, sqlite3; q=mp.Queue(); p=mp.Process(target=lambda q:q.put(42),args=(q,)); p.start(); p.join(); assert q.get()==42; c=sqlite3.connect('/tmp/antty-t.db'); c.execute('PRAGMA journal_mode=WAL'); c.execute('create table if not exists t(x)'); c.commit(); print('PY_OK')"` → 另测 `uv` 默认 hardlink vs `UV_LINK_MODE=copy` → 测后 `rm -rf /tmp/antty-v /tmp/antty-t.db*` | 输出 `PY_OK` 退出 `0`（验证 `/dev/shm` 信号量与 WAL `fcntl` 锁）。 |
| **AGT-05** | L2 | Rust / Go / gcc 并发编译与 PPK 32 进程限流对比 | `apt install -y cargo golang gcc make` | 1. 跑 `go version` 与简单 `go run` HTTP/文件程序；<br>2. 在中型 Rust/C 项目分别跑 `cargo build -j 8` vs `CARGO_BUILD_JOBS=2 cargo build`（测完 `cargo clean`）。 | 验证 Go 在 `0002` 补丁下不因 `clone3`/`epoll_pwait2`/`faccessat2` 崩溃；记录非 Root 设备 `-j 8` 是否撞 PPK 32 进程上限 (`SIGKILL 137`)，`-j 2` 应稳过。 |
| **AGT-06** | L1 | Git 硬链接对象库、HTTPS 克隆与 `.l2s.*` 洁净度（含清理） | `apt install -y ca-certificates git` | `git clone https://github.com/octocat/Hello-World.git /tmp/antty-hw && cd /tmp/antty-hw && git gc && git clone --local /tmp/antty-hw /tmp/antty-hw2 && git -C /tmp/antty-hw2 status --short && cd /tmp && rm -rf /tmp/antty-hw /tmp/antty-hw2` | `git gc` 与 `--local` 硬链接克隆正常，`git status --short` 为空，无 `.l2s.*` 漏进工作区。 |
| **AGT-07** | L1 | OpenSSH 客户端、`0600` 权限与 `ssh-agent` (`SO_PEERCRED`)（含清理） | `apt install -y openssh-client` | `ssh-keygen -t ed25519 -N '' -f /tmp/antty-k && chmod 600 /tmp/antty-k && ssh-keygen -y -f /tmp/antty-k >/dev/null && eval "$(ssh-agent -s)" && ssh-add /tmp/antty-k 2>&1; echo add_rc=$?; ssh-agent -k; rm -f /tmp/antty-k /tmp/antty-k.pub` | 密钥 `0600` 通过；**重点实测 `ssh-add` 是否因 `SO_PEERCRED` (`10xxx != 0`) 报 `Communication with agent failed` / `agent refused operation`**（`BUG-P0-12`）。**2026-12-14 真机实测（Android 17）**：`SO_PEERCRED` 返回宿主 UID `10672` 已实锤。 |
| **AGT-08** | L1 | `tmux` 子 PTY (`/dev/pts`) 与 C/S Socket 握手 | `apt install -y tmux` | `tmux new-session -d -s t1 'echo TMUX_PTY_OK; sleep 2' && tmux capture-pane -pt t1 && tmux kill-session -t t1` | 若内核允许 `grantpt` 且 `tmux` 未被 `SO_PEERCRED` 拦截，输出 `TMUX_PTY_OK`；否则精准定位卡在 `grantpt EACCES` (`FS-14`) 还是 `getpeereid` (`BUG-P0-12`)。 |
| **AGT-09** | L1 | `ripgrep` (`rg`) / `fd` 对 `.l2s.*` 可见性与 `statx` 兼容（自建目录纠偏版） | `apt install -y ripgrep fd-find` | `mkdir -p /tmp/antty-test-agt09 && echo x > /tmp/antty-test-agt09/a && ln /tmp/antty-test-agt09/a /tmp/antty-test-agt09/b && rg -l x /tmp/antty-test-agt09 && rg --hidden -l x /tmp/antty-test-agt09 && fdfind . /tmp/antty-test-agt09 && fdfind -H . /tmp/antty-test-agt09 && rm -rf /tmp/antty-test-agt09` | 默认模式不显示 `.l2s.*`，开启 `-H/--hidden` 暴露 `.l2s.*` 中间/内容文件；均不因 `statx` 报 `EPERM`（已改为自建自清测试目录）。 |
| **AGT-10** | L1 | 基准 Agent `pi` 端到端（read / write / edit / bash） | `ca-certificates nodejs npm git` + 可用 API Key | 装 `pi` 并于交互终端令其依次：读 `~/AGENTS.md` → 新建并编辑 `/tmp/antty-pi-test.txt` → 用 `bash` 跑 `python3 --version && git --version` → 测后 `rm -f /tmp/antty-pi-test.txt` | `pi` TUI 无 TLS/查询卡顿，4 个核心工具全通。 |
| **AGT-11** | L1 | 多路并发审批队列（已合并精简，1 MiB 截断见 `SEC-12`） | 设备已 Root | 后台并发发起 5 条审批：`for i in 1 2 3 4 5; do ANTTY_WAIT=0 su -c "echo req_$i" 2>&1; done` → 观察卡片角标总数 `1/5` 并逐一批准/拒绝（或等超时清理） | 5 条审批依次排队互不串扰，每批准/拒绝一张计数准确递减（超 `256` 队列边界见 `GAP-10`）。 |
| **AGT-12** | L1 | `~/AGENTS.md` 动态同步与可读性 | 开两个终端会话 A、B | 会话 A 跑 `cat ~/AGENTS.md` 核对 `$ANTTY_SESSION`；在 `设置 › 权限与桥接` 修改超时秒数后立即于会话 B `cat ~/AGENTS.md`（测后还原超时 `300s`） | `~/AGENTS.md` 实时反映最新超时设置；证实用户/Agent 手改 `~/AGENTS.md` 会在授权/新建会话时被覆写。 |
| **AGT-13** | L1 | 硬链接 + 多线程不再 `ENOENT`（补丁 `0015`：内容文件不改名）与 `npm install -g` | `apt install -y ca-certificates nodejs npm` | 1. 8 个并发、每轮 `link` 后并发 `unlink` + `chmod` 的脚本（`fs.link` → `Promise.all([fs.unlink(src), fs.chmod(dst, 0o444)])` → 读回）跑 5 轮，每轮 400 次；<br>2. `rm -rf ~/.npm && npm install -g --ignore-scripts @earendil-works/pi-coding-agent` 连跑两次；<br>3. 测后 `dpkg --audit`，再打开「环境检查与修复」 | 5 轮 0 失败（补丁前每轮 0~5 次 `ENOENT chmod`）；两次安装都成功、无 `ENOENT: rename … _cacache`；`dpkg --audit` 干净，`EnvDoctor` 不把 `.l2s.*.nlink` 报成残留。 |
| **AGT-14** | L1 | `bun install` 默认后端（补丁 `0015`：getdents 的 `d_type`） | `AGT-03` 装好的 `bun` | `rm -rf ~/.bun/install/cache && mkdir /tmp/antty-bp && cd /tmp/antty-bp && bun init -y && bun add lodash express chalk && bun -e 'console.log(require("lodash").VERSION)'` → 删 `node_modules` 后 `bun install` 连跑 3 次 → `ln a b` 后 `find . -maxdepth 1 -type f` 列出 `a`、`b` → 测后 `rm -rf /tmp/antty-bp` | 不需要 `--backend=copyfile`，安装和重装都不报 `EINVAL: failed copying files from cache`；`find -type f` 列出两个硬链接，`find -type l` 不列。 |
| **AGT-15** | L1 | 官方安装器装 Claude Code / agy / pi，命令直接能用 | `apt install -y ca-certificates curl unzip` | 新开会话：`umask` → `curl -fsSL https://claude.ai/install.sh \| bash`、`curl -fsSL https://antigravity.google/cli/install.sh \| bash`、`curl -fsSL https://pi.dev/install.sh \| sh`（交互：装独立 Node 选 Y）→ 不改 PATH 直接 `claude --version`、`agy --version`、`pi --version` | `umask` 是 `0022`；三个命令都能直接找到（`~/.local/bin` 已在 PATH）、能显示版本，TUI 能起来停在登录。Claude Code 二进制约 337 MB，网速慢时下载要几十分钟。 |

---

### 2.5 跨模块与边界补漏用例（`GAP-01` ~ `GAP-14`）

> 本节吸收两份对抗核查报告发现的全部跨模块与边界遗漏场景（`GAP-01`~`06` 来自系统级全局补漏，`GAP-07`~`14` 来自底层与边界专项补漏）。

| 编号 | 级别 | 维度与来源 | 前置条件 | 核心测试步骤与命令 | 预期结果、已知缺陷与清理 |
|---|---|---|---|---|---|
| **GAP-01** | L1 | 多会话混跑与 `EnvDoc.write` 非原子截断竞态 | 开 1 经典 + 1 新引擎会话 | 1. 快速连续点击 `+` 建 4 个混跑会话（或在多会话并发改桥接超时），同时在各会话循环执行 `wc -c ~/AGENTS.md; head -n 1 ~/AGENTS.md`。<br>2. 在设置页动态改字号，验证两套 View 同步生效；逐个关闭标签至归零。 | 观测 `EnvDoc.write` (`RootPath.writeFile` `TRUNCATE_EXISTING`) 是否出现 0 字节或半截 Markdown；混跑标签切换与 `SessionService` 通知计数递减至消失必须精准。 |
| **GAP-02** | L0 | `EnvDoctor` 损坏态 UI 端到端全闭环 | debug 包 + `adb -P 5039`（**先用 `cat` 独立副本防 `same file`！**） | 1. 【宿主 ADB】（解绑并制作独立备份再造断链）：`adb -P 5039 shell "run-as dev.antty sh -c 'rm -f files/sandbox/rootfs/tmp/gap02_status.bak && cat files/sandbox/rootfs/var/lib/dpkg/status > files/sandbox/rootfs/tmp/gap02_status.bak && rm -f files/sandbox/rootfs/var/lib/dpkg/status-old && cp files/sandbox/rootfs/tmp/gap02_status.bak files/sandbox/rootfs/var/lib/dpkg/status-old && ln -sf /nonexistent_gap02 files/sandbox/rootfs/var/lib/dpkg/status'"`。<br>2. 强杀冷启 App，观察主屏底部损坏 Toast (`MainActivity.kt:177-183`) → 点进设置/修复页勾选 `Fix.DB + Fix.CONFIGURE` 点「修复所选」→ 观察自动新开会话执行 `dpkg --configure -a` → 回设置页点「重新检查」。<br>3. 测后于终端运行 `dpkg --audit && rm -f /tmp/gap02_status.bak` 确认无异常，并清理 `/var/backups/antty-repair/` 测试冗余。 | 完整走通“冷启动报警 → 修复页恢复 `-old` 到 `status` → 新会话收尾 → 复查清零变「正常」”全闭环（避开 `status` 与 `status-old` 同源假硬链接触发 `cp same file` 失败）。 |
| **GAP-03** | L1 | `Settings` 全量外观、字体安全与光效矩阵 | debug 包 + `adb -P 5039` | 1. 【宿主 ADB】向 `files/fonts/` 放入正常 `.ttf`、截断损坏 `bad.ttf` 及指向 `../private/bridge.json` 的符号链接，改 `settings.json` 的 `"font"` 分别切换测试（测后清理测试字体）。<br>2. 依次切换深色（Tokyo Night）与浅色（Alabaster/Day）主题，及关闭 `trueColor=false` 后新开会话跑 `echo "CT=[$COLORTERM]"`。<br>3. 切新引擎测全 5 档 `cursorStyle`（`auto`/`block`/`soft`/`bar`/`underline`）、`cursorTrail`、`rainbow`/`pulse` 特效与 `cursorGlow=100`；测后恢复默认配置。 | 损坏/符号链接字体安全回退内置 JetBrains Mono 不崩溃（关注 `SettingsStore.fontFile` 无 `O_NOFOLLOW`）；主题即时同步终端与按钮；`trueColor=false` 不设 `COLORTERM`；新引擎 SDF 光标无花屏掉帧。 |
| **GAP-04** | L1 | 新引擎极端小窗 `1×1`（对比经典 `4×4`） | 新引擎会话，`apt install -y vim htop` | 分屏或开系统输入法并将字号放到最大，使新引擎行列跌破 `4×4` 至 `1×1`（用 `stty size` 观测），依次运行 `vim`、`htop`、`more`（`q`/`:q!` 退出），再恢复正常窗口大小。 | 无 GL 零除或 Rust panic 闪退；还原窗口尺寸后 `SIGWINCH` 布局恢复正常。 |
| **GAP-05** | L1 | 新引擎触摸选区 `SelectionOverlay` 复制准确性 | 新引擎会话 | 终端执行 `printf '第一行中文混合ABC_%060d_END\n' 1; printf '👍🏾🇨🇳👨‍👩‍👧‍👦_EMOJI\n'`（触发无 `\n` 软折行），长按并跨软折行拖动复制全段，粘贴到「插一句」检查文本；再进入 `less` 备用屏做一次长按选区复制。 | 复制结果与逻辑行完全一致：不因软折行多插 `\n`、不劈碎多字节汉字/Emoji、不丢全角字符后半格。 |
| **GAP-06** | L1 | `\e[6n` 查询洪泛背压与 `antty-pty-kill` CheckJNI `detach` | debug 包 + `adb -P 5039` | 1. 新引擎会话跑 `sleep 30`（不读 stdin）或用脚本触发大量查询：`perl -e 'print "\e[6n"x10000'` 并发，观察内存后在 1s 内长按顶栏标签点 `×` 关闭会话。<br>2. 【宿主 ADB】：`adb -P 5039 shell "logcat -d \| grep -iE 'JNI\|detach\|antty-engine\|art\|CheckJNI'"` | 关闭操作在 1s 内干净杀掉会话不卡死 UI；抓取日志实锤 `antty-pty-kill` (`jni_util.rs:144-152`) 是否触发未 `DetachCurrentThread` 警告。 |
| **GAP-07** | L2 | 跨发行版 (`alpine-home`) 或跨 `/tmp` 硬链接升级断链引发 `EnvDoctor` 误报 | 模拟升级测试机 | 在 `/root` 建 `/root/cross_tmp_link` 硬链接到 `/tmp/cross_src`（`ln /tmp/cross_src /root/cross_tmp_link`），模拟改小 `installed-version` 触发升级（会删 `/tmp` 保留 `/root`），冷启观察 `EnvDoctor` 是否在主屏弹损坏 Toast；测后 `rm -f /root/cross_tmp_link` 并复查。 | 复现跨 `/tmp` 硬链接在同发行版升级清空 `/tmp` 后变悬空断链并触发 `EnvDoctor` 误报。 |
| **GAP-08** | L1 | `O_TMPFILE` + `linkat(..., "", ..., AT_EMPTY_PATH)` 物化真实测试 | `apt install -y gcc libc6-dev` | 编译运行 C 探针：`int fd = open("/tmp", O_TMPFILE\|O_RDWR, 0600); int r = linkat(fd, "", AT_FDCWD, "/tmp/otmp_empty_out", AT_EMPTY_PATH); printf("ret=%d errno=%d\n", r, errno);` 测后 `rm -f /tmp/test_otmp* /tmp/otmp_empty_out` | 验证 `syscall/enter.c:60-61` 对 `oldpath == ""` 跳过翻译导致 `link2symlink.c:603` 报 `-ENOENT`（`cargo`/`uv` 常用原子写路径）。**2026-12-14 真机实测（Android 17）**：`O_TMPFILE` + `linkat(AT_EMPTY_PATH)` 报 `ENOENT` 已实锤。 |
| **GAP-09** | L2 | `link2symlink` 极限路径长度 (`4081..4090`) 与超高硬链接计数 (`>999` / `>9999`) | 测试目录 `/tmp/antty-gap09`（测后 `rm -rf`） | 1. 构造总宿主机绝对路径达 `4081..4086` 字节的文件调用 `ln`；<br>2. 用 `perl` 在同目录对同一文件建 `1005` 次（再试 `10005` 次如空间允许）硬链接，检查最后链接与原文件 `cat` 完整性及 `nlink`，测后 `rm -rf /tmp/antty-gap09`。 | 观测 `link2symlink.c:96` (`+5` 未计 `.0002` 总 14B)、`L116`（同目录中间名限 1000 次）、`L140-144`（`%04d` >9999 回绕删文件）边界错误表现。 |
| **GAP-10** | L2 | 审批队列 `ApprovalCenter.KEEP_RESULTS (256)` 溢出淘汰测试 | 测试机（测完强杀重启 App 清空队列） | 循环发 260 条异步请求：`first_out=$(ANTTY_WAIT=0 su -c 'echo first' 2>&1); first_id=$(echo "$first_out" \| sed -n 's/.*#\([0-9]*\).*/\1/p'); for i in $(seq 1 259); do ANTTY_WAIT=0 su -c "echo q_$i" >/dev/null 2>&1; done; antty wait "$first_id"; echo rc=$?` → **测后执行**：`adb -P 5039 shell am force-stop dev.antty` 重置内存队列 | 超过 256 条后最旧请求 `first_id` 被静默淘汰，`antty wait "$first_id"` 返回 `unknown_request (77)`（`ApprovalCenter.kt:90-96, 225`）。 |
| **GAP-11** | L0 | 非登录 / 非交互 `bash -c` 与 `/bin/sh` 环境差异（Agent 执行器场景） | 离线开箱 | `bash -c 'echo "PS1=[$PS1]"; type command_not_found_handle 2>&1; nonexistent_cmd_xyz 2>&1; echo rc=$?'`；及 `/bin/sh -c 'nonexistent_cmd_xyz 2>&1; echo rc=$?'` | 两者均不加载 `/etc/profile.d/antty.sh`：`PS1` 为空、无中文包名提示、均返回 `127`；确认以非 TTY 方式调用 `su` 不阻塞等待。 |
| **GAP-12** | L2 | 16 KB 页设备上新装 / 自编及 4 KB 对齐第三方 ELF 映射测试 | **16 KB 页真机** + `gcc` | 1. 在 16 KB 页真机容器内运行 `apt` 新装 `file`/`jq`/`git` 并执行；<br>2. 用 `gcc -Wl,-z,max-page-size=4096`（与默认 `-z,max-page-size=16384` 对照）编译静态 ELF 在 `/tmp/t4k` 执行，测后 `rm -f /tmp/t4k*`。 | 验证 `libproot_loader.so` (`loader.c` + `execve/enter.c`) 按 `sysconf(_SC_PAGE_SIZE)` 动态映射第三方 guest ELF 是否受 4 KB 段合并影响。 |
| **GAP-13** | L1 | `EnvDoctor` 扫描-加锁竞态、备份积累与二次修复幂等性 | debug 包 + `gcc` | 1. 后台跑 `apt install -y jq` 同时冷启/切入设置页点「重新检查」验证 `doctorLock` 与 `dpkg` 锁竞争不崩溃；<br>2. 连续构造 2 次 `.dpkg-tmp` 修复，检查 `/var/backups/antty-repair/` 每次生成独立时间戳目录且不清理旧备份，二次检查回归「正常」；测后清理测试备份。 | 无竞态异常退出，重复修复幂等；记录 `/var/backups/antty-repair/` 长期占用膨胀需人工或策略清理。 |
| **GAP-14** | L1 | 环境内安装 `sudo` 及其在 PRoot `-0` + `nosuid` 下的退化边界 | 联网（测后 `apt purge -y sudo` 还原） | `apt update && apt install -y sudo && ls -l /usr/bin/sudo && sudo -u nobody id 2>&1; sudo -l 2>&1; apt purge -y sudo` | `sudo` 虽可在 PRoot 假 root 下切假 UID (`nobody`)，但因宿主 `nosuid` + `no_new_privs` 永远无法突破宿主权限拿到真 root，也不能触发宿主 `su` 桥接。 |

### 2.6 MCP（`MCP-01` ~ `MCP-16`）

> 4A：antty 自己的 MCP 服务器（`antty mcp` 只是 stdio ↔ 桥接的管道，协议在 App 的 `bridge/mcp/` 里实现）；4B：环境里跑第三方 MCP 服务器，只做兼容测试和文档。
> 桌面上已有的覆盖：`McpServerTest`（JVM，分帧、两种握手、pending → approval_wait、拒绝 77、cancelled 不消耗、任务、路径不越界、64 KiB 截断）、`McpClientScriptTest`（`tools/mcp/mcp-client.py` 对着 JVM 里的服务器）、`tools/mcp/relay-test.py`（gcc 编的宿主版 antty 对着假桥接）。下面是要在真机上过的。
> 客户端脚本：把 `tools/mcp/mcp-client.py` 放进环境（push 到 `/data/local/tmp` 后 `run-as` 拷进 rootfs 的 `/root`），在 antty 的终端里跑（要会话的 `ANTTY_BRIDGE` / `ANTTY_TOKEN`）。

| 编号 | 级别 | 测试目的 | 前置条件 | 执行命令与步骤 | 预期结果与判定标准 |
|---|---|---|---|---|---|
| **MCP-01** | L1 | modern 握手 + 工具列表 + 批准后执行 | 有特权来源（root 或 Shizuku） | `python3 ~/mcp-client.py`，卡片出现后点「允许一次」 | 标准错误依次打出 tools（7 个）、bridge_info（`user_language` 和 App 语言一致、来源一行和 `antty info` 一样）、android_shell 的 pending → done；退出码 0，最后一行摘要里 `stdout` 是机型。卡片上的命令是 `adb shell getprop ro.product.model`（和 CLI 同一条）。 |
| **MCP-02** | L1 | legacy 客户端（initialize） | 同上 | `python3 ~/mcp-client.py --legacy` | 摘要里 `protocolVersion` 是 `2025-11-25`；结果没有 `resultType`。 |
| **MCP-03** | L1 | 拒绝和超时 | 同上 | `python3 ~/mcp-client.py --shell id --tries 1` 点「拒绝」；再跑一次不点，等审批超时（设置里先改成 30 秒，测后改回 300） | 拒绝：`status=denied`、`exit=77`、`reason=user_denied`、`isError=true`，宿主上没执行；超时：`reason=timeout`。 |
| **MCP-04** | L1 | pending 后再 approval_wait（Agent 不等） | 同上 | `python3 ~/mcp-client.py --wait 0`，看到 pending 后过 10 秒再点「允许一次」 | 第一次 `status=pending`、`exit=75`、带 `request_id` 和 `expires_in_seconds`；之后的 approval_wait 拿到 done。同一个编号再 approval_wait 一次是 `unknown_request`。 |
| **MCP-05** | L1 | notifications/cancelled 不消耗请求 | 同上 | `python3 ~/mcp-client.py --cancel`（2 秒后发 cancelled），卡片还在时点「允许一次」 | 取消后卡片不消失；接着的同一条调用接回同一张卡片（只有一张），批准后 done。 |
| **MCP-06** | L1 | progress 通知 | 同上 | `python3 ~/mcp-client.py --wait 30`，等 25 秒再批准 | 等待期间约每 10 秒一行 `progress: Waiting for the user's approval…`。 |
| **MCP-07** | L1 | tasks 扩展 | 同上 | `python3 ~/mcp-client.py --tasks`，等几秒再批准；再跑 `--tasks --task-cancel` | 第一次：返回任务（`ttlMs` ≈ 剩余审批时间，`pollIntervalMs` 2000），批准前 `tasks/get` 是 `working`，之后 `completed` 带结果；`--task-cancel`：卡片立刻消失，任务 `cancelled`，通知也消失。拒绝时任务 `failed`，`error.code` 是 -31077、`error.data.exit` 77。 |
| **MCP-08** | L1 | android_root 每次都问、不能记住 | 有 root 来源 | `python3 ~/mcp-client.py --root` | android_root 的卡片没有「允许并记住」；结果 `stdout` 含 `uid=0`。 |
| **MCP-09** | L1 | 记住的授权两边通用 | 同上 | 终端里 `adb shell getprop ro.product.model` 选「允许并记住（本会话）」，再在同一会话跑 `python3 ~/mcp-client.py` | MCP 那边不弹卡片直接 done；`bridge_info` 的 `remembered.session` 里有这一条。 |
| **MCP-10** | L1 | push / pull / install 的环境路径 | 同上，准备 `~/t.bin`（20 MB）和只有 manifest 的测试 APK | 用 MCP 客户端（或 Claude Code）调 `android_push {local_path:"~/t.bin", device_path:"/data/local/tmp/"}`、`android_pull {device_path:"/data/local/tmp/t.bin", local_path:"/tmp"}`、`android_install {apk_path:"~/test.apk"}` | 三者都要批准；pull 回来的 SHA-256 一致，批准前 `/tmp` 里没有文件、失败时不留 `.antty-pull-mcp-*`；install 卡片显示大小；`local_path` 是 `/proc/...`、`/.antty/...`、相对路径时直接 `usage`，不弹卡片；`~/link -> /data/data/dev.antty/files/private/bridge.json` 这种链接在环境根里解析（`no_such_file`），不会读到 App 私有文件。 |
| **MCP-11** | L1 | 64 KiB 截断 | 同上 | `android_shell {command:"yes a \| head -c 200000"}` | `stdout` 只有 65536 字节，`stdout_truncated=true`、`stdout_bytes=200000`，`message` 提示重定向到文件再 android_pull。 |
| **MCP-12** | L1 | 令牌和会话归属 | 开两个会话 A、B | 1. `env -u ANTTY_TOKEN antty mcp </dev/null`；2. 在 B 里用 A 的令牌（A 里 `echo $ANTTY_TOKEN`，B 里 `ANTTY_TOKEN=<A 的> python3 ~/mcp-client.py --wait 0`），再在 B 里用自己的令牌 approval_wait 那个编号；3. 关掉 A 后在 B 里重放 A 的令牌 | 1 直接 69 并在标准错误说明；2 卡片上显示的是会话 A，B 的 approval_wait 是 `unknown_request`；3 `antty mcp` 报「the app closed the connection」并退出 69。 |
| **MCP-13** | L2 | 真 Agent：Claude Code / Codex | 已按 AGT-15 装好、已登录 | `antty mcp --print-config claude` 照着执行；Codex 把 `--print-config codex` 的片段贴进 `~/.codex/config.toml`；让 Agent 调 `android_shell` 跑 `getprop ro.build.version.release` | Agent 看到 7 个工具；pending 时会调 approval_wait；Codex 的 `env_vars` 生效（不加时 `antty mcp` 报 ANTTY_TOKEN 未设置、69）。客户端设成自动批准工具调用时，仍然要在 antty 的卡片上点。 |
| **MCP-14** | L1 | 4B：npx / uvx 起的 stdio 服务器 | `apt install -y nodejs npm`；`curl -LsSf https://astral.sh/uv/install.sh \| sh` | `npx -y @modelcontextprotocol/server-filesystem /tmp` 和 `uvx mcp-server-fetch` 分别配给 Claude Code（或用 `mcp-client.py --command '<命令>'` 只跑握手和 tools/list） | 都能起来并列出工具；uv 下载的是 aarch64 glibc 的 Python；失败时记录报错（多半是 proot 的已知限制，见 `antty doctor`）。 |
| **MCP-15** | L1 | 4B：本机 HTTP 服务器和手机共用网络 | 同上 | 环境里起一个监听 `127.0.0.1:8931` 的 HTTP MCP 服务器（例如 `npx -y @playwright/mcp --port 8931`，或 `python3 -m http.server 8931` 代替），在手机浏览器里打开 `http://127.0.0.1:8931/` | 手机上别的 App 能连上：确认 AGENTS.md 的「MCP (optional)」一节写了「要么带认证，要么用 stdio」。 |
| **MCP-16** | L2 | 4B：要浏览器 / Docker 的服务器 | 同上 | `npx -y @playwright/mcp` 配 `--browser chromium --no-sandbox`（Chromium arm64 能装上的话）；Docker 类的服务器 | Playwright 尽力：记录要 `--no-sandbox`、缺的库、能否截图；Docker 不支持（环境里没有 Docker），写明即可。 |

---

## 5. 第三部分：需要产品 / 架构拍板的开放问题清单

1. **[P0] `RootfsInstaller` `installed-version` 缺失销毁 `/root` 与升级静默清空系统层（`BUG-P0-01` / `BUG-P0-02`）**
   - **现状问题**：`installed-version` 缺失/为空时 `homeDestination` 返回 `null` 直接删掉旧 `/root`；同发行版升级 `BUNDLED_VERSION` 静默删除全部 `apt` 装过的包及 `/usr/local`、`/etc`、`/var`。
   - **备选方案**：(A) 当 `installed-version` 缺失但 `rootfs/root` 非空时兜底按同发行版保留（或移至 `~/unknown-home`）；升级前弹窗确认并在 `/root/antty-upgraded-packages.txt` 自动导出原 `dpkg` 手动安装包清单。(B) 进一步把用户持久化数据与发行版包解耦，或提供一键重装脚本。
   - **推荐意见**：**立即采用方案 A**，作为下个提交的最高优先级安全修复，杜绝用户数据被静默抹除。

2. **[P0] Debian slim 最小底座缺口：`ca-certificates`、`netbase` 与「打开配置文件」编辑器（`BUG-P0-06` / `BUG-P0-11` / `BUG-P1-09`）**
   - **现状问题**：裸机缺 `ca-certificates` 阻塞所有现代 Agent HTTPS API、缺 `netbase` 影响语言标准库服务名解析、缺 `vi`/`nano`/`less` 导致设置页「打开配置文件」与 `zless` 开箱即崩。
   - **备选方案**：(A) 保持官方 slim 镜像零改包，但在首次联网引导 / 设置页提供「一键安装基础工具（`ca-certificates netbase nano less curl`）」按钮，且「打开配置文件」无编辑器时改用内嵌 JSON 编辑页或弹窗引导安装。(B) 在打包/构建期直接向 rootfs 补入 `ca-certificates` 与 `netbase`（<1 MB）及极简编辑器 `nano-tiny`。
   - **推荐意见**：**`ca-certificates` + `netbase` 走方案 B（或首启可选补装）**，同时在设置页为「打开配置文件」补齐**方案 A 的降级弹窗/内嵌编辑器**，避免无网或新手开箱即撞 `command not found`。

3. **[P0] `/etc/resolv.conf` 动态同步宿主 DNS 与代理透传（`BUG-P0-05`）**
   - **现状问题**：静态写死 `1.1.1.1`/`8.8.8.8`，屏蔽公共 DNS 的内网/运营商、严格私有 DNS (DoT)、VPN Split-DNS 与纯 IPv6+DNS64 网络下全部断网。
   - **备选方案**：(A) 每次 `SessionManager.prepare()` 经 `ConnectivityManager.getLinkProperties(activeNetwork)?.dnsServers` 读取宿主实时 DNS（无值再回退 `1.1.1.1`/`8.8.8.8`），并同步检测系统 HTTP 代理提示或注入 `HTTP_PROXY`/`HTTPS_PROXY`。(B) 配合后续只读 rootfs 规划改用 `-b` 外部生成文件绑定 `/etc/resolv.conf`。
   - **推荐意见**：**先落地动态写入（方案 A）**，预留 `-b` 绑定挂载接口（方案 B）给解耦重构。

4. **[P0] 16 KB 内存页合规与经典引擎 (`libtermux.so`) 退场节奏（`BUG-P0-07`）**
   - **现状问题**：`libtermux.so` 仅 4 KB 对齐且 `R E`/`RW` 同页冲突，而默认引擎仍是 `Engine.CLASSIC`。
   - **备选方案**：(A) 修完新引擎全部 P0/P1 阻断缺陷并通过本测试计划后直接切换默认引擎并移除 Termux 依赖。(B) 短期自行重编 16 KB 对齐版 `libtermux.so`。
   - **推荐意见**：**选方案 A**，把精力集中在新引擎阶段 2/3 收尾（`pty.rs` 清 `IXON`、`⇧` 锁回车、`WRITE_PTY` 回调、`SelectionOverlay` 与无障碍）后一次性退场 Termux，避免维护重编成本。

5. **[P0] 新引擎键盘行为：`⇧` 锁定下 `↵`/`ESC` 修复与 `Ctrl+I/M/[` 的 `fixterms` 兼容策略（`BUG-P0-10`）**
   - **现状问题**：`AnttyKeyboard.kt:145` 给 `ENTER`/`ESCAPE` 带 `shiftMeta()` 导致锁定大写时按回车/ESC 失效；`libghostty-vt` 对 `Ctrl+I/M/[` 发 CSI u，破坏传统 CLI/Vim 习惯。
   - **备选方案**：(A) 立即修改 `AnttyKeyboard` 对 `ENTER`/`ESCAPE`/`DEL` 不携带 `⇧` 锁定状态；对于 `Ctrl+I/M/[`，在未协商 Kitty 键盘协议时回退传统 `\t`/`\r`/`\x1b`（或设置页提供开关）。(B) 保持纯 `fixterms` 要求用户改用内置独立 `TAB`/`ESC` 键。
   - **推荐意见**：**选方案 A**（`⇧` 锁定绝不可破坏回车/ESC；`Ctrl+I/M/[` 在未开启增强键盘协议时默认走传统控制字符）。

6. **[P0] 非 Root 设备 Android 12+ Phantom Process Killer (32 子进程上限) 应对方案（`BUG-P0-08`）**
   - **现状问题**：非 Root 用户无法用 `su` 修改 `max_phantom_processes`，并发编译或开多 Agent 极易撞 32 上限被杀 `proot` 闪退。
   - **备选方案**：(A) 在设置页 / `EnvDoctor` 识别 Android 12+ 后展示「停用子进程限制（开发者选项）」图文引导，并在 `~/AGENTS.md` 默认提示 `CARGO_BUILD_JOBS=2`/`MAKEFLAGS=-j2`/`GOMAXPROCS=2`。(B) 等 `adb` 无线调试桥接完成后提供一键解除开关。
   - **推荐意见**：**立即做方案 A**，待 `adb` 桥接落地后叠加方案 B。

7. **[P1] 容器同 UID 安全边界（`prctl(PR_SET_DUMPABLE, 0)`、`process_vm_readv/writev` 与 `SO_PEERCRED`）（`BUG-P0-03` / `BUG-P0-12`）**
   - **现状问题**：容器多会话同 UID 可互相读取 `/proc/<pid>/environ` 窃取 `ANTTY_TOKEN` 并能对 `proot` 调 `process_vm_writev`；`ssh-agent`/`tmux` 因 `SO_PEERCRED` 暴露真 UID (`10xxx`) 拒连。
   - **备选方案**：(A) 最小成本加固：`proot` 自身设 `PR_SET_DUMPABLE=0` 并在 `seccomp.c`/`enter.c` 屏蔽跨进程 `process_vm_readv/writev`；文档明确“不要对 `dev.antty` 永久免确认授权 KernelSU”；对 `SO_PEERCRED` 评估在 PRoot `getsockopt` 做 `-0` 伪装还是提醒用 TCP/替代方案。(B) 为每个会话做独立隔离 UID（Android App 单进程架构不可行）。
   - **推荐意见**：**采用方案 A**，立即补 `PR_SET_DUMPABLE=0` 与 `process_vm_*` 过滤，并针对 `ssh-agent`/`tmux` 验证结果拍板是否由 PRoot 伪造 `SO_PEERCRED` 返还 `0`。

8. **[P1] PRoot 稳定性补丁与 `EnvDoctor` 误删/扫描策略（`BUG-P0-04` / `BUG-P1-01` / `BUG-P1-02` / `BUG-P1-05`）**
   - **现状问题**：缺 `PR_clone3` 悬依赖宿主 seccomp；`inherit_extensions` 反转链序致 `深度 2` 硬链接暴露宿主 UID；`link2symlink` 5 处边界缺陷使 `pnpm`/`uv` 易断链；`EnvDoctor` 冷启动全扫 `/root` 且 `Fix.TMP` 无备份直接 `deleteTree`。
   - **备选方案**：(A) PRoot 侧补齐 `proot-0007` (`clone3` `-ENOSYS`) 与 `proot-0008`（固定 `inherit_extensions` 链序、`newfstatat`/`lstat` 仅局部写 `st_nlink`、`AT_EMPTY_PATH`、`AT_SYMLINK_FOLLOW`）；`EnvDoctor` 侧让 `Fix.TMP` 同样先走 `backup()`、冷启动只扫系统目录不自动扫 `/root`（手动点再全扫）、`Fix.DB` 落盘前重检；`AGENTS.md` 指导 `PNPM_PACKAGE_IMPORT_METHOD=copy` 与 `UV_LINK_MODE=copy`。(B) 彻底重写 `link2symlink` 集中存储。
   - **推荐意见**：**优先落地方案 A**，成本低且直击所有高危损坏点。

9. **[P1] 后台保活策略：`WAKE_LOCK` 权限取舍与 `SessionService` 划卡清理（`BUG-P1-07`）**
   - **现状问题**：`AndroidManifest.xml` 声明 `WAKE_LOCK` 却从未持锁；`refresh(0)` 调 `startService` 后台会残留通知；`keepRunning=false` 划卡不清理；`START_STICKY` 重建空转。
   - **备选方案**：(A) 在「会话守护」增加「息屏保持唤醒（WakeLock）」可选开关（仅运行会话期间持有 `PARTIAL_WAKE_LOCK`），将 `refresh(0)` 改为 `stopService()`，重写 `SessionService.onTaskRemoved` 在 `!keepRunning` 时调 `closeAll()`。(B) 删除多余 `WAKE_LOCK` 权限声明仅引导关闭电池优化。
   - **推荐意见**：**修好 `stopService` 与 `onTaskRemoved`（必改）**，并采用方案 A 提供用户可控的 WakeLock 开关。

10. **[P1/P2] 终端体验、桥接 CLI 与代码健壮性细节打磨（`BUG-P1-10~13` / `BUG-P2-01~06`）**
    - **现状问题**：新引擎缺 `OPT_COLOR_SCHEME` (`996n`) / `OPT_SIZE` / `OPT_TERMINFO_NAME` / OSC 52 / `2026` / `1004` / 输入法 `BaseInputConnection(true)` / 物理键盘原始 `deviceId` / `WindowInsetsAnimation` / `antty-pty-kill` `detach()`；双引擎 `TERM` (`xterm-256color` vs `xterm-ghostty`) 与粗体提亮不一致；`antty.c` 提前打印提示、64 报错多打一行、`HostExecutor` 1 MiB 无截断提示且 UTF-8 断字、`adb` 先审后报 69、`EnvDoc.write` 非原子重写、`SandboxDirs.ensure` 漏重建 `dirs.config`、`command_not_found_handle` 包名映射缺漏。
    - **推荐意见**：分两批收尾——(1) 协议与输入链缺陷（`OPT_COLOR_SCHEME`/OSC 52/`1004`/`BaseInputConnection(true)`/`KeyEvent` `deviceId`/`detach()`/`WindowInsetsAnimation`/`SandboxDirs.ensure`）并入新引擎阶段 2/3；(2) `TERM` 暂保持 `xterm-256color`（新引擎保持原色、不强制粗体提亮），同步补齐 `antty.c` 提示时机、`adb` 提前返回 69、`HostExecutor` 截断标记与 UTF-8 对齐、`RootPath.writeFile` 原子 `rename` 及 `command_not_found_handle` 常用包名映射。
