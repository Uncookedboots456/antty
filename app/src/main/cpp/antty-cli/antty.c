/*
 * antty — 环境里的桥接命令（静态链接，在 Alpine/Debian 里都能跑）。
 *
 *   antty info              查看环境和桥接状态
 *   antty su [参数...]       通过宿主的 su 执行（需要用户批准）
 *   antty adb [参数...]      通过 adb 桥接执行（第一版未实现）
 *   antty wait <编号>        等待某个审批请求的结果
 *
 * 环境里的 /usr/local/bin/su 和 /usr/local/bin/adb 是转给本命令的小脚本，所以直接敲 su、adb 也会走到这里。
 *
 * 是否阻塞等待：标准输入是终端（人在敲）时默认等待，像 sudo 一样；不是终端（Agent、脚本）时立即返回
 * 「待批准」和编号，退出码 75。设 ANTTY_WAIT=1 / ANTTY_WAIT=0 可以强制。这只影响体验，不影响安全：
 * 两种情况都必须经过同一个审批。
 *
 * 退出码：命令自己的退出码 | 75 待批准 | 77 被拒绝或超时 | 69 桥接不可用 | 64 用法错误
 *
 * 等待中被 Ctrl-C 或被杀掉不会作废请求：App 发现连接断了就停止等待，之后还能 antty wait 同一个编号。
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
#include <errno.h>
#include <poll.h>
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

/* 和 App 的 HostExecutor.shellQuote 同一规则：回显的命令和批准卡片上的一字不差 */
static void shell_quote(buf_t *b, const char *s) {
	int safe = *s != 0;
	for (const char *c = s; *c && safe; c++)
		safe = (*c >= 'a' && *c <= 'z') || (*c >= 'A' && *c <= 'Z') || (*c >= '0' && *c <= '9') || strchr("-_./=:@%+,", *c);
	if (safe) { buf_puts(b, s); return; }
	buf_puts(b, "'");
	for (const char *c = s; *c; c++) {
		if (*c == '\'') buf_puts(b, "'\\''");
		else buf_put(b, c, 1);
	}
	buf_puts(b, "'");
}

/* ---------- 只解析回复里用到的扁平 JSON 对象 ---------- */

typedef struct {
	char *status, *stdout_, *stderr_, *risk, *risk_reason, *reason, *message;
	long exit_code, id, timeout;
	int has_exit, has_id;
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
			else if (!strcmp(key, "stdout")) r->stdout_ = val;
			else if (!strcmp(key, "stderr")) r->stderr_ = val;
			else if (!strcmp(key, "risk")) r->risk = val;
				else if (!strcmp(key, "riskReason")) r->risk_reason = val;
			else if (!strcmp(key, "reason")) r->reason = val;
			else if (!strcmp(key, "message")) r->message = val;
			else free(val);
		} else {
			char *end;
			long v = strtol(p, &end, 10);
			if (end == p) { /* null / true / false：跳过 */
				while (*p && *p != ',' && *p != '}') p++;
			} else {
				p = end;
				if (!strcmp(key, "exit")) { r->exit_code = v; r->has_exit = 1; }
				else if (!strcmp(key, "id")) { r->id = v; r->has_id = 1; }
				else if (!strcmp(key, "timeoutSec")) r->timeout = v;
			}
		}
		free(key);
	}
	return r->status ? 0 : -1;
}

/* ---------- 连接 App ---------- */

/* banner 不为空时：App 过一会儿还没回复（要等人批准）才打出来。已记住的授权、用法错误、拒绝都是立刻回复的，不该先说「等待批准」。 */
static char *request(const char *line, const char *banner) {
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
	size_t off = 0, total = strlen(line);
	while (off < total) {
		ssize_t w = write(fd, line + off, total - off);
		if (w < 0) { if (errno == EINTR) continue; perror("antty: write"); exit(EXIT_UNAVAILABLE); }
		off += (size_t)w;
	}
	if (banner) {
		struct pollfd p = { .fd = fd, .events = POLLIN };
		int pr;
		do pr = poll(&p, 1, 300); while (pr < 0 && errno == EINTR);
		if (pr == 0) fputs(banner, stderr);
	}
	buf_t out = {0};
	char chunk[8192];
	for (;;) {
		ssize_t n = read(fd, chunk, sizeof chunk);
		if (n < 0) { if (errno == EINTR) continue; perror("antty: read"); exit(EXIT_UNAVAILABLE); }
		if (n == 0) break;
		buf_put(&out, chunk, (size_t)n);
		if (memchr(chunk, '\n', (size_t)n)) break;
	}
	close(fd);
	if (!out.p) { fprintf(stderr, "antty: the app did not reply\n"); exit(EXIT_UNAVAILABLE); }
	return out.p;
}

static char *build(const char *method, const char *target, int argc, char **argv, int wait, long id) {
	const char *token = getenv("ANTTY_TOKEN");
	buf_t b = {0};
	buf_puts(&b, "{\"token\":");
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

/* ---------- 把回复变成给人和 Agent 都看得懂的输出（画布 10 屏） ---------- */

static int report(const reply_t *r, const char *display) {
	if (!strcmp(r->status, "done")) {
		if (r->stdout_) fputs(r->stdout_, stdout);
		if (r->stderr_) fputs(r->stderr_, stderr);
		return r->has_exit ? (int)r->exit_code : 0;
	}
	if (!strcmp(r->status, "pending")) {
		fprintf(stderr, "[bridge] User approval required · request #%ld\n", r->id);
		if (display) fprintf(stderr, "  Action: %s\n", display);
		fprintf(stderr, "  Risk:   %s", r->risk && !strcmp(r->risk, "high") ? "high" : "normal");
		if (r->risk_reason) fprintf(stderr, " (%s)", r->risk_reason);
		fputc('\n', stderr);
		fprintf(stderr, "  Status: user notified; denied automatically if not answered within %ld s\n", r->timeout);
		fprintf(stderr, "  Next:   antty wait %ld   (or carry on with other work)\n", r->id);
		return EXIT_PENDING;
	}
	if (!strcmp(r->status, "denied")) {
		const char *why = r->reason ? r->reason : "";
		if (!strcmp(why, "timeout")) fprintf(stderr, "[bridge] #%ld denied: timed out waiting. You can request again once the user is back.\n", r->id);
		else if (!strcmp(why, "user_denied")) fprintf(stderr, "[bridge] #%ld denied: the user denied it. Do not retry the same action in another form.\n", r->id);
		else if (!strcmp(why, "unknown_request")) fprintf(stderr, "[bridge] #%ld cannot be claimed: unknown number, already claimed, expired, or issued by another session.\n", r->id);
		else fprintf(stderr, "[bridge] #%ld denied: %s\n", r->id, why);
		return EXIT_DENIED;
	}
	if (!strcmp(r->status, "usage")) {
		fprintf(stderr, "antty: %s\n", r->message ? r->message : "usage error");
		return EXIT_USAGE;
	}
	if (!strcmp(r->status, "unavailable")) {
		fprintf(stderr, "[bridge] unavailable: %s\n", r->message ? r->message : "");
		return EXIT_UNAVAILABLE;
	}
	fprintf(stderr, "[bridge] error: %s\n", r->reason ? r->reason : "unknown");
	return EXIT_UNAVAILABLE;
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
	      "Exit codes: the command's own | 75 pending approval | 77 denied or timed out | 69 unavailable | 64 usage error\n"
	      "See ~/AGENTS.md for the environment guide\n", f);
}

int main(int argc, char **argv) {
	if (argc < 2 || !strcmp(argv[1], "-h") || !strcmp(argv[1], "--help")) {
		usage(argc < 2 ? stderr : stdout);
		return argc < 2 ? EXIT_USAGE : 0;
	}
	const char *cmd = argv[1];
	char *line;
	buf_t display = {0};

	if (!strcmp(cmd, "info")) {
		line = build("info", NULL, 0, NULL, 0, -1);
	} else if (!strcmp(cmd, "su") || !strcmp(cmd, "adb")) {
		buf_puts(&display, cmd);
		for (int i = 2; i < argc; i++) { buf_puts(&display, " "); shell_quote(&display, argv[i]); }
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

	int blocking = should_wait() && strcmp(cmd, "info") != 0 && strcmp(cmd, "wait") != 0;
	char *raw = request(line, blocking ? "[bridge] Waiting for your approval in antty...\n" : NULL);
	reply_t r;
	if (parse_reply(raw, &r) != 0) { fprintf(stderr, "antty: cannot parse the app's reply\n"); return EXIT_UNAVAILABLE; }
	return report(&r, display.p);
}
