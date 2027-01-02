using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;
using Windows.UI;

namespace LanPageWinUI3;

/// <summary>端口扫描表格里的一格：空闲无底色，被占用橙色高亮。</summary>
public sealed class PortItem
{
    private static readonly SolidColorBrush OccupiedBg = new(Color.FromArgb(255, 194, 65, 12));
    private static readonly SolidColorBrush OccupiedFg = new(Microsoft.UI.Colors.White);
    private static readonly SolidColorBrush TransparentBrush = new(Microsoft.UI.Colors.Transparent);
    private static readonly SolidColorBrush FreeFg = ResolveFreeForeground();

    public int Port { get; init; }
    public string Label => Port.ToString();
    public bool Occupied { get; init; }
    public Brush Background => Occupied ? OccupiedBg : TransparentBrush;
    public Brush BorderBrush => Occupied ? OccupiedBg : TransparentBrush;
    public Brush Foreground => Occupied ? OccupiedFg : FreeFg;
    public string ToolTip { get; init; } = "";

    private static SolidColorBrush ResolveFreeForeground()
    {
        try
        {
            if (Application.Current?.Resources?["TextFillColorPrimaryBrush"] is SolidColorBrush b) return b;
        }
        catch { }
        return new SolidColorBrush(Color.FromArgb(255, 32, 32, 32));
    }
}