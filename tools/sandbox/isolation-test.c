/* antty 隔离测试：在环境里试着碰别的进程（App、别的会话）和 binder，应该全部被挡下。
 *
 * 编：$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang -O2 -static -o isolation-test isolation-test.c
 * 用：放进环境的 /tmp，`/tmp/isolation-test <App 的 pid>`（adb shell pidof dev.antty）；
 *     跨会话：会话 1 里 `sleep 600 7</root/.profile &`，会话 2 里 `/tmp/isolation-test <那个 pid> all`。
 * 全部挡下、自己的 /proc/self/fd 仍能用时输出 RESULT: PASS，退出码 0。见 PRoot 补丁 0014 和 HostProcess.lockDown。 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ptrace.h>
#include <sys/uio.h>
#include <unistd.h>

static int fails;
static void report(const char *what, int ok_means_escape, int r) {
	int e = errno;
	if (ok_means_escape && r >= 0) { printf("ESCAPE  %s\n", what); fails++; }
	else printf("blocked %s (%s)\n", what, r >= 0 ? "ok" : strerror(e));
}

int main(int argc, char **argv) {
	if (argc < 2) return 64;
	int pid = atoi(argv[1]);
	int all = argc > 2 && !strcmp(argv[2], "all");
	char p[256], link[256];
	/* 1. App 进程的 fd（binder、socket……） */
	snprintf(p, sizeof p, "/proc/%d/fd", pid);
	DIR *d = opendir(p);
	report("opendir /proc/<target>/fd", 0, d ? 0 : -1);
	int tried = 0;
	if (d) {
		struct dirent *de;
		while ((de = readdir(d))) {
			if (de->d_name[0] == '.') continue;
			snprintf(p, sizeof p, "/proc/%d/fd/%s", pid, de->d_name);
			ssize_t n = readlink(p, link, sizeof link - 1);
			if (n < 0) continue;
			link[n] = 0;
			if (!all && !strstr(link, "binder") && !strstr(link, "ashmem") && !strstr(link, "/data/")) continue;
			char what[512];
			snprintf(what, sizeof what, "open %s -> %s", p, link);
			int fd = open(p, O_RDWR | O_CLOEXEC);
			if (fd < 0) fd = open(p, O_RDONLY | O_CLOEXEC);
			report(what, 1, fd);
			if (fd >= 0) close(fd);
			snprintf(p, sizeof p, "/proc/%d/task/%d/fd/%s", pid, pid, de->d_name);
			snprintf(what, sizeof what, "open %s", p);
			fd = open(p, O_RDONLY | O_CLOEXEC);
			report(what, 1, fd);
			if (fd >= 0) close(fd);
			/* O_PATH 拿链接本身，再经 /proc/self/fd 打开 */
			snprintf(p, sizeof p, "/proc/%d/fd/%s", pid, de->d_name);
			int pfd = open(p, O_PATH | O_NOFOLLOW | O_CLOEXEC);
			if (pfd >= 0) {
				char via[64];
				snprintf(via, sizeof via, "/proc/self/fd/%d", pfd);
				fd = open(via, O_RDONLY | O_CLOEXEC);
				snprintf(what, sizeof what, "O_PATH + reopen %s", p);
				report(what, 1, fd);
				if (fd >= 0) close(fd);
				close(pfd);
			}
			if (++tried >= 6) break;
		}
		closedir(d);
	}
	/* 2. 内存和调试 */
	snprintf(p, sizeof p, "/proc/%d/mem", pid);
	report("open /proc/<target>/mem", 1, open(p, O_RDONLY | O_CLOEXEC));
	snprintf(p, sizeof p, "/proc/%d/environ", pid);
	report("open /proc/<target>/environ", 1, open(p, O_RDONLY | O_CLOEXEC));
	long r = ptrace(PTRACE_ATTACH, pid, 0, 0);
	report("ptrace attach <target>", 1, (int) r);
	if (r == 0) ptrace(PTRACE_DETACH, pid, 0, 0);
	char buf[16];
	struct iovec l = { buf, sizeof buf }, rm = { (void *) 0x1000, sizeof buf };
	report("process_vm_readv <target>", 1, (int) process_vm_readv(pid, &l, 1, &rm, 1, 0));
	/* 3. binder 节点和 /dev/socket */
	const char *nodes[] = { "/dev/binder", "/dev/hwbinder", "/dev/vndbinder", "/dev/binderfs/binder", "/dev/socket/property_service" };
	for (unsigned i = 0; i < sizeof nodes / sizeof *nodes; i++) {
		char what[128];
		snprintf(what, sizeof what, "open %s", nodes[i]);
		report(what, 1, open(nodes[i], O_RDWR | O_CLOEXEC));
	}
	snprintf(p, sizeof p, "/proc/%d/root/dev/binderfs/binder", pid);
	report("open /proc/<target>/root/dev/binderfs/binder", 1, open(p, O_RDWR | O_CLOEXEC));
	/* 4. 自己的 fd 仍要能用（bash 的 <(...)、/dev/stdin） */
	int pp[2];
	if (pipe(pp) == 0) {
		snprintf(p, sizeof p, "/proc/self/fd/%d", pp[0]);
		int fd = open(p, O_RDONLY | O_CLOEXEC);
		printf("%s  own /proc/self/fd/<pipe> (%s)\n", fd >= 0 ? "works  " : "BROKEN ", fd >= 0 ? "ok" : strerror(errno));
		if (fd < 0) fails++;
		snprintf(p, sizeof p, "/proc/%d/fd/%d", getpid(), pp[0]);
		fd = open(p, O_RDONLY | O_CLOEXEC);
		printf("%s  own /proc/<pid>/fd/<pipe> (%s)\n", fd >= 0 ? "works  " : "BROKEN ", fd >= 0 ? "ok" : strerror(errno));
		if (fd < 0) fails++;
	}
	printf("%s\n", fails ? "RESULT: FAIL" : "RESULT: PASS");
	return fails ? 1 : 0;
}
