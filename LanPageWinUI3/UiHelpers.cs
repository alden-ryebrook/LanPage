using Windows.ApplicationModel.DataTransfer;
using Windows.System;

namespace LanPageWinUI3;

public static class UiHelpers
{
    public static void Copy(string text)
    {
        var dp = new DataPackage();
        dp.SetText(text ?? "");
        Clipboard.SetContent(dp);
    }

    public static async Task OpenUrlAsync(string url)
    {
        if (string.IsNullOrWhiteSpace(url)) return;
        await Launcher.LaunchUriAsync(new Uri(url));
    }

    public static string OriginLabel(SiteInfo s) => s.IsDirect ? "原地引用" : "已复制导入";

    public static string EntryModeLabel(SiteInfo s)
    {
        if (s.ForceListing) return "始终显示文件列表";
        if (s.EntryDownload) return "入口文件直接下载";
        if (!string.IsNullOrWhiteSpace(s.Entry)) return "指定入口：" + s.Entry;
        return "自动（index.html 优先，否则文件列表）";
    }
}