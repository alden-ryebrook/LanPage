using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;
using Microsoft.Web.WebView2.Core;

namespace LanPageWinUI3;

public sealed partial class FullAdminPage : Page
{
    private Snapshot? _snap;
    private bool _ready;
    private bool _navigating;
    private bool _loginBusy;
    private string _adminUrl = "";

    public FullAdminPage()
    {
        InitializeComponent();
    }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        await EnsureReadyAsync();
        await LoadAsync();
    }

    private async Task EnsureReadyAsync()
    {
        if (_ready) return;
        try
        {
            // App 启动时已把 WEBVIEW2_BROWSER_EXECUTABLE_FOLDER 指向程序目录自带的
            // WebView2Runtime（固定版运行时），这里直接初始化即可，不依赖系统安装 WebView2。
            await Web.EnsureCoreWebView2Async();
            _ready = true;
        }
        catch (Exception ex)
        {
            ShowMsg("WebView2 初始化失败（内置 WebView2Runtime 目录缺失或损坏）：" + ex.Message, true);
        }
    }

    private void ShowMsg(string text, bool error = false)
    {
        MsgBar.IsOpen = true;
        MsgBar.Severity = error ? InfoBarSeverity.Error : InfoBarSeverity.Informational;
        MsgBar.Message = text;
    }

    private async Task LoadAsync()
    {
        try
        {
            _snap = await App.Bridge.SnapshotAsync();
            StartBtn.Visibility = _snap.Running ? Visibility.Collapsed : Visibility.Visible;
            if (!_snap.Running)
            {
                _adminUrl = "";
                ShowMsg("服务还没启动。点一下右上角的「启动服务」，这里就会加载完整管理功能。");
                return;
            }
            var host = string.IsNullOrEmpty(_snap.PrimaryIp) ? "127.0.0.1" : "127.0.0.1";
            _adminUrl = $"http://{host}:{_snap.Port}/admin/";
            if (!_ready) return;
            if (!_navigating)
            {
                _navigating = true;
                Web.Source = new Uri(_adminUrl);
            }
        }
        catch (Exception ex) { ShowMsg("连接后台失败：" + ex.Message, true); }
    }

    private async void StartBtn_Click(object sender, RoutedEventArgs e)
    {
        StartBtn.IsEnabled = false;
        ShowMsg("正在启动服务…");
        try
        {
            var r = await App.Bridge.StartServiceAsync();
            var ok = r.TryGetProperty("ok", out var okEl) && okEl.ValueKind == System.Text.Json.JsonValueKind.True;
            if (!ok) ShowMsg("启动失败：" + (r.TryGetProperty("error", out var err) ? err.GetString() : "未知错误"), true);
            await LoadAsync();
            await MainWindow.Instance?.RefreshTopStatusAsync()!;
        }
        catch (Exception ex) { ShowMsg("启动失败：" + ex.Message, true); }
        finally { StartBtn.IsEnabled = true; }
    }

    private async void RefreshBtn_Click(object sender, RoutedEventArgs e)
    {
        _navigating = false;
        _loginBusy = false;
        await LoadAsync();
        if (_ready && !string.IsNullOrEmpty(_adminUrl))
        {
            try { Web.Reload(); } catch { Web.Source = new Uri(_adminUrl); }
        }
    }

    private async void OpenBrowser_Click(object sender, RoutedEventArgs e)
    {
        if (_snap == null) return;
        var url = string.IsNullOrEmpty(_snap.AdminUrl) ? _adminUrl : _snap.AdminUrl;
        await UiHelpers.OpenUrlAsync(url);
    }

    private async void Web_NavigationCompleted(WebView2 sender, CoreWebView2NavigationCompletedEventArgs args)
    {
        _navigating = false;
        if (!args.IsSuccess) return;
        if (_snap == null) return;
        var src = Web.Source?.ToString() ?? "";
        if (!src.Contains("/admin", StringComparison.OrdinalIgnoreCase)) return;
        if (_loginBusy) return;
        _loginBusy = true;
        try
        {
            var user = EscapeJs(_snap.Username);
            var pass = EscapeJs(_snap.Password);
            var js = "(async function(){try{var s=await fetch('/admin/api/session',{credentials:'same-origin'}).then(function(r){return r.json()});if(s&&s.authenticated)return 'auth';var body='user='+encodeURIComponent('" + user + "')+'&pass='+encodeURIComponent('" + pass + "');var l=await fetch('/admin/api/login',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:body,credentials:'same-origin'}).then(function(r){return r.json()});if(l&&l.ok){location.reload();return 'login'}return 'fail:'+(l&&l.error||'')}catch(e){return 'err:'+e}})()";
            await Web.ExecuteScriptAsync(js);
        }
        catch { }
        finally { _loginBusy = false; }
    }

    private static string EscapeJs(string s) => (s ?? "").Replace("\\", "\\\\").Replace("'", "\\'").Replace("\r", "").Replace("\n", "");
}