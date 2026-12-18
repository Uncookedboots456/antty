# 发行版目录（签名）

App 的「设置 › 环境与插件 › 新建 › 发行版目录」读一份 minisign 签名的 `distros.json`
（固定地址 `https://github.com/Uncookedboots456/antty/releases/latest/download/distros.json` 和同名 `.minisig`），
取不到时用 APK 里 `app/src/main/assets/catalog/` 的签名副本；两份都验过时取 `serial` 大的。
公钥钉在 `Catalog.PUBLIC_KEY`（`app/src/main/java/dev/antty/sandbox/Catalog.kt`），验证在 Rust（`native/crates/antty-sign`）。

## 文件

- `catalog.lock.json`：每个发行版钉 URL、大小、SHA-256（官方来源写在 `official`，pin 之后要人核对）。
- `build-catalog.py`：`pin`（下载并填 size / sha256）、`build`（核对锁、写 `distros.json`、签名、复制一份进 assets）、`verify`。
- `minisign.py`：不依赖 minisign 程序的签名工具（python3 + openssl 3）。
- `distros.json`、`distros.json.minisig`：生成物，提交进库，发布时当 Release 文件用。

## 密钥

私钥 `~/.config/antty-signing/antty-catalog.key.pem`（openssl 的 Ed25519 PEM，权限 600，**绝不入库**）。
丢了或泄露了：`minisign.py init <新路径>` 生成新的，用 `minisign.py pubkey <路径>` 取公钥，
改 `Catalog.PUBLIC_KEY` 发新版 App（老版本只认老公钥，换钥后新目录老版本验不过，会退回内置副本）。
`minisign.py pubkey` 同时打印 key id 和公钥的 SHA-256 指纹。

## 加一个发行版

1. 在 `catalog.lock.json` 加一项（id、name、os、version、url、official、format、strip、packageManager，size 和 sha256 留 0 / 空）。
2. `./build-catalog.py pin <id>`，对照官方校验和（`official` 里的地址）核对后再提交。
3. 只收 aarch64、版本固定的文件（不要 `latest` 这种会变的链接；Arch Linux ARM 只有 latest，所以暂时没收）。

## 发布（不要自动发）

1. `./build-catalog.py build`，会重新生成 `distros.json`（`serial` 取当前时间）、`.minisig` 和 assets 里的副本。
2. 提交这三个文件。
3. 到 GitHub 的 Releases 里，在最新的正式 release（不是 pre-release，`latest` 才指它）上传 `distros.json` 和 `distros.json.minisig`
   （网页上编辑 release 拖进去，或 `gh release upload <tag> tools/distros/distros.json tools/distros/distros.json.minisig --clobber`）。
4. 下载回来用 `tools/minisign-verify.py <公钥> distros.json` 验一遍。
