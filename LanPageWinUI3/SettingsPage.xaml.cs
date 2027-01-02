using System.Text.Json;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace LanPageWinUI3;

public sealed partial class SettingsPage : Page
{
    private Snapshot? _snap;

    private bool _langReady;

    public SettingsPage()
    {
        InitializeComponent();
        LanguageCombo.ItemsSource = I18n.Languages.Select(l => l.NativeName).ToList();
        var idx = I18n.Languages.ToList().FindIndex(l => l.Code == I18n.CurrentCode);
        LanguageCombo.SelectedIndex = idx < 0 ? 0 : idx;
        _langReady = true;
    }

    private void LanguageCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!_langReady || LanguageCombo.SelectedIndex < 0) return;
        var lang = I18n.Languages[LanguageCombo.SelectedIndex];
        if (lang.Code == I18n.CurrentCode) return;
        I18n.SetLanguage(lang.Code);
        MainWindow.Instance?.ReloadForLanguage();
    }

    private async void DisclaimerBtn_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var body = new TextBlock { Text = I18n.LegalText(), TextWrapping = TextWrapping.Wrap, FontSize = 13 };
            var scroll = new ScrollViewer { Content = body, MaxHeight = 420, MinWidth = 520 };
            var dlg = new ContentDialog
            {
                XamlRoot = XamlRoot,
                Title = I18n.T("安全声明与免责声明"),
                Content = scroll,
                CloseButtonText = I18n.T("确定"),
            };
            await dlg.ShowAsync();
        }
        catch { }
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
            var s = _snap.Settings;
            PortBox.Text = s.Port.ToString();
            TitleBox.Text = s.PortalTitle;
            SubtitleBox.Text = s.PortalSubtitle;
            ManualIpBox.Text = s.ManualIp;
            HttpsCheck.IsChecked = s.HttpsEnabled;
            HttpsPortBox.Text = s.HttpsPort.ToString();
            DirListCheck.IsChecked = s.DirectoryListing;
            BindCombo.SelectedIndex = s.BindMode == "manual" ? 1 : 0;
            UpdateManualIpState();
        }
        catch (Exception ex) { ShowMsg("读取设置失败：" + ex.Message, true); }
    }

    private void BindCombo_SelectionChanged(object sender, SelectionChangedEventArgs e) => UpdateManualIpState();

    private void UpdateManualIpState()
    {
        if (ManualIpBox == null) return;
        var manual = BindCombo.SelectedIndex == 1;
        ManualIpBox.IsEnabled = manual;
    }

    private async void ReloadBtn_Click(object sender, RoutedEventArgs e) => await LoadAsync();

    private async void SaveBtn_Click(object sender, RoutedEventArgs e)
    {
        if (!int.TryParse(PortBox.Text.Trim(), out var port) || port < 1024 || port > 65535)
        {
            ShowMsg("端口需要是 1024–65535 的整数", true);
            return;
        }
        if (!int.TryParse(HttpsPortBox.Text.Trim(), out var httpsPort) || httpsPort < 1024 || httpsPort > 65535)
        {
            ShowMsg("HTTPS 端口需要是 1024–65535 的整数", true);
            return;
        }
        var bindItem = BindCombo.SelectedItem as ComboBoxItem;
        var bindMode = (bindItem?.Tag as string) ?? "all";
        var manualIp = ManualIpBox.Text.Trim();
        if (bindMode == "manual" && manualIp.Length == 0)
        {
            ShowMsg("选择了「仅指定 IP」时需要填写 IP 地址", true);
            return;
        }

        SaveBtn.IsEnabled = false;
        try
        {
            var settings = new ServerSettings
            {
                Port = port,
                BindMode = bindMode,
                ManualIp = manualIp,
                PortalTitle = TitleBox.Text.Trim(),
                PortalSubtitle = SubtitleBox.Text.Trim(),
                HttpsEnabled = HttpsCheck.IsChecked == true,
                HttpsPort = httpsPort,
                DirectoryListing = DirListCheck.IsChecked == true,
            };
            var r = await App.Bridge.SaveSettingsAsync(settings);
            var ok = r.TryGetProperty("ok", out var okEl) && okEl.ValueKind == JsonValueKind.True;
            if (ok)
            {
                var msg = r.TryGetProperty("message", out var m) ? m.GetString() : "已保存";
                ShowMsg(string.IsNullOrEmpty(msg) ? "设置已保存" : msg);
                await LoadAsync();
                await MainWindow.Instance?.RefreshTopStatusAsync()!;
            }
            else
            {
                ShowMsg("保存失败：" + (r.TryGetProperty("error", out var err) ? err.GetString() : "未知错误"), true);
            }
        }
        catch (Exception ex) { ShowMsg("保存失败：" + ex.Message, true); }
        finally { SaveBtn.IsEnabled = true; }
    }
}