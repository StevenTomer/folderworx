// Starts FolderWorX with the Java that comes with it. app\options.txt says how.
#include <windows.h>
#include <shobjidl.h>
#include <shellapi.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <jni.h>

typedef jint (JNICALL *Create)(JavaVM **, void **, void *);

static int fail(const wchar_t *why) {
    wchar_t text[600];
    _snwprintf(text, 599, L"FolderWorX could not start: %ls\n\nUnpacking or installing it again may help.", why);
    text[599] = 0;
    MessageBoxW(NULL, text, L"FolderWorX", MB_ICONERROR);
    return 1;
}

// Java takes its options in the program's character set. The manifest makes that UTF-8, but only since Windows 10 1903.
// Before that, a folder whose name doesn't fit into that has a short name, too.
static int narrow(const wchar_t *w, char *out, int size) {
    BOOL lost = FALSE;
    if (WideCharToMultiByte(CP_ACP, WC_NO_BEST_FIT_CHARS, w, -1, out, size, NULL, &lost) && !lost) return 1;
    wchar_t s[MAX_PATH];
    DWORD n = GetShortPathNameW(w, s, MAX_PATH);
    lost = FALSE;
    return n && n < MAX_PATH && WideCharToMultiByte(CP_ACP, WC_NO_BEST_FIT_CHARS, s, -1, out, size, NULL, &lost) && !lost;
}

int WINAPI wWinMain(HINSTANCE self, HINSTANCE none, LPWSTR line, int show) {
    (void)self; (void)none; (void)line; (void)show;
    wchar_t home[MAX_PATH * 4], file[MAX_PATH * 4 + 64];
    DWORD n = GetModuleFileNameW(NULL, home, MAX_PATH * 4);
    if (!n || n >= MAX_PATH * 4) return fail(L"its folder has too long a name.");
    *wcsrchr(home, L'\\') = 0;
    SetDllDirectoryW(L""); // Nothing from whatever folder is current.
    SetCurrentProcessExplicitAppUserModelID(L"org.folderworx.FolderWorX");

    char base[MAX_PATH * 4];
    if (!narrow(home, base, sizeof base)) return fail(L"Java can't read the name of its folder. Move it to another one.");
    _snwprintf(file, MAX_PATH * 4 + 63, L"%ls\\app\\options.txt", home);
    FILE *f = _wfopen(file, L"rb");
    if (!f) return fail(L"app\\options.txt is missing.");
    static JavaVMOption options[64];
    static char row[65536];
    int count = 0;
    while (count < 64 && fgets(row, sizeof row, f)) {
        row[strcspn(row, "\r\n")] = 0;
        if (!*row) continue;
        size_t places = 0;
        for (char *p = row; (p = strstr(p, "$HOME")); p += 5) places++;
        char *o = malloc(strlen(row) + places * strlen(base) + 1), *to = o;
        if (!o) return fail(L"there is not enough memory.");
        for (char *p = row; *p;) {
            if (!strncmp(p, "$HOME", 5)) { strcpy(to, base); to += strlen(base); p += 5; } else *to++ = *p++;
        }
        *to = 0;
        options[count++].optionString = o;
    }
    fclose(f);

    _snwprintf(file, MAX_PATH * 4 + 63, L"%ls\\runtime\\bin\\server\\jvm.dll", home);
    HMODULE java = LoadLibraryExW(file, NULL, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!java) {
        // What it needs lies one folder further up.
        wchar_t up[MAX_PATH * 4 + 64];
        _snwprintf(up, MAX_PATH * 4 + 63, L"%ls\\runtime\\bin", home);
        SetDllDirectoryW(up);
        java = LoadLibraryW(file);
    }
    if (!java) return fail(L"its Java is missing or damaged.");
    Create create = (Create)(void *)GetProcAddress(java, "JNI_CreateJavaVM");
    JavaVM *vm; JNIEnv *env;
    JavaVMInitArgs args = { JNI_VERSION_10, count, options, JNI_FALSE };
    if (!create || create(&vm, (void **)&env, &args) != JNI_OK) return fail(L"Java did not start. There may not be enough memory.");

    int words = 0;
    wchar_t **word = CommandLineToArgvW(GetCommandLineW(), &words);
    jclass start = (*env)->FindClass(env, "org/folderworx/desktop/MainKt");
    jmethodID entry = start ? (*env)->GetStaticMethodID(env, start, "main", "([Ljava/lang/String;)V") : NULL;
    if (!entry) return fail(L"parts of it are missing.");
    jobjectArray given = (*env)->NewObjectArray(env, words > 1 ? words - 1 : 0, (*env)->FindClass(env, "java/lang/String"), NULL);
    for (int i = 1; i < words; i++) (*env)->SetObjectArrayElement(env, given, i - 1, (*env)->NewString(env, (const jchar *)word[i], (jsize)wcslen(word[i])));
    (*env)->CallStaticVoidMethod(env, start, entry, given);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        fail(L"something unexpected went wrong.");
        ExitProcess(1);
    }
    (*vm)->DestroyJavaVM(vm);
    return 0;
}
