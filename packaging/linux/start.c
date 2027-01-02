// Starts FolderWorX with the Java that comes with it. lib/app/folderworx.cfg, which jpackage wrote, says how.
// jpackage's own starter crashes for root, before Java has even begun.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <langinfo.h>
#include <limits.h>
#include <locale.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <jni.h>

typedef jint (*Create)(JavaVM **, void **, void *);

static char home[PATH_MAX];
static int words;
static char **word;

static int fail(const char *why) {
    fprintf(stderr, "FolderWorX could not start: %s\n", why);
    return 1;
}

static void *need(void *p) {
    if (!p) exit(fail("there is not enough memory."));
    return p;
}

// Puts the program's own folder wherever the text says $APPDIR.
static char *filled(const char *text) {
    const char *mark = "$APPDIR";
    size_t n = strlen(text) + 1;
    for (const char *p = text; (p = strstr(p, mark)); p += strlen(mark)) n += strlen(home) + 8;
    char *out = need(malloc(n)), *to = out;
    while (*text) {
        if (!strncmp(text, mark, strlen(mark))) { to += sprintf(to, "%s/lib/app", home); text += strlen(mark); }
        else *to++ = *text++;
    }
    *to = 0;
    return out;
}

// As Java itself does it: in whatever way the system writes file names.
static jstring text(JNIEnv *env, const char *s) {
    jclass system = (*env)->FindClass(env, "java/lang/System"), string = (*env)->FindClass(env, "java/lang/String");
    jobject encoding = (*env)->CallStaticObjectMethod(env, system, (*env)->GetStaticMethodID(env, system, "getProperty", "(Ljava/lang/String;)Ljava/lang/String;"), (*env)->NewStringUTF(env, "sun.jnu.encoding"));
    jsize n = (jsize)strlen(s);
    jbyteArray bytes = (*env)->NewByteArray(env, n);
    if (!bytes) return NULL;
    (*env)->SetByteArrayRegion(env, bytes, 0, n, (const jbyte *)s);
    return (*env)->NewObject(env, string, (*env)->GetMethodID(env, string, "<init>", "([BLjava/lang/String;)V"), bytes, encoding);
}

static int run(void) {
    char file[PATH_MAX + 64];
    snprintf(file, sizeof file, "%s/lib/app/folderworx.cfg", home);
    FILE *f = fopen(file, "r");
    if (!f) return fail("lib/app/folderworx.cfg is missing.");
    JavaVMOption options[64];
    memset(options, 0, sizeof options);
    int count = 1;
    char *path = need(strdup("-Djava.class.path=")), *row = NULL;
    size_t size = 0;
    while (getline(&row, &size, f) > 0) {
        row[strcspn(row, "\r\n")] = 0;
        char *value = strchr(row, '=');
        if (!value) continue;
        *value++ = 0;
        if (!strcmp(row, "app.classpath")) {
            char *more = filled(value);
            path = need(realloc(path, strlen(path) + strlen(more) + 2));
            if (path[strlen(path) - 1] != '=') strcat(path, ":");
            strcat(path, more);
            free(more);
        } else if (!strcmp(row, "java-options")) {
            if (count == 64) return fail("there are too many options.");
            options[count++].optionString = filled(value);
        }
    }
    free(row);
    fclose(f);
    options[0].optionString = path;

    snprintf(file, sizeof file, "%s/lib/runtime/lib/server/libjvm.so", home);
    void *java = dlopen(file, RTLD_NOW | RTLD_GLOBAL);
    if (!java) return fail(dlerror());
    Create create;
    *(void **)&create = dlsym(java, "JNI_CreateJavaVM");
    JavaVM *vm;
    JNIEnv *env;
    JavaVMInitArgs args = { JNI_VERSION_10, count, options, JNI_FALSE };
    if (!create || create(&vm, (void **)&env, &args) != JNI_OK) return fail("Java did not start.");

    jclass start = (*env)->FindClass(env, "org/folderworx/desktop/MainKt");
    jmethodID entry = start ? (*env)->GetStaticMethodID(env, start, "main", "([Ljava/lang/String;)V") : NULL;
    jobjectArray given = entry ? (*env)->NewObjectArray(env, words - 1, (*env)->FindClass(env, "java/lang/String"), NULL) : NULL;
    for (int i = 1; given && i < words && !(*env)->ExceptionCheck(env); i++) (*env)->SetObjectArrayElement(env, given, i - 1, text(env, word[i]));
    if (given && !(*env)->ExceptionCheck(env)) (*env)->CallStaticVoidMethod(env, start, entry, given);
    int bad = !given || (*env)->ExceptionCheck(env);
    if (bad) (*env)->ExceptionDescribe(env);
    // Waits until the window is closed.
    (*vm)->DestroyJavaVM(vm);
    return bad;
}

static void *begin(void *none) {
    (void)none;
    exit(run());
}

int main(int argc, char **argv) {
    words = argc > 0 ? argc : 1;
    word = argv;
    ssize_t n = readlink("/proc/self/exe", home, sizeof home - 1);
    if (n <= 0 || n >= (ssize_t)sizeof home - 1) return fail("its own folder can't be found.");
    home[n] = 0;
    // From <folder>/bin/folderworx to <folder>.
    for (int i = 0; i < 2; i++) { char *s = strrchr(home, '/'); if (!s) return fail("its own folder can't be found."); *s = 0; }
    // Without any language, as root often is, Java could not read names with more than plain English letters.
    if (setlocale(LC_CTYPE, "") && !strcmp(nl_langinfo(CODESET), "ANSI_X3.4-1968") && setlocale(LC_CTYPE, "C.UTF-8")) {
        const char *all = getenv("LC_ALL");
        setenv(all && *all ? "LC_ALL" : "LC_CTYPE", "C.UTF-8", 1);
    }
    setlocale(LC_CTYPE, "C");
    // Java wants a thread of its own, the first one's stack is special.
    pthread_attr_t how;
    pthread_t thread;
    pthread_attr_init(&how);
    pthread_attr_setstacksize(&how, 8 << 20);
    if (pthread_create(&thread, &how, begin, NULL)) return fail("there is not enough memory.");
    pthread_join(thread, NULL);
    return 0;
}
