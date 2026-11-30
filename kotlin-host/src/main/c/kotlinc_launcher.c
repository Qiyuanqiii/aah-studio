/* The APK starts this executable from PackageManager's nativeLibraryDir.
 * Each supported mode invokes a fixed tool packaged in the APK. */
#include <jni.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef jint (JNICALL *CreateVm)(JavaVM **, void **, void *);

int main(int argc, char **argv) {
    const char *home = getenv("JAVA_HOME");
    int first_option = 1;
    const char *tool_name = "org/jetbrains/kotlin/cli/jvm/K2JVMCompiler";
    if (argc > 1 && strcmp(argv[1], "--manifest-merger") == 0) {
        first_option = 2;
        tool_name = "dev/aah/apkpack/tool/ManifestMergeMain";
    }
    int separator = first_option;
    while (separator < argc && strcmp(argv[separator], "--") != 0) {
        ++separator;
    }
    if (home == NULL || home[0] != '/' || separator == argc || separator - first_option > 32) {
        fputs("Invalid packaged JVM invocation\n", stderr);
        return 2;
    }
    char library[PATH_MAX];
    int length = snprintf(library, sizeof(library), "%s/lib/server/libjvm.so", home);
    if (length < 0 || (size_t)length >= sizeof(library)) return 2;
    void *hotspot = dlopen(library, RTLD_NOW | RTLD_GLOBAL);
    if (hotspot == NULL) {
        fprintf(stderr, "Cannot load packaged JVM: %s\n", dlerror());
        return 1;
    }
    CreateVm create_vm = (CreateVm)dlsym(hotspot, "JNI_CreateJavaVM");
    if (create_vm == NULL) {
        fputs("JNI_CreateJavaVM missing from packaged JVM\n", stderr);
        return 1;
    }
    JavaVMOption options[32] = {0};
    for (int i = first_option; i < separator; ++i) options[i - first_option].optionString = argv[i];
    JavaVMInitArgs config = {
        .version = JNI_VERSION_1_6, .nOptions = separator - first_option,
        .options = options, .ignoreUnrecognized = JNI_FALSE,
    };
    JavaVM *vm = NULL;
    JNIEnv *env = NULL;
    if (create_vm(&vm, (void **)&env, &config) != JNI_OK) {
        fputs("Could not initialize packaged JVM\n", stderr);
        return 1;
    }
    int result = 1;
    jclass compiler = (*env)->FindClass(env, tool_name);
    if (compiler == NULL) goto done;
    jmethodID main_method = (*env)->GetStaticMethodID(env, compiler, "main", "([Ljava/lang/String;)V");
    if (main_method == NULL) goto done;
    jclass string = (*env)->FindClass(env, "java/lang/String");
    if (string == NULL) goto done;
    jobjectArray args = (*env)->NewObjectArray(env, argc - separator - 1, string, NULL);
    if (args == NULL) goto done;
    for (int i = separator + 1; i < argc; ++i) {
        jstring arg = (*env)->NewStringUTF(env, argv[i]);
        if (arg == NULL) goto done;
        (*env)->SetObjectArrayElement(env, args, i - separator - 1, arg);
        (*env)->DeleteLocalRef(env, arg);
        if ((*env)->ExceptionCheck(env)) goto done;
    }
    (*env)->CallStaticVoidMethod(env, compiler, main_method, args);
    result = (*env)->ExceptionCheck(env) ? 1 : 0;
done:
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionDescribe(env);
    (*vm)->DestroyJavaVM(vm);
    return result;
}
