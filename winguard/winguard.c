/*
 * winguard.c — LanCast Windows 守护（OBS 共享）
 *
 * 对标安卓 LanGuard：
 *   - 常驻系统服务（SCM 注册，开机自启，失败自动重启），无托盘占位
 *   - UDP 15997 授权协议（与安卓守护同协议）：GUARD? / GUARD_NEED / GUARD_OK|<ip> / GUARD_DENY / PING
 *   - 收到未授权请求时，在活动用户会话里拉起验证 UI（服务在 session 0 不能弹窗）
 *   - 验证方式二选一：Windows Hello（指纹/人脸/PIN，走 UserConsentVerifier）或 Windows 账号密码（CredUI + LogonUser）
 *   - 通过后写入白名单，下次同 IP 自动放行
 *   - 全部动作写日志：%ProgramData%\LanCast\winguard.log
 *
 * 用法：
 *   winguard.exe                 无参 = 若服务未注册则自动注册并启动（需管理员），已注册则启动
 *   winguard.exe --install       注册为系统服务并启动
 *   winguard.exe --uninstall     停止并删除服务
 *   winguard.exe --run           前台运行（调试，不注册服务）
 *   winguard.exe --svc           服务模式（SCM 拉起时用）
 *   winguard.exe --ask <ip> <p>  内部：在用户会话弹验证窗
 */

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <winsock2.h>
#include <ws2tcpip.h>
#include <wtsapi32.h>
#include <userenv.h>
#include <wincred.h>
#include <shellapi.h>
#include <shlobj.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>

#define SVCNAME     L"LanCastWinGuard"
#define SVCDISPLAY  L"OBS 共享 · LanCast 守护"
#define SVCDESC     L"LanCast 局域网直推守护：负责本机投送授权，验证 Windows 身份（Windows Hello 或账号密码），并记录日志。"
#define GUARD_PORT  15997

static wchar_t g_log[MAX_PATH * 2];
static wchar_t g_wl[MAX_PATH * 2];
static volatile LONG g_stop = 0;
static SERVICE_STATUS_HANDLE g_ssh = NULL;

/* ---------------- 日志 ---------------- */
static void InitPaths(void)
{
    wchar_t base[MAX_PATH];
    if (!SHGetFolderPathW(NULL, CSIDL_COMMON_APPDATA, NULL, 0, base))
        wcscpy(base, L"C:\\ProgramData");
    wchar_t dir[MAX_PATH * 2];
    swprintf(dir, MAX_PATH * 2, L"%ls\\LanCast", base);
    CreateDirectoryW(dir, NULL);
    swprintf(g_log, MAX_PATH * 2, L"%ls\\winguard.log", dir);
    swprintf(g_wl,  MAX_PATH * 2, L"%ls\\whitelist.txt", dir);
}

static void LogA(const char *fmt, ...)
{
    char body[900];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(body, sizeof(body), fmt, ap);
    va_end(ap);

    SYSTEMTIME st;
    GetLocalTime(&st);
    char line[1100];
    int n = snprintf(line, sizeof(line), "[%04d-%02d-%02d %02d:%02d:%02d] %s\r\n",
                     st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond, body);
    if (n <= 0) return;
    if (n > (int)sizeof(line)) n = sizeof(line);

    HANDLE h = CreateFileW(g_log, FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE,
                           NULL, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
    if (h) {
        DWORD written = 0;
        WriteFile(h, line, (DWORD)n, &written, NULL);
        CloseHandle(h);
    }
}

/* ---------------- 白名单 ---------------- */
static BOOL WhitelistHas(const char *ip)
{
    FILE *f = _wfopen(g_wl, L"rb");
    if (!f) return FALSE;
    char line[128];
    BOOL found = FALSE;
    while (fgets(line, sizeof(line), f)) {
        char *p = line;
        while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') p++;
        char *e = p;
        while (*e && *e != '\r' && *e != '\n' && *e != ' ' && *e != '|') e++;
        char tmp[64];
        int len = (int)(e - p);
        if (len > 63) len = 63;
        memcpy(tmp, p, len);
        tmp[len] = 0;
        if (!strcmp(tmp, ip)) { found = TRUE; break; }
    }
    fclose(f);
    return found;
}

static void WhitelistAdd(const char *ip)
{
    if (WhitelistHas(ip)) return;
    FILE *f = _wfopen(g_wl, L"ab");
    if (!f) return;
    SYSTEMTIME st;
    GetLocalTime(&st);
    fprintf(f, "%s | approved %04d-%02d-%02d %02d:%02d:%02d\r\n",
            ip, st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond);
    fclose(f);
    LogA("whitelist add %s", ip);
}

/* ---------------- UDP 应答 ---------------- */
static void ReplyUdp(const char *ip, int port, const char *text)
{
    SOCKET s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s == INVALID_SOCKET) return;
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_port = htons((u_short)port);
    if (inet_pton(AF_INET, ip, &a.sin_addr) == 1)
        sendto(s, text, (int)strlen(text), 0, (struct sockaddr *)&a, sizeof(a));
    closesocket(s);
}

/* ---------------- 会话内拉起验证 UI ---------------- */
static BOOL SpawnAsk(const char *ip, int port)
{
    /* 服务运行在 session 0，弹窗必须在交互用户会话里 */
    DWORD sid = WTSGetActiveConsoleSessionId();
    if (sid == 0xFFFFFFFF) {
        LogA("SpawnAsk: no active console session");
        return FALSE;
    }
    HANDLE utok = NULL;
    if (!WTSQueryUserToken(sid, &utok)) {
        LogA("SpawnAsk: WTSQueryUserToken sid=%lu err=%lu", (unsigned long)sid,
             (unsigned long)GetLastError());
        return FALSE;
    }
    HANDLE prim = NULL;
    if (!DuplicateTokenEx(utok, TOKEN_ALL_ACCESS, NULL, SecurityImpersonation,
                          TokenPrimary, &prim)) {
        LogA("SpawnAsk: DuplicateTokenEx err=%lu", (unsigned long)GetLastError());
        CloseHandle(utok);
        return FALSE;
    }
    LPVOID env = NULL;
    CreateEnvironmentBlock(&env, prim, FALSE);

    wchar_t exe[MAX_PATH];
    GetModuleFileNameW(NULL, exe, MAX_PATH);
    wchar_t wip[64];
    MultiByteToWideChar(CP_ACP, 0, ip, -1, wip, 64);
    wchar_t cmd[900];
    swprintf(cmd, 900, L"\"%ls\" --ask %ls %d", exe, wip, port);

    STARTUPINFOW si;
    memset(&si, 0, sizeof(si));
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESHOWWINDOW;
    si.wShowWindow = SW_SHOWNORMAL;
    PROCESS_INFORMATION pi;
    memset(&pi, 0, sizeof(pi));

    BOOL ok = CreateProcessAsUserW(prim, NULL, cmd, NULL, NULL, FALSE,
                                   CREATE_UNICODE_ENVIRONMENT | CREATE_NO_WINDOW,
                                   env, NULL, &si, &pi);
    LogA("SpawnAsk: ip=%s port=%d session=%lu -> %s (err=%lu)", ip, port,
         (unsigned long)sid, ok ? "launched" : "FAILED", (unsigned long)GetLastError());
    if (ok) {
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
    }
    if (env) DestroyEnvironmentBlock(env);
    CloseHandle(prim);
    CloseHandle(utok);
    return ok;
}

/* ---------------- 服务 UDP 主循环 ---------------- */
static DWORD WINAPI UdpLoop(LPVOID unused)
{
    (void)unused;
    SOCKET s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s == INVALID_SOCKET) {
        LogA("UdpLoop: socket failed %d", WSAGetLastError());
        return 0;
    }
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = INADDR_ANY;
    a.sin_port = htons(GUARD_PORT);
    if (bind(s, (struct sockaddr *)&a, sizeof(a)) != 0) {
        LogA("UdpLoop: bind %d failed %d", GUARD_PORT, WSAGetLastError());
        closesocket(s);
        return 0;
    }
    LogA("UdpLoop: listening on UDP %d", GUARD_PORT);

    char buf[512];
    while (!g_stop) {
        fd_set fds;
        FD_ZERO(&fds);
        FD_SET(s, &fds);
        struct timeval tv;
        tv.tv_sec = 0;
        tv.tv_usec = 200000;
        int r = select(0, &fds, NULL, NULL, &tv);
        if (r <= 0) continue;

        struct sockaddr_in from;
        int fl = sizeof(from);
        int n = recvfrom(s, buf, sizeof(buf) - 1, 0, (struct sockaddr *)&from, &fl);
        if (n <= 0) continue;
        buf[n] = 0;

        char ip[64];
        inet_ntop(AF_INET, &from.sin_addr, ip, sizeof(ip));
        int port = ntohs(from.sin_port);
        LogA("recv %s:%d \"%s\"", ip, port, buf);

        if (!strncmp(buf, "GUARD?", 6)) {
            if (WhitelistHas(ip)) {
                ReplyUdp(ip, port, "GUARD_OK|trusted");
                LogA("reply GUARD_OK (trusted) -> %s:%d", ip, port);
            } else {
                ReplyUdp(ip, port, "GUARD_NEED");
                LogA("reply GUARD_NEED -> %s:%d", ip, port);
                SpawnAsk(ip, port);
            }
        } else if (!strncmp(buf, "PING", 4)) {
            ReplyUdp(ip, port, "GUARD_OK|winguard");
        } else if (!strncmp(buf, "GUARD_", 6)) {
            /* 由 UI 进程回报结果（同机会话内也可能直接发过来） */
            LogA("result from %s: %s", ip, buf);
        }
    }
    closesocket(s);
    return 0;
}

/* ---------------- 服务控制 ---------------- */
static void ReportStatus(DWORD state, DWORD winsock_startup_hint)
{
    if (!g_ssh) return;
    SERVICE_STATUS ss;
    memset(&ss, 0, sizeof(ss));
    ss.dwServiceType = SERVICE_WIN32_OWN_PROCESS;
    ss.dwCurrentState = state;
    ss.dwControlsAccepted = (state == SERVICE_RUNNING) ? SERVICE_ACCEPT_STOP : 0;
    ss.dwWin32ExitCode = 0;
    ss.dwServiceSpecificExitCode = 0;
    ss.dwCheckPoint = (state == SERVICE_START_PENDING || state == SERVICE_STOP_PENDING) ? 1 : 0;
    ss.dwWaitHint = (state == SERVICE_START_PENDING || state == SERVICE_STOP_PENDING) ? 3000 : 0;
    (void)winsock_startup_hint;
    SetServiceStatus(g_ssh, &ss);
}

static DWORD WINAPI CtrlHandler(DWORD ctrl, DWORD evtype, LPVOID evdata, LPVOID ctx)
{
    (void)evtype; (void)evdata; (void)ctx;
    if (ctrl == SERVICE_CONTROL_STOP || ctrl == SERVICE_CONTROL_SHUTDOWN) {
        ReportStatus(SERVICE_STOP_PENDING, 0);
        InterlockedExchange(&g_stop, 1);
        return NO_ERROR;
    }
    if (ctrl == SERVICE_CONTROL_INTERROGATE) {
        ReportStatus(SERVICE_RUNNING, 0);
        return NO_ERROR;
    }
    return ERROR_CALL_NOT_IMPLEMENTED;
}

static void ServiceMain(int argc, char **argv)
{
    (void)argc; (void)argv;
    g_ssh = RegisterServiceCtrlHandlerExW(SVCNAME, CtrlHandler, NULL);
    if (!g_ssh) return;
    ReportStatus(SERVICE_START_PENDING, 0);
    InitPaths();
    LogA("service starting (pid %lu) log=%ls\\..", (unsigned long)GetCurrentProcessId(), L"");
    WSADATA wsa;
    WSAStartup(MAKEWORD(2, 2), &wsa);
    ReportStatus(SERVICE_RUNNING, 0);
    HANDLE th = CreateThread(NULL, 0, UdpLoop, NULL, 0, NULL);
    while (!g_stop) Sleep(500);
    if (th) {
        WaitForSingleObject(th, 3000);
        CloseHandle(th);
    }
    WSACleanup();
    LogA("service stopped");
    ReportStatus(SERVICE_STOPPED, 0);
}

/* ---------------- 安装 / 卸载 ---------------- */
static void FailureActions(SC_HANDLE svc)
{
    SC_ACTION acts[3];
    acts[0].Type = SC_ACTION_RESTART; acts[0].Delay = 5000;
    acts[1].Type = SC_ACTION_RESTART; acts[1].Delay = 10000;
    acts[2].Type = SC_ACTION_NONE;    acts[2].Delay = 0;
    SERVICE_FAILURE_ACTIONSW fa;
    memset(&fa, 0, sizeof(fa));
    fa.dwResetPeriod = 86400;
    fa.cActions = 3;
    fa.lpsaActions = acts;
    ChangeServiceConfig2W(svc, SERVICE_CONFIG_FAILURE_ACTIONS, &fa);
}

static int SvcInstall(void)
{
    SC_HANDLE scm = OpenSCManagerW(NULL, NULL, SC_MANAGER_ALL_ACCESS);
    if (!scm) {
        wprintf(L"[错误] 打开服务管理器失败，错误码 %lu（需要以管理员身份运行）\n", GetLastError());
        return 1;
    }
    wchar_t exe[MAX_PATH];
    GetModuleFileNameW(NULL, exe, MAX_PATH);
    wchar_t cmd[MAX_PATH * 2];
    swprintf(cmd, MAX_PATH * 2, L"\"%ls\" --svc", exe);

    SC_HANDLE svc = CreateServiceW(scm, SVCNAME, SVCDISPLAY, SERVICE_ALL_ACCESS,
                                   SERVICE_WIN32_OWN_PROCESS, SERVICE_AUTO_START,
                                   SERVICE_ERROR_NORMAL, cmd, NULL, NULL, NULL, NULL, NULL);
    if (!svc) {
        DWORD err = GetLastError();
        if (err == ERROR_SERVICE_EXISTS) {
            svc = OpenServiceW(scm, SVCNAME, SERVICE_ALL_ACCESS);
            if (svc) {
                ChangeServiceConfigW(svc, SERVICE_NO_CHANGE, SERVICE_AUTO_START,
                                     SERVICE_NO_CHANGE, cmd, NULL, NULL, NULL, NULL,
                                     SVCDISPLAY, NULL);
                wprintf(L"[信息] 服务已存在，已更新为自动启动\n");
            }
        } else {
            wprintf(L"[错误] 创建服务失败，错误码 %lu\n", err);
            CloseServiceHandle(scm);
            return 1;
        }
    }
    if (svc) {
        SERVICE_DESCRIPTIONW sd;
        sd.lpDescription = (LPWSTR)SVCDESC;
        ChangeServiceConfig2W(svc, SERVICE_CONFIG_DESCRIPTION, &sd);
        FailureActions(svc);
        DWORD r = StartServiceW(svc, 0, NULL);
        if (r == ERROR_SERVICE_ALREADY_RUNNING)
            wprintf(L"[信息] 服务已在运行\n");
        else if (r)
            wprintf(L"[警告] 启动服务失败，错误码 %lu\n", r);
        else
            wprintf(L"[成功] 服务已注册并启动：%ls\n", SVCDISPLAY);
        CloseServiceHandle(svc);
    }
    CloseServiceHandle(scm);
    InitPaths();
    LogA("service installed: %ls", SVCNAME);
    return 0;
}

static int SvcUninstall(void)
{
    SC_HANDLE scm = OpenSCManagerW(NULL, NULL, SC_MANAGER_ALL_ACCESS);
    if (!scm) {
        wprintf(L"[错误] 打开服务管理器失败，错误码 %lu（需要管理员身份）\n", GetLastError());
        return 1;
    }
    SC_HANDLE svc = OpenServiceW(scm, SVCNAME, SERVICE_ALL_ACCESS);
    if (!svc) {
        wprintf(L"[信息] 服务未安装\n");
        CloseServiceHandle(scm);
        return 0;
    }
    SERVICE_STATUS st;
    ControlService(svc, SERVICE_CONTROL_STOP, &st);
    Sleep(1200);
    if (DeleteService(svc))
        wprintf(L"[成功] 服务已删除\n");
    else
        wprintf(L"[错误] 删除失败，错误码 %lu\n", GetLastError());
    CloseServiceHandle(svc);
    CloseServiceHandle(scm);
    return 0;
}

static int SvcQuery(void)
{
    SC_HANDLE scm = OpenSCManagerW(NULL, NULL, SC_MANAGER_CONNECT);
    if (!scm) return 0;
    SC_HANDLE svc = OpenServiceW(scm, SVCNAME, SERVICE_QUERY_STATUS);
    int installed = svc ? 1 : 0;
    if (svc) CloseServiceHandle(svc);
    CloseServiceHandle(scm);
    return installed;
}

/* ---------------- Base64（UTF-16LE → EncodedCommand） ---------------- */
static void B64(const unsigned char *in, int n, char *out)
{
    static const char tbl[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    int i = 0, o = 0;
    while (i + 2 < n) {
        out[o++] = tbl[in[i] >> 2];
        out[o++] = tbl[((in[i] & 3) << 4) | (in[i + 1] >> 4)];
        out[o++] = tbl[((in[i + 1] & 0xF) << 2) | (in[i + 2] >> 6)];
        out[o++] = tbl[in[i + 2] & 0x3F];
        i += 3;
    }
    if (i + 1 == n) {
        out[o++] = tbl[in[i] >> 2];
        out[o++] = tbl[(in[i] & 3) << 4];
        out[o++] = '=';
        out[o++] = '=';
    } else if (i + 2 == n) {
        out[o++] = tbl[in[i] >> 2];
        out[o++] = tbl[((in[i] & 3) << 4) | (in[i + 1] >> 4)];
        out[o++] = tbl[(in[i + 1] & 0xF) << 2];
        out[o++] = '=';
    }
    out[o] = 0;
}

/* Windows Hello（UserConsentVerifier）返回：0 = Verified */
static int HelloVerify(const char *ip)
{
    wchar_t wip[64];
    MultiByteToWideChar(CP_ACP, 0, ip, -1, wip, 64);
    wchar_t script[1600];
    swprintf(script, 1600,
        L"$u=[Windows.Security.Credentials.UI.UserConsentVerifier,Windows.Security.Credentials.UI,ContentType=WindowsRuntime];"
        L"$m=[System.WindowsRuntimeSystemExtensions].GetMethods()|Where-Object{$_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'}|Select-Object -First 1;"
        L"$op=$u::RequestVerificationAsync('LanCast: %ls 请求投送画面');"
        L"$t=$m.MakeGenericMethod([Windows.Security.Credentials.UI.UserConsentVerificationResult]).Invoke($null,@($op));"
        L"try{$t.Wait()}catch{exit 9};exit [int]$t.Result",
        wip);

    char *b64 = (char *)malloc(1600 * 4);
    if (!b64) return 9;
    B64((const unsigned char *)script, (int)(wcslen(script) * sizeof(wchar_t)), b64);

    wchar_t cmd[8192];
    swprintf(cmd, 8192,
        L"powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -EncodedCommand %hs", b64);
    free(b64);

    STARTUPINFOW si;
    memset(&si, 0, sizeof(si));
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESHOWWINDOW;
    si.wShowWindow = SW_SHOWNORMAL; /* Hello 框由系统画 */
    PROCESS_INFORMATION pi;
    memset(&pi, 0, sizeof(pi));
    if (!CreateProcessW(NULL, cmd, NULL, NULL, FALSE, CREATE_NO_WINDOW, NULL, NULL, &si, &pi)) {
        LogA("Hello: CreateProcess failed %lu", (unsigned long)GetLastError());
        return 9;
    }
    DWORD code = 9;
    WaitForSingleObject(pi.hProcess, 60000);
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    LogA("Hello: exit=%lu", (unsigned long)code);
    return (int)code;
}

/* 账号密码：CredUI 系统安全框 + LogonUser 校验 */
static int PasswordVerify(void)
{
    CREDUI_INFOW ui;
    memset(&ui, 0, sizeof(ui));
    ui.pszCaptionText = L"OBS 共享 · 身份验证";
    ui.pszMessageText = L"请输入本机 Windows 账号密码，授权这次画面投送";

    ULONG pack = 0;
    PVOID outAuth = NULL;
    ULONG outSize = 0;
    BOOL save = FALSE;
    DWORD r = CredUIPromptForWindowsCredentialsW(&ui, 0, &pack, NULL, 0,
                                                 &outAuth, &outSize, &save,
                                                 CREDUIWIN_ENUMERATE_CURRENT_USER);
    if (r != ERROR_SUCCESS) {
        LogA("CredUI: rc=%lu (1223 = 用户取消)", (unsigned long)r);
        if (outAuth) CoTaskMemFree(outAuth);
        return r == ERROR_CANCELLED ? 7 : 9;
    }

    wchar_t user[256], domain[256], pass[256];
    ULONG usz = 256, dsz = 256, psz = 256;
    user[0] = domain[0] = pass[0] = 0;
    BOOL unpacked = CredUnPackAuthenticationBufferW(0, outAuth, outSize,
                                                    user, &usz, domain, &dsz, pass, &psz);
    if (outAuth) CoTaskMemFree(outAuth);
    if (!unpacked) {
        LogA("CredUnPackAuthenticationBuffer failed %lu", (unsigned long)GetLastError());
        return 9;
    }
    LogA("CredUI: user=%ls domain=%ls", user, domain);

    HANDLE tok = NULL;
    BOOL ok = LogonUserW(user, domain[0] ? domain : NULL, pass,
                         LOGON32_LOGON_INTERACTIVE, LOGON32_PROVIDER_DEFAULT, &tok);
    SecureZeroMemory(pass, sizeof(pass));
    if (ok) {
        CloseHandle(tok);
        LogA("LogonUser: OK");
        return 0;
    }
    DWORD err = GetLastError();
    LogA("LogonUser: failed %lu", (unsigned long)err);
    MessageBoxW(NULL, L"账号或密码不正确。", L"OBS 共享 · 验证失败",
                MB_OK | MB_ICONERROR | MB_TOPMOST);
    return 9;
}

/* ---------------- UI 模式（用户会话内） ---------------- */
static int RunAsk(const char *ip, int port)
{
    InitPaths();
    LogA("ask UI start: %s:%d", ip, port);

    wchar_t wip[64];
    MultiByteToWideChar(CP_ACP, 0, ip, -1, wip, 64);
    wchar_t msg[700];
    swprintf(msg, 700,
        L"%ls 请求把 OBS 画面投送到本机（LanCast）。\n\n"
        L"[是]    用 Windows Hello 验证（指纹 / 人脸 / PIN）\n"
        L"[否]    改用 Windows 账号密码验证\n"
        L"[取消]  拒绝这次请求", wip);

    /* 尽量前台 */
    AllowSetForegroundWindow(ASFW_ANY);
    int r = MessageBoxW(NULL, msg, L"OBS 共享 · 授权请求",
                        MB_YESNOCANCEL | MB_ICONQUESTION | MB_TOPMOST | MB_SETFOREGROUND);
    if (r != IDYES && r != IDNO) {
        ReplyUdp(ip, port, "GUARD_DENY");
        LogA("ask: user denied");
        return 0;
    }

    int pass = 0;
    if (r == IDYES) {
        int h = HelloVerify(ip);
        if (h == 0) pass = 1;
        else {
            LogA("Hello not verified (code %d), falling back to password", h);
            int p = PasswordVerify();
            pass = (p == 0);
        }
    } else {
        int p = PasswordVerify();
        pass = (p == 0);
    }

    if (pass) {
        ReplyUdp(ip, port, "GUARD_OK|verified");
        WhitelistAdd(ip);
        LogA("ask: APPROVED %s", ip);
        MessageBoxW(NULL, L"验证通过，已授权并记住这台设备。", L"OBS 共享",
                    MB_OK | MB_ICONINFORMATION | MB_TOPMOST);
    } else {
        ReplyUdp(ip, port, "GUARD_DENY");
        LogA("ask: DENIED %s", ip);
        MessageBoxW(NULL, L"验证未通过，已拒绝这次请求。", L"OBS 共享",
                MB_OK | MB_ICONWARNING | MB_TOPMOST);
    }
    return 0;
}

/* ---------------- 入口 ---------------- */
int main(int argc, char **argv)
{
    /* 用宽字符命令行重新解析，避免中文路径问题 */
    int wargc = 0;
    LPWSTR *wargv = CommandLineToArgvW(GetCommandLineW(), &wargc);
    (void)argc; (void)argv;
    if (!wargv) return 1;

    /* 服务模式：无论参数如何，先尝试走 SCM 分发 */
    int is_svc = 0;
    for (int i = 1; i < wargc; i++)
        if (!wcscmp(wargv[i], L"--svc")) is_svc = 1;

    if (is_svc) {
        SERVICE_TABLE_ENTRYW tbl[2];
        tbl[0].lpServiceName = (LPWSTR)SVCNAME;
        tbl[0].lpServiceProc = (LPSERVICE_MAIN_FUNCTIONW)ServiceMain;
        tbl[1].lpServiceName = NULL;
        tbl[1].lpServiceProc = NULL;
        if (!StartServiceCtrlDispatcherW(tbl)) {
            /* 直接双击 exe 带 --svc 时也会到这里：转前台运行 */
            InitPaths();
            LogA("StartServiceCtrlDispatcher failed %lu, run inline", (unsigned long)GetLastError());
            g_ssh = NULL;
            WSADATA wsa;
            WSAStartup(MAKEWORD(2, 2), &wsa);
            UdpLoop(NULL);
            WSACleanup();
        }
        LocalFree(wargv);
        return 0;
    }

    if (wargc >= 2 && !wcscmp(wargv[1], L"--install"))   { int r = SvcInstall(); LocalFree(wargv); return r; }
    if (wargc >= 2 && !wcscmp(wargv[1], L"--uninstall")) { int r = SvcUninstall(); LocalFree(wargv); return r; }
    if (wargc >= 3 && !wcscmp(wargv[1], L"--ask")) {
        char aip[64], aport[32];
        WideCharToMultiByte(CP_ACP, 0, wargv[2], -1, aip, 64, NULL, NULL);
        WideCharToMultiByte(CP_ACP, 0, wargv[3], -1, aport, 32, NULL, NULL);
        int r = RunAsk(aip, atoi(aport));
        LocalFree(wargv);
        return r;
    }
    if (wargc >= 2 && !wcscmp(wargv[1], L"--run")) {
        InitPaths();
        LogA("foreground run");
        WSADATA wsa;
        WSAStartup(MAKEWORD(2, 2), &wsa);
        UdpLoop(NULL);
        WSACleanup();
        LocalFree(wargv);
        return 0;
    }
    if (wargc >= 2 && !wcscmp(wargv[1], L"--status")) {
        wprintf(L"%ls\n", SvcQuery() ? L"已注册" : L"未注册");
        LocalFree(wargv);
        return 0;
    }

    /* 无参：自动注册 */
    InitPaths();
    LogA("no-arg start: auto install");
    int r = SvcInstall();
    if (r == 0) {
        wprintf(L"\n服务列表里可以看到「%ls」。\n", SVCDISPLAY);
        wprintf(L"日志：%ls\n", g_log);
    }
    LocalFree(wargv);
    return r;
}
