using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace LanPageWinUI3;

/// <summary>WinUI 3 本地化引擎：读取项目内 i18n/&lt;code&gt;.tsv（离线词典，不调用在线翻译）。</summary>
public static class I18n
{
    public sealed record Language(string Code, string NativeName);

    public static readonly IReadOnlyList<Language> Languages = new List<Language>
    {
        new("zh-CN", "简体中文"), new("zh-TW", "繁體中文"), new("en", "English"), new("ja", "日本語"),
        new("ko", "한국어"), new("es", "Español"), new("fr", "Français"), new("de", "Deutsch"),
        new("it", "Italiano"), new("pt-BR", "Português (Brasil)"), new("ru", "Русский"), new("ar", "العربية"),
        new("hi", "हिन्दी"), new("id", "Bahasa Indonesia"), new("vi", "Tiếng Việt"), new("th", "ไทย"),
        new("tr", "Türkçe"), new("nl", "Nederlands"), new("pl", "Polski"), new("uk", "Українська"),
        new("fa", "فارسی"), new("ms", "Bahasa Melayu"),
    };

    private static readonly Regex Han = new("[\\u4e00-\\u9fff]", RegexOptions.Compiled);
    private static readonly object Gate = new();
    private static Dictionary<string, string> _table = new();
    private static Dictionary<string, string> _english = new();
    private static Regex? _segmentRegex;
    private static Dictionary<string, string>? _segmentMap;
    private static readonly Dictionary<string, string> Cache = new();
    private static string _code = "zh-CN";
    private static bool _initialized;

    public static string CurrentCode => _code;
    public static bool IsRtl => _code is "ar" or "fa";

    public static string Normalize(string? code)
    {
        var raw = (code ?? "").Trim().Replace('_', '-');
        if (raw.Length == 0) return "zh-CN";
        if (raw.Equals("zh", StringComparison.OrdinalIgnoreCase) || raw.StartsWith("zh-CN", StringComparison.OrdinalIgnoreCase) || raw.StartsWith("zh-Hans", StringComparison.OrdinalIgnoreCase)) return "zh-CN";
        if (raw.StartsWith("zh-TW", StringComparison.OrdinalIgnoreCase) || raw.StartsWith("zh-HK", StringComparison.OrdinalIgnoreCase) || raw.StartsWith("zh-Hant", StringComparison.OrdinalIgnoreCase)) return "zh-TW";
        if (raw.StartsWith("pt", StringComparison.OrdinalIgnoreCase)) return "pt-BR";
        return Languages.FirstOrDefault(l => l.Code.Equals(raw, StringComparison.OrdinalIgnoreCase))?.Code ?? "en";
    }

    private static string ConfigDir => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "LanPage");
    private static string LangFile => Path.Combine(ConfigDir, "language.txt");
    private static string AcceptFile => Path.Combine(ConfigDir, "disclaimer_accepted_v1.txt");

    public static void Init()
    {
        if (_initialized) return;
        _initialized = true;
        try
        {
            _english = Parse(ReadAsset("en"));
        }
        catch { _english = new(); }
        var code = "";
        try { if (File.Exists(LangFile)) code = File.ReadAllText(LangFile).Trim(); } catch { }
        if (code.Length == 0) code = CultureInfo.CurrentUICulture.Name;
        SetLanguage(Normalize(code));
    }

    public static void SetLanguage(string code)
    {
        _code = Normalize(code);
        lock (Gate)
        {
            Cache.Clear();
            _segmentRegex = null;
            _segmentMap = null;
            _table = _code == "zh-CN" ? new() : Parse(ReadAsset(_code));
        }
        try
        {
            Directory.CreateDirectory(ConfigDir);
            File.WriteAllText(LangFile, _code, Encoding.UTF8);
        }
        catch { }
    }

    public static bool DisclaimerAccepted
    {
        get { try { return File.Exists(AcceptFile) && File.ReadAllText(AcceptFile).Trim() == "1"; } catch { return false; } }
    }

    public static void AcceptDisclaimer()
    {
        try { Directory.CreateDirectory(ConfigDir); File.WriteAllText(AcceptFile, "1"); } catch { }
    }

    private static string ReadAsset(string code)
    {
        var root = AppContext.BaseDirectory;
        var path = Path.Combine(root, "i18n", code + ".tsv");
        if (!File.Exists(path)) path = Path.Combine(root, "i18n", "en.tsv");
        return File.Exists(path) ? File.ReadAllText(path, Encoding.UTF8) : "";
    }

    public static string LegalText()
    {
        var root = AppContext.BaseDirectory;
        var code = _code;
        string Read(string c) { var p = Path.Combine(root, "i18n", "legal", "DISCLAIMER." + c + ".txt"); return File.Exists(p) ? File.ReadAllText(p, Encoding.UTF8).Trim() : ""; }
        if (code == "zh-CN") { var zh = Read("zh-CN"); if (zh.Length > 0) return zh; }
        var own = Read(code);
        if (own.Length > 0) return own;
        var en = Read("en");
        return en.Length > 0 ? en : "LanPage is provided AS IS, without warranty. Use only on networks and devices you are legally authorized to manage.";
    }

    private static Dictionary<string, string> Parse(string raw)
    {
        var map = new Dictionary<string, string>();
        if (string.IsNullOrEmpty(raw)) return map;
        foreach (var lineRaw in raw.Split('\n'))
        {
            var line = lineRaw.TrimEnd('\r');
            var t = line.Trim();
            if (t.Length == 0 || t.StartsWith("#")) continue;
            var tab = line.IndexOf('\t');
            if (tab <= 0) continue;
            var key = Unescape(line[..tab]);
            var val = line[(tab + 1)..];
            if (key.Length > 0 && val.Length > 0) map[key] = val;
        }
        return map;
    }

    private static string Unescape(string key)
    {
        if (!key.Contains('\\')) return key;
        return key.Replace("\\n", "\n").Replace("\\t", "\t").Replace("\\\\", "\\");
    }

    public static bool HasChinese(string? s) => !string.IsNullOrEmpty(s) && Han.IsMatch(s);

    public static string T(string? text)
    {
        if (string.IsNullOrEmpty(text) || _code == "zh-CN" || !Han.IsMatch(text)) return text ?? "";
        lock (Gate)
        {
            if (Cache.TryGetValue(text, out var cached)) return cached;
            string result = text;
            if (_table.TryGetValue(text, out var cur)) result = cur;
            else if (_english.TryGetValue(text, out var en)) result = en;
            else
            {
                var seg = TranslateSegments(text, _table);
                if (seg != null) result = seg;
                else
                {
                    var segEn = TranslateSegments(text, _english);
                    if (segEn != null) result = segEn;
                }
            }
            if (Cache.Count > 20000) Cache.Clear();
            Cache[text] = result;
            return result;
        }
    }

    private static string? TranslateSegments(string text, Dictionary<string, string> map)
    {
        if (map.Count == 0) return null;
        if (_segmentRegex == null || !ReferenceEquals(_segmentMap, map))
        {
            var keys = map.Keys.Where(k => k.Length > 0).OrderByDescending(k => k.Length).Select(Regex.Escape);
            _segmentMap = map;
            _segmentRegex = new Regex(string.Join("|", keys), RegexOptions.Compiled);
        }
        bool matched = false;
        var replaced = _segmentRegex!.Replace(text, m =>
        {
            if (map.TryGetValue(m.Value, out var hit)) { matched = true; return hit; }
            return m.Value;
        });
        return matched ? replaced : null;
    }

    public static string T(string? text, string fallback) => string.IsNullOrEmpty(text) ? fallback : T(text);
}

/// <summary>定时扫描可见的 WinUI 控件树，把中文原文替换为当前语言，覆盖 XAML 静态文字与代码动态文字。</summary>
public static class Localizer
{
    public static void TranslateTree(DependencyObject? root)
    {
        if (root == null) return;
        try
        {
            if (root is TextBlock tb && I18n.HasChinese(tb.Text))
                tb.Text = I18n.T(tb.Text);
            else if (root is TextBox box)
            {
                if (I18n.HasChinese(box.PlaceholderText)) box.PlaceholderText = I18n.T(box.PlaceholderText);
                if (I18n.HasChinese(box.Header as string)) box.Header = I18n.T(box.Header as string);
            }
            if (root is NavigationView nav)
            {
                foreach (var mi in nav.MenuItems) if (mi is DependencyObject md) TranslateTree(md);
                foreach (var mi in nav.FooterMenuItems) if (mi is DependencyObject md) TranslateTree(md);
            }
            if (root is InfoBar bar && I18n.HasChinese(bar.Message))
                bar.Message = I18n.T(bar.Message);
            if (root is ContentControl cc && cc.Content is string s && I18n.HasChinese(s))
                cc.Content = I18n.T(s);
            if (root is NavigationViewItem nvi && nvi.Content is string ns && I18n.HasChinese(ns))
                nvi.Content = I18n.T(ns);
            if (root is ToolTip tip && I18n.HasChinese(tip.Content as string))
                tip.Content = I18n.T(tip.Content as string);
            if (root is FrameworkElement fe)
            {
                var tt = ToolTipService.GetToolTip(fe);
                if (tt is string tts && I18n.HasChinese(tts)) ToolTipService.SetToolTip(fe, I18n.T(tts));
                else if (tt is ToolTip tto && I18n.HasChinese(tto.Content as string)) tto.Content = I18n.T(tto.Content as string);
            }
            if (root is Panel panel)
            {
                foreach (var child in panel.Children) TranslateTree(child);
            }
            else if (root is ItemsControl items)
            {
                for (int i = 0; i < items.Items.Count; i++)
                {
                    var item = items.Items[i];
                    if (item is string str && I18n.HasChinese(str)) items.Items[i] = I18n.T(str);
                    else if (item is DependencyObject d) TranslateTree(d);
                }
            }
            else if (root is ContentControl content && content.Content is DependencyObject cd)
            {
                TranslateTree(cd);
            }
            else if (root is Border border && border.Child != null)
            {
                TranslateTree(border.Child);
            }
            else if (root is ScrollViewer sv && sv.Content is DependencyObject sc)
            {
                TranslateTree(sc);
            }
            else if (root is UserControl uc && uc.Content is DependencyObject ucc)
            {
                TranslateTree(ucc);
            }
            else
            {
                int count = VisualTreeHelper.GetChildrenCount(root);
                for (int i = 0; i < count; i++) TranslateTree(VisualTreeHelper.GetChild(root, i));
            }
        }
        catch { }
    }

    public static void PrepareDialog(ContentDialog dlg)
    {
        try
        {
            var title = dlg.Title as string;
            if (I18n.HasChinese(title)) dlg.Title = I18n.T(title);
            if (I18n.HasChinese(dlg.PrimaryButtonText)) dlg.PrimaryButtonText = I18n.T(dlg.PrimaryButtonText);
            if (I18n.HasChinese(dlg.SecondaryButtonText)) dlg.SecondaryButtonText = I18n.T(dlg.SecondaryButtonText);
            if (I18n.HasChinese(dlg.CloseButtonText)) dlg.CloseButtonText = I18n.T(dlg.CloseButtonText);
            if (dlg.Content is string str && I18n.HasChinese(str)) dlg.Content = I18n.T(str);
            else TranslateTree(dlg.Content as DependencyObject);
        }
        catch { }
    }

    public static void TranslateVisualChildren(DependencyObject root)
    {
        try
        {
            int count = VisualTreeHelper.GetChildrenCount(root);
            for (int i = 0; i < count; i++) TranslateTree(VisualTreeHelper.GetChild(root, i));
        }
        catch { }
    }
}
