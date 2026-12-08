// bindmount-ns — bind-mount a file into another process's mount namespace.
// usage: bindmount-ns <pid> <source> <target>
//
// Why: toybox nsenter on this build resolves the target pid to 0, so it cannot
// enter zygote's namespace. setns() directly is the whole job.
#define _GNU_SOURCE
#include <fcntl.h>
#include <sched.h>
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 4) {
        fprintf(stderr, "usage: %s <pid> <source> <target>\n", argv[0]);
        return 2;
    }

    char path[64];
    snprintf(path, sizeof(path), "/proc/%s/ns/mnt", argv[1]);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        perror(path);
        return 3;
    }
    if (setns(fd, CLONE_NEWNS) != 0) {
        perror("setns");
        return 4;
    }
    close(fd);

    if (mount(argv[2], argv[3], NULL, MS_BIND, NULL) != 0) {
        perror("mount");
        return 5;
    }
    printf("bound %s -> %s\n", argv[2], argv[3]);
    return 0;
}
