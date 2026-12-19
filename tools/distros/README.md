# 发行版目录（签名）

App 的「设置 › 环境与插件 › 新建 › 发行版目录」读一份 minisign 签名的 `distros.json`
（固定地址 `https://github.com/Uncookedboots456/antty/releases/latest/download/distros.json` 和同名 `.minisig`），
取不到时用 APK 里 `app/src/main/assets/catalog/` 的签名副本；两份都验过时取 `serial` 大的（网上那份比内置的旧 = 回滚，不用）。
受信公钥钉在 `Catalog.TRUSTED_KEYS`（`app/src/main/java/dev/antty/sandbox/Catalog.kt`：当前的 `PUBLIC_KEY` + 换钥期间的 `NEXT_KEY`），
验证在 Rust（`native/crates/antty-sign` 的 `verify_any`，按签名里的 key id 挑公钥）。

## 文件

- `catalog.lock.json`：`serial`（目录版本号，手动递增）、`nextKey`（换钥期间预告的下一把公钥，平时 `null`），
  每个发行版钉 URL、大小、SHA-256（官方来源写在 `official`，pin 之后要人核对）。
- `build-catalog.py`：`pin`（下载并填 size / sha256）、`bump`（serial 加一）、`build [--key 私钥]`（核对锁、写 `distros.json`、签名、复制一份进 assets）、
  `verify [--key 私钥]`。`build` 拒绝 serial 比已有 `distros.json` 小的（回滚），也拒绝 serial 没变但内容变了的（忘了 bump）；内容不变时重跑结果逐字节相同。
- `minisign.py`：不依赖 minisign 程序的签名工具（python3 + openssl 3）。
- `distros.json`、`distros.json.minisig`：生成物，提交进库，发布时当 Release 文件用。

## 密钥

私钥 `~/.config/antty-signing/antty-catalog.key.pem`（openssl 的 Ed25519 PEM，权限 600，**绝不入库**）。
`minisign.py pubkey <路径>` 打印公钥（第一行，RW 开头）、key id 和公钥的 SHA-256 指纹。

## 换钥

App 接受 `TRUSTED_KEYS` 里任何一把签的目录；验网上那份时还认内置副本里 `nextKey` 预告的那把（内置副本由受信钥签，等于老钥担保新钥）。
网上那份自己写的 `nextKey` 不算数。这样只钉了老钥的旧版 App，只要内置副本预告过，换钥之后也还能用新目录。

计划内换钥（老钥没泄露）：

1. `minisign.py init <新路径>` 生成新钥，`minisign.py pubkey <新路径>` 取公钥；新私钥照老钥的做法加密备份。
2. 把新公钥写进 `catalog.lock.json` 的 `nextKey` 和 `Catalog.NEXT_KEY`；`bump`，`build`（仍用老钥签），提交，发新版 App，再按下面「发布」把目录传上去。
3. 等大多数用户升级到带预告的版本（内置副本有 `nextKey`），再 `bump`，`build --key <新路径>`（改用新钥签），发布。
   这时旧版 App（只有老钥 + 内置副本预告）和新版 App（`NEXT_KEY`）都接受。
4. 下一版 App：`PUBLIC_KEY` 换成新钥，`NEXT_KEY` 改回 `null`，`catalog.lock.json` 的 `nextKey` 改回 `null`，`bump` + `build --key <新路径>`。
   老私钥销毁。没升级到第 2 步版本的 App 只认老钥，会退回它自己的内置副本。

老钥泄露了：泄露的钥能签出任何目录（包括预告别的钥），只能尽快发新版 App 把它从 `TRUSTED_KEYS` 里去掉
（`PUBLIC_KEY` 直接换新钥、`NEXT_KEY = null`），用新钥 `bump` + `build --key` 发布。没升级的 App 在升级前仍信老钥。

## 加一个发行版

1. 在 `catalog.lock.json` 加一项（id、name、os、version、url、official、format、strip、packageManager，size 和 sha256 留 0 / 空）。
2. `./build-catalog.py pin <id>`，对照官方校验和（`official` 里的地址）核对后再提交。
3. 只收 aarch64、版本固定的文件（不要 `latest` 这种会变的链接；Arch Linux ARM 只有 latest，所以暂时没收）。

## 发布（不要自动发）

1. 内容有变时先 `./build-catalog.py bump`，再 `./build-catalog.py build`，会重新生成 `distros.json`（`serial` 取自锁）、`.minisig` 和 assets 里的副本。
2. 提交这三个文件。
3. 到 GitHub 的 Releases 里，在最新的正式 release（不是 pre-release，`latest` 才指它）上传 `distros.json` 和 `distros.json.minisig`
   （网页上编辑 release 拖进去，或 `gh release upload <tag> tools/distros/distros.json tools/distros/distros.json.minisig --clobber`）。
4. 下载回来用 `tools/minisign-verify.py <公钥> distros.json` 验一遍。
