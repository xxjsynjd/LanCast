/*
 * lancast-guard.c — LanCast Linux 守护（OBS 共享）
 *
 * 对标 winguard.exe（Windows）/ LanGuard（安卓）：
 *   - 注册为 systemd 系统服务（lancast-guard.service），开机自启，Restart=always
 *   - UDP 15997 授权协议：GUARD? / GUARD_NEED / GUARD_OK|<ip> / GUARD_DENY / PING
 *   - 未授权请求 → 在图形会话里以登录用户身份执行 polkit 认证（系统凭据框，密码/指纹）
 *   - 通过后写白名单 /etc/lancast/whitelist.txt，下次同 IP 自动放行
 *   - 日志 /var/log/lancast-guard.log（同时进 journald）
 *
 * 用法：
 *   sudo ./lancast-guard --install       安装（复制到 /usr/local/bin + unit + polkit policy）
 *   sudo ./lancast-guard --uninstall     卸载
 *   ./lancast-guard --status             查看状态
 *   ./lancast-guard --run                前台运行（调试）
 *   sudo ./lancast-guard --svc           systemd 拉起时用
 *   lancast-guard --ask <ip> <port>      内部：UI 进程
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <time.h>
#include <signal.h>
#include <stdarg.h>
#include <sys/types.h>
#include <sys/stat.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <sys/select.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <fcntl.h>
#include <dirent.h>
#include <pwd.h>
#include <grp.h>

#define GUARD_PORT   15997
#define INSTALL_BIN  "/usr/local/bin/lancast-guard"
#define UNIT_PATH    "/etc/systemd/system/lancast-guard.service"
#define POLICY_PATH  "/usr/share/polkit-1/actions/com.xxjsynjd.lancast.approve.policy"
#define WHITELIST    "/etc/lancast/whitelist.txt"
#define LOG_PATH     "/var/log/lancast-guard.log"
#define ACTION_ID    "com.xxjsynjd.lancast.approve"

static volatile int g_stop = 0;

static void on_sig(int s) { (void)s; g_stop = 1; }

static void logf_(const char *fmt, ...)
{
    char body[900];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(body, sizeof(body), fmt, ap);
    va_end(ap);

    time_t t = time(NULL);
    struct tm tm;
    localtime_r(&t, &tm);
    char line[1100];
    int n = snprintf(line, sizeof(line), "[%04d-%02d-%02d %02d:%02d:%02d] %s\n",
                     tm.tm_year + 1900, tm.tm_mon + 1, tm.tm_mday,
                     tm.tm_hour, tm.tm_min, tm.tm_sec, body);
    if (n <= 0) return;

    FILE *f = fopen(LOG_PATH, "a");
    if (!f) f = fopen("/tmp/lancast-guard.log", "a"); /* 非 root 前台调试时降级 */
    if (f) { fwrite(line, 1, (size_t)n, f); fclose(f); }

    /* 前台/调试模式同时打到 stderr；systemd 下进 journald */
    if (isatty(2)) fprintf(stderr, "%s", line);
}

/* ---------------- 白名单 ---------------- */
static int wl_has(const char *ip)
{
    FILE *f = fopen(WHITELIST, "r");
    if (!f) return 0;
    char line[160];
    int found = 0;
    while (fgets(line, sizeof(line), f)) {
        const char *p = line;
        while (*p == ' ' || *p == '\t') p++;
        size_t L = strlen(ip);
        if (!strncmp(p, ip, L) && (p[L] == 0 || p[L] == ' ' || p[L] == '|' ||
                                   p[L] == '\n' || p[L] == '\r'))
            { found = 1; break; }
    }
    fclose(f);
    return found;
}

static void wl_add(const char *ip)
{
    if (wl_has(ip)) return;
    mkdir("/etc/lancast", 0755);
    FILE *f = fopen(WHITELIST, "a");
    if (!f) { logf_("whitelist: open failed: %s", strerror(errno)); return; }
    time_t t = time(NULL);
    struct tm tm;
    localtime_r(&t, &tm);
    fprintf(f, "%s | approved %04d-%02d-%02d %02d:%02d:%02d\n", ip,
            tm.tm_year + 1900, tm.tm_mon + 1, tm.tm_mday,
            tm.tm_hour, tm.tm_min, tm.tm_sec);
    fclose(f);
    logf_("whitelist add %s", ip);
}

/* ---------------- UDP ---------------- */
static void reply_udp(const char *ip, int port, const char *text)
{
    int s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s < 0) return;
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_port = htons((unsigned short)port);
    inet_pton(AF_INET, ip, &a.sin_addr);
    sendto(s, text, strlen(text), 0, (struct sockaddr *)&a, sizeof(a));
    close(s);
}

/* ---------------- 找图形会话环境（root 可读 /proc/<pid>/environ） ---------------- */
struct gui_env {
    int uid;
    char user[64];
    char display[64];
    char xauth[256];
    char dbus[256];
    char home[256];
    int pid;           /* 会话里的图形进程，用作 polkit subject */
    int valid;
};

static void env_get(const char *blob, size_t len, const char *key, char *out, size_t cap)
{
    out[0] = 0;
    size_t klen = strlen(key);
    for (size_t i = 0; i < len;) {
        const char *e = blob + i;
        size_t elen = strnlen(e, len - i);
        if (elen > klen && !strncmp(e, key, klen) && e[klen] == '=') {
            size_t vlen = elen - klen - 1;
            if (vlen >= cap) vlen = cap - 1;
            memcpy(out, e + klen + 1, vlen);
            out[vlen] = 0;
            return;
        }
        i += elen + 1;
    }
}

static int find_gui_env(struct gui_env *g)
{
    memset(g, 0, sizeof(*g));
    DIR *d = opendir("/proc");
    if (!d) return 0;
    struct dirent *de;
    while ((de = readdir(d))) {
        if (de->d_name[0] < '0' || de->d_name[0] > '9') continue;
        char path[280];
        snprintf(path, sizeof(path), "/proc/%s/environ", de->d_name);
        int fd = open(path, O_RDONLY);
        if (fd < 0) continue;
        char buf[8192];
        ssize_t n = read(fd, buf, sizeof(buf));
        close(fd);
        if (n <= 0) continue;

        char disp[64];
        env_get(buf, (size_t)n, "DISPLAY", disp, sizeof(disp));
        if (!disp[0] || strncmp(disp, ":", 1)) continue;

        char st[280];
        snprintf(st, sizeof(st), "/proc/%s", de->d_name);
        struct stat ssb;
        if (stat(st, &ssb) != 0) continue;
        if (ssb.st_uid == 0) continue; /* 跳过 root 自己的 X */

        g->uid = (int)ssb.st_uid;
        g->pid = atoi(de->d_name);
        struct passwd *pw = getpwuid((uid_t)g->uid);
        if (pw) snprintf(g->user, sizeof(g->user), "%s", pw->pw_name);
        snprintf(g->display, sizeof(g->display), "%s", disp);
        env_get(buf, (size_t)n, "XAUTHORITY", g->xauth, sizeof(g->xauth));
        env_get(buf, (size_t)n, "DBUS_SESSION_BUS_ADDRESS", g->dbus, sizeof(g->dbus));
        env_get(buf, (size_t)n, "HOME", g->home, sizeof(g->home));
        if (!g->home[0] && pw) snprintf(g->home, sizeof(g->home), "%s", pw->pw_dir);
        g->valid = 1;
        break;
    }
    closedir(d);
    return g->valid;
}

/* ---------------- 以登录用户身份拉起 UI ---------------- */
static int spawn_ask(const char *ip, int port)
{
    struct gui_env g;
    if (!find_gui_env(&g)) {
        logf_("spawn_ask: no graphical session found (DISPLAY) -> cannot prompt");
        return 0;
    }
    struct passwd *pw = getpwuid((uid_t)g.uid);
    if (!pw) { logf_("spawn_ask: no passwd for uid %d", g.uid); return 0; }

    pid_t pid = fork();
    if (pid == 0) {
        if (setgid(pw->pw_gid) != 0) { logf_("child setgid %d failed: %s", pw->pw_gid, strerror(errno)); _exit(127); }
        initgroups(pw->pw_name, pw->pw_gid); /* 非 root 时 EPERM，忽略 */
        if (setuid((uid_t)g.uid) != 0) { logf_("child setuid %d failed: %s", g.uid, strerror(errno)); _exit(127); }
        setenv("DISPLAY", g.display, 1);
        if (g.xauth[0]) setenv("XAUTHORITY", g.xauth, 1);
        if (g.dbus[0]) setenv("DBUS_SESSION_BUS_ADDRESS", g.dbus, 1);
        if (g.home[0]) setenv("HOME", g.home, 1);
        setenv("USER", g.user, 1);
        setenv("LOGNAME", g.user, 1);
        {
            char spid[16];
            snprintf(spid, sizeof(spid), "%d", g.pid);
            { char sport[16]; snprintf(sport, sizeof(sport), "%d", port);
              char selfp[300]; ssize_t rl = readlink("/proc/self/exe", selfp, sizeof(selfp)-1);
              if (rl > 0) selfp[rl] = 0; else snprintf(selfp, sizeof(selfp), "/proc/self/exe");
              execl(selfp, "lancast-guard", "--ask", ip, sport, spid, (char *)NULL);
              logf_("child execl failed: %s (%s)", strerror(errno), selfp);
            }
        }
        _exit(127);
    }
    logf_("spawn_ask: ip=%s port=%d session uid=%d(%s) DISPLAY=%s -> %s",
          ip, port, g.uid, g.user, g.display, pid > 0 ? "forked" : "FAILED");
    return pid > 0;
}

/* ---------------- UDP 主循环 ---------------- */
static void udp_loop(void)
{
    int s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s < 0) { logf_("socket: %s", strerror(errno)); return; }
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = INADDR_ANY;
    a.sin_port = htons(GUARD_PORT);
    if (bind(s, (struct sockaddr *)&a, sizeof(a)) != 0) {
        logf_("bind %d: %s", GUARD_PORT, strerror(errno));
        close(s);
        return;
    }
    logf_("udp listening on %d (pid %d)", GUARD_PORT, (int)getpid());

    while (!g_stop) {
        fd_set fds;
        FD_ZERO(&fds);
        FD_SET(s, &fds);
        struct timeval tv = {0, 200000};
        int r = select(s + 1, &fds, NULL, NULL, &tv);
        { int st; pid_t cp; while ((cp = waitpid(-1, &st, WNOHANG)) > 0)
              logf_("child %d exited status=%d (exited=%d code=%d sig=%d)", (int)cp, st,
                    WIFEXITED(st), WIFEXITED(st) ? WEXITSTATUS(st) : -1,
                    WIFSIGNALED(st) ? WTERMSIG(st) : 0); }
        if (r <= 0) continue;

        char buf[512];
        struct sockaddr_in from;
        socklen_t fl = sizeof(from);
        ssize_t n = recvfrom(s, buf, sizeof(buf) - 1, 0, (struct sockaddr *)&from, &fl);
        if (n <= 0) continue;
        buf[n] = 0;

        char ip[64];
        inet_ntop(AF_INET, &from.sin_addr, ip, sizeof(ip));
        int port = ntohs(from.sin_port);
        logf_("recv %s:%d \"%s\"", ip, port, buf);

        if (!strncmp(buf, "GUARD?", 6)) {
            if (wl_has(ip)) {
                reply_udp(ip, port, "GUARD_OK|trusted");
                logf_("reply GUARD_OK (trusted) -> %s:%d", ip, port);
            } else {
                reply_udp(ip, port, "GUARD_NEED");
                logf_("reply GUARD_NEED -> %s:%d", ip, port);
                spawn_ask(ip, port);
            }
        } else if (!strncmp(buf, "PING", 4)) {
            reply_udp(ip, port, "GUARD_OK|lancast-guard");
        } else if (!strncmp(buf, "GUARD_", 6)) {
            logf_("result from %s: %s", ip, buf);
        }
    }
    close(s);
}

/* ---------------- UI：polkit 系统认证 ---------------- */
static int run_cmd(char *const argv[], int timeout_sec, int *exitcode)
{
    pid_t pid = fork();
    if (pid == 0) {
        execvp(argv[0], argv);
        _exit(127);
    }
    if (pid < 0) return -1;
    int waited = 0;
    int st = 0;
    while (waited < timeout_sec * 10) {
        pid_t r = waitpid(pid, &st, WNOHANG);
        if (r == pid) {
            if (WIFEXITED(st)) *exitcode = WEXITSTATUS(st);
            else *exitcode = 128 + WTERMSIG(st);
            return 0;
        }
        usleep(100000);
        waited++;
    }
    kill(pid, SIGKILL);
    waitpid(pid, &st, 0);
    *exitcode = 124;
    return 0;
}

static int polkit_verify(const char *ip, int subject_pid)
{
    char detail[128];
    snprintf(detail, sizeof(detail), "ip=%s", ip);
    char selfpid[32];
    snprintf(selfpid, sizeof(selfpid), "%d", subject_pid > 0 ? subject_pid : (int)getpid());

    char *argv[] = {
        "pkcheck",
        "--action-id", (char *)ACTION_ID,
        "--process", selfpid,
        "--allow-user-interaction",
        "--detail", detail,
        NULL
    };
    int code = 127;
    logf_("pkcheck start ip=%s pid=%s", ip, selfpid);
    run_cmd(argv, 45, &code);
    logf_("pkcheck exit=%d", code);
    return code == 0;
}

static int run_ask(const char *ip, int port, int subject_pid)
{
    logf_("ask ui start: %s:%d uid=%d subject_pid=%d", ip, port, (int)getuid(), subject_pid);

    if (access(POLICY_PATH, R_OK) != 0) {
        logf_("ask: polkit policy missing (%s) -> deny", POLICY_PATH);
        reply_udp(ip, port, "GUARD_DENY");
        return 0;
    }
    int ok = polkit_verify(ip, subject_pid);

    if (ok) {
        reply_udp(ip, port, "GUARD_OK|verified");
        wl_add(ip);
        logf_("ask: APPROVED %s", ip);
        return 0;
    }
    reply_udp(ip, port, "GUARD_DENY");
    logf_("ask: DENIED %s (auth failed or cancelled)", ip);
    return 0;
}

/* ---------------- 安装 / 卸载 ---------------- */
static void write_file(const char *path, const char *body)
{
    FILE *f = fopen(path, "w");
    if (!f) { fprintf(stderr, "写入 %s 失败：%s\n", path, strerror(errno)); return; }
    fputs(body, f);
    fclose(f);
}

static const char *UNIT_BODY =
    "[Unit]\n"
    "Description=LanCast Guard (OBS 共享)\n"
    "After=network-online.target\n"
    "Wants=network-online.target\n"
    "\n"
    "[Service]\n"
    "Type=simple\n"
    "ExecStart=" INSTALL_BIN " --svc\n"
    "Restart=always\n"
    "RestartSec=5\n"
    "\n"
    "[Install]\n"
    "WantedBy=multi-user.target\n";

static const char *POLICY_BODY =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
    "<!DOCTYPE policyconfig PUBLIC \"-//freedesktop//DTD PolicyKit Policy Configuration 1.0//EN\"\n"
    " \"http://www.freedesktop.org/standards/PolicyKit/1/policyconfig.dtd\">\n"
    "<policyconfig>\n"
    "  <vendor>LanCast</vendor>\n"
    "  <action id=\"" ACTION_ID "\">\n"
    "    <description>授权 LanCast 投送 OBS 画面</description>\n"
    "    <message>允许本机把 OBS 画面投送到请求的设备</message>\n"
    "    <defaults>\n"
    "      <allow_anonymous>no</allow_anonymous>\n"
    "      <allow_active>auth_admin</allow_active>\n"
    "      <allow_inactive>auth_admin</allow_inactive>\n"
    "      <allow_any>auth_admin</allow_any>\n"
    "    </defaults>\n"
    "  </action>\n"
    "</policyconfig>\n";

static int do_install(void)
{
    if (geteuid() != 0) {
        fprintf(stderr, "需要 root：sudo %s --install\n", "/proc/self/exe");
        return 1;
    }
    char self[300];
    if (readlink("/proc/self/exe", self, sizeof(self) - 1) < 0) {
        fprintf(stderr, "readlink /proc/self/exe 失败\n");
        return 1;
    }
    self[sizeof(self) - 1] = 0;

    if (strcmp(self, INSTALL_BIN) != 0) {
        char cmd[800];
        snprintf(cmd, sizeof(cmd), "install -m 755 '%s' " INSTALL_BIN, self);
        if (system(cmd) != 0) { fprintf(stderr, "复制到 " INSTALL_BIN " 失败\n"); return 1; }
    }
    write_file(UNIT_PATH, UNIT_BODY);
    chmod(UNIT_PATH, 0644);
    write_file(POLICY_PATH, POLICY_BODY);
    chmod(POLICY_PATH, 0644);

    system("systemctl daemon-reload");
    system("systemctl enable lancast-guard.service >/dev/null 2>&1");
    int rc = system("systemctl restart lancast-guard.service");
    printf("已安装：\n  %s\n  %s\n  %s\n", UNIT_PATH, POLICY_PATH, WHITELIST);
    printf("服务状态：systemctl status lancast-guard\n日志：%s 或 journalctl -u lancast-guard -f\n", LOG_PATH);
    logf_("service installed, restart rc=%d", rc);
    return 0;
}

static int do_uninstall(void)
{
    if (geteuid() != 0) { fprintf(stderr, "需要 root\n"); return 1; }
    system("systemctl stop lancast-guard.service 2>/dev/null");
    system("systemctl disable lancast-guard.service 2>/dev/null");
    unlink(UNIT_PATH);
    unlink(POLICY_PATH);
    unlink(INSTALL_BIN);
    system("systemctl daemon-reload");
    printf("已卸载（白名单 %s 与日志保留）\n", WHITELIST);
    return 0;
}

static int do_status(void)
{
    struct stat st;
    int inst = (stat(UNIT_PATH, &st) == 0);
    printf("unit:   %s (%s)\n", UNIT_PATH, inst ? "已安装" : "未安装");
    printf("policy: %s (%s)\n", POLICY_PATH, stat(POLICY_PATH, &st) == 0 ? "已安装" : "未安装");
    printf("白名单: %s\n", WHITELIST);
    printf("日志:   %s\n", LOG_PATH);
    system("systemctl is-active lancast-guard 2>/dev/null");
    return 0;
}

static void usage(void)
{
    printf("LanCast Linux 守护\n"
           "  --install    安装为 systemd 服务（sudo）\n"
           "  --uninstall  卸载（sudo）\n"
           "  --status     状态\n"
           "  --run        前台调试运行\n"
           "  --svc        systemd 模式\n"
           "无参运行时：未安装则自动安装（需 root）\n");
}

int main(int argc, char **argv)
{
    if (argc >= 2 && !strcmp(argv[1], "--install"))   return do_install();
    if (argc >= 2 && !strcmp(argv[1], "--uninstall")) return do_uninstall();
    if (argc >= 2 && !strcmp(argv[1], "--status"))    return do_status();
    if (argc >= 2 && !strcmp(argv[1], "--help"))      { usage(); return 0; }
    if (argc >= 2 && !strcmp(argv[1], "--print-policy")) { fputs(POLICY_BODY, stdout); return 0; }
    if (argc >= 2 && !strcmp(argv[1], "--print-unit"))   { fputs(UNIT_BODY, stdout); return 0; }

    if (argc >= 4 && !strcmp(argv[1], "--ask"))
        return run_ask(argv[2], atoi(argv[3]), argc >= 5 ? atoi(argv[4]) : 0);

    if (argc >= 2 && !strcmp(argv[1], "--run")) {
        signal(SIGTERM, on_sig);
        signal(SIGINT, on_sig);
        logf_("foreground run");
        udp_loop();
        return 0;
    }

    if (argc >= 2 && !strcmp(argv[1], "--svc")) {
        signal(SIGTERM, on_sig);
        signal(SIGINT, on_sig);
        logf_("service start (pid %d)", (int)getpid());
        udp_loop();
        logf_("service stopped");
        return 0;
    }

    if (argc >= 2 && !strcmp(argv[1], "--help2")) { usage(); return 0; }

    /* 无参：自动安装 */
    if (geteuid() == 0) return do_install();
    fprintf(stderr, "未安装。请运行：sudo %s --install\n", argv[0]);
    return 1;
}
