// nsrun — enter another process's mount namespace, then either bind-mount a file
// or stat a path, to prove what that namespace actually sees.
//
//   nsrun <pid> bind <source> <target>
//   nsrun <pid> stat <path>
//
// toybox nsenter on this build resolves the target pid to 0, so setns() directly.
#define _GNU_SOURCE
#include <fcntl.h>
#include <sched.h>
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <unistd.h>

static int enter_ns(const char *pid) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%s/ns/mnt", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        perror(path);
        return -1;
    }
    if (setns(fd, CLONE_NEWNS) != 0) {
        perror("setns");
        close(fd);
        return -1;
    }
    close(fd);
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 4) {
        fprintf(stderr, "usage: %s <pid> bind <src> <dst> | %s <pid> stat <path>\n", argv[0], argv[0]);
        return 2;
    }
    if (enter_ns(argv[1]) != 0) return 3;

    if (strcmp(argv[2], "bind") == 0) {
        if (argc != 5) return 2;
        if (mount(argv[3], argv[4], NULL, MS_BIND, NULL) != 0) {
            perror("mount");
            return 5;
        }
        printf("bound %s -> %s\n", argv[3], argv[4]);
        return 0;
    }

    if (strcmp(argv[2], "stat") == 0) {
        struct stat st;
        if (stat(argv[3], &st) != 0) {
            perror(argv[3]);
            return 6;
        }
        printf("%s size=%lld ino=%llu mode=%o\n", argv[3], (long long)st.st_size,
               (unsigned long long)st.st_ino, st.st_mode & 07777);
        return 0;
    }

    fprintf(stderr, "unknown mode %s\n", argv[2]);
    return 2;
}
