// rootdctl — one-shot client for labrootd (debug from adb: status, ca list, ca on, ...).
#include <arpa/inet.h>
#include <netinet/in.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: rootdctl <ping|status|ca list|ca clear|ca on|ca off|frida on|frida off>\n");
        return 2;
    }
    char cmd[4096];
    snprintf(cmd, sizeof cmd, "%s", argv[1]);
    for (int i = 2; i < argc; i++) {
        strncat(cmd, " ", sizeof(cmd) - strlen(cmd) - 1);
        strncat(cmd, argv[i], sizeof(cmd) - strlen(cmd) - 1);
    }
    int s = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in a;
    memset(&a, 0, sizeof a);
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    a.sin_port = htons(9092);
    if (connect(s, (struct sockaddr *)&a, sizeof a) < 0) { perror("connect"); return 1; }
    dprintf(s, "%s\n", cmd);
    char buf[4096];
    ssize_t n = read(s, buf, sizeof buf - 1);
    if (n > 0) { buf[n] = 0; fputs(buf, stdout); }
    close(s);
    return 0;
}
