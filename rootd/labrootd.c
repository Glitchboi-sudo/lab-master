// labrootd — small root helper for Lab Master on rooted payment terminals.
// Runs as root (started from adb shell or su), listens on 127.0.0.1:9092 (loopback TCP so apps
// may connect without SELinux socket-file denials). One line in, one line out:
//   ping | status
//   ca add <8hex.digit> <base64-cert> | ca list | ca clear | ca on | ca off
//   frida on | frida off
// `ca on` mounts a tmpfs over the system CA stores and fills it with the factory CAs plus every
// PEM file in /data/local/tmp/lab/cacerts, inside the init namespace and the zygote namespaces
// (apps inherit from zygote). `ca off` unmounts them and restarts zygote.
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <poll.h>
#include <sys/types.h>
#include <unistd.h>

#define LAB_DIR "/data/local/tmp/lab"
#define SCRIPT_PATH LAB_DIR "/ca-run.sh"
#define CACERTS_DIR LAB_DIR "/cacerts"
#define CA_LOG LAB_DIR "/ca.log"
#define CA_DIR "/system/etc/security/cacerts"
#define CA_APEX "/apex/com.android.conscrypt/cacerts"
#define FRIDA LAB_DIR "/frida-server"
#define FRIDA_LOG LAB_DIR "/frida.log"
#define SIM_HELPER LAB_DIR "/simhelper.jar"

// Installs the CACERTS_DIR PEM files as system CAs for Android 10-15 without touching /system:
// a tmpfs fills both store paths (factory CAs come from the versioned APEX mount, which the
// tmpfs does not hide) and the same mounts are repeated inside each zygote mount namespace.
static const char *CA_SCRIPT =
    "#!/system/bin/sh\n"
    "set -e\n"
    "LAB=" LAB_DIR "\n"
    "CAC=$LAB/cacerts\n"
    "ALL=$LAB/all\n"
    "mkdir -p \"$ALL\" \"$CAC\"\n"
    "rm -f \"$ALL\"/* 2>/dev/null || true\n"
    "SRC=$(ls -d /apex/com.android.conscrypt@*/cacerts 2>/dev/null | head -1)\n"
    "if [ -n \"$SRC\" ]; then cp \"$SRC\"/* \"$ALL\"/ 2>/dev/null || true; "
    "else cp /system/etc/security/cacerts/* \"$ALL\"/ 2>/dev/null || true; fi\n"
    "cp \"$CAC\"/* \"$ALL\"/ 2>/dev/null || true\n"
    "chmod 644 \"$ALL\"/* && chown root:root \"$ALL\"/*\n"
    "populate() {\n"
    "  d=$1\n"
    "  grep -q \" $d tmpfs \" /proc/mounts || mount -t tmpfs tmpfs \"$d\"\n"
    "  cp \"$ALL\"/* \"$d\"/\n"
    "  chmod 644 \"$d\"/* && chown root:root \"$d\"/*\n"
    "  chcon u:object_r:system_security_cacerts_file:s0 \"$d\"/* 2>/dev/null || true\n"
    "}\n"
    "populate " CA_DIR "\n"
    "populate " CA_APEX "\n"
    "for p in $(pidof zygote64 2>/dev/null) $(pidof zygote 2>/dev/null); do\n"
    "  nsenter -t \"$p\" -m -- sh -c '\n"
    "    for d in " CA_DIR " " CA_APEX "; do\n"
    "      grep -q \" $d tmpfs \" /proc/mounts || mount -t tmpfs tmpfs $d\n"
    "      cp " LAB_DIR "/all/* $d/\n"
    "      chmod 644 $d/* && chown root:root $d/*\n"
    "      chcon u:object_r:system_security_cacerts_file:s0 $d/* 2>/dev/null || true\n"
    "    done' 2>/dev/null || true\n"
    "done\n"
    "echo \"ok count=$(ls " CA_DIR " 2>/dev/null | wc -l)\"\n";

static int count_files(const char *dir) {
    DIR *d = opendir(dir);
    if (!d) return -1;
    int n = 0;
    struct dirent *e;
    while ((e = readdir(d))) if (e->d_name[0] != '.') n++;
    closedir(d);
    return n;
}

static int mounted_tmpfs(const char *path) {
    FILE *f = fopen("/proc/mounts", "r");
    if (!f) return 0;
    char line[1024], target[512], type[64];
    int found = 0;
    while (fgets(line, sizeof line, f)) {
        if (sscanf(line, "%*s %511s %63s", target, type) == 2 &&
            strcmp(target, path) == 0 && strcmp(type, "tmpfs") == 0) { found = 1; break; }
    }
    fclose(f);
    return found;
}

static int ca_active(void) {
    return mounted_tmpfs(CA_DIR) || mounted_tmpfs(CA_APEX);
}

static int pid_of(const char *needle) {
    DIR *d = opendir("/proc");
    if (!d) return 0;
    struct dirent *e;
    int pid = 0;
    while ((e = readdir(d))) {
        if (e->d_name[0] < '0' || e->d_name[0] > '9') continue;
        char path[64], buf[512];
        snprintf(path, sizeof path, "/proc/%s/cmdline", e->d_name);
        int fd = open(path, O_RDONLY);
        if (fd < 0) continue;
        ssize_t n = read(fd, buf, sizeof buf - 1);
        close(fd);
        if (n <= 0) continue;
        buf[n] = 0;
        for (ssize_t i = 0; i < n - 1; i++) if (buf[i] == 0) buf[i] = ' ';
        if (strstr(buf, needle)) { pid = atoi(e->d_name); break; }
    }
    closedir(d);
    return pid;
}

static void send_line(int fd, const char *fmt, ...) {
    char buf[4096];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    (void)!write(fd, buf, strlen(buf));
}

static void status_reply(int fd) {
    send_line(fd, "ok ca=%d frida=%d count=%d certs=%d root=1\n",
              ca_active() ? 1 : 0, pid_of("frida-server"), count_files(CA_DIR), count_files(CACERTS_DIR));
}

static int valid_cert_name(const char *name) {
    // Android's TrustedCertificateStore only loads files named ^[0-9a-f]{8}\.[0-9]$.
    if (strlen(name) != 10 || name[8] != '.') return 0;
    for (int i = 0; i < 8; i++) if (!isxdigit((unsigned char)name[i]) || isupper((unsigned char)name[i])) return 0;
    return isdigit((unsigned char)name[9]) != 0;
}

static int base64_val(int c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;
    return -1;
}

// Decodes base64 into out (must hold strlen(in)); returns bytes written or -1 on bad input.
static long base64_decode(const char *in, unsigned char *out) {
    long n = 0;
    int quad[4], q = 0;
    for (const char *p = in; *p; p++) {
        if (*p == '=' || isspace((unsigned char)*p)) continue;
        int v = base64_val((unsigned char)*p);
        if (v < 0) return -1;
        quad[q++] = v;
        if (q == 4) {
            out[n++] = (unsigned char)((quad[0] << 2) | (quad[1] >> 4));
            out[n++] = (unsigned char)(((quad[1] & 15) << 4) | (quad[2] >> 2));
            out[n++] = (unsigned char)(((quad[2] & 3) << 6) | quad[3]);
            q = 0;
        }
    }
    if (q == 2) out[n++] = (unsigned char)((quad[0] << 2) | (quad[1] >> 4));
    else if (q == 3) {
        out[n++] = (unsigned char)((quad[0] << 2) | (quad[1] >> 4));
        out[n++] = (unsigned char)(((quad[1] & 15) << 4) | (quad[2] >> 2));
    } else if (q != 0) return -1;
    return n;
}

static void ca_add(int fd, char *args) {
    char *name = strtok(args, " ");
    char *b64 = strtok(NULL, "");
    if (!name || !b64) { send_line(fd, "err usage: ca add <name> <base64>\n"); return; }
    if (!valid_cert_name(name)) { send_line(fd, "err bad-name\n"); return; }
    mkdir(LAB_DIR, 0755);
    mkdir(CACERTS_DIR, 0755);
    size_t cap = strlen(b64) + 4;
    unsigned char *der = malloc(cap);
    if (!der) { send_line(fd, "err oom\n"); return; }
    long n = base64_decode(b64, der);
    if (n <= 0) { free(der); send_line(fd, "err bad-base64\n"); return; }
    char path[256];
    snprintf(path, sizeof path, "%s/%s", CACERTS_DIR, name);
    FILE *f = fopen(path, "wb");
    if (!f) { free(der); send_line(fd, "err write %d\n", errno); return; }
    size_t wrote = fwrite(der, 1, (size_t)n, f);
    fclose(f);
    free(der);
    chmod(path, 0644);
    if (wrote != (size_t)n) { send_line(fd, "err short-write\n"); return; }
    send_line(fd, "ok file=%s bytes=%ld\n", name, n);
}

static void ca_clear(int fd) {
    DIR *d = opendir(CACERTS_DIR);
    int n = 0;
    if (d) {
        struct dirent *e;
        while ((e = readdir(d))) {
            if (e->d_name[0] == '.') continue;
            char path[320];
            snprintf(path, sizeof path, "%s/%s", CACERTS_DIR, e->d_name);
            if (unlink(path) == 0) n++;
        }
        closedir(d);
    }
    send_line(fd, "ok cleared=%d\n", n);
}

static void ca_list(int fd) {
    char buf[2048] = "";
    size_t used = 0;
    DIR *d = opendir(CACERTS_DIR);
    if (d) {
        struct dirent *e;
        while ((e = readdir(d))) {
            if (e->d_name[0] == '.') continue;
            int k = snprintf(buf + used, sizeof buf - used, "%s%s", used ? "," : "", e->d_name);
            if (k < 0 || (size_t)k >= sizeof buf - used) break;
            used += (size_t)k;
        }
        closedir(d);
    }
    send_line(fd, "ok list=%s\n", buf);
}

static void ca_on(int fd) {
    FILE *f = fopen(SCRIPT_PATH, "w");
    if (!f) { send_line(fd, "err script %d\n", errno); return; }
    fputs(CA_SCRIPT, f);
    fclose(f);
    chmod(SCRIPT_PATH, 0755);
    int r = system("sh " SCRIPT_PATH " >" CA_LOG " 2>&1");
    send_line(fd, "%s ca=%d count=%d\n", r == 0 ? "ok" : "err-ca",
              ca_active() ? 1 : 0, count_files(CA_DIR));
}

static void ca_off(int fd) {
    const char *names[2] = { "zygote64", "zygote" };
    for (int i = 0; i < 2; i++) {
        int p = pid_of(names[i]);
        if (p <= 0) continue;
        char cmd[512];
        snprintf(cmd, sizeof cmd,
            "nsenter -t %d -m -- sh -c 'umount " CA_DIR " 2>/dev/null; umount " CA_APEX " 2>/dev/null' 2>/dev/null",
            p);
        int r = system(cmd); (void)r;
    }
    int r = system("umount " CA_DIR " 2>/dev/null; umount " CA_APEX " 2>/dev/null");
    (void)r;
    int active = ca_active();
    send_line(fd, "ok ca=%d count=%d restarting-zygote\n", active, count_files(CA_DIR));
    system("(setprop ctl.restart zygote) >/dev/null 2>&1 &");
}


// ---------------------------------------------------------------------------------------------
// `sim <args...>`: runs the root-side SIM helper (Java, app_process) and returns its one JSON line.
// The helper lives at /data/local/tmp/lab/simhelper.jar (built by build.sh: rootd/simhelper).
static void sim_cmd(int fd, char *args) {
    // tokens: no shell is involved; reject anything that is not [A-Za-z0-9 ._:=/-]
    for (const char *p = args; *p; p++) {
        if (!(isalnum((unsigned char)*p) || *p == ' ' || *p == '.' || *p == '_' || *p == ':' || *p == '=' || *p == '/' || *p == '-')) {
            send_line(fd, "{\"ok\":false,\"error\":\"bad args\"}\n");
            return;
        }
    }
    if (access(SIM_HELPER, R_OK) != 0) {
        send_line(fd, "{\"ok\":false,\"error\":\"falta %s (adb push simhelper.jar)\"}\n", SIM_HELPER);
        return;
    }
    int pipefd[2];
    if (pipe(pipefd) != 0) { send_line(fd, "{\"ok\":false,\"error\":\"pipe\"}\n"); return; }
    pid_t pid = fork();
    if (pid < 0) { close(pipefd[0]); close(pipefd[1]); send_line(fd, "{\"ok\":false,\"error\":\"fork\"}\n"); return; }
    if (pid == 0) {
        dup2(pipefd[1], STDOUT_FILENO);
        int devnull = open("/dev/null", O_WRONLY);
        if (devnull >= 0) dup2(devnull, STDERR_FILENO);
        close(pipefd[0]); close(pipefd[1]);
        setenv("CLASSPATH", SIM_HELPER, 1);
        setenv("ANDROID_ROOT", "/system", 0);
        setenv("ANDROID_DATA", "/data", 0);
        // argv: app_process /system/bin SimHelper <tokens...>
        char *argv[32];
        int n = 0;
        argv[n++] = (char *)"app_process";
        argv[n++] = (char *)"/system/bin";
        argv[n++] = (char *)"SimHelper";
        char *save = NULL;
        for (char *tok = strtok_r(args, " \t", &save); tok && n < 31; tok = strtok_r(NULL, " \t", &save)) argv[n++] = tok;
        argv[n] = NULL;
        execv("/system/bin/app_process", argv);
        _exit(127);
    }
    close(pipefd[1]);
    size_t cap = 131072, used = 0;
    char *out = malloc(cap);
    if (!out) { close(pipefd[0]); kill(pid, SIGKILL); waitpid(pid, NULL, 0); send_line(fd, "{\"ok\":false,\"error\":\"oom\"}\n"); return; }
    struct pollfd pfd = { .fd = pipefd[0], .events = POLLIN };
    int done = 0, timed_out = 0;
    while (!done) {
        int pr = poll(&pfd, 1, 30000);
        if (pr == 0) { timed_out = 1; break; }           // helper stuck: kill it
        if (pr < 0) { if (errno == EINTR) continue; break; }
        char chunk[4096];
        ssize_t r = read(pipefd[0], chunk, sizeof chunk);
        if (r <= 0) break;                                // EOF
        size_t room = cap - used - 1;
        if (room > (size_t)r) room = (size_t)r;
        if (room > 0) { memcpy(out + used, chunk, room); used += room; }
    }
    close(pipefd[0]);
    if (timed_out) kill(pid, SIGKILL);
    int st = 0; waitpid(pid, &st, 0);
    // one line out: any newline inside the JSON text becomes a space
    for (size_t i = 0; i < used; i++) if (out[i] == '\n' || out[i] == '\r') out[i] = ' ';
    out[used] = 0;
    if (used == 0) {
        send_line(fd, "{\"ok\":false,\"error\":\"sim helper sin salida (rc=%d)\"}\n", WIFEXITED(st) ? WEXITSTATUS(st) : -1);
    } else {
        // send_line() buffers 4 KB; a dump is larger, so write the whole JSON line directly.
        size_t off = 0, len = strlen(out);
        while (off < len) {
            ssize_t w = write(fd, out + off, len - off);
            if (w <= 0) break;
            off += (size_t)w;
        }
        (void)!write(fd, "\n", 1);
    }
    free(out);
}

// ---------------------------------------------------------------------------------------------
// `posil <hexframe> [timeout_ms]`: sends ONE POSIL frame straight to /dev/socket/posild and
// returns every frame that came back (`ok <hex>`), stopping at the first reply frame (type 0)
// or at the deadline. This helper runs as root, so it is not subject to posrelay's PED
// deny-list (ids 63, 86, 128-157, 241, 65528-65535); the agent in Lab Master is the client.
#define POSILD_PATH "/dev/socket/posild"

static int hex_nib(int c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static void posil_cmd(int fd, char *args) {
    char *hex = strtok(args, " \t");
    char *tms = strtok(NULL, " \t");
    if (!hex) { send_line(fd, "err usage: posil <hexframe> [timeout_ms]\n"); return; }
    size_t hn = strlen(hex);
    if (hn < 16 || (hn & 1) || hn > 40000) { send_line(fd, "err bad-hex\n"); return; }
    int timeout_ms = tms ? atoi(tms) : 3000;
    if (timeout_ms < 50) timeout_ms = 50;
    if (timeout_ms > 120000) timeout_ms = 120000;
    size_t blen = hn / 2;
    unsigned char *buf = malloc(blen);
    if (!buf) { send_line(fd, "err oom\n"); return; }
    for (size_t i = 0; i < blen; i++) {
        int a = hex_nib((unsigned char)hex[2 * i]), b = hex_nib((unsigned char)hex[2 * i + 1]);
        if (a < 0 || b < 0) { free(buf); send_line(fd, "err bad-hex\n"); return; }
        buf[i] = (unsigned char)((a << 4) | b);
    }
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    if (s < 0) { int e = errno; free(buf); send_line(fd, "err socket %d\n", e); return; }
    struct sockaddr_un sa;
    memset(&sa, 0, sizeof sa);
    sa.sun_family = AF_UNIX;
    snprintf(sa.sun_path, sizeof sa.sun_path, "%s", POSILD_PATH);
    if (connect(s, (struct sockaddr *)&sa, sizeof sa) != 0) {
        int e = errno; close(s); free(buf); send_line(fd, "err connect %d\n", e); return;
    }
    size_t off = 0;
    while (off < blen) {
        ssize_t w = write(s, buf + off, blen - off);
        if (w <= 0) break;
        off += (size_t)w;
    }
    free(buf);
    size_t cap = 65536, used = 0;
    unsigned char *in = malloc(cap);
    if (!in) { close(s); send_line(fd, "err oom\n"); return; }
    struct timeval t0;
    gettimeofday(&t0, NULL);
    long deadline = t0.tv_sec * 1000L + t0.tv_usec / 1000L + timeout_ms;
    for (;;) {
        struct timeval now;
        gettimeofday(&now, NULL);
        long left = deadline - (now.tv_sec * 1000L + now.tv_usec / 1000L);
        if (left <= 0) break;
        struct pollfd pfd = { .fd = s, .events = POLLIN };
        int pr = poll(&pfd, 1, (int)left);
        if (pr <= 0) break;
        if (used + 4096 > cap) {
            if (cap >= 262144) break;
            unsigned char *n = realloc(in, cap * 2);
            if (!n) break;
            in = n; cap *= 2;
        }
        ssize_t r = read(s, in + used, cap - used);
        if (r <= 0) break;
        used += (size_t)r;
        size_t pos = 0; int done = 0;
        while (pos + 4 <= used) {
            size_t flen = ((size_t)in[pos] << 24) | ((size_t)in[pos + 1] << 16) |
                          ((size_t)in[pos + 2] << 8) | in[pos + 3];
            if (flen < 1 || flen > 8192 || pos + 4 + flen > used) break;
            if (in[pos + 4] == 0) { done = 1; break; }   // type 0 = solicited reply
            pos += 4 + flen;
        }
        if (done) break;
    }
    close(s);
    char *out = malloc(used * 2 + 8);
    if (!out) { free(in); send_line(fd, "err oom\n"); return; }
    size_t n = 0;
    memcpy(out, "ok ", 3); n = 3;
    for (size_t i = 0; i < used; i++) n += (size_t)sprintf(out + n, "%02x", in[i]);
    out[n++] = '\n';
    size_t woff = 0;
    while (woff < n) {
        ssize_t w = write(fd, out + woff, n - woff);
        if (w <= 0) break;
        woff += (size_t)w;
    }
    free(out);
    free(in);
}

static void handle(int fd, char *line) {
    size_t n = strlen(line);
    while (n && (line[n - 1] == '\n' || line[n - 1] == '\r' || line[n - 1] == ' ')) line[--n] = 0;
    if (strcmp(line, "ping") == 0) { send_line(fd, "pong\n"); return; }
    if (strncmp(line, "posil ", 6) == 0) { posil_cmd(fd, line + 6); return; }
    if (strncmp(line, "sim", 3) == 0 && (line[3] == ' ' || line[3] == 0)) { sim_cmd(fd, line + 3 + (line[3] == ' ')); return; }
    if (strcmp(line, "status") == 0) { status_reply(fd); return; }
    if (strncmp(line, "ca add ", 7) == 0) { ca_add(fd, line + 7); return; }
    if (strcmp(line, "ca clear") == 0) { ca_clear(fd); return; }
    if (strcmp(line, "ca list") == 0) { ca_list(fd); return; }
    if (strcmp(line, "ca on") == 0) { ca_on(fd); return; }
    if (strcmp(line, "ca off") == 0) { ca_off(fd); return; }
    if (strcmp(line, "frida on") == 0) {
        if (pid_of("frida-server") == 0) {
            int r = system("(nohup " FRIDA " -D >" FRIDA_LOG " 2>&1 &)");
            (void)r;
            usleep(700000);
        }
        send_line(fd, "ok frida=%d\n", pid_of("frida-server"));
        return;
    }
    if (strcmp(line, "frida off") == 0) {
        int p = pid_of("frida-server");
        if (p > 0) kill(p, SIGKILL);
        usleep(200000);
        send_line(fd, "ok frida=%d\n", pid_of("frida-server"));
        return;
    }
    send_line(fd, "err unknown\n");
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);
    mkdir(LAB_DIR, 0755);
    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) return 1;
    int one = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof addr);
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons(9092);
    if (bind(s, (struct sockaddr *)&addr, sizeof addr) < 0) return 1;
    if (listen(s, 8) < 0) return 1;
    for (;;) {
        int c = accept(s, NULL, NULL);
        if (c < 0) { if (errno == EINTR) continue; break; }
        char *buf = malloc(65536);
        if (!buf) { close(c); continue; }
        size_t off = 0;
        while (off < 65535) {
            ssize_t r = read(c, buf + off, 1);
            if (r <= 0) break;
            if (buf[off] == '\n') break;
            off++;
        }
        buf[off] = 0;
        if (off > 0) handle(c, buf);
        free(buf);
        close(c);
    }
    return 0;
}
