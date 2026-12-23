#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <linux/fs.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

static int copy_path(JNIEnv * env, jbyteArray arr, char out[PATH_MAX]) {
    if (arr == NULL) return EINVAL;
    jsize n = (*env)->GetArrayLength(env, arr);
    if (n <= 0) return EINVAL;
    if ((size_t) n >= PATH_MAX) return ENAMETOOLONG;
    (*env)->GetByteArrayRegion(env, arr, 0, n, (jbyte *) out);
    if ((*env)->ExceptionCheck(env)) return -1;
    out[n] = '\0';
    return memchr(out, '\0', (size_t) n) != NULL ? EINVAL : 0;
}

JNIEXPORT jint JNICALL
Java_com_dkapp_data_repo_AtomicNoReplaceNative_nativeRenameNoReplace(
    JNIEnv * env,
    jobject thiz,
    jbyteArray src_bytes,
    jbyteArray dst_bytes
) {
    (void) thiz;
    char src[PATH_MAX];
    char dst[PATH_MAX];
    int err = copy_path(env, src_bytes, src);
    if (err != 0) return err;
    err = copy_path(env, dst_bytes, dst);
    if (err != 0) return err;

    errno = 0;
    if (syscall(SYS_renameat2, AT_FDCWD, src, AT_FDCWD, dst, RENAME_NOREPLACE) != 0) {
        return errno > 0 ? errno : EIO;
    }

    char * s1 = strrchr(src, '/');
    char * s2 = strrchr(dst, '/');
    if (dst[0] == '/' && s1 && s2 && (s1 - src) == (s2 - dst) &&
        memcmp(src, dst, (size_t) (s2 - dst)) == 0) {
        *s2 = '\0';
        int fd = open(s2 == dst ? "/" : dst, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (fd >= 0) {
            fsync(fd);
            close(fd);
        }
    }
    return 0;
}
