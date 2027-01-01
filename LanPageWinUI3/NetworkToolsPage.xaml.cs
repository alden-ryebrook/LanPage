using System.ComponentModel;
using System.Diagnostics;
using System.Net.NetworkInformation;
using System.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using Windows.UI;

namespace LanPageWinUI3;

public sealed partial class NetworkToolsPage : Page
{
    private const string FirewallRuleName = "LanPage 轻页局域网服务 (Java)";
    private bool _busy;

    private string JavaPath => Path.Combine(AppContext.BaseDirectory, "runtime", "bin", "java.exe");

    private static string PowerShellPath
    {
        get
        {
            var p = Path.Combine(Environment.SystemDirectory, "WindowsPowerShell", "v1.0", "powershell.exe");
            return File.Exists(p) ? p : "powershell.exe";
        }
    }

    public NetworkToolsPage()
    {
        InitializeComponent();
    }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        JavaPathText.Text = "当前服务程序：" + JavaPath;
        _ = LoadFirewallStatusAsync();
        await ScanAsync(1, 1024);
    }

    private void ShowMsg(string text, bool error = false)
    {
        MsgBar.IsOpen = true;
        MsgBar.Severity = error ? InfoBarSeverity.Error : InfoBarSeverity.Success;
        MsgBar.Message = text;
    }

    // ---------------- 防火墙放行 ----------------

    private static string PsQuote(string value) => "'" + value.Replace("'", "''") + "'";

    private static (int Code, string Out, string Err) RunPowerShell(string script)
    {
        var psi = new ProcessStartInfo
        {
            FileName = PowerShellPath,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
        };
        psi.ArgumentList.Add("-NoProfile");
        psi.ArgumentList.Add("-ExecutionPolicy");
        psi.ArgumentList.Add("Bypass");
        psi.ArgumentList.Add("-EncodedCommand");
        psi.ArgumentList.Add(Convert.ToBase64String(Encoding.Unicode.GetBytes("[Console]::OutputEncoding=[Text.Encoding]::UTF8; " + script)));
        using var proc = Process.Start(psi) ?? throw new InvalidOperationException("无法启动 PowerShell");
        var errTask = proc.StandardError.ReadToEndAsync();
        var outText = proc.StandardOutput.ReadToEnd();
        proc.WaitForExit();
        return (proc.ExitCode, outText, errTask.GetAwaiter().GetResult());
    }

    private static async Task<(bool Ok, string Message)> RunElevatedPowerShellAsync(string script)
    {
        var psi = new ProcessStartInfo
        {
            FileName = PowerShellPath,
            UseShellExecute = true,
            Verb = "runas",
            WindowStyle = ProcessWindowStyle.Hidden,
        };
        psi.ArgumentList.Add("-NoProfile");
        psi.ArgumentList.Add("-ExecutionPolicy");
        psi.ArgumentList.Add("Bypass");
        psi.ArgumentList.Add("-EncodedCommand");
        psi.ArgumentList.Add(Convert.ToBase64String(Encoding.Unicode.GetBytes(script)));
        try
        {
            using var proc = Process.Start(psi);
            if (proc == null) return (false, "无法启动管理员进程");
            await proc.WaitForExitAsync();
            return proc.ExitCode == 0 ? (true, "") : (false, $"系统命令退出码 {proc.ExitCode}");
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            return (false, "你取消了管理员授权，防火墙规则没有改动。");
        }
        catch (Exception ex)
        {
            return (false, ex.Message);
        }
    }

    private async Task LoadFirewallStatusAsync()
    {
        FirewallStatusText.Text = "正在检测防火墙规则…";
        FirewallStatusText.Foreground = new SolidColorBrush(Color.FromArgb(255, 107, 114, 128));
        var script = @"
$ErrorActionPreference='SilentlyContinue'
$rule = Get-NetFirewallRule -DisplayName " + PsQuote(FirewallRuleName) + @" | Select-Object -First 1
if (-not $rule) { Write-Output 'NONE'; exit 0 }
$app = $rule | Get-NetFirewallApplicationFilter | Select-Object -First 1
Write-Output ('RULE|' + $rule.Enabled + '|' + $rule.Action + '|' + $app.Program)
";
        try
        {
            var res = await Task.Run(() => RunPowerShell(script));
            var line = (res.Out ?? "").Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries)
                .Select(s => s.Trim()).FirstOrDefault(s => s.StartsWith("NONE") || s.StartsWith("RULE|")) ?? "";
            bool allowed = false;
            bool stale = false;
            if (line.StartsWith("RULE|"))
            {
                var parts = line.Split('|', 4);
                if (parts.Length == 4)
                {
                    var enabled = parts[1].Trim();
                    var action = parts[2].Trim();
                    var program = parts[3].Trim();
                    if (string.Equals(enabled, "True", StringComparison.OrdinalIgnoreCase) &&
                        string.Equals(action, "Allow", StringComparison.OrdinalIgnoreCase))
                    {
                        if (string.Equals(program, JavaPath, StringComparison.OrdinalIgnoreCase)) allowed = true;
                        else stale = true;
                    }
                }
            }
            if (allowed)
            {
                FirewallStatusText.Text = "当前状态：已放行（当前目录的 Java 已加入 Windows 防火墙允许列表）";
                FirewallStatusText.Foreground = new SolidColorBrush(Color.FromArgb(255, 21, 128, 61));
            }
            else
            {
                FirewallStatusText.Text = stale
                    ? "当前状态：未放行当前目录（旧规则指向其他位置，点右侧「一键放行防火墙」更新）"
                    : "当前状态：未放行（手机等局域网设备访问会被 Windows 防火墙拦截）";
                FirewallStatusText.Foreground = new SolidColorBrush(Color.FromArgb(255, 194, 65, 12));
            }
        }
        catch (Exception ex)
        {
            FirewallStatusText.Text = "检测失败：" + ex.Message;
            FirewallStatusText.Foreground = new SolidColorBrush(Color.FromArgb(255, 194, 65, 12));
        }
    }

    private async void RefreshFirewallBtn_Click(object sender, RoutedEventArgs e) => await LoadFirewallStatusAsync();

    private async void AllowFirewallBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_busy) return;
        _busy = true;
        AllowFirewallBtn.IsEnabled = false;
        RefreshFirewallBtn.IsEnabled = false;
        try
        {
            var script = @"
$ErrorActionPreference='Stop'
$name = " + PsQuote(FirewallRuleName) + @"
$prog = " + PsQuote(JavaPath) + @"
Get-NetFirewallRule -DisplayName $name -ErrorAction SilentlyContinue | Remove-NetFirewallRule -ErrorAction SilentlyContinue
New-NetFirewallRule -DisplayName $name -Direction Inbound -Action Allow -Program $prog -Profile Any -Enabled True -Description 'LanPage LAN inbound allow' | Out-Null
";
            var r = await RunElevatedPowerShellAsync(script);
            if (r.Ok)
            {
                string tip = "现在手机连同一个 WiFi，打开电脑的局域网地址即可访问。";
                try
                {
                    var snap = await App.Bridge.SnapshotAsync();
                    if (snap.Running && !string.IsNullOrWhiteSpace(snap.PortalUrl))
                        tip = $"现在手机连同一个 WiFi，浏览器打开 {snap.PortalUrl} 即可访问。";
                }
                catch { }
                ShowMsg("防火墙已放行。" + tip);
                await Task.Delay(200);
                await LoadFirewallStatusAsync();
            }
            else
            {
                ShowMsg("放行失败：" + r.Message, true);
            }
        }
        finally
        {
            _busy = false;
            AllowFirewallBtn.IsEnabled = true;
            RefreshFirewallBtn.IsEnabled = true;
        }
    }

    // ---------------- 本地端口扫描 ----------------

    private sealed class ScanResult
    {
        public List<PortItem> Items { get; init; } = new();
        public int OccupiedCount { get; init; }
    }

    private static ScanResult BuildPortItems(int start, int end, bool onlyOccupied)
    {
        var occupied = new Dictionary<int, List<string>>();
        try
        {
            var props = IPGlobalProperties.GetIPGlobalProperties();
            foreach (var ep in props.GetActiveTcpListeners())
                AddEndpoint(occupied, ep.Port, "TCP " + FormatEndPoint(ep));
            foreach (var ep in props.GetActiveUdpListeners())
                AddEndpoint(occupied, ep.Port, "UDP " + FormatEndPoint(ep));
        }
        catch { }

        var items = new List<PortItem>(Math.Max(0, end - start + 1));
        int occupiedCount = 0;
        for (int p = start; p <= end; p++)
        {
            occupied.TryGetValue(p, out var details);
            if (details != null) occupiedCount++;
            if (onlyOccupied && details == null) continue;
            string tip = details == null
                ? $"端口 {p} · 空闲（本机未监听）"
                : $"端口 {p} · 已被占用\n" + string.Join("\n", details.Distinct());
            items.Add(new PortItem { Port = p, Occupied = details != null, ToolTip = tip });
        }
        return new ScanResult { Items = items, OccupiedCount = occupiedCount };
    }

    private static void AddEndpoint(Dictionary<int, List<string>> map, int port, string text)
    {
        if (port < 1 || port > 65535) return;
        if (!map.TryGetValue(port, out var list))
        {
            list = new List<string>();
            map[port] = list;
        }
        if (!list.Contains(text)) list.Add(text);
    }

    private static string FormatEndPoint(System.Net.IPEndPoint ep)
    {
        try { return ep.ToString(); } catch { return ep.Port.ToString(); }
    }

    private async Task ScanAsync(int start, int end)
    {
        if (start < 1 || end > 65535 || start > end)
        {
            ShowMsg("端口范围需要是 1–65535 之间，且开始端口不大于结束端口。", true);
            return;
        }
        ScanRing.IsActive = true;
        ScanBtn.IsEnabled = false;
        try
        {
            bool only = OnlyOccupiedCheck.IsChecked == true;
            var result = await Task.Run(() => BuildPortItems(start, end, only));
            PortGrid.ItemsSource = result.Items;
            ScanSummaryText.Text = $"范围 {start}–{end} · 已占用 {result.OccupiedCount} 个" +
                (only ? "（只看被占用）" : $" · 显示 {result.Items.Count} 个");
        }
        catch (Exception ex)
        {
            ShowMsg("扫描失败：" + ex.Message, true);
        }
        finally
        {
            ScanRing.IsActive = false;
            ScanBtn.IsEnabled = true;
        }
    }

    private async void ScanBtn_Click(object sender, RoutedEventArgs e)
    {
        if (!int.TryParse(StartPortBox.Text.Trim(), out var start) || !int.TryParse(EndPortBox.Text.Trim(), out var end))
        {
            ShowMsg("端口需要填写 1–65535 的整数。", true);
            return;
        }
        await ScanAsync(start, end);
    }

    private async void Preset1024_Click(object sender, RoutedEventArgs e)
    {
        StartPortBox.Text = "1";
        EndPortBox.Text = "1024";
        await ScanAsync(1, 1024);
    }

    private async void Preset10000_Click(object sender, RoutedEventArgs e)
    {
        StartPortBox.Text = "1";
        EndPortBox.Text = "10000";
        await ScanAsync(1, 10000);
    }

    private async void PresetAll_Click(object sender, RoutedEventArgs e)
    {
        StartPortBox.Text = "1";
        EndPortBox.Text = "65535";
        await ScanAsync(1, 65535);
    }
}