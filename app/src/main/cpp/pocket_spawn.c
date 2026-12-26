/*
 * LocalSkydive-S25Ultra — Thinking Brain v3 · Level 3 (5.1)
 * libpocketspawn.so — طبقة تشغيل عمليات جذرية (fork/execve/setsid/pipe) لساندبوكس PRoot.
 *
 * الغرض:
 *   تشغيل `proot ... python3 ...` أو `proot ... /bin/sh -c ...` كعملية مستقلة في مجموعة/جلسة
 *   خاصة بها (setsid ⇒ pgid == pid)، مع:
 *     - أنبوبان مستقلان لالتقاط stdout و stderr (يقرأهما Kotlin بحد 256KB).
 *     - مهلة زمنية: Kotlin يستدعي nativeWaitFor(pid, timeoutMs) ثم عند انتهائها
 *       nativeKillGroup(pid, SIGTERM) ← انتظار 1.5s ← nativeKillGroup(pid, SIGKILL) ← nativeReap.
 *     - prctl(PR_SET_PDEATHSIG, SIGKILL) في الابن: لو قُتل التطبيق لا تبقى عمليات يتيمة.
 *
 * ملاحظة قانونية: هذا الملف كود أصلي خاص بالمشروع (Apache/BSD-compatible) ولا يحتوي أي
 * جزء من proot (GPL-2.0). يُستدعى proot كمُنفَّذ منفصل عبر execve (فصل العملية Out-of-process).
 *
 * JNI class: com.localskydive.agent.sandbox.PocketSpawn (Kotlin object · @JvmStatic external).
 */

#include <jni.h>
#include <android/log.h>

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#define LOG_TAG "PocketSpawn"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* ------------------------------------------------------------------------- */
/* helpers                                                                    */
/* ------------------------------------------------------------------------- */

static void free_c_array(char **list, size_t count) {
    if (!list) return;
    for (size_t i = 0; i < count; i++) {
        free(list[i]);
    }
    free(list);
}

/** يحوّل jobjectArray من Strings إلى مصفوفة C منتهية بـ NULL (تُحرَّر بـ free_c_array). */
static char **to_c_array(JNIEnv *env, jobjectArray arr, size_t *count_out) {
    *count_out = 0;
    if (arr == NULL) return NULL;
    jsize len = (*env)->GetArrayLength(env, arr);
    if (len < 0) return NULL;
    char **out = (char **) calloc((size_t) len + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring s = (jstring) (*env)->GetObjectArrayElement(env, arr, i);
        if (s == NULL) {
            out[i] = strdup("");
            continue;
        }
        const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
        out[i] = utf ? strdup(utf) : strdup("");
        if (utf) (*env)->ReleaseStringUTFChars(env, s, utf);
        (*env)->DeleteLocalRef(env, s);
    }
    out[len] = NULL;
    *count_out = (size_t) len;
    return out;
}

static void write_status(JNIEnv *env, jintArray jstatus, jint value) {
    if (jstatus == NULL) return;
    jint v = value;
    (*env)->SetIntArrayRegion(env, jstatus, 0, 1, &v);
}

/* ------------------------------------------------------------------------- */
/* nativeSpawn                                                                */
/* ------------------------------------------------------------------------- */

/*
 * class PocketSpawn {
 *   static native long nativeSpawn(String[] argv, String[] envp, String cwd,
 *                                  int stdinFd, int[] outFds);
 * }
 *
 * argv[0] = المسار الكامل للمُنفَّذ (مثال: <nativeLibraryDir>/libproot_bin.so).
 * envp    = بيئة كاملة (لا تُورَث بيئة التطبيق إطلاقاً).
 * cwd     = مجلد العمل داخل الـrootfs (مثل "/workspace") أو null.
 * stdinFd = fd جاهز للـstdin أو -1 (يُفتح /dev/null). ملكية الـfd تنتقل للابن وتُغلق في الأب.
 * outFds  = مصفوفة بطول 2 تُملأ بـ [stdoutReadFd, stderrReadFd] — على Kotlin إغلاقهما.
 *
 * القيمة المعادة: pid (>0) عند النجاح، أو سالب (-errno) عند الفشل.
 */
JNIEXPORT jlong JNICALL
Java_com_localskydive_agent_sandbox_PocketSpawn_nativeSpawn(
        JNIEnv *env, jclass clazz,
        jobjectArray jargv, jobjectArray jenvp, jstring jcwd,
        jint stdinFd, jintArray joutFds) {
    (void) clazz;
    if (jargv == NULL) return (jlong) (-EINVAL);

    size_t argc = 0, envc = 0;
    char **argv = to_c_array(env, jargv, &argc);
    if (!argv || argc == 0) {
        free_c_array(argv, argc);
        return (jlong) (-EINVAL);
    }
    char **envp = to_c_array(env, jenvp, &envc);

    char cwd_buf[PATH_MAX];
    cwd_buf[0] = '\0';
    if (jcwd != NULL) {
        const char *u = (*env)->GetStringUTFChars(env, jcwd, NULL);
        if (u) {
            snprintf(cwd_buf, sizeof(cwd_buf), "%s", u);
            (*env)->ReleaseStringUTFChars(env, jcwd, u);
        }
    }

    int outPipe[2] = { -1, -1 };
    int errPipe[2] = { -1, -1 };
    if (pipe(outPipe) != 0) {
        int e = errno;
        LOGE("pipe(stdout) failed: %s", strerror(e));
        free_c_array(argv, argc);
        free_c_array(envp, envc);
        return (jlong) (-e);
    }
    if (pipe(errPipe) != 0) {
        int e = errno;
        LOGE("pipe(stderr) failed: %s", strerror(e));
        close(outPipe[0]);
        close(outPipe[1]);
        free_c_array(argv, argc);
        free_c_array(envp, envc);
        return (jlong) (-e);
    }

    /* طرفا القراءة للأب فقط — لا يُورَّثان لأي exec لاحق. */
    fcntl(outPipe[0], F_SETFD, FD_CLOEXEC);
    fcntl(errPipe[0], F_SETFD, FD_CLOEXEC);

    pid_t pid = fork();
    if (pid < 0) {
        int e = errno;
        LOGE("fork failed: %s", strerror(e));
        close(outPipe[0]); close(outPipe[1]);
        close(errPipe[0]); close(errPipe[1]);
        free_c_array(argv, argc);
        free_c_array(envp, envc);
        return (jlong) (-e);
    }

    if (pid == 0) {
        /* ------------------------------ child ------------------------------ */
        /* جلسة/مجموعة عمليات جديدة: pgid = pid ⇒ kill(-pid, sig) يقتل الشجرة كلها. */
        setsid();
        /* لو مات التطبيق الأب تُقتل العملية تلقائياً (لا يتامى). */
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        signal(SIGPIPE, SIG_DFL);
        sigset_t empty;
        sigemptyset(&empty);
        sigprocmask(SIG_SETMASK, &empty, NULL);

        if (stdinFd >= 0) {
            dup2(stdinFd, STDIN_FILENO);
        } else {
            int devnull = open("/dev/null", O_RDONLY);
            if (devnull >= 0) {
                dup2(devnull, STDIN_FILENO);
                if (devnull > STDERR_FILENO) close(devnull);
            }
        }
        dup2(outPipe[1], STDOUT_FILENO);
        dup2(errPipe[1], STDERR_FILENO);

        if (outPipe[1] > STDERR_FILENO) close(outPipe[1]);
        if (errPipe[1] > STDERR_FILENO) close(errPipe[1]);
        close(outPipe[0]);
        close(errPipe[0]);
        if (stdinFd > STDERR_FILENO) close(stdinFd);

        if (cwd_buf[0] != '\0') {
            if (chdir(cwd_buf) != 0) {
                dprintf(STDERR_FILENO, "PocketSpawn: chdir(%s): %s\n", cwd_buf, strerror(errno));
                _exit(127);
            }
        }

        execve(argv[0], argv, envp);
        int err = errno;
        dprintf(STDERR_FILENO, "PocketSpawn: execve(%s): %s\n", argv[0], strerror(err));
        _exit(err == ENOENT ? 127 : 126);
    }

    /* ------------------------------ parent ------------------------------ */
    close(outPipe[1]);
    close(errPipe[1]);
    if (stdinFd >= 0) close(stdinFd);
    free_c_array(argv, argc);
    free_c_array(envp, envc);

    if (joutFds != NULL) {
        jint fds[2] = { outPipe[0], errPipe[0] };
        (*env)->SetIntArrayRegion(env, joutFds, 0, 2, fds);
    } else {
        close(outPipe[0]);
        close(errPipe[0]);
    }
    return (jlong) pid;
}

/* ------------------------------------------------------------------------- */
/* nativeWaitFor                                                              */
/* ------------------------------------------------------------------------- */

/*
 * static native int nativeWaitFor(long pid, int timeoutMs, int[] statusOut);
 * عودة:  1 = انتهت طبيعياً (statusOut[0] = exit code)
 *        2 = قُتلت بإشارة   (statusOut[0] = رقم الإشارة)
 *        0 = ما زالت تعمل بعد انتهاء المهلة
 *       -1 = خطأ waitpid
 * timeoutMs <= 0 → تحقّق فوري بلا انتظار.
 */
JNIEXPORT jint JNICALL
Java_com_localskydive_agent_sandbox_PocketSpawn_nativeWaitFor(
        JNIEnv *env, jclass clazz, jlong jpid, jint timeoutMs, jintArray jstatus) {
    (void) clazz;
    pid_t pid = (pid_t) jpid;
    if (pid <= 0) return -1;

    int status = 0;
    long waited = 0;
    const long stepMs = 20;
    const long limit = timeoutMs > 0 ? (long) timeoutMs : 0;

    for (;;) {
        pid_t r = waitpid(pid, &status, WNOHANG);
        if (r == pid) break;
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (limit <= 0 || waited >= limit) return 0;
        usleep((useconds_t) (stepMs * 1000));
        waited += stepMs;
    }

    if (WIFEXITED(status)) {
        write_status(env, jstatus, (jint) WEXITSTATUS(status));
        return 1;
    }
    if (WIFSIGNALED(status)) {
        write_status(env, jstatus, (jint) WTERMSIG(status));
        return 2;
    }
    write_status(env, jstatus, -1);
    return 1;
}

/* ------------------------------------------------------------------------- */
/* nativeReap                                                                 */
/* ------------------------------------------------------------------------- */

/*
 * static native int nativeReap(long pid, int[] statusOut);
 * انتظار حاجز بعد SIGKILL (لتفادي zombie). نفس دلالات العودة: 1 / 2 / -1.
 */
JNIEXPORT jint JNICALL
Java_com_localskydive_agent_sandbox_PocketSpawn_nativeReap(
        JNIEnv *env, jclass clazz, jlong jpid, jintArray jstatus) {
    (void) clazz;
    pid_t pid = (pid_t) jpid;
    if (pid <= 0) return -1;
    int status = 0;
    for (;;) {
        pid_t r = waitpid(pid, &status, 0);
        if (r == pid) break;
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
    }
    if (WIFEXITED(status)) {
        write_status(env, jstatus, (jint) WEXITSTATUS(status));
        return 1;
    }
    if (WIFSIGNALED(status)) {
        write_status(env, jstatus, (jint) WTERMSIG(status));
        return 2;
    }
    write_status(env, jstatus, -1);
    return 1;
}

/* ------------------------------------------------------------------------- */
/* nativeKillGroup                                                            */
/* ------------------------------------------------------------------------- */

/*
 * static native int nativeKillGroup(long pid, int signal);
 * kill(-pid, sig) أولاً (مجموعة العمليات كاملة)، وإن لم توجد المجموعة kill(pid, sig).
 * عودة: 0 نجاح أو -errno.
 */
JNIEXPORT jint JNICALL
Java_com_localskydive_agent_sandbox_PocketSpawn_nativeKillGroup(
        JNIEnv *env, jclass clazz, jlong jpid, jint sig) {
    (void) env;
    (void) clazz;
    pid_t pid = (pid_t) jpid;
    if (pid <= 0) return (jint) (-EINVAL);
    if (kill(-pid, (int) sig) == 0) return 0;
    int e = errno;
    if (e == ESRCH) {
        if (kill(pid, (int) sig) == 0) return 0;
        return (jint) (-errno);
    }
    return (jint) (-e);
}

/* ------------------------------------------------------------------------- */
/* nativeGroupExists                                                          */
/* ------------------------------------------------------------------------- */

/* static native int nativeGroupExists(long pid); → 1 إذا كانت المجموعة/العملية حيّة. */
JNIEXPORT jint JNICALL
Java_com_localskydive_agent_sandbox_PocketSpawn_nativeGroupExists(
        JNIEnv *env, jclass clazz, jlong jpid) {
    (void) env;
    (void) clazz;
    pid_t pid = (pid_t) jpid;
    if (pid <= 0) return 0;
    if (kill(-pid, 0) == 0) return 1;
    if (errno == ESRCH && kill(pid, 0) == 0) return 1;
    return 0;
}

/* ------------------------------------------------------------------------- */
/* nativeRead / nativeCloseFd                                                 */
/* ------------------------------------------------------------------------- */

/*
 * static native int nativeRead(int fd, byte[] buf, int off, int len);
 * قراءة واحدة (read(2)) بحد أقصى 8KB في النداء؛ عودة: عدد البايتات، 0=EOF، سالب=-errno.
 */
JNIEXPORT jint JNICALL
Java_com_localskydive_agent_sandbox_PocketSpawn_nativeRead(
        JNIEnv *env, jclass clazz, jint fd, jbyteArray jbuf, jint off, jint len) {
    (void) clazz;
    if (jbuf == NULL || fd < 0 || off < 0 || len <= 0) return (jint) (-EINVAL);
    jsize alen = (*env)->GetArrayLength(env, jbuf);
    if (off > alen || (jsize) len > alen - off) return (jint) (-EINVAL);

    char tmp[8192];
    size_t want = (size_t) len > sizeof(tmp) ? sizeof(tmp) : (size_t) len;
    ssize_t n;
    do {
        n = read((int) fd, tmp, want);
    } while (n < 0 && errno == EINTR);
    if (n < 0) return (jint) (-errno);
    if (n > 0) {
        (*env)->SetByteArrayRegion(env, jbuf, (jsize) off, (jsize) n, (const jbyte *) tmp);
    }
    return (jint) n;
}

/* static native void nativeCloseFd(int fd); */
JNIEXPORT void JNICALL
Java_com_localskydive_agent_sandbox_PocketSpawn_nativeCloseFd(
        JNIEnv *env, jclass clazz, jint fd) {
    (void) env;
    (void) clazz;
    if (fd >= 0) close((int) fd);
}
