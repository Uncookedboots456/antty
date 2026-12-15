/*
 * antty — 环境里的桥接命令（静态链接，在 Alpine/Debian 里都能跑）。
 *
 *   antty info              查看环境和桥接状态
 *   antty su [参数...]       通过宿主的 su 执行（需要用户批准）
 *   antty adb [参数...]      通过 adb 桥接执行（第一版未实现）
 *   antty wait <编号>        等待某个审批请求的结果
 *   antty doctor            检查当前环境的已知问题（只读，不要审批；检查由 App 做）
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
 * 等待中被 Ctrl-C 或被杀掉不会作废请求：App 发现连接断了就停止等待，之后还能 antty wait 同一个编号；
 * 命令已经在宿主上跑了的话，App 会结束它。
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
#include <errno.h>
#include <fcntl.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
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
	char *status, *text;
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

/* 把 data 发出去，0 / 1 / 2 用 SCM_RIGHTS 挂在第一段上（App 读到第一个字节时拿到 fd） */
static void send_with_stdio(int fd, const char *data, size_t total) {
	char ctl[CMSG_SPACE(3 * sizeof(int))];
	memset(ctl, 0, sizeof ctl);
	struct iovec io = { (void *)data, total };
	struct msghdr m = { .msg_iov = &io, .msg_iovlen = 1, .msg_control = ctl, .msg_controllen = sizeof ctl };
	struct cmsghdr *h = CMSG_FIRSTHDR(&m);
	h->cmsg_level = SOL_SOCKET;
	h->cmsg_type = SCM_RIGHTS;
	h->cmsg_len = CMSG_LEN(3 * sizeof(int));
	int fds[3] = { 0, 1, 2 };
	memcpy(CMSG_DATA(h), fds, sizeof fds);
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

static void usage(FILE *f) {
	fputs("Usage:\n"
	      "  antty info            show environment and bridge status\n"
	      "  antty su [args...]    run through the host su (needs approval), e.g. antty su -c 'id'\n"
	      "  antty adb [args...]   run through the adb bridge (not implemented yet)\n"
	      "  antty wait <number>   wait for an approval result\n"
	      "  antty doctor          check this environment for known problems (no approval needed)\n"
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
		line = build("run", cmd, argc - 2, argv + 2, should_wait(), -1);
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
	reply_t r;
	if (parse_reply(raw, &r) != 0) { fprintf(stderr, "antty: cannot parse the app's reply\n"); return EXIT_UNAVAILABLE; }
	if (json) {
		fflush(stdout);
		printf("%s\n", raw);
		return r.has_exit ? (int)r.exit_code : EXIT_UNAVAILABLE;
	}
	return report(&r);
}
