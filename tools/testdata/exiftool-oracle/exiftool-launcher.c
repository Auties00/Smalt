/*
 * exiftool.exe for the Windows runners: runs the ExifTool Perl distribution that oracles.py installs next to it
 * (exiftool-perl/exiftool) with the perl on PATH, passing its own command line on unchanged, so that every argument
 * reaches ExifTool as the caller quoted it, and returns ExifTool's exit status. Phil Harvey's Windows executable is
 * published only for the latest releases, while the GitHub tags of the Perl distribution stay.
 */
#include <stdio.h>
#include <stdlib.h>
#include <wchar.h>
#include <windows.h>

int wmain(void) {
    wchar_t *rest = GetCommandLineW();
    /* skip this program's own name, quoted or not, as the C runtime parses it */
    if (*rest == L'"') {
        rest++;
        while (*rest && *rest != L'"') {
            rest++;
        }
        if (*rest) {
            rest++;
        }
    } else {
        while (*rest && *rest != L' ' && *rest != L'\t') {
            rest++;
        }
    }
    wchar_t directory[MAX_PATH];
    DWORD length = GetModuleFileNameW(NULL, directory, MAX_PATH);
    if (length == 0 || length >= MAX_PATH) {
        fwprintf(stderr, L"exiftool launcher: cannot find its own path\n");
        return 127;
    }
    wchar_t *slash = wcsrchr(directory, L'\\');
    if (slash != NULL) {
        *slash = 0;
    }
    size_t size = wcslen(directory) + wcslen(rest) + 64;
    wchar_t *line = malloc(size * sizeof(wchar_t));
    if (line == NULL) {
        return 127;
    }
    swprintf(line, size, L"perl \"%ls\\exiftool-perl\\exiftool\"%ls", directory, rest);
    STARTUPINFOW startup;
    ZeroMemory(&startup, sizeof startup);
    startup.cb = sizeof startup;
    startup.dwFlags = STARTF_USESTDHANDLES;
    startup.hStdInput = GetStdHandle(STD_INPUT_HANDLE);
    startup.hStdOutput = GetStdHandle(STD_OUTPUT_HANDLE);
    startup.hStdError = GetStdHandle(STD_ERROR_HANDLE);
    PROCESS_INFORMATION process;
    if (!CreateProcessW(NULL, line, NULL, NULL, TRUE, 0, NULL, NULL, &startup, &process)) {
        fwprintf(stderr, L"exiftool launcher: cannot run perl (error %lu); ExifTool needs perl on PATH\n",
                 GetLastError());
        return 127;
    }
    WaitForSingleObject(process.hProcess, INFINITE);
    DWORD code = 1;
    GetExitCodeProcess(process.hProcess, &code);
    CloseHandle(process.hThread);
    CloseHandle(process.hProcess);
    free(line);
    return (int) code;
}
