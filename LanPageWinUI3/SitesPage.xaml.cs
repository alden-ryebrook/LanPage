using System.Diagnostics;
using System.Text.Json;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using Windows.Storage.Pickers;

namespace LanPageWinUI3;

public sealed partial class SitesPage : Page
{
    private Snapshot? _snap;
    private bool _busy;

    public SitesPage()
    {
        InitializeComponent();
    }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        await ReloadAsync();
    }

    private void ShowMsg(string text, bool error = false)
    {
        MsgBar.IsOpen = true;
        MsgBar.Severity = error ? InfoBarSeverity.Error : InfoBarSeverity.Success;
        MsgBar.Message = text;
    }

    private void SetBusy(bool busy)
    {
        _busy = busy;
        RefFolderBtn.IsEnabled = !busy;
        RefFileBtn.IsEnabled = !busy;
        CopyFolderBtn.IsEnabled = !busy;
    }

    private async Task ReloadAsync()
    {
        try
        {
            _snap = await App.Bridge.SnapshotAsync();
            RenderList();
        }
        catch (Exception ex) { ShowMsg("读取站点失败：" + ex.Message, true); }
    }

    private void RenderList()
    {
        SiteListPanel.Children.Clear();
        var sites = _snap?.Sites ?? new List<SiteInfo>();
        if (sites.Count == 0)
        {
            SiteListPanel.Children.Add(new TextBlock
            {
                Text = "还没有站点。点击「引用文件夹…」选一个文件夹，或者把文件夹放进「网站」目录后点「扫描」。",
                Foreground = (Brush)Application.Current.Resources["TextFillColorSecondaryBrush"],
                Margin = new Thickness(0, 20, 0, 0),
                TextWrapping = TextWrapping.Wrap,
            });
            return;
        }
        foreach (var s in sites) SiteListPanel.Children.Add(BuildCard(s));
    }

    private Border BuildCard(SiteInfo s)
    {
        var card = new Border
        {
            Background = (Brush)Application.Current.Resources["CardBackgroundFillColorDefaultBrush"],
            BorderBrush = (Brush)Application.Current.Resources["CardStrokeColorDefaultBrush"],
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(16, 12, 16, 12),
        };
        var grid = new Grid { ColumnSpacing = 12 };
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var info = new StackPanel { Spacing = 4 };
        var titleRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        titleRow.Children.Add(new TextBlock { Text = s.Title, FontSize = 16, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold, VerticalAlignment = VerticalAlignment.Center });
        titleRow.Children.Add(Pill(UiHelpers.OriginLabel(s), s.IsDirect ? "#1F665E" : "#5B6470"));
        if (s.ForceListing) titleRow.Children.Add(Pill("文件列表", "#8A5A00"));
        if (s.EntryDownload) titleRow.Children.Add(Pill("直链下载", "#2B5F9E"));
        info.Children.Add(titleRow);
        info.Children.Add(new TextBlock { Text = s.Url, Foreground = (Brush)Application.Current.Resources["TextFillColorSecondaryBrush"], TextWrapping = TextWrapping.Wrap });
        if (s.EntryIps.Count > 0)
        {
            var port = _snap?.Port ?? 80;
            var altAddresses = s.EntryIps.Select(ip => port == 80 ? $"http://{ip}/" : $"http://{ip}:{port}/");
            info.Children.Add(new TextBlock
            {
                Text = "另一个访问地址：" + string.Join("、", altAddresses),
                Foreground = (Brush)Application.Current.Resources["TextFillColorSecondaryBrush"],
                TextWrapping = TextWrapping.Wrap,
            });
        }
        info.Children.Add(new TextBlock { Text = "入口：" + UiHelpers.EntryModeLabel(s), FontSize = 12, Foreground = (Brush)Application.Current.Resources["TextFillColorSecondaryBrush"], TextWrapping = TextWrapping.Wrap });
        grid.Children.Add(info);

        var actions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6, VerticalAlignment = VerticalAlignment.Center };
        var open = new Button { Content = "打开" };
        open.Click += async (_, _) => await UiHelpers.OpenUrlAsync(s.Url);
        actions.Children.Add(open);
        var list = new Button { Content = "文件列表" };
        ToolTipService.SetToolTip(list, "打开 /路径/?list=1，强制显示这个文件夹里的所有文件");
        list.Click += async (_, _) => await UiHelpers.OpenUrlAsync(s.Url.TrimEnd('/') + "/?list=1");
        actions.Children.Add(list);
        var edit = new Button { Content = "设置" };
        edit.Click += async (_, _) => await ShowEditDialogAsync(s);
        actions.Children.Add(edit);
        var copy = new Button { Content = "复制地址" };
        copy.Click += (_, _) => { UiHelpers.Copy(s.Url); ShowMsg("已复制站点地址"); };
        actions.Children.Add(copy);
        var del = new Button { Content = "删除" };
        del.Click += async (_, _) => await DeleteAsync(s);
        actions.Children.Add(del);
        Grid.SetColumn(actions, 1);
        grid.Children.Add(actions);
        card.Child = grid;
        return card;
    }

    private static Border Pill(string text, string colorHex) => new()
    {
        Background = new SolidColorBrush(Windows.UI.Color.FromArgb(38, Convert.ToByte(colorHex.Substring(1, 2), 16), Convert.ToByte(colorHex.Substring(3, 2), 16), Convert.ToByte(colorHex.Substring(5, 2), 16))),
        BorderBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(255, Convert.ToByte(colorHex.Substring(1, 2), 16), Convert.ToByte(colorHex.Substring(3, 2), 16), Convert.ToByte(colorHex.Substring(5, 2), 16))),
        BorderThickness = new Thickness(1),
        CornerRadius = new CornerRadius(9),
        Padding = new Thickness(7, 1, 7, 2),
        VerticalAlignment = VerticalAlignment.Center,
        Child = new TextBlock { Text = text, FontSize = 11 },
    };

    private async Task<string?> PickFolderAsync()
    {
        try
        {
            var picker = new FolderPicker { SuggestedStartLocation = PickerLocationId.ComputerFolder };
            picker.FileTypeFilter.Add("*");
            var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(MainWindow.Instance);
            WinRT.Interop.InitializeWithWindow.Initialize(picker, hwnd);
            var folder = await picker.PickSingleFolderAsync();
            return folder?.Path;
        }
        catch (Exception ex) { ShowMsg("无法打开文件夹选择器：" + ex.Message, true); return null; }
    }

    private async Task<string?> PickFileAsync()
    {
        try
        {
            var picker = new FileOpenPicker { SuggestedStartLocation = PickerLocationId.ComputerFolder };
            picker.FileTypeFilter.Add("*");
            var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(MainWindow.Instance);
            WinRT.Interop.InitializeWithWindow.Initialize(picker, hwnd);
            var file = await picker.PickSingleFileAsync();
            return file?.Path;
        }
        catch (Exception ex) { ShowMsg("无法打开文件选择器：" + ex.Message, true); return null; }
    }

    private async Task PublishAsync(string path, string title, string mode)
    {
        if (_busy) return;
        SetBusy(true);
        ShowMsg(mode == "link" ? "正在添加原地引用（不会复制文件）…" : "正在复制导入，请稍候…", false);
        try
        {
            var r = await App.Bridge.PublishLocalAsync(path, title, mode);
            if (r.TryGetProperty("ok", out var ok) && ok.ValueKind == JsonValueKind.True)
            {
                var linked = r.TryGetProperty("linked", out var l) && l.ValueKind == JsonValueKind.True;
                var siteTitle = r.TryGetProperty("site", out var st) && st.TryGetProperty("title", out var t) ? t.GetString() : "";
                ShowMsg((linked ? "已原地引用：" : "已复制导入：") + siteTitle);
                await ReloadAsync();
            }
            else
            {
                ShowMsg("发布失败：" + (r.TryGetProperty("error", out var err) ? err.GetString() : "未知错误"), true);
            }
        }
        catch (Exception ex) { ShowMsg("发布失败：" + ex.Message, true); }
        finally { SetBusy(false); }
    }

    private async void RefFolderBtn_Click(object sender, RoutedEventArgs e)
    {
        var path = await PickFolderAsync();
        if (!string.IsNullOrEmpty(path)) await PublishAsync(path, "", "link");
    }

    private async void RefFileBtn_Click(object sender, RoutedEventArgs e)
    {
        var path = await PickFileAsync();
        if (!string.IsNullOrEmpty(path)) await PublishAsync(path, "", "link");
    }

    private async void CopyFolderBtn_Click(object sender, RoutedEventArgs e)
    {
        var path = await PickFolderAsync();
        if (!string.IsNullOrEmpty(path)) await PublishAsync(path, "", "copy");
    }

    private async void ManualPathBtn_Click(object sender, RoutedEventArgs e)
    {
        var pathBox = new TextBox { Header = "本机文件或文件夹路径", PlaceholderText = @"例如 D:\Movies 或 E:\资料\说明.pdf" };
        var titleBox = new TextBox { Header = "站点名称（留空自动使用文件夹/文件名）" };
        var modeCombo = new ComboBox { Header = "发布方式", SelectedIndex = 0 };
        modeCombo.Items.Add("原地引用（不复制文件，推荐）");
        modeCombo.Items.Add("复制导入（复制一份到 LanPage 数据目录）");
        var panel = new StackPanel { Spacing = 10, Width = 520 };
        panel.Children.Add(new TextBlock { Text = "路径可以手动输入，也可以粘贴后点「浏览」；引用模式会在「网站」文件夹里创建一个快捷方式。", TextWrapping = TextWrapping.Wrap, Foreground = (Brush)Application.Current.Resources["TextFillColorSecondaryBrush"], FontSize = 12 });
        panel.Children.Add(pathBox);
        panel.Children.Add(titleBox);
        panel.Children.Add(modeCombo);
        var dlg = new ContentDialog
        {
            XamlRoot = XamlRoot, Title = "手动填写路径发布", Content = panel,
            PrimaryButtonText = "发布", CloseButtonText = "取消", DefaultButton = ContentDialogButton.Primary,
        };
        Localizer.PrepareDialog(dlg);
        if (await dlg.ShowAsync() == ContentDialogResult.Primary)
        {
            var path = pathBox.Text.Trim();
            if (path.Length == 0) { ShowMsg("请填写路径", true); return; }
            await PublishAsync(path, titleBox.Text.Trim(), modeCombo.SelectedIndex == 1 ? "copy" : "link");
        }
    }

    private async void ScanBtn_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            ShowMsg("正在扫描「网站」目录…", false);
            var r = await App.Bridge.RescanAsync();
            var n = r.TryGetProperty("count", out var c) && c.TryGetInt32(out var x) ? x : 0;
            ShowMsg($"扫描完成：新增或更新 {n} 个站点");
            await ReloadAsync();
        }
        catch (Exception ex) { ShowMsg("扫描失败：" + ex.Message, true); }
    }

    private void OpenSiteRootBtn_Click(object sender, RoutedEventArgs e)
    {
        var root = _snap?.SiteRoot;
        if (string.IsNullOrEmpty(root)) return;
        try { Directory.CreateDirectory(root); Process.Start(new ProcessStartInfo("explorer.exe", root) { UseShellExecute = true }); }
        catch (Exception ex) { ShowMsg("打开目录失败：" + ex.Message, true); }
    }

    private async void RefreshBtn_Click(object sender, RoutedEventArgs e) => await ReloadAsync();

    private async Task ShowEditDialogAsync(SiteInfo site)
    {
        var titleBox = new TextBox { Header = "站点名称", Text = site.Title };
        var slugBox = new TextBox { Header = "访问路径（不用写斜杠，例如 site 或 movies）", Text = site.Slug };
        var altAddressBox = new TextBox
        {
            Header = "另一个访问地址（可选）",
            Text = string.Join(", ", site.EntryIps),
            PlaceholderText = "只填 IP，例如 192.168.1.50；不需要就留空",
        };
        var altAddressHint = new TextBlock
        {
            Text = "填了以后，别人打开 http://这个IP/ 就会直接进入这个站点，不用加 /路径/；原来的门户地址不变。只填这台电脑上已有的 IP，不要带 http:// 或 /路径/，多个地址用英文逗号隔开。",
            TextWrapping = TextWrapping.Wrap,
            Foreground = (Brush)Application.Current.Resources["TextFillColorSecondaryBrush"],
            FontSize = 12,
        };
        var modeCombo = new ComboBox { Header = "访问 /路径/ 时打开什么", HorizontalAlignment = HorizontalAlignment.Stretch };
        modeCombo.Items.Add("自动选择（有 index.html 就打开它，否则显示文件列表）");
        modeCombo.Items.Add("指定入口文件（例如 music.html / docs/index.html）");
        modeCombo.Items.Add("始终显示文件列表（即使目录里有 index.html）");
        modeCombo.Items.Add("入口文件直接作为下载（不打开网页）");
        modeCombo.SelectedIndex = site.ForceListing ? 2 : site.EntryDownload ? 3 : (!string.IsNullOrEmpty(site.Entry) ? 1 : 0);

        var entryBox = new TextBox { Header = "入口文件（相对站点目录）", Text = site.Entry, PlaceholderText = "例如 music.html 或 docs/index.html" };
        var fileCombo = new ComboBox { Header = "从站点文件里选择", PlaceholderText = "正在读取站点文件…", HorizontalAlignment = HorizontalAlignment.Stretch };
        fileCombo.IsEnabled = false;
        fileCombo.SelectionChanged += (_, _) =>
        {
            if (fileCombo.SelectedItem is string f && f.Length > 0)
            {
                entryBox.Text = f;
                if (modeCombo.SelectedIndex == 0 || modeCombo.SelectedIndex == 2) modeCombo.SelectedIndex = 1;
            }
        };
        modeCombo.SelectionChanged += (_, _) =>
        {
            var idx = modeCombo.SelectedIndex;
            entryBox.IsEnabled = idx == 1 || idx == 3;
            fileCombo.IsEnabled = (idx == 1 || idx == 3) && fileCombo.Items.Count > 0;
        };
        var enableEntry = modeCombo.SelectedIndex == 1 || modeCombo.SelectedIndex == 3;
        entryBox.IsEnabled = enableEntry;

        var panel = new StackPanel { Spacing = 10, Width = 540 };
        panel.Children.Add(titleBox);
        panel.Children.Add(slugBox);
        panel.Children.Add(altAddressBox);
        panel.Children.Add(altAddressHint);
        panel.Children.Add(modeCombo);
        panel.Children.Add(fileCombo);
        panel.Children.Add(entryBox);
        var hint = new TextBlock
        {
            Text = "提示：入口文件也可以直接手动输入；点击「文件列表」按钮可以随时查看文件夹里的全部文件。",
            TextWrapping = TextWrapping.Wrap,
            Foreground = (Brush)Application.Current.Resources["TextFillColorSecondaryBrush"],
            FontSize = 12,
        };
        panel.Children.Add(hint);

        var dlg = new ContentDialog
        {
            XamlRoot = XamlRoot, Title = "站点设置 · " + site.Title, Content = panel,
            PrimaryButtonText = "保存", CloseButtonText = "取消", DefaultButton = ContentDialogButton.Primary,
        };

        // 异步加载文件列表，不阻塞对话框显示
        _ = LoadSiteFilesAsync(site, fileCombo, entryBox);

        Localizer.PrepareDialog(dlg);
        if (await dlg.ShowAsync() != ContentDialogResult.Primary) return;
        var mode = modeCombo.SelectedIndex;
        var entry = (mode == 1 || mode == 3) ? entryBox.Text.Trim() : "";
        if ((mode == 1 || mode == 3) && entry.Length == 0)
        {
            ShowMsg("请选择或填写入口文件，或把入口方式改为「自动」/「文件列表」", true);
            return;
        }
        var forceListing = mode == 2;
        var entryDownload = mode == 3;
        try
        {
            var r = await App.Bridge.UpdateSiteAsync(site.Id, slugBox.Text.Trim(), titleBox.Text.Trim(), entry, entryDownload, forceListing, altAddressBox.Text.Trim());
            if (r.TryGetProperty("ok", out var ok) && ok.ValueKind == JsonValueKind.True)
            {
                ShowMsg("站点设置已保存");
                await ReloadAsync();
            }
            else
            {
                ShowMsg("保存失败：" + (r.TryGetProperty("error", out var err) ? err.GetString() : "未知错误"), true);
            }
        }
        catch (Exception ex) { ShowMsg("保存失败：" + ex.Message, true); }
    }

    private async Task LoadSiteFilesAsync(SiteInfo site, ComboBox fileCombo, TextBox entryBox)
    {
        try
        {
            var r = await App.Bridge.SiteFilesAsync(site.Id);
            if (r.TryGetProperty("files", out var files) && files.ValueKind == JsonValueKind.Array)
            {
                var list = new List<string>();
                foreach (var f in files.EnumerateArray())
                {
                    var v = f.GetString();
                    if (!string.IsNullOrEmpty(v)) list.Add(v);
                }
                fileCombo.Items.Clear();
                foreach (var f in list) fileCombo.Items.Add(f);
                fileCombo.IsEnabled = list.Count > 0;
                fileCombo.PlaceholderText = list.Count == 0 ? "站点目录里没有可选择的文件" : $"共 {list.Count} 个文件，点击选择";
                if (list.Count > 0 && string.IsNullOrWhiteSpace(entryBox.Text))
                {
                    var idx = list.FindIndex(x => x.EndsWith("index.html", StringComparison.OrdinalIgnoreCase));
                    if (idx >= 0) { fileCombo.SelectedIndex = Math.Min(idx, 200); }
                }
            }
            else
            {
                fileCombo.PlaceholderText = "读取文件列表失败";
            }
        }
        catch { fileCombo.PlaceholderText = "读取文件列表失败"; }
    }

    private async Task DeleteAsync(SiteInfo site)
    {
        var dlg = new ContentDialog
        {
            XamlRoot = XamlRoot,
            Title = "删除站点？",
            Content = $"确定删除「{site.Title}」吗？\n" + (site.IsDirect ? "这是原地引用：只会移除站点，不会删除你电脑上的原文件。" : "这是复制导入的站点：会删除 LanPage 数据目录里的副本。"),
            PrimaryButtonText = "删除", CloseButtonText = "取消", DefaultButton = ContentDialogButton.Close,
        };
        Localizer.PrepareDialog(dlg);
        if (await dlg.ShowAsync() != ContentDialogResult.Primary) return;
        try
        {
            var r = await App.Bridge.DeleteSiteAsync(site.Id);
            if (r.TryGetProperty("ok", out var ok) && ok.ValueKind == JsonValueKind.True) ShowMsg("已删除：" + site.Title);
            else ShowMsg("删除失败：" + (r.TryGetProperty("error", out var err) ? err.GetString() : "未知错误"), true);
            await ReloadAsync();
        }
        catch (Exception ex) { ShowMsg("删除失败：" + ex.Message, true); }
    }
}