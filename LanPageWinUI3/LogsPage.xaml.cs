using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;

namespace LanPageWinUI3;

public sealed partial class LogsPage : Page
{
    public LogsPage()
    {
        InitializeComponent();
    }

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        LogText.Text = LogStore.Dump();
        LogStore.Added += OnAdded;
        LogScroll.UpdateLayout();
        LogScroll.ChangeView(null, LogScroll.ScrollableHeight, null);
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        LogStore.Added -= OnAdded;
    }

    private void OnAdded(string line)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            if (LogText.Text.Length > 100000) LogText.Text = LogText.Text.Substring(LogText.Text.Length - 60000);
            LogText.Text += line + Environment.NewLine;
            LogScroll.UpdateLayout();
            LogScroll.ChangeView(null, LogScroll.ScrollableHeight, null);
        });
    }

    private void CopyBtn_Click(object sender, RoutedEventArgs e)
    {
        UiHelpers.Copy(LogStore.Dump());
    }

    private void ClearBtn_Click(object sender, RoutedEventArgs e)
    {
        LogText.Text = "";
    }
}