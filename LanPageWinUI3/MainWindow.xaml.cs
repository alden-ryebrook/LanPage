using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;
using Windows.Graphics;

namespace LanPageWinUI3;

public sealed partial class MainWindow : Window
{
    public static MainWindow? Instance { get; private set; }
    private string _currentTag = "";
    private TrayIcon? _tray;
    private Snapshot? _lastSnap;
    private bool _allowClose;
    private bool _trayBalloonShown;
    private bool _trayBusy;
    private DispatcherTimer? _localizeTimer;

    [DllImport("user32.dll")]
    private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    public MainWindow()
    {
        Instance = this;
        InitializeComponent();
        ExtendsContentIntoTitleBar = true;
        SetTitleBar(AppTitleBar);
        TryEnableBackdrop();
        try
        {
            var icon = Path.Combine(AppContext.BaseDirectory, "Assets", "AppIcon.ico");
            if (File.Exists(icon)) AppWindow.SetIcon(icon);
            AppWindow.Resize(new SizeInt32(1180, 780));
            var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(this);
            _tray = new TrayIcon(hwnd, icon, ShowFromTray, OnTrayCommand, BuildTrayStatus);
            if (!_tray.IsAdded) LogStore.Add("托盘图标注册失败，稍后会自动重试");
            AppWindow.Closing += OnAppWindowClosing;
        }
        catch (Exception ex) { LogStore.Add("创建托盘图标失败：" + ex.Message); }
        Closed += async (_, _) =>
        {
            try { _tray?.Dispose(); _tray = null; } catch { }
            try { await App.Bridge.ShutdownAsync(); } catch { }
        };
        App.Bridge.Log += OnBridgeLog;
        App.Bridge.Restarted += OnBridgeRestarted;
        RootGrid.Loaded += async (_, _) =>
        {
            try
            {
                if (!I18n.DisclaimerAccepted)
                {
                    await ShowFirstRunDisclaimerAsync();
                    if (!I18n.DisclaimerAccepted) return;
                }
                StartLocalizeTimer();
                // 启动时后台扫描一次「网站」目录：文件夹/快捷方式按原地引用登记，不再复制文件。
                try { await App.Bridge.RescanAsync(); } catch { }
                var snap = await App.Bridge.SnapshotAsync();
                // 保持旧版的使用习惯：设置里开了自动启动就自动启动服务。
                if (!snap.Running && snap.Settings.AutoStart)
                {
                    try { await App.Bridge.StartServiceAsync(); snap = await App.Bridge.SnapshotAsync(); } catch { }
                }
                _lastSnap = snap;
                TopStatusText.Text = snap.Running
                    ? $"服务运行中 · {snap.PrimaryIp}:{snap.Port} · v{snap.Version}"
                    : $"服务未启动 · v{snap.Version}";
                _tray?.UpdateStatus(BuildTrayStatus());
            }
            catch (Exception ex)
            {
                TopStatusText.Text = "后台内核连接失败";
                LogStore.Add("启动后台内核失败：" + ex.Message);
            }
            Nav.SelectedItem = Nav.MenuItems[0];
            Navigate("overview");
        };
    }

    private void StartLocalizeTimer()
    {
        if (_localizeTimer != null) return;
        Localizer.TranslateTree(RootGrid);
        _localizeTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(350) };
        _localizeTimer.Tick += (_, _) =>
        {
            try
            {
                Localizer.TranslateTree(RootGrid);
                if (I18n.HasChinese(Title)) Title = I18n.T(Title);
                TopStatusText.Text = I18n.T(TopStatusText.Text);
                _tray?.UpdateStatus(BuildTrayStatus());
            }
            catch { }
        };
        _localizeTimer.Start();
    }

    private async Task ShowFirstRunDisclaimerAsync()
    {
        try
        {
            var body = new TextBlock
            {
                Text = I18n.LegalText(),
                TextWrapping = TextWrapping.Wrap,
                FontSize = 13,
                Margin = new Thickness(4)
            };
            var scroll = new ScrollViewer { Content = body, MaxHeight = 420, MinWidth = 520, HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled };
            var dialog = new ContentDialog
            {
                XamlRoot = RootGrid.XamlRoot,
                Title = I18n.T("安全声明与免责声明"),
                Content = scroll,
                PrimaryButtonText = I18n.T("同意并继续"),
                CloseButtonText = I18n.T("退出"),
                DefaultButton = ContentDialogButton.Primary,
            };
            var res = await dialog.ShowAsync();
            if (res == ContentDialogResult.Primary)
            {
                I18n.AcceptDisclaimer();
            }
            else
            {
                _allowClose = true;
                Close();
            }
        }
        catch { }
    }

    public void ReloadForLanguage()
    {
        try
        {
            Localizer.TranslateTree(RootGrid);
            _tray?.UpdateStatus(BuildTrayStatus());
            var tag = _currentTag;
            Navigate(string.IsNullOrEmpty(tag) ? "overview" : tag);
        }
        catch { }
    }

    // ---------------- 托盘常驻 ----------------

    private void OnAppWindowClosing(AppWindow sender, AppWindowClosingEventArgs args)
    {
        if (_allowClose) return;
        // 点右上角 × 不退出：隐藏到托盘继续后台运行，只有托盘菜单「退出 LanPage」才真正退出。
        args.Cancel = true;
        HideToTray();
    }

    private void HideToTray()
    {
        try
        {
            var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(this);
            ShowWindow(hwnd, 0); // SW_HIDE
        }
        catch { }
        if (!_trayBalloonShown)
        {
            _trayBalloonShown = true;
            _tray?.ShowBalloon("轻页 LanPage", I18n.T("已最小化到系统托盘并继续在后台运行。右键托盘图标可启动/停止服务、打开管理后台或退出。"));
        }
    }

    private void ShowFromTray()
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            try
            {
                var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(this);
                ShowWindow(hwnd, 5); // SW_SHOW
                ShowWindow(hwnd, 9); // SW_RESTORE
                SetForegroundWindow(hwnd);
                Activate();
            }
            catch { }
        });
    }

    private TrayStatus BuildTrayStatus()
    {
        var snap = _lastSnap;
        return new TrayStatus
        {
            Running = snap?.Running == true,
            PrimaryIp = snap?.PrimaryIp ?? "",
            Port = snap?.Port ?? 80,
            PortalUrl = snap?.PortalUrl ?? "",
            AdminUrl = snap?.AdminUrl ?? "",
            Version = snap?.Version ?? "",
        };
    }

    private void OnTrayCommand(string command)
    {
        DispatcherQueue.TryEnqueue(async () =>
        {
            switch (command)
            {
                case "open-admin":
                    OpenUrl(_lastSnap?.AdminUrl);
                    break;
                case "open-portal":
                    OpenUrl(_lastSnap?.PortalUrl);
                    break;
                case "start":
                    await ToggleServiceFromTrayAsync(true);
                    break;
                case "stop":
                    await ToggleServiceFromTrayAsync(false);
                    break;
                case "exit":
                    await ExitFromTrayAsync();
                    break;
            }
        });
    }

    private static void OpenUrl(string? url)
    {
        if (string.IsNullOrWhiteSpace(url)) return;
        try { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true }); }
        catch (Exception ex) { LogStore.Add("打开地址失败：" + ex.Message); }
    }

    private async Task ToggleServiceFromTrayAsync(bool start)
    {
        if (_trayBusy) return;
        _trayBusy = true;
        try
        {
            if (start) await App.Bridge.StartServiceAsync();
            else await App.Bridge.StopServiceAsync();
            await Task.Delay(250);
            await RefreshTopStatusAsync();
            var st = BuildTrayStatus();
            _tray?.ShowBalloon("轻页 LanPage", start
                ? $"服务已启动 · {(string.IsNullOrEmpty(st.PrimaryIp) ? "本机" : st.PrimaryIp + ":" + st.Port)}"
                : "服务已停止");
        }
        catch (Exception ex)
        {
            LogStore.Add((start ? "启动" : "停止") + "服务失败：" + ex.Message);
            _tray?.ShowBalloon("轻页 LanPage", I18n.T((start ? "启动" : "停止") + "服务失败：") + ex.Message);
        }
        finally { _trayBusy = false; }
    }

    private async Task ExitFromTrayAsync()
    {
        if (_allowClose) return;
        _allowClose = true;
        try { await App.Bridge.ShutdownAsync(); } catch { }
        try { _tray?.Dispose(); _tray = null; } catch { }
        try { Close(); } catch { }
        try { Application.Current.Exit(); } catch { }
    }

    private void TryEnableBackdrop()
    {
        try { SystemBackdrop = new MicaBackdrop(); }
        catch
        {
            try { SystemBackdrop = new DesktopAcrylicBackdrop(); } catch { }
        }
    }

    private void OnBridgeLog(string line)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            if (line.Contains("已启动") || line.Contains("服务已启动") || line.Contains("服务已停止"))
                _ = RefreshTopStatusAsync();
        });
    }

    private void OnBridgeRestarted()
    {
        DispatcherQueue.TryEnqueue(() => _ = RefreshTopStatusAsync());
    }

    public async Task RefreshTopStatusAsync()
    {
        try
        {
            var snap = await App.Bridge.SnapshotAsync();
            _lastSnap = snap;
            TopStatusText.Text = snap.Running
                ? $"服务运行中 · {snap.PrimaryIp}:{snap.Port} · v{snap.Version}"
                : $"服务未启动 · v{snap.Version}";
            _tray?.UpdateStatus(BuildTrayStatus());
        }
        catch
        {
            TopStatusText.Text = "后台内核未连接";
            _tray?.UpdateStatus(new TrayStatus { Running = false });
        }
    }

    public void GoTo(string tag)
    {
        foreach (var item in Nav.MenuItems)
        {
            if (item is NavigationViewItem nvi && (string?)nvi.Tag == tag)
            {
                Nav.SelectedItem = nvi;
                break;
            }
        }
        Navigate(tag);
    }

    private void Nav_SelectionChanged(NavigationView sender, NavigationViewSelectionChangedEventArgs args)
    {
        if (args.SelectedItem is NavigationViewItem nvi && nvi.Tag is string tag)
            Navigate(tag);
    }

    private void Navigate(string tag)
    {
        if (_currentTag == tag) return;
        _currentTag = tag;
        Type? pageType = tag switch
        {
            "overview" => typeof(OverviewPage),
            "sites" => typeof(SitesPage),
            "settings" => typeof(SettingsPage),
            "nettools" => typeof(NetworkToolsPage),
            "full" => typeof(FullAdminPage),
            "logs" => typeof(LogsPage),
            _ => null,
        };
        if (pageType != null)
            ContentFrame.Navigate(pageType, null, new EntranceNavigationTransitionInfo());
    }
}