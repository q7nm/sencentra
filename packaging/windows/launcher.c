#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <wchar.h>

static int error(const wchar_t *message) {
    MessageBoxW(NULL, message, L"Sencentra", MB_OK | MB_ICONERROR);
    return 1;
}

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE previous, PWSTR args, int show) {
    (void)instance;
    (void)previous;
    (void)show;
    static wchar_t root[32768], java[32768], command[32768];
    DWORD length = GetModuleFileNameW(NULL, root, 32768);
    if (!length || length >= 32768) return error(L"Cannot locate Sencentra.");
    wchar_t *slash = wcsrchr(root, L'\\');
    if (!slash) return error(L"Cannot locate installation directory.");
    *slash = L'\0';
    int n = _snwprintf(java, 32768, L"%ls\\runtime\\bin\\javaw.exe", root);
    if (n < 0 || n >= 32768) return error(L"Installation path is too long.");
    n = _snwprintf(command, 32768, L"%ls\\gtk\\loaders.cache", root);
    if (n < 0 || n >= 32768) return error(L"Installation path is too long.");
    if (GetFileAttributesW(command) == INVALID_FILE_ATTRIBUTES ||
        !SetEnvironmentVariableW(L"GDK_PIXBUF_MODULE_FILE", command))
        return error(L"GTK loader cache is missing. Reinstall Sencentra.");
    n = _snwprintf(command, 32768,
        L"\"%ls\" \"-Dsencentra.bundle.root=%ls\" -jar \"%ls\\Sencentra.jar\" %ls",
        java, root, root, args ? args : L"");
    if (n < 0 || n >= 32768) return error(L"Command line is too long.");
    STARTUPINFOW startup = {0};
    PROCESS_INFORMATION process = {0};
    startup.cb = sizeof(startup);
    if (!CreateProcessW(java, command, NULL, NULL, FALSE, 0, NULL, root, &startup, &process))
        return error(L"Cannot start bundled Java. Reinstall Sencentra.");
    CloseHandle(process.hThread);
    CloseHandle(process.hProcess);
    return 0;
}
