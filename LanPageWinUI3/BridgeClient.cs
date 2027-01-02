using System.Text;
using System.Text.Json;
using System.Diagnostics;

namespace LanPageWinUI3;

public sealed class SiteInfo
{
    public string Id { get; set; } = "";
    public string Slug { get; set; } = "";
    public string Title { get; set; } = "";
    public string Entry { get; set; } = "";
    public string EntryLabel { get; set; } = "";
    public string Url { get; set; } = "";
    public string FilesDir { get; set; } = "";
    public string Origin { get; set; } = "imported";
    public bool EntryDownload { get; set; }
    public bool ForceListing { get; set; }
    public List<string> EntryIps { get; set; } = new();
    public bool IsDirect => string.Equals(Origin, "direct", StringComparison.OrdinalIgnoreCase);
}

public sealed class ServerSettings
{
    public int Port { get; set; } = 80;
    public string BindMode { get; set; } = "all";
    public string ManualIp { get; set; } = "";
    public bool AutoStart { get; set; }
    public string PortalTitle { get; set; } = "";
    public string PortalSubtitle { get; set; } = "";
    public bool PortalEnabled { get; set; } = true;
    public bool DirectoryListing { get; set; } = true;
    public string VisitorMode { get; set; } = "";
    public int LogLimit { get; set; }
    public bool HttpsEnabled { get; set; }
    public int HttpsPort { get; set; } = 8443;
}

public sealed class NetInterface
{
    public string Ip { get; set; } = "";
    public string Name { get; set; } = "";
    public bool Primary { get; set; }
    public bool Local { get; set; }
}

public sealed class Snapshot
{
    public string Version { get; set; } = "";
    public string KernelVersion { get; set; } = "";
    public string DataDir { get; set; } = "";
    public string SiteRoot { get; set; } = "";
    public string HomeDir { get; set; } = "";
    public bool Running { get; set; }
    public int Port { get; set; } = 80;
    public string BindMode { get; set; } = "";
    public string ManualIp { get; set; } = "";
    public string PrimaryIp { get; set; } = "";
    public string PortalUrl { get; set; } = "";
    public string AdminUrl { get; set; } = "";
    public bool HttpsEnabled { get; set; }
    public int HttpsPort { get; set; }
    public bool HttpsActive { get; set; }
    public string PortalTitle { get; set; } = "";
    public string PortalSubtitle { get; set; } = "";
    public string Username { get; set; } = "";
    public string Password { get; set; } = "";
    public ServerSettings Settings { get; set; } = new();
    public List<SiteInfo> Sites { get; set; } = new();
    public List<NetInterface> Interfaces { get; set; } = new();
}

/// <summary>
/// 与 app/lanpage.jar 中的 DesktopBridge 通信：一行一条 JSON（Base64 包一层，避免换行问题）。
/// </summary>
public sealed class BridgeClient
{
    private Process? _proc;
    private readonly string _baseDir;
    private readonly Dictionary<string, TaskCompletionSource<JsonElement>> _pending = new();
    private readonly object _lock = new();
    private long _seq;
    private bool _started;
    private readonly StringBuilder _stderrBuf = new();

    public BridgeClient(string baseDir) => _baseDir = baseDir;

    public event Action<string>? Log;
    public event Action? Restarted;

    public bool IsStarted { get { lock (_lock) return _started; } }

    private void EmitLog(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return;
        Log?.Invoke(text);
        LogStore.Add(text);
    }

    public void Start()
    {
        lock (_lock)
        {
            if (_started) return;
            var java = Path.Combine(_baseDir, "runtime", "bin", "java.exe");
            var jar = Path.Combine(_baseDir, "app", "lanpage.jar");
            if (!File.Exists(java)) java = "java";
            if (!File.Exists(jar)) throw new FileNotFoundException("找不到后台内核 app\\lanpage.jar", jar);

            var psi = new ProcessStartInfo
            {
                FileName = java,
                WorkingDirectory = _baseDir,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardInput = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8,
                StandardErrorEncoding = Encoding.UTF8,
            };
            psi.ArgumentList.Add("-Dfile.encoding=UTF-8");
            psi.ArgumentList.Add("-Duser.language=zh");
            psi.ArgumentList.Add("-Duser.region=CN");
            psi.ArgumentList.Add("-Xms16m");
            psi.ArgumentList.Add("-Xmx256m");
            psi.ArgumentList.Add("-cp");
            psi.ArgumentList.Add(jar);
            psi.ArgumentList.Add("com.lanpage.win.DesktopBridgeMain");

            _proc = new Process { StartInfo = psi, EnableRaisingEvents = true };
            _proc.OutputDataReceived += OnStdout;
            _proc.ErrorDataReceived += OnStderr;
            _proc.Exited += OnExited;
            if (!_proc.Start()) throw new InvalidOperationException("无法启动后台内核进程");
            _proc.BeginOutputReadLine();
            _proc.BeginErrorReadLine();
            _started = true;
        }
    }

    private void OnStdout(object sender, DataReceivedEventArgs e)
    {
        var line = e.Data;
        if (string.IsNullOrEmpty(line)) return;
        var parts = line.Split('\t');
        if (parts.Length < 3) { EmitLog(line); return; }
        if (parts[0] == "R")
        {
            var id = parts[1];
            TaskCompletionSource<JsonElement>? tcs = null;
            lock (_lock) { if (_pending.Remove(id, out var found)) tcs = found; }
            if (tcs == null) return;
            try
            {
                var json = Encoding.UTF8.GetString(Convert.FromBase64String(parts[2]));
                using var doc = JsonDocument.Parse(json);
                tcs.TrySetResult(doc.RootElement.Clone());
            }
            catch (Exception ex) { tcs.TrySetException(ex); }
        }
        else if (parts[0] == "E")
        {
            try
            {
                var type = parts[1];
                var json = Encoding.UTF8.GetString(Convert.FromBase64String(parts[2]));
                if (type == "progress")
                {
                    using var doc = JsonDocument.Parse(json);
                    if (doc.RootElement.TryGetProperty("text", out var t)) EmitLog(t.GetString() ?? "");
                }
                else if (type == "restarted")
                {
                    Restarted?.Invoke();
                }
                else if (type == "fatal")
                {
                    using var doc = JsonDocument.Parse(json);
                    var msg = doc.RootElement.TryGetProperty("message", out var m) ? m.GetString() : json;
                    EmitLog("后台初始化失败：" + msg);
                }
            }
            catch { }
        }
    }

    private void OnStderr(object sender, DataReceivedEventArgs e)
    {
        if (string.IsNullOrWhiteSpace(e.Data)) return;
        EmitLog(e.Data);
    }

    private void OnExited(object? sender, EventArgs e)
    {
        lock (_lock) { _started = false; }
        foreach (var kv in _pending)
            kv.Value.TrySetException(new InvalidOperationException("后台内核已退出"));
        _pending.Clear();
        EmitLog("后台内核进程已退出");
    }

    public async Task<JsonElement> CallAsync(string cmd, params string[] args)
    {
        Start();
        var id = Interlocked.Increment(ref _seq).ToString();
        var tcs = new TaskCompletionSource<JsonElement>(TaskCreationOptions.RunContinuationsAsynchronously);
        lock (_lock) { _pending[id] = tcs; }
        var sb = new StringBuilder();
        sb.Append(id).Append('\t').Append(cmd);
        foreach (var a in args)
            sb.Append('\t').Append(Convert.ToBase64String(Encoding.UTF8.GetBytes(a ?? "")));
        try
        {
            var p = _proc;
            if (p == null) throw new InvalidOperationException("后台内核未启动");
            await p.StandardInput.WriteLineAsync(sb.ToString());
            await p.StandardInput.FlushAsync();
        }
        catch (Exception ex)
        {
            lock (_lock) { _pending.Remove(id); }
            throw new InvalidOperationException("无法发送命令到后台内核：" + ex.Message, ex);
        }
        var done = await Task.WhenAny(tcs.Task, Task.Delay(120000));
        if (done != tcs.Task)
        {
            lock (_lock) { _pending.Remove(id); }
            throw new TimeoutException("后台内核响应超时（" + cmd + "）");
        }
        return await tcs.Task;
    }

    public async Task<Snapshot> SnapshotAsync()
    {
        var r = await CallAsync("snapshot");
        return ParseSnapshot(r);
    }

    public async Task<JsonElement> RescanAsync() => await CallAsync("rescan");
    public async Task<JsonElement> StartServiceAsync() => await CallAsync("start");
    public async Task<JsonElement> StopServiceAsync() => await CallAsync("stop");
    public async Task<JsonElement> RestartServiceAsync() => await CallAsync("restart");
    public async Task<JsonElement> DeleteSiteAsync(string id) => await CallAsync("delete-site", id);
    public async Task<JsonElement> PublishLocalAsync(string path, string title, string mode) => await CallAsync("publish-local", path, title, mode);
    public async Task<JsonElement> UpdateSiteAsync(string id, string slug, string title, string entry, bool entryDownload, bool forceListing, string entryIps)
        => await CallAsync("update-site", id, slug, title, entry, entryDownload ? "1" : "0", forceListing ? "1" : "0", entryIps ?? "");
    public async Task<JsonElement> SiteFilesAsync(string id) => await CallAsync("site-files", id);
    public async Task<JsonElement> SaveSettingsAsync(ServerSettings s)
        => await CallAsync("save-settings",
            s.Port.ToString(), s.BindMode, s.ManualIp, s.PortalTitle, s.PortalSubtitle,
            s.HttpsEnabled ? "1" : "0", s.HttpsPort.ToString(), "", s.DirectoryListing ? "1" : "0");

    public async Task ShutdownAsync()
    {
        try
        {
            if (_started)
            {
                var t = CallAsync("quit");
                await Task.WhenAny(t, Task.Delay(2500));
            }
        }
        catch { }
        try { if (_proc != null && !_proc.HasExited) _proc.Kill(true); } catch { }
        _started = false;
    }

    private static Snapshot ParseSnapshot(JsonElement r)
    {
        var s = new Snapshot();
        string Str(JsonElement e, string n) => e.TryGetProperty(n, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() ?? "" : "";
        bool Bool(JsonElement e, string n) => e.TryGetProperty(n, out var v) && (v.ValueKind == JsonValueKind.True || (v.ValueKind == JsonValueKind.String && v.GetString() == "true"));
        int Int(JsonElement e, string n, int def = 0) => e.TryGetProperty(n, out var v) && v.TryGetInt32(out var x) ? x : def;

        s.Version = Str(r, "version");
        s.KernelVersion = Str(r, "kernelVersion");
        s.DataDir = Str(r, "dataDir");
        s.SiteRoot = Str(r, "siteRoot");
        s.HomeDir = Str(r, "homeDir");
        s.Running = Bool(r, "running");
        s.Port = Int(r, "port", 80);
        s.BindMode = Str(r, "bindMode");
        s.ManualIp = Str(r, "manualIp");
        s.PrimaryIp = Str(r, "primaryIp");
        s.PortalUrl = Str(r, "portalUrl");
        s.AdminUrl = Str(r, "adminUrl");
        s.HttpsEnabled = Bool(r, "httpsEnabled");
        s.HttpsPort = Int(r, "httpsPort", 8443);
        s.HttpsActive = Bool(r, "httpsActive");
        s.PortalTitle = Str(r, "portalTitle");
        s.PortalSubtitle = Str(r, "portalSubtitle");
        s.Username = Str(r, "username");
        s.Password = Str(r, "password");

        if (r.TryGetProperty("settings", out var st) && st.ValueKind == JsonValueKind.Object)
        {
            s.Settings = new ServerSettings
            {
                Port = Int(st, "port", 80),
                BindMode = Str(st, "bindMode"),
                ManualIp = Str(st, "manualIp"),
                AutoStart = Bool(st, "autoStart"),
                PortalTitle = Str(st, "portalTitle"),
                PortalSubtitle = Str(st, "portalSubtitle"),
                PortalEnabled = Bool(st, "portalEnabled"),
                DirectoryListing = Bool(st, "directoryListing"),
                VisitorMode = Str(st, "visitorMode"),
                LogLimit = Int(st, "logLimit"),
                HttpsEnabled = Bool(st, "httpsEnabled"),
                HttpsPort = Int(st, "httpsPort", 8443),
            };
        }
        if (r.TryGetProperty("sites", out var sites) && sites.ValueKind == JsonValueKind.Array)
        {
            foreach (var it in sites.EnumerateArray())
            {
                var entryIps = new List<string>();
                if (it.TryGetProperty("entryIps", out var eipArr) && eipArr.ValueKind == JsonValueKind.Array)
                {
                    foreach (var ipv in eipArr.EnumerateArray())
                        if (ipv.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(ipv.GetString()))
                            entryIps.Add(ipv.GetString()!);
                }
                s.Sites.Add(new SiteInfo
                {
                    Id = Str(it, "id"), Slug = Str(it, "slug"), Title = Str(it, "title"),
                    Entry = Str(it, "entry"), EntryLabel = Str(it, "entryLabel"),
                    Url = Str(it, "url"), FilesDir = Str(it, "filesDir"),
                    Origin = Str(it, "origin"), EntryDownload = Bool(it, "entryDownload"),
                    ForceListing = Bool(it, "forceListing"), EntryIps = entryIps,
                });
            }
        }
        if (r.TryGetProperty("interfaces", out var ifs) && ifs.ValueKind == JsonValueKind.Array)
        {
            foreach (var it in ifs.EnumerateArray())
            {
                s.Interfaces.Add(new NetInterface
                {
                    Ip = Str(it, "ip"), Name = Str(it, "name"),
                    Primary = Bool(it, "primary"), Local = Bool(it, "local"),
                });
            }
        }
        return s;
    }
}

public static class LogStore
{
    private static readonly object Lock = new();
    private static readonly StringBuilder Buffer = new();
    public static event Action<string>? Added;
    public static void Add(string line)
    {
        var stamped = $"[{DateTime.Now:HH:mm:ss}] {line}";
        lock (Lock) { Buffer.AppendLine(stamped); if (Buffer.Length > 120000) Buffer.Remove(0, 30000); }
        Added?.Invoke(stamped);
    }
    public static string Dump() { lock (Lock) return Buffer.ToString(); }
}