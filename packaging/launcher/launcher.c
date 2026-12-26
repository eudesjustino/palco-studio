/*
 * Palco Studio - launcher nativo para Windows.
 * Localiza o JRE embutido (runtime\bin\javaw.exe) e inicia a aplicação Java
 * com o classpath do pacote, sem janela de console.
 */
#include <windows.h>
#include <stdio.h>

static void append(wchar_t *dst, size_t cap, const wchar_t *src) {
    wcsncat(dst, src, cap - wcslen(dst) - 1);
}

int WINAPI wWinMain(HINSTANCE hInstance, HINSTANCE hPrev, PWSTR cmdLine, int show) {
    (void) hInstance; (void) hPrev; (void) cmdLine; (void) show;
    wchar_t exePath[MAX_PATH];
    DWORD len = GetModuleFileNameW(NULL, exePath, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) {
        MessageBoxW(NULL, L"Não foi possível determinar a pasta do Palco Studio.", L"Palco Studio", MB_ICONERROR);
        return 1;
    }
    wchar_t dir[MAX_PATH];
    wcscpy(dir, exePath);
    wchar_t *slash = wcsrchr(dir, L'\\');
    if (slash) *slash = L'\0';

    wchar_t javaw[MAX_PATH * 2];
    wcscpy(javaw, dir);
    append(javaw, MAX_PATH * 2, L"\\runtime\\bin\\javaw.exe");
    if (GetFileAttributesW(javaw) == INVALID_FILE_ATTRIBUTES) {
        MessageBoxW(NULL,
            L"O runtime Java não foi encontrado em runtime\\bin\\javaw.exe.\n"
            L"Extraia todo o conteúdo do ZIP mantendo a estrutura de pastas.",
            L"Palco Studio", MB_ICONERROR);
        return 1;
    }

    wchar_t cmd[8192];
    _snwprintf(cmd, 8192,
        L"\"%ls\" -Dpalco.home=\"%ls\" -Dfile.encoding=UTF-8 "
        L"-Xms128m -Xmx768m -XX:+UseG1GC -XX:MaxGCPauseMillis=40 -XX:ReservedCodeCacheSize=128m "
        L"-cp \"%ls\\app\\*;%ls\\app\\lib\\*\" br.com.palco.Launcher",
        javaw, dir, dir, dir);

    STARTUPINFOW si;
    PROCESS_INFORMATION pi;
    ZeroMemory(&si, sizeof(si));
    si.cb = sizeof(si);
    ZeroMemory(&pi, sizeof(pi));
    if (!CreateProcessW(javaw, cmd, NULL, NULL, FALSE, 0, NULL, dir, &si, &pi)) {
        MessageBoxW(NULL, L"Falha ao iniciar o Palco Studio (não foi possível executar o Java).",
                    L"Palco Studio", MB_ICONERROR);
        return 1;
    }
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return 0;
}
