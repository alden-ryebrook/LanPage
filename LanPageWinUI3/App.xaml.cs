using Microsoft.UI.Xaml;

namespace LanPageWinUI3;

public partial class App : Application
{
    public static Window? MainWindow { get; private set; }
    public static BridgeClient Bridge { get; } = new(AppContext.BaseDirectory);

    /// <summary>程序目录内置的 WebView2 固定版运行时目录（WebView2Runtime\msedgewebview2.exe）。</summary>
    public static string? BundledWebView2Folder { get; } = FindBundledWebView2Folder();

    private static string? FindBundledWebView2Folder()
    {
        try
        {
            var root = Path.Combine(AppContext.BaseDirectory, "WebView2Runtime");
            if (!Directory.Exists(root)) return null;
            var exe = Path.Combine(root, "msedgewebview2.exe");
            if (File.Exists(exe)) return root;
            var found = Directory.EnumerateFiles(root, "msedgewebview2.exe", SearchOption.AllDirectories).FirstOrDefault();
            return found == null ? null : Path.GetDirectoryName(found);
        }
        catch { return null; }
    }

    public App()
    {
        InitializeComponent();
        I18n.Init();
        try
        {
            if (!string.IsNullOrEmpty(BundledWebView2Folder))
                Environment.SetEnvironmentVariable("WEBVIEW2_BROWSER_EXECUTABLE_FOLDER", BundledWebView2Folder);
        }
        catch { }
        UnhandledException += (_, e) =>
        {
            try { LogStore.Add("未处理异常：" + e.Exception?.Message); } catch { }
        };
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        MainWindow = new MainWindow();
        MainWindow.Activate();
    }
}