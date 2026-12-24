/*
 * acexec: run a program that lives in the app's private storage.
 *
 * Android (10 and later) does not let an app execve() a file in its own data
 * folder, but it does let the system linker load one. This small program is
 * shipped in the APK's native library folder (the one place an app may exec
 * from) under the name libacexec.so. The app makes symlinks to it, for example
 *
 *     <jdk>/bin/java  ->  <nativeLibraryDir>/libacexec.so
 *
 * and keeps the real program next to the symlink as "<name>.real". When the
 * symlink is run, acexec starts the real program through the system linker
 * (or directly on Android 9, which has no such restriction).
 *
 * It knows nothing about the JDK or AAPT2, so the downloaded tools can change
 * version without this binary changing.
 */
#include <android/api-level.h>
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define SUFFIX ".real"

static int die(const char *what, const char *path) {
    fprintf(stderr, "acexec: %s: %s: %s\n", what, path ? path : "(null)", strerror(errno));
    return 126;
}

/* Put "<dir of real>/../lib" at the front of LD_LIBRARY_PATH so the program
 * finds the libraries installed beside it even if the caller cleared the
 * environment. */
static void prepend_lib_dir(const char *real) {
    char dir[PATH_MAX];
    size_t n = strlen(real);
    if (n >= sizeof dir) return;
    memcpy(dir, real, n + 1);
    char *slash = strrchr(dir, '/');
    if (!slash) return;
    *slash = '\0';

    const char *old = getenv("LD_LIBRARY_PATH");
    size_t need = strlen(dir) + sizeof "/../lib" + (old ? strlen(old) + 1 : 0);
    char *value = malloc(need);
    if (!value) return;
    if (old && *old) snprintf(value, need, "%s/../lib:%s", dir, old);
    else snprintf(value, need, "%s/../lib", dir);
    setenv("LD_LIBRARY_PATH", value, 1);
    free(value);
}

int main(int argc, char **argv) {
    const char *self = argc > 0 ? argv[0] : NULL;
    if (!self || !strchr(self, '/')) {
        fprintf(stderr, "acexec: run me through a symlink with a full path (got \"%s\")\n",
                self ? self : "");
        return 127;
    }

    char real[PATH_MAX];
    if (snprintf(real, sizeof real, "%s%s", self, SUFFIX) >= (int) sizeof real) {
        errno = ENAMETOOLONG;
        return die("path too long", self);
    }
    if (access(real, R_OK) != 0) return die("cannot read", real);

    prepend_lib_dir(real);

    char **next = calloc((size_t) argc + 2, sizeof *next);
    if (!next) return die("out of memory", real);

    if (android_get_device_api_level() >= 29) {
        const char *linker = sizeof(void *) == 8 ? "/system/bin/linker64" : "/system/bin/linker";
        next[0] = (char *) linker;
        next[1] = real;
        for (int i = 1; i < argc; i++) next[i + 1] = argv[i];
        execv(linker, next);
        return die("cannot start through the system linker", real);
    }

    next[0] = real;
    for (int i = 1; i < argc; i++) next[i] = argv[i];
    execv(real, next);
    return die("cannot start", real);
}
