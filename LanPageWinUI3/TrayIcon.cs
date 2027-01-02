using System.Runtime.InteropServices;

namespace LanPageWinUI3;

public sealed class TrayStatus
{
    public bool Running { get; init; }
    public string PrimaryIp { get; init; } = "";
    public int Port { get; init; } = 80;
    public string PortalUrl { get; init; } = "";
    public string AdminUrl { get; init; } = "";
    public string Version { get; init; } = "";
    public string StatusLine => Running
        ? I18n.T($"正在运行 · {(string.IsNullOrEmpty(PrimaryIp) ? "IP 未知" : $"{PrimaryIp}:{Port}")}")
        : I18n.T("服务未启动");
}

/// <summary>Windows 系统托盘图标与右键菜单（Win32 Shell_NotifyIcon）。</summary>
public sealed class TrayIcon : IDisposable
{
    private const int WM_TRAY = 0x8000 + 101;
    private const int GWLP_WNDPROC = -4;
    private const uint NIM_ADD = 0;
    private const uint NIM_MODIFY = 1;
    private const uint NIM_DELETE = 2;
    private const uint NIF_MESSAGE = 0x1;
    private const uint NIF_ICON = 0x2;
    private const uint NIF_TIP = 0x4;
    private const uint NIF_INFO = 0x10;
    private const uint NIIF_INFO = 0x1;
    private const uint IMAGE_ICON = 1;
    private const uint LR_LOADFROMFILE = 0x10;
    private const uint MF_STRING = 0x0;
    private const uint MF_DISABLED = 0x2;
    private const uint MF_GRAYED = 0x1;
    private const uint MF_SEPARATOR = 0x800;
    private const uint TPM_RETURNCMD = 0x0100;
    private const uint TPM_RIGHTBUTTON = 0x0002;
    private const uint TPM_BOTTOMALIGN = 0x0020;

    private const int WM_LBUTTONUP = 0x0202;
    private const int WM_LBUTTONDBLCLK = 0x0203;
    private const int WM_RBUTTONUP = 0x0205;
    private const int WM_CONTEXTMENU = 0x007B;

    private delegate IntPtr WndProcDelegate(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct NOTIFYICONDATAW
    {
        public int cbSize;
        public IntPtr hWnd;
        public uint uID;
        public uint uFlags;
        public uint uCallbackMessage;
        public IntPtr hIcon;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string szTip;
        public uint dwState;
        public uint dwStateMask;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 256)] public string szInfo;
        public uint uTimeoutOrVersion;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 64)] public string szInfoTitle;
        public uint dwInfoFlags;
        public Guid guidItem;
        public IntPtr hBalloonIcon;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X; public int Y; }

    [DllImport("user32.dll", EntryPoint = "SetWindowLongPtrW")]
    private static extern IntPtr SetWindowLongPtr(IntPtr hWnd, int nIndex, IntPtr dwNewLong);

    [DllImport("user32.dll", EntryPoint = "CallWindowProcW")]
    private static extern IntPtr CallWindowProc(IntPtr lpPrevWndFunc, IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern bool Shell_NotifyIconW(uint dwMessage, ref NOTIFYICONDATAW lpData);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr LoadImageW(IntPtr hInst, string name, uint type, int cx, int cy, uint fuLoad);

    [DllImport("user32.dll")]
    private static extern bool DestroyIcon(IntPtr hIcon);

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll")]
    private static extern IntPtr CreatePopupMenu();

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool AppendMenuW(IntPtr hMenu, uint uFlags, UIntPtr uIDNewItem, string? lpNewItem);

    [DllImport("user32.dll")]
    private static extern bool DestroyMenu(IntPtr hMenu);

    [DllImport("user32.dll")]
    private static extern bool GetCursorPos(out POINT lpPoint);

    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern uint TrackPopupMenu(IntPtr hMenu, uint uFlags, int x, int y, int nReserved, IntPtr hWnd, IntPtr prcRect);

    [DllImport("user32.dll")]
    private static extern bool PostMessageW(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern uint RegisterWindowMessageW(string lpString);

    private readonly IntPtr _hwnd;
    private readonly Action _showWindow;
    private readonly Action<string> _onCommand;
    private readonly Func<TrayStatus> _statusProvider;
    private readonly WndProcDelegate _newWndProc;
    private readonly IntPtr _oldWndProc;
    private readonly IntPtr _hIcon;
    private readonly bool _ownsIcon;
    private readonly uint _taskbarCreatedMsg = RegisterWindowMessageW("TaskbarCreated");
    private NOTIFYICONDATAW _data;
    private bool _added;
    private bool _disposed;
    private TrayStatus _status = new();

    public TrayIcon(IntPtr hwnd, string iconPath, Action showWindow, Action<string> onCommand, Func<TrayStatus> statusProvider)
    {
        _hwnd = hwnd;
        _showWindow = showWindow;
        _onCommand = onCommand;
        _statusProvider = statusProvider;

        int cx = GetSystemMetrics(49); // SM_CXSMICON
        int cy = GetSystemMetrics(50); // SM_CYSMICON
        if (cx <= 0) cx = 16;
        if (cy <= 0) cy = 16;
        _hIcon = LoadImageW(IntPtr.Zero, iconPath, IMAGE_ICON, cx, cy, LR_LOADFROMFILE);
        _ownsIcon = _hIcon != IntPtr.Zero;

        _newWndProc = WndProc;
        _oldWndProc = SetWindowLongPtr(_hwnd, GWLP_WNDPROC, Marshal.GetFunctionPointerForDelegate(_newWndProc));

        _data = new NOTIFYICONDATAW
        {
            cbSize = Marshal.SizeOf<NOTIFYICONDATAW>(),
            hWnd = _hwnd,
            uID = 1,
            uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP,
            uCallbackMessage = WM_TRAY,
            hIcon = _hIcon,
            szTip = Truncate(I18n.T("轻页 LanPage · 服务未启动"), 127),
            szInfo = "",
            szInfoTitle = "",
            dwInfoFlags = 0,
            guidItem = Guid.Empty,
        };
        _added = Shell_NotifyIconW(NIM_ADD, ref _data);
        if (!_added)
        {
            // Explorer 可能还没准备好，交给上层重试一次
            _added = Shell_NotifyIconW(NIM_ADD, ref _data);
        }
    }

    public bool IsAdded => _added;

    public void UpdateStatus(TrayStatus status)
    {
        _status = status;
        if (_disposed) return;
        _data.szTip = Truncate(I18n.T("轻页 LanPage · ") + status.StatusLine, 127);
        _data.uFlags = NIF_TIP;
        if (_added) Shell_NotifyIconW(NIM_MODIFY, ref _data);
    }

    public void ShowBalloon(string title, string text)
    {
        if (_disposed || !_added) return;
        try
        {
            _data.uFlags = NIF_INFO;
            _data.szInfoTitle = Truncate(I18n.T(title), 63);
            _data.szInfo = Truncate(I18n.T(text), 255);
            _data.dwInfoFlags = NIIF_INFO;
            _data.uTimeoutOrVersion = 5000;
            Shell_NotifyIconW(NIM_MODIFY, ref _data);
        }
        catch { }
        finally
        {
            _data.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
            _data.szInfo = "";
            _data.szInfoTitle = "";
        }
    }

    private static string Truncate(string value, int max)
    {
        if (string.IsNullOrEmpty(value)) return "";
        return value.Length <= max ? value : value.Substring(0, max);
    }

    private IntPtr WndProc(IntPtr hwnd, uint msg, IntPtr wParam, IntPtr lParam)
    {
        if (_taskbarCreatedMsg != 0 && msg == _taskbarCreatedMsg)
        {
            // Explorer (任务栏) 重启后重新注册托盘图标
            _data.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
            _added = Shell_NotifyIconW(NIM_ADD, ref _data);
            return IntPtr.Zero;
        }
        if (msg == WM_TRAY)
        {
            int ev = (int)(lParam.ToInt64() & 0xFFFF);
            if (ev == WM_LBUTTONUP || ev == WM_LBUTTONDBLCLK)
            {
                _showWindow();
                return IntPtr.Zero;
            }
            if (ev == WM_RBUTTONUP || ev == WM_CONTEXTMENU)
            {
                ShowMenu();
                return IntPtr.Zero;
            }
            return IntPtr.Zero;
        }
        return CallWindowProc(_oldWndProc, hwnd, msg, wParam, lParam);
    }

    private void ShowMenu()
    {
        TrayStatus st;
        try { st = _statusProvider(); } catch { st = _status; }
        UpdateStatus(st);

        IntPtr menu = CreatePopupMenu();
        try
        {
            uint disabled = MF_STRING | MF_DISABLED | MF_GRAYED;
            uint inactive = st.Running ? 0u : (MF_GRAYED | MF_DISABLED);
            AppendMenuW(menu, disabled, new UIntPtr(100), I18n.T("轻页 LanPage · ") + st.StatusLine);
            AppendMenuW(menu, MF_SEPARATOR, UIntPtr.Zero, null);
            AppendMenuW(menu, MF_STRING, new UIntPtr(1), I18n.T("显示主窗口"));
            AppendMenuW(menu, MF_STRING | inactive, new UIntPtr(2), I18n.T("打开管理后台"));
            AppendMenuW(menu, MF_STRING | inactive, new UIntPtr(3), I18n.T("打开门户首页"));
            AppendMenuW(menu, MF_STRING, new UIntPtr(st.Running ? 5u : 4u), I18n.T(st.Running ? "停止服务" : "启动服务"));
            AppendMenuW(menu, MF_SEPARATOR, UIntPtr.Zero, null);
            AppendMenuW(menu, MF_STRING, new UIntPtr(9), I18n.T("退出 LanPage"));

            GetCursorPos(out var pt);
            SetForegroundWindow(_hwnd);
            int id = (int)TrackPopupMenu(menu, TPM_RETURNCMD | TPM_RIGHTBUTTON | TPM_BOTTOMALIGN, pt.X, pt.Y, 0, _hwnd, IntPtr.Zero);
            PostMessageW(_hwnd, 0x0000, IntPtr.Zero, IntPtr.Zero);
            switch (id)
            {
                case 1: _showWindow(); break;
                case 2: _onCommand("open-admin"); break;
                case 3: _onCommand("open-portal"); break;
                case 4: _onCommand("start"); break;
                case 5: _onCommand("stop"); break;
                case 9: _onCommand("exit"); break;
            }
        }
        finally
        {
            DestroyMenu(menu);
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try
        {
            if (_added) Shell_NotifyIconW(NIM_DELETE, ref _data);
        }
        catch { }
        try
        {
            if (_oldWndProc != IntPtr.Zero)
                SetWindowLongPtr(_hwnd, GWLP_WNDPROC, _oldWndProc);
        }
        catch { }
        try
        {
            if (_ownsIcon && _hIcon != IntPtr.Zero) DestroyIcon(_hIcon);
        }
        catch { }
    }
}