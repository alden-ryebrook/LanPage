using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace LanPageWinUI3;

public sealed partial class OverviewPage : Page
{
    private Snapshot? _snap;

    public OverviewPage()
    {
        InitializeComponent();
    }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        await LoadAsync();
    }

    private void ShowMsg(string text, bool error = false)
    {
        MsgBar.IsOpen = true;
        MsgBar.Severity = error ? InfoBarSeverity.Error : InfoBarSeverity.Success;
        MsgBar.Message = text;
    }

    private async Task LoadAsync()
    {
        try
        {
            _snap = await App.Bridge.SnapshotAsync();
            Render();
            await MainWindow.Instance?.RefreshTopStatusAsync()!;
        }
        catch (Exception ex)
        {
            StatusText.Text = "后台内核连接失败";
            ShowMsg(ex.Message, true);
            LogStore.Add("读取概览失败：" + ex.Message);
        }
    }

    private void Render()
    {
        var s = _snap;
        if (s == null) return;
        StatusText.Text = s.Running ? "● 运行中" : "○ 已停止";
        EndpointText.Text = s.Running ? $"监听端口：{s.Port}" + (s.HttpsActive ? $"（HTTPS {s.HttpsPort}）" : "") : "服务尚未启动，点击右上角「启动服务」。";
        BindText.Text = $"监听网卡：{s.BindMode} {(string.IsNullOrEmpty(s.ManualIp) ? "" : s.ManualIp)} · 主 IP：{s.PrimaryIp}";
        VersionText.Text = $"桌面壳 0.0.2 · 内核 {s.KernelVersion} · 数据目录：{s.DataDir}";
        StartBtn.IsEnabled = !s.Running;
        StopBtn.IsEnabled = s.Running;

        PortalUrlText.Text = string.IsNullOrEmpty(s.PortalUrl) ? "服务未启动" : s.PortalUrl;
        AdminUrlText.Text = string.IsNullOrEmpty(s.AdminUrl) ? "服务未启动" : s.AdminUrl;
        AccountText.Text = $"管理员账号：{s.Username}    密码：{s.Password}";
        SitesSummaryText.Text = $"已发布 {s.Sites.Count} 个站点（原地引用 {s.Sites.Count(x => x.IsDirect)} 个，复制导入 {s.Sites.Count(x => !x.IsDirect)} 个）";
        SiteRootText.Text = "「网站」文件夹：" + s.SiteRoot;

        IfacesPanel.Children.Clear();
        foreach (var i in s.Interfaces)
        {
            var row = new Grid { ColumnSpacing = 8 };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var ip = new TextBlock { Text = i.Ip + (i.Primary ? "  （主地址）" : ""), VerticalAlignment = VerticalAlignment.Center };
            var btn = new Button { Content = "复制" };
            btn.Click += (_, _) => UiHelpers.Copy(i.Ip);
            Grid.SetColumn(btn, 1);
            row.Children.Add(ip);
            row.Children.Add(btn);
            IfacesPanel.Children.Add(row);
        }
    }

    private async void StartBtn_Click(object sender, RoutedEventArgs e)
    {
        StartBtn.IsEnabled = false;
        ShowMsg("正在启动服务…", false);
        try
        {
            var r = await App.Bridge.StartServiceAsync();
            if (r.TryGetProperty("ok", out var ok) && ok.ValueKind == System.Text.Json.JsonValueKind.True)
                ShowMsg("服务已启动");
            else
                ShowMsg("启动失败：" + (r.TryGetProperty("error", out var err) ? err.GetString() : "未知错误"), true);
            await LoadAsync();
        }
        catch (Exception ex) { ShowMsg("启动失败：" + ex.Message, true); await LoadAsync(); }
    }

    private async void StopBtn_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            await App.Bridge.StopServiceAsync();
            ShowMsg("服务已停止");
            await LoadAsync();
        }
        catch (Exception ex) { ShowMsg("停止失败：" + ex.Message, true); }
    }

    private async void RefreshBtn_Click(object sender, RoutedEventArgs e) => await LoadAsync();
    private void CopyPortal_Click(object sender, RoutedEventArgs e) { UiHelpers.Copy(_snap?.PortalUrl ?? ""); ShowMsg("已复制门户地址"); }
    private async void OpenPortal_Click(object sender, RoutedEventArgs e) => await UiHelpers.OpenUrlAsync(_snap?.PortalUrl ?? "");
    private void CopyAdmin_Click(object sender, RoutedEventArgs e) { UiHelpers.Copy(_snap?.AdminUrl ?? ""); ShowMsg("已复制管理后台地址"); }
    private async void OpenAdmin_Click(object sender, RoutedEventArgs e) => await UiHelpers.OpenUrlAsync(_snap?.AdminUrl ?? "");
    private void GoSites_Click(object sender, RoutedEventArgs e) => MainWindow.Instance?.GoTo("sites");
    private void GoFull_Click(object sender, RoutedEventArgs e) => MainWindow.Instance?.GoTo("full");
}