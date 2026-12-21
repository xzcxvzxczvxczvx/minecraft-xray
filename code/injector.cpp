// injector.exe  --  Phase 0a: classic DLL injection into the Minecraft JVM.
//
// Finds the target process (javaw.exe by default), then injects prism.dll the
// textbook way: VirtualAllocEx a buffer for the DLL path, WriteProcessMemory the
// path in, and CreateRemoteThread on kernel32!LoadLibraryW pointed at it. The
// remote thread's exit code is the loaded HMODULE (low 32 bits) -> nonzero means
// the DLL mapped. (Later Phase 0/3 work: graduate to manual mapping for stealth.)
//
// Usage:  injector.exe [process.exe | PID] [full\path\to\prism.dll]
//   defaults: process = javaw.exe, dll = prism.dll next to the injector.
//   If the first arg is all digits it is treated as an exact PID (so headless
//   tests can target a throwaway JVM and never the live game's javaw.exe).
#include <windows.h>
#include <tlhelp32.h>
#include <cstdio>

static DWORD find_pid(const wchar_t* name) {
    DWORD pid = 0;
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (snap == INVALID_HANDLE_VALUE) return 0;
    PROCESSENTRY32W e{}; e.dwSize = sizeof(e);
    if (Process32FirstW(snap, &e)) {
        do {
            if (_wcsicmp(e.szExeFile, name) == 0) { pid = e.th32ProcessID; break; }
        } while (Process32NextW(snap, &e));
    }
    CloseHandle(snap);
    return pid;
}

static bool all_digits(const wchar_t* s) {
    if (!s || !*s) return false;
    for (const wchar_t* p = s; *p; ++p) if (*p < L'0' || *p > L'9') return false;
    return true;
}

int wmain(int argc, wchar_t** argv) {
    const wchar_t* target = (argc > 1) ? argv[1] : L"javaw.exe";

    wchar_t dll[MAX_PATH];
    if (argc > 2) {
        wcscpy_s(dll, MAX_PATH, argv[2]);
    } else {
        GetModuleFileNameW(nullptr, dll, MAX_PATH);
        wchar_t* slash = wcsrchr(dll, L'\\');
        if (slash) wcscpy_s(slash + 1, MAX_PATH - (slash + 1 - dll), L"prism.dll");
    }
    if (GetFileAttributesW(dll) == INVALID_FILE_ATTRIBUTES) {
        wprintf(L"[injector] dll not found: %s\n", dll);
        return 1;
    }

    DWORD pid = all_digits(target) ? (DWORD)_wtoi(target) : find_pid(target);
    if (!pid) { wprintf(L"[injector] target not running: %s\n", target); return 1; }
    wprintf(L"[injector] target=%s pid=%lu\n", target, pid);
    wprintf(L"[injector] dll=%s\n", dll);

    HANDLE proc = OpenProcess(
        PROCESS_CREATE_THREAD | PROCESS_VM_OPERATION | PROCESS_VM_WRITE |
        PROCESS_VM_READ | PROCESS_QUERY_INFORMATION, FALSE, pid);
    if (!proc) { wprintf(L"[injector] OpenProcess failed (%lu)\n", GetLastError()); return 1; }

    SIZE_T bytes = (wcslen(dll) + 1) * sizeof(wchar_t);
    void* remote = VirtualAllocEx(proc, nullptr, bytes, MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
    if (!remote) { wprintf(L"[injector] VirtualAllocEx failed (%lu)\n", GetLastError()); CloseHandle(proc); return 1; }

    if (!WriteProcessMemory(proc, remote, dll, bytes, nullptr)) {
        wprintf(L"[injector] WriteProcessMemory failed (%lu)\n", GetLastError());
        VirtualFreeEx(proc, remote, 0, MEM_RELEASE); CloseHandle(proc); return 1;
    }

    auto loadlib = (LPTHREAD_START_ROUTINE)GetProcAddress(
        GetModuleHandleW(L"kernel32.dll"), "LoadLibraryW");
    HANDLE th = CreateRemoteThread(proc, nullptr, 0, loadlib, remote, 0, nullptr);
    if (!th) {
        wprintf(L"[injector] CreateRemoteThread failed (%lu)\n", GetLastError());
        VirtualFreeEx(proc, remote, 0, MEM_RELEASE); CloseHandle(proc); return 1;
    }

    WaitForSingleObject(th, 8000);
    DWORD loaded = 0; GetExitCodeThread(th, &loaded);   // low 32 bits of HMODULE
    wprintf(L"[injector] LoadLibraryW -> 0x%08lx  (%s)\n",
            loaded, loaded ? L"DLL mapped" : L"FAILED to map");

    VirtualFreeEx(proc, remote, 0, MEM_RELEASE);
    CloseHandle(th);
    CloseHandle(proc);
    return loaded ? 0 : 2;
}
