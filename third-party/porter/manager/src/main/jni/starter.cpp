// Adapted from Porter's starter.cpp for Supernova. Shell only, fixed entry point,
// no process replacement, root support, debug flags or user-provided APK path.
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main() {
    if (getuid() != 2000) return 1;
    char apk[PATH_MAX] = {};
    auto length = readlink("/proc/self/exe", apk, sizeof(apk) - 1);
    if (length <= 0 || length >= sizeof(apk) - 1) return 2;
    auto lib = strstr(apk, "/lib/");
    if (!lib) return 2;
    strcpy(lib, "/base.apk");
    if (access(apk, R_OK) || setenv("CLASSPATH", apk, 1)) return 3;

    // Wait for the child to detach before the wireless debugging session closes.
    int fds[2];
    if (pipe(fds)) return 4;
    pid_t pid = fork();
    if (pid < 0) return 4;
    if (pid > 0) {
        close(fds[1]);
        char ready;
        return read(fds[0], &ready, 1) == 1 ? 0 : 5;
    }
    close(fds[0]);
    if (setsid() < 0 || chdir("/")) return 5;
    int fd = open("/dev/null", O_RDWR);
    if (fd < 0) return 5;
    for (int i = 0; i <= 2; ++i) if (dup2(fd, i) < 0) return 5;
    if (fd > 2) close(fd);
    if (write(fds[1], "1", 1) != 1) return 5;
    close(fds[1]);
    execl("/system/bin/app_process", "app_process", "/system/bin", "--nice-name=supernova_agent",
          "eu.darken.porter.privileged.PorterServer", nullptr);
    return 6;
}
