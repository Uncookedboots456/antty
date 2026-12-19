/*
 * antty — 环境里的桥接命令（静态链接，在 Alpine/Debian 里都能跑）。
 *
 *   antty info              查看环境和桥接状态
 *   antty su [参数...]       通过宿主的 su 执行（需要用户批准）
 *   antty adb [参数...]      adb 门面：以 shell 身份（uid 2000）在宿主执行常用子命令（需要用户批准）
 *   antty wait <编号>        等待某个审批请求的结果
 *   antty doctor            检查当前环境的已知问题（只读，不要审批；检查由 App 做）
 *   antty mcp               stdio MCP 服务器：只是标准输入输出 ↔ 桥接的管道，MCP 协议在 App 里实现
 *   antty mcp --print-config claude|codex|json   打印给 Agent 用的配置片段（不改任何配置文件）
 *
 * 环境里的 /.antty/bin/su 和 /.antty/bin/adb（PATH 最前）是转给本命令的小脚本，所以直接敲 su、adb 也会走到这里。
 *
 * 是否阻塞等待：标准输入是终端（人在敲）时默认等待，像 sudo 一样；不是终端（Agent、脚本）时立即返回
 * 「待批准」和编号，退出码 75。设 ANTTY_WAIT=1 / ANTTY_WAIT=0 可以强制。这只影响体验，不影响安全：
 * 两种情况都必须经过同一个审批。
 *
 * 退出码：命令自己的退出码 | 75 待批准 | 77 被拒绝或超时 | 69 不可用 | 64 用法错误
 *
 * 协议 v2（见 App 的 BridgeProtocol.kt）：请求随 SCM_RIGHTS 把本进程的 0 / 1 / 2 交给 App，批准后宿主上的命令
 * 直接读写它们（流式、二进制安全、没有长度上限）。回复里只有机器码和 App 生成的英文说明 text，这里只管打印：
 * status 是 done 时打到标准输出，其余打到标准错误。中途的 waiting 行（在等人批准）打印后接着读。
 * --json 或 ANTTY_FORMAT=json：不打印说明，把最后的回复原样打到标准输出（命令自己的输出在它前面）。
 *
 * adb install / push / pull 的本地文件由这里在环境里打开（路径按环境解析），fd 跟在 0 / 1 / 2 后面一起交过去，
 * 请求里的 files 写明是哪个参数、读还是写。找文件参数的规则要和 App 的 AdbFacade 一致。
 * pull 不直接写目标：先在目标旁边建临时文件 .<名字>.antty-pull-<pid> 交过去，回复是 done 且退出码 0 才改名，
 * 否则删掉（批准之前不碰已有文件）。回复里的 tempFile / destFile 说明要收尾的文件，antty wait 也照着做。
 *
 * 等待中被 Ctrl-C 或被杀掉不会作废请求：App 发现连接断了就停止等待，之后还能 antty wait 同一个编号；
 * 命令已经在宿主上跑了的话，App 会结束它。
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#define EXIT_PENDING 75
#define EXIT_DENIED 77
#define EXIT_UNAVAILABLE 69
#define EXIT_USAGE 64

/* ---------- 可增长的字符串 ---------- */

typedef struct { char *p; size_t n, cap; } buf_t;

static void buf_put(buf_t *b, const char *s, size_t n) {
	if (b->n + n + 1 > b->cap) {
		b->cap = (b->n + n + 1) * 2;
		b->p = realloc(b->p, b->cap);
		if (!b->p) { perror("antty"); exit(1); }
	}
	memcpy(b->p + b->n, s, n);
	b->n += n;
	b->p[b->n] = 0;
}
static void buf_puts(buf_t *b, const char *s) { buf_put(b, s, strlen(s)); }

static void json_str(buf_t *b, const char *s) {
	buf_puts(b, "\"");
	for (const unsigned char *c = (const unsigned char *)s; *c; c++) {
		char esc[8];
		switch (*c) {
		case '"': buf_puts(b, "\\\""); break;
		case '\\': buf_puts(b, "\\\\"); break;
		case '\n': buf_puts(b, "\\n"); break;
		case '\r': buf_puts(b, "\\r"); break;
		case '\t': buf_puts(b, "\\t"); break;
		default:
			if (*c < 0x20) { snprintf(esc, sizeof esc, "\\u%04x", *c); buf_puts(b, esc); }
			else buf_put(b, (const char *)c, 1);
		}
	}
	buf_puts(b, "\"");
}

/* ---------- 只解析回复里用到的扁平 JSON 对象 ---------- */

typedef struct {
	char *status, *text, *temp_file, *dest_file;
	long exit_code;
	int has_exit;
} reply_t;

static void put_utf8(buf_t *b, unsigned cp) {
	char o[4];
	if (cp < 0x80) { o[0] = cp; buf_put(b, o, 1); }
	else if (cp < 0x800) { o[0] = 0xC0 | (cp >> 6); o[1] = 0x80 | (cp & 0x3F); buf_put(b, o, 2); }
	else if (cp < 0x10000) { o[0] = 0xE0 | (cp >> 12); o[1] = 0x80 | ((cp >> 6) & 0x3F); o[2] = 0x80 | (cp & 0x3F); buf_put(b, o, 3); }
	else { o[0] = 0xF0 | (cp >> 18); o[1] = 0x80 | ((cp >> 12) & 0x3F); o[2] = 0x80 | ((cp >> 6) & 0x3F); o[3] = 0x80 | (cp & 0x3F); buf_put(b, o, 4); }
}

static const char *parse_string(const char *p, char **out) {
	buf_t b = {0};
	buf_puts(&b, "");
	p++; /* 跳过开头的引号 */
	while (*p && *p != '"') {
		if (*p == '\\') {
			p++;
			switch (*p) {
			case 'n': buf_puts(&b, "\n"); break;
			case 't': buf_puts(&b, "\t"); break;
			case 'r': buf_puts(&b, "\r"); break;
			case 'b': buf_puts(&b, "\b"); break;
			case 'f': buf_puts(&b, "\f"); break;
			case 'u': {
				unsigned cp = (unsigned)strtoul((char[]){p[1], p[2], p[3], p[4], 0}, NULL, 16);
				p += 4;
				if (cp >= 0xD800 && cp < 0xDC00 && p[1] == '\\' && p[2] == 'u') {
					unsigned lo = (unsigned)strtoul((char[]){p[3], p[4], p[5], p[6], 0}, NULL, 16);
					cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
					p += 6;
				}
				put_utf8(&b, cp);
				break;
			}
			default: buf_put(&b, p, 1);
			}
			if (*p) p++;
		} else {
			buf_put(&b, p, 1);
			p++;
		}
	}
	*out = b.p;
	return *p ? p + 1 : p;
}

static int parse_reply(const char *s, reply_t *r) {
	memset(r, 0, sizeof *r);
	const char *p = strchr(s, '{');
	if (!p) return -1;
	p++;
	while (*p) {
		while (*p == ' ' || *p == ',') p++;
		if (*p == '}' || !*p) break;
		if (*p != '"') return -1;
		char *key;
		p = parse_string(p, &key);
		while (*p == ' ' || *p == ':') p++;
		if (*p == '"') {
			char *val;
			p = parse_string(p, &val);
			if (!strcmp(key, "status")) r->status = val;
			else if (!strcmp(key, "text")) r->text = val;
			else if (!strcmp(key, "tempFile")) r->temp_file = val;
			else if (!strcmp(key, "destFile")) r->dest_file = val;
			else free(val);
		} else {
			char *end;
			long v = strtol(p, &end, 10);
			if (end == p) { /* null / true / false：跳过 */
				while (*p && *p != ',' && *p != '}') p++;
			} else {
				p = end;
				if (!strcmp(key, "exit")) { r->exit_code = v; r->has_exit = 1; }
			}
		}
		free(key);
	}
	return r->status ? 0 : -1;
}

/* ---------- 连接 App ---------- */

/* 随请求交过去的本地文件（adb install / push / pull），跟在 0 / 1 / 2 后面 */
static int file_fd = -1;

/* 把 data 发出去，0 / 1 / 2（和本地文件）用 SCM_RIGHTS 挂在第一段上（App 读到第一个字节时拿到 fd） */
static void send_with_stdio(int fd, const char *data, size_t total) {
	int fds[4] = { 0, 1, 2, file_fd };
	int nfds = file_fd >= 0 ? 4 : 3;
	char ctl[CMSG_SPACE(4 * sizeof(int))];
	memset(ctl, 0, sizeof ctl);
	struct iovec io = { (void *)data, total };
	struct msghdr m = { .msg_iov = &io, .msg_iovlen = 1, .msg_control = ctl, .msg_controllen = CMSG_SPACE(nfds * sizeof(int)) };
	struct cmsghdr *h = CMSG_FIRSTHDR(&m);
	h->cmsg_level = SOL_SOCKET;
	h->cmsg_type = SCM_RIGHTS;
	h->cmsg_len = CMSG_LEN(nfds * sizeof(int));
	memcpy(CMSG_DATA(h), fds, nfds * sizeof(int));
	ssize_t w;
	do w = sendmsg(fd, &m, MSG_NOSIGNAL); while (w < 0 && errno == EINTR);
	if (w < 0) { perror("antty: sendmsg"); exit(EXIT_UNAVAILABLE); }
	size_t off = (size_t)w;
	while (off < total) {
		w = send(fd, data + off, total - off, MSG_NOSIGNAL);
		if (w < 0) { if (errno == EINTR) continue; perror("antty: write"); exit(EXIT_UNAVAILABLE); }
		off += (size_t)w;
	}
}

static int connect_bridge(void) {
	const char *name = getenv("ANTTY_BRIDGE");
	if (!name || !*name) {
		fprintf(stderr, "antty: no bridge found (ANTTY_BRIDGE is not set). This only works inside an antty session.\n");
		exit(EXIT_UNAVAILABLE);
	}
	int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (fd < 0) { perror("antty: socket"); exit(EXIT_UNAVAILABLE); }
	struct sockaddr_un addr;
	memset(&addr, 0, sizeof addr);
	addr.sun_family = AF_UNIX;
	size_t len = strlen(name);
	if (len + 1 > sizeof addr.sun_path) { fprintf(stderr, "antty: bridge name too long\n"); exit(EXIT_UNAVAILABLE); }
	memcpy(addr.sun_path + 1, name, len); /* 抽象命名空间：sun_path[0] = 0 */
	socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + len);
	if (connect(fd, (struct sockaddr *)&addr, alen) < 0) {
		fprintf(stderr, "antty: cannot reach the app (%s). It may have exited.\n", strerror(errno));
		exit(EXIT_UNAVAILABLE);
	}
	return fd;
}

/*
 * 发请求，读回复直到最后一行（不是 waiting 的那行），返回它的原文。
 * waiting 行：不是 JSON 模式时把说明打到标准错误。
 */
static char *request(const char *line, int json) {
	int fd = connect_bridge();
	send_with_stdio(fd, line, strlen(line));
	buf_t in = {0};
	size_t start = 0;
	char chunk[8192];
	for (;;) {
		char *nl;
		while (in.p && (nl = memchr(in.p + start, '\n', in.n - start))) {
			*nl = 0;
			char *cur = in.p + start;
			start = (size_t)(nl - in.p) + 1;
			reply_t r;
			if (parse_reply(cur, &r) == 0 && !strcmp(r.status, "waiting")) {
				if (!json && r.text) fputs(r.text, stderr);
				continue;
			}
			close(fd);
			return cur;
		}
		ssize_t n = read(fd, chunk, sizeof chunk);
		if (n < 0) { if (errno == EINTR) continue; perror("antty: read"); exit(EXIT_UNAVAILABLE); }
		if (n == 0) break;
		buf_put(&in, chunk, (size_t)n);
	}
	fprintf(stderr, "antty: the app did not reply\n");
	exit(EXIT_UNAVAILABLE);
}

/* 本地文件在 argv 里的下标、读写方式；pull 的临时文件和目标（绝对路径） */
static int file_arg = -1;
static const char *file_mode;
static char pull_temp[PATH_MAX], pull_dest[PATH_MAX];

static char *build(const char *method, const char *target, int argc, char **argv, int wait, long id) {
	const char *token = getenv("ANTTY_TOKEN");
	buf_t b = {0};
	buf_puts(&b, "{\"v\":2,\"token\":");
	json_str(&b, token ? token : "");
	buf_puts(&b, ",\"method\":");
	json_str(&b, method);
	if (target) { buf_puts(&b, ",\"target\":"); json_str(&b, target); }
	buf_puts(&b, ",\"argv\":[");
	for (int i = 0; i < argc; i++) { if (i) buf_puts(&b, ","); json_str(&b, argv[i]); }
	buf_puts(&b, "]");
	buf_puts(&b, wait ? ",\"wait\":true" : ",\"wait\":false");
	if (file_arg >= 0) {
		char n[64];
		snprintf(n, sizeof n, ",\"files\":[{\"arg\":%d,\"mode\":", file_arg);
		buf_puts(&b, n);
		json_str(&b, file_mode);
		if (pull_temp[0]) {
			buf_puts(&b, ",\"temp\":"); json_str(&b, pull_temp);
			buf_puts(&b, ",\"dest\":"); json_str(&b, pull_dest);
		}
		buf_puts(&b, "}]");
	}
	if (id >= 0) { char n[32]; snprintf(n, sizeof n, ",\"id\":%ld", id); buf_puts(&b, n); }
	buf_puts(&b, "}\n");
	return b.p;
}

/* ---------- 输出：说明文字都由 App 生成（固定英文），这里只管打印 ---------- */

static int report(const reply_t *r) {
	if (r->text) fputs(r->text, !strcmp(r->status, "done") ? stdout : stderr);
	return r->has_exit ? (int)r->exit_code : EXIT_UNAVAILABLE;
}

static int should_wait(void) {
	const char *w = getenv("ANTTY_WAIT");
	if (w && *w) return strcmp(w, "0") != 0;
	return isatty(STDIN_FILENO);
}

/* ---------- adb 的本地文件 ---------- */

/* Ctrl-C / 被杀时删掉还没改名的 pull 临时文件（只用异步信号安全的调用） */
static void drop_temp(int sig) {
	if (pull_temp[0]) unlink(pull_temp);
	signal(sig, SIG_DFL);
	raise(sig);
}

static void fail(int code, const char *fmt, const char *a, const char *b) {
	fputs("adb: error: ", stderr);
	fprintf(stderr, fmt, a, b);
	fputc('\n', stderr);
	exit(code);
}

static void open_read(char **argv, int idx) {
	int fd = open(argv[idx], O_RDONLY | O_CLOEXEC);
	if (fd < 0) fail(1, "cannot open '%s': %s", argv[idx], strerror(errno));
	struct stat st;
	if (fstat(fd, &st) < 0 || !S_ISREG(st.st_mode))
		fail(EXIT_USAGE, "'%s' is not a regular file%s", argv[idx], S_ISDIR(st.st_mode) ? " (directories are not supported yet)" : "");
	file_fd = fd;
	file_arg = idx;
	file_mode = "r";
}

/* 相对路径接上当前目录，得到绝对路径（antty wait 可能在别的目录里收尾） */
static void absolute(char *out, const char *dir, const char *name) {
	char cwd[PATH_MAX];
	int n;
	if (dir[0] == '/') n = snprintf(out, PATH_MAX, "%s/%s", dir, name);
	else if (getcwd(cwd, sizeof cwd)) n = snprintf(out, PATH_MAX, "%s/%s/%s", cwd, dir, name);
	else n = snprintf(out, PATH_MAX, "%s/%s", dir, name);
	if (n < 0 || n >= PATH_MAX) fail(EXIT_USAGE, "path too long: %s/%s", dir, name);
}

static void open_pull(char **argv, int remote_idx, int local_idx) {
	/* 设备上的文件名：去掉末尾的 / 取最后一段 */
	char remote[PATH_MAX];
	snprintf(remote, sizeof remote, "%s", argv[remote_idx]);
	size_t n = strlen(remote);
	while (n > 1 && remote[n - 1] == '/') remote[--n] = 0;
	const char *base = strrchr(remote, '/') ? strrchr(remote, '/') + 1 : remote;
	if (!*base) fail(EXIT_USAGE, "cannot pull '%s': not a file%s", argv[remote_idx], "");

	/* 目标：给了已有目录就放进去用设备上的名字；给了文件路径就用它；没给就是当前目录 */
	char dir[PATH_MAX], name[PATH_MAX];
	struct stat st;
	if (local_idx < 0) {
		snprintf(dir, sizeof dir, ".");
		snprintf(name, sizeof name, "%s", base);
	} else if (stat(argv[local_idx], &st) == 0 && S_ISDIR(st.st_mode)) {
		snprintf(dir, sizeof dir, "%s", argv[local_idx]);
		snprintf(name, sizeof name, "%s", base);
	} else {
		const char *l = argv[local_idx];
		const char *slash = strrchr(l, '/');
		if (slash) {
			snprintf(dir, sizeof dir, "%.*s", (int)(slash - l == 0 ? 1 : slash - l), l);
			snprintf(name, sizeof name, "%s", slash + 1);
		} else {
			snprintf(dir, sizeof dir, ".");
			snprintf(name, sizeof name, "%s", l);
		}
		if (!*name) fail(EXIT_USAGE, "'%s' is not a file path%s", l, "");
	}
	absolute(pull_dest, dir, name);
	char tmp[PATH_MAX];
	int tn = snprintf(tmp, sizeof tmp, ".%s.antty-pull-%d", name, (int)getpid());
	if (tn < 0 || tn >= (int)sizeof tmp) fail(EXIT_USAGE, "file name too long: %s%s", name, "");
	absolute(pull_temp, dir, tmp);
	int fd = open(pull_temp, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
	if (fd < 0) { pull_temp[0] = 0; fail(1, "cannot create a file in '%s': %s", dir, strerror(errno)); }
	signal(SIGINT, drop_temp);
	signal(SIGTERM, drop_temp);
	signal(SIGHUP, drop_temp);
	file_fd = fd;
	file_arg = local_idx >= 0 ? local_idx : remote_idx;
	file_mode = "w";
}

/* 跳过全局选项找到子命令，install / push / pull 打开本地文件。参数不对时什么都不做，交给 App 报用法错误。 */
static void adb_files(int argc, char **argv) {
	int i = 0;
	while (i < argc && argv[i][0] == '-') {
		const char *a = argv[i];
		i += (!strcmp(a, "-s") || !strcmp(a, "-t") || !strcmp(a, "-H") || !strcmp(a, "-P") || !strcmp(a, "-L")) ? 2 : 1;
	}
	if (i >= argc) return;
	const char *sub = argv[i];
	int first = i + 1, count = argc - first, dashes = 0, positional = -1, npos = 0;
	for (int k = first; k < argc; k++) {
		if (argv[k][0] == '-') dashes++;
		else { npos++; positional = k; }
	}
	if (!strcmp(sub, "install")) {
		if (npos == 1) open_read(argv, positional);
	} else if (!strcmp(sub, "push")) {
		if (count == 2 && !dashes) open_read(argv, first);
	} else if (!strcmp(sub, "pull")) {
		if ((count == 1 || count == 2) && !dashes) open_pull(argv, first, count == 2 ? first + 1 : -1);
	}
}

/* pull 收尾：回复是 done 且退出码 0 时改名，pending 时留着（之后 antty wait 收尾），其余删掉 */
static int finish_pull(const reply_t *r, int code) {
	if (!r->temp_file || !strcmp(r->status, "pending")) return code;
	if (!strcmp(r->status, "done") && r->has_exit && r->exit_code == 0 && r->dest_file) {
		if (rename(r->temp_file, r->dest_file) == 0) return code;
		fprintf(stderr, "adb: error: cannot move the pulled file to '%s': %s\n", r->dest_file, strerror(errno));
		code = 1;
	}
	unlink(r->temp_file);
	return code;
}


/* ---------- antty mcp：stdio ↔ 桥接的管道 ---------- */

/* 写完 n 字节；对方关了（EPIPE 等）返回 -1 */
static int write_all(int fd, const char *p, size_t n) {
	while (n > 0) {
		ssize_t w = write(fd, p, n);
		if (w < 0) { if (errno == EINTR) continue; return -1; }
		p += w;
		n -= (size_t)w;
	}
	return 0;
}

static int send_all(int fd, const char *p, size_t n) {
	while (n > 0) {
		ssize_t w = send(fd, p, n, MSG_NOSIGNAL);
		if (w < 0) { if (errno == EINTR) continue; return -1; }
		p += w;
		n -= (size_t)w;
	}
	return 0;
}

/*
 * 连上桥接，发一行 {"v":2,"token":…,"method":"mcp"}（不带 fd），之后只搬字节：标准输入 → 套接字，套接字 → 标准输出。
 * 标准输入读到 EOF 就把写端半关，App 收尾后关连接，我们读到 EOF 再退出（最后的回复不会丢）。
 * 标准输出只能有 JSON-RPC，说明都打到标准错误。
 */
static int mcp_relay(void) {
	const char *token = getenv("ANTTY_TOKEN");
	if (!token || !*token) {
		fprintf(stderr, "antty mcp: ANTTY_TOKEN is not set. Start the MCP client from an antty session (it must pass ANTTY_BRIDGE and ANTTY_TOKEN through).\n");
		return EXIT_UNAVAILABLE;
	}
	int fd = connect_bridge();
	buf_t b = {0};
	buf_puts(&b, "{\"v\":2,\"token\":");
	json_str(&b, token);
	buf_puts(&b, ",\"method\":\"mcp\"}\n");
	if (send_all(fd, b.p, b.n) < 0) { perror("antty mcp: send"); return EXIT_UNAVAILABLE; }
	free(b.p);
	signal(SIGPIPE, SIG_IGN);

	char chunk[65536];
	/* got：App 回过东西；sent：客户端发过东西。发了请求却一个字节都没收到就断了，也是令牌失效（App 一开始就关了连接） */
	int in_open = 1, got = 0, sent = 0;
	for (;;) {
		struct pollfd p[2] = { { fd, POLLIN, 0 }, { STDIN_FILENO, POLLIN, 0 } };
		int n = poll(p, in_open ? 2 : 1, -1);
		if (n < 0) { if (errno == EINTR) continue; perror("antty mcp: poll"); return EXIT_UNAVAILABLE; }
		if (p[0].revents & (POLLIN | POLLHUP | POLLERR)) {
			ssize_t r = read(fd, chunk, sizeof chunk);
			if (r < 0 && errno == EINTR) continue;
			if (r <= 0) break;
			got = 1;
			if (write_all(STDOUT_FILENO, chunk, (size_t)r) < 0) return 0; /* 客户端不读了 */
		}
		if (in_open && (p[1].revents & (POLLIN | POLLHUP | POLLERR))) {
			ssize_t r = read(STDIN_FILENO, chunk, sizeof chunk);
			if (r < 0 && errno == EINTR) continue;
			if (r <= 0) {
				in_open = 0;
				shutdown(fd, SHUT_WR);
			} else if (send_all(fd, chunk, (size_t)r) < 0) {
				break;
			} else {
				sent = 1;
			}
		}
	}
	if (!got && (in_open || sent)) {
		fprintf(stderr, "antty mcp: the app closed the connection. This session's bridge token may no longer be valid; start the MCP client again from an open antty session.\n");
		return EXIT_UNAVAILABLE;
	}
	return 0;
}

static int mcp_print_config(const char *kind) {
	const char *bin = "/.antty/bin/antty";
	if (!strcmp(kind, "claude")) {
		printf("# Claude Code: run this once inside the antty environment\n"
		       "claude mcp add antty -- %s mcp\n", bin);
	} else if (!strcmp(kind, "codex")) {
		printf("# Codex: add to ~/.codex/config.toml\n"
		       "# Codex passes only a few environment variables to MCP servers; env_vars forwards antty's bridge variables.\n"
		       "[mcp_servers.antty]\n"
		       "command = \"%s\"\n"
		       "args = [\"mcp\"]\n"
		       "env_vars = [\"ANTTY_BRIDGE\", \"ANTTY_TOKEN\", \"ANTTY_SESSION\", \"ANTTY_ENV\", \"ANTTY_USER_LANG\"]\n"
		       "# approval waits are 45 s by default (wait_seconds up to 120); keep the tool timeout above that\n"
		       "tool_timeout_sec = 150\n", bin);
	} else if (!strcmp(kind, "json")) {
		printf("{\n  \"mcpServers\": {\n    \"antty\": {\n      \"command\": \"%s\",\n      \"args\": [\"mcp\"]\n    }\n  }\n}\n", bin);
	} else {
		fprintf(stderr, "antty mcp: --print-config takes claude, codex or json\n");
		return EXIT_USAGE;
	}
	fputs("# The server inherits ANTTY_BRIDGE and ANTTY_TOKEN from the antty session the client was started in.\n"
	      "# Approvals still happen only in the antty app; a \"pending\" result means: call the approval_wait tool.\n",
	      !strcmp(kind, "json") ? stderr : stdout);
	return 0;
}

static void usage(FILE *f) {
	fputs("Usage:\n"
	      "  antty info            show environment and bridge status\n"
	      "  antty su [args...]    run through the host su (needs approval), e.g. antty su -c 'id'\n"
	      "  antty adb [args...]   adb facade, runs on this device as the shell user (needs approval); antty adb help\n"
	      "  antty wait <number>   wait for an approval result\n"
	      "  antty doctor          check this environment for known problems (no approval needed)\n"
	      "  antty mcp             MCP server over stdio (tools: android_shell, android_root, ...; same approvals)\n"
	      "  antty mcp --print-config claude|codex|json   print a config snippet for an agent (changes nothing)\n"
	      "Option: --json  print the app's reply as JSON on stdout (antty --json <command>, antty doctor --json, or ANTTY_FORMAT=json)\n"
	      "Exit codes: the command's own | 75 pending approval | 77 denied or timed out | 69 unavailable | 64 usage error\n"
	      "See ~/AGENTS.md for the environment guide\n", f);
}

/* 0 / 1 / 2 缺了（被调用方关掉）时补上 /dev/null：SCM_RIGHTS 发无效 fd 会失败，宿主上的命令也需要它们 */
static void ensure_stdio(void) {
	for (int fd = 0; fd < 3; fd++) {
		if (fcntl(fd, F_GETFD) < 0 && errno == EBADF) {
			int n = open("/dev/null", O_RDWR);
			if (n >= 0 && n != fd) { dup2(n, fd); close(n); }
		}
	}
}

int main(int argc, char **argv) {
	ensure_stdio();
	const char *fmt = getenv("ANTTY_FORMAT");
	int json = fmt && !strcmp(fmt, "json");
	if (argc >= 2 && !strcmp(argv[1], "--json")) { json = 1; argv++; argc--; }
	if (argc < 2 || !strcmp(argv[1], "-h") || !strcmp(argv[1], "--help")) {
		usage(argc < 2 ? stderr : stdout);
		return argc < 2 ? EXIT_USAGE : 0;
	}
	const char *cmd = argv[1];
	char *line;

	if (!strcmp(cmd, "info") || !strcmp(cmd, "doctor")) {
		if (argc > 2 && !strcmp(argv[2], "--json")) { json = 1; argc--; }
		if (argc != 2) { usage(stderr); return EXIT_USAGE; }
		line = build(cmd, NULL, 0, NULL, 0, -1);
	} else if (!strcmp(cmd, "su") || !strcmp(cmd, "adb")) {
		if (!strcmp(cmd, "adb")) adb_files(argc - 2, argv + 2);
		line = build("run", cmd, argc - 2, argv + 2, should_wait(), -1);
	} else if (!strcmp(cmd, "mcp")) {
		if (argc == 2) return mcp_relay();
		if (argc == 4 && !strcmp(argv[2], "--print-config")) return mcp_print_config(argv[3]);
		usage(stderr);
		return EXIT_USAGE;
	} else if (!strcmp(cmd, "wait")) {
		if (argc != 3) { usage(stderr); return EXIT_USAGE; }
		char *end;
		long id = strtol(argv[2], &end, 10);
		if (*end || id <= 0) { fprintf(stderr, "antty: invalid request number: %s\n", argv[2]); return EXIT_USAGE; }
		line = build("wait", NULL, 0, NULL, 1, id);
	} else {
		fprintf(stderr, "antty: unknown command: %s\n", cmd);
		usage(stderr);
		return EXIT_USAGE;
	}

	char *raw = request(line, json);
	if (file_fd >= 0) close(file_fd); /* App 有了自己的副本 */
	reply_t r;
	if (parse_reply(raw, &r) != 0) {
		fprintf(stderr, "antty: cannot parse the app's reply\n");
		if (pull_temp[0]) unlink(pull_temp);
		return EXIT_UNAVAILABLE;
	}
	if (json) {
		fflush(stdout);
		printf("%s\n", raw);
		return finish_pull(&r, r.has_exit ? (int)r.exit_code : EXIT_UNAVAILABLE);
	}
	return finish_pull(&r, report(&r));
}
