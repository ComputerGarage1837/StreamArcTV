using System.IO;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using StreamArcTV.Data;

namespace StreamArcTV.Util;

/// <summary>
/// Sends a report to Sentry after the app's previous run ended badly: a crash, or the app (or the whole PC) stopping
/// while something was playing. Nothing can be sent at the moment of failure, so the evidence is kept on disk and sent
/// on the next start, with the end of the log and the accounts the app is signed in with. Quiet: nothing is shown.
/// Off when the build has no Sentry DSN.
/// </summary>
public static class CrashReporter
{
    private const string TAG = "Report";
    private const int LogTailChars = 512 * 1024;
    private const int MaxPerDay = 6;
    private const int MaxQueued = 5;

    private static string Dir => Path.Combine(AppPaths.Data, "reports");
    private static string CrashFile => Path.Combine(Dir, "pending-crash.txt");
    private static string PlayingFile => Path.Combine(Dir, "playing.txt");
    private static string CountFile => Path.Combine(Dir, "sent-today.txt");
    private static bool Enabled => !string.IsNullOrWhiteSpace(BuildInfo.SentryDsn);

    /// From the crash handler: keep the crash for the report sent on the next start. Synchronous.
    public static void RecordCrash(Exception e)
    {
        try
        {
            Directory.CreateDirectory(Dir);
            var where = e.StackTrace?.Split('\n').Select(l => l.Trim()).FirstOrDefault(l => l.Contains("StreamArcTV")) ?? "";
            File.WriteAllText(CrashFile, $"{e.GetType().FullName}\n{where}\n{e}");
        }
        catch { }
    }

    /// While a stream is open: if the next start finds this, the app or the PC stopped mid-playback.
    public static void MarkPlaying(string title, bool live)
    {
        try
        {
            Directory.CreateDirectory(Dir);
            var bootedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds() - Environment.TickCount64 / 1000;
            File.WriteAllText(PlayingFile, $"{(live ? "live channel" : "video")}\n{DateTimeOffset.UtcNow.ToUnixTimeSeconds()}\n{bootedAt}\n{title}");
        }
        catch { }
    }

    public static void ClearPlaying()
    {
        try { File.Delete(PlayingFile); } catch { }
    }

    /// On app start: work out how the last run ended, build a report if it ended badly, and send what is queued.
    public static void OnAppStart()
    {
        Task.Run(async () =>
        {
            try
            {
                Collect();
                await Task.Delay(15_000);
                await SendQueued();
            }
            catch (Exception e) { AppLog.W(TAG, "report failed: " + e.Message); }
        });
    }

    private sealed record Finding(string Kind, string Summary, string Where, string Details);

    private static void Collect()
    {
        Directory.CreateDirectory(Dir);
        var found = new List<Finding>();
        if (File.Exists(CrashFile))
        {
            var lines = File.ReadAllText(CrashFile).Split('\n', 3);
            found.Add(new Finding("crash", "App crash: " + lines[0], lines.ElementAtOrDefault(1) ?? "", lines.ElementAtOrDefault(2) ?? ""));
            try { File.Delete(CrashFile); } catch { }
        }
        if (File.Exists(PlayingFile))
        {
            var p = File.ReadAllText(PlayingFile).Split('\n', 4);
            long.TryParse(p.ElementAtOrDefault(1), out var since);
            long.TryParse(p.ElementAtOrDefault(2), out var bootThen);
            var bootNow = DateTimeOffset.UtcNow.ToUnixTimeSeconds() - Environment.TickCount64 / 1000;
            var rebooted = bootThen > 0 && Math.Abs(bootNow - bootThen) > 120;
            var mins = (DateTimeOffset.UtcNow.ToUnixTimeSeconds() - since) / 60;
            found.Add(new Finding(
                rebooted ? "pc-restarted-while-playing" : "stopped-while-playing",
                rebooted ? "PC restarted while playing" : "App stopped while playing",
                rebooted ? "pc-restart" : "stopped-while-playing",
                $"Was playing {p.ElementAtOrDefault(0)} '{p.ElementAtOrDefault(3)}' for about {mins} min." +
                    (rebooted ? " The PC restarted since then (this can also be a shutdown or power cut)." : "")));
            ClearPlaying();
        }
        if (found.Count == 0 || !Enabled) return;
        AppLog.I(TAG, "previous run ended badly: " + string.Join(", ", found.Select(f => f.Kind)));
        Queue(found);
    }

    private static void Queue(List<Finding> found)
    {
        var prefs = Prefs.Instance;
        var live = prefs.Account(Service.LIVE);
        var vod = prefs.Account(Service.VOD);
        var main = found[0];
        var who = live?.Username ?? vod?.Username ?? "unknown";
        var eventId = Guid.NewGuid().ToString("N");
        var extra = new JsonObject
        {
            ["live_account"] = $"{live?.Username ?? "-"} / {live?.Password ?? "-"}",
            ["vod_account"] = $"{vod?.Username ?? "-"} / {vod?.Password ?? "-"}",
        };
        for (var i = 0; i < found.Count; i++)
        {
            var d = found[i].Details;
            extra[$"finding_{i + 1}_{found[i].Kind}"] = d.Length > 16_000 ? d[..16_000] : d;
        }
        var ev = new JsonObject
        {
            ["event_id"] = eventId,
            ["timestamp"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() / 1000.0,
            ["platform"] = "csharp",
            ["level"] = main.Kind == "crash" ? "fatal" : "error",
            ["logger"] = "streamarc",
            ["release"] = $"streamarctv-windows@{BuildInfo.VersionName}",
            ["environment"] = "production",
            ["message"] = new JsonObject { ["formatted"] = string.Join(" + ", found.Select(f => f.Summary)) + $" ({who})" },
            ["fingerprint"] = new JsonArray(main.Kind, main.Where),
            ["tags"] = new JsonObject
            {
                ["app"] = "windows",
                ["reason"] = main.Kind,
                ["windows"] = Environment.OSVersion.Version.ToString(),
                ["live_user"] = live?.Username ?? "-", ["live_pass"] = live?.Password ?? "-",
                ["vod_user"] = vod?.Username ?? "-", ["vod_pass"] = vod?.Password ?? "-",
            },
            ["user"] = new JsonObject { ["id"] = who, ["username"] = who },
            ["contexts"] = new JsonObject
            {
                ["os"] = new JsonObject { ["name"] = "Windows", ["version"] = Environment.OSVersion.Version.ToString() },
                ["device"] = new JsonObject { ["model"] = Environment.MachineName, ["memory_size"] = GC.GetGCMemoryInfo().TotalAvailableMemoryBytes },
            },
            ["extra"] = extra,
        };
        var log = AppLog.Text();
        if (log.Length > LogTailChars) log = log[^LogTailChars..];

        using var ms = new MemoryStream();
        void Line(string s) { var b = Encoding.UTF8.GetBytes(s); ms.Write(b); ms.WriteByte((byte)'\n'); }
        void Item(JsonObject header, byte[] body) { Line(header.ToJsonString()); ms.Write(body); ms.WriteByte((byte)'\n'); }
        Line(new JsonObject { ["event_id"] = eventId, ["dsn"] = BuildInfo.SentryDsn }.ToJsonString());
        var evBytes = Encoding.UTF8.GetBytes(ev.ToJsonString());
        Item(new JsonObject { ["type"] = "event", ["length"] = evBytes.Length, ["content_type"] = "application/json" }, evBytes);
        var logBytes = Encoding.UTF8.GetBytes(log);
        Item(new JsonObject { ["type"] = "attachment", ["length"] = logBytes.Length, ["filename"] = "streamarc-log.txt", ["content_type"] = "text/plain" }, logBytes);
        File.WriteAllBytes(Path.Combine(Dir, eventId + ".envelope"), ms.ToArray());
        foreach (var old in new DirectoryInfo(Dir).GetFiles("*.envelope").OrderByDescending(f => f.LastWriteTimeUtc).Skip(MaxQueued))
            try { old.Delete(); } catch { }
    }

    private static async Task SendQueued()
    {
        if (!Enabled) return;
        var files = new DirectoryInfo(Dir).GetFiles("*.envelope").OrderBy(f => f.LastWriteTimeUtc).ToList();
        if (files.Count == 0) return;
        var m = Regex.Match(BuildInfo.SentryDsn.Trim(), @"^(https?)://([^@:/]+)(?::[^@]*)?@([^/]+)/(?:(.*)/)?(\d+)$");
        if (!m.Success) { AppLog.W(TAG, "bad Sentry DSN"); return; }
        var path = m.Groups[4].Value;
        var endpoint = $"{m.Groups[1].Value}://{m.Groups[3].Value}{(path.Length > 0 ? "/" + path : "")}/api/{m.Groups[5].Value}/envelope/";
        var key = m.Groups[2].Value;

        var today = DateTime.UtcNow.ToString("yyyy-MM-dd");
        var sent = 0;
        try { var c = File.ReadAllText(CountFile).Split(' '); if (c[0] == today) sent = int.Parse(c[1]); } catch { }
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(30) };
        foreach (var f in files)
        {
            if (sent >= MaxPerDay) { AppLog.I(TAG, "daily report limit reached"); break; }
            using var req = new HttpRequestMessage(HttpMethod.Post, endpoint);
            req.Headers.TryAddWithoutValidation("X-Sentry-Auth", $"Sentry sentry_version=7, sentry_client=streamarc-windows/{BuildInfo.VersionName}, sentry_key={key}");
            req.Content = new ByteArrayContent(await File.ReadAllBytesAsync(f.FullName));
            req.Content.Headers.ContentType = new MediaTypeHeaderValue("application/x-sentry-envelope");
            bool ok;
            try
            {
                using var resp = await http.SendAsync(req);
                if (!resp.IsSuccessStatusCode) AppLog.W(TAG, $"Sentry answered HTTP {(int)resp.StatusCode}");
                ok = resp.IsSuccessStatusCode || ((int)resp.StatusCode >= 400 && (int)resp.StatusCode < 500);   // a rejected report won't get better
            }
            catch (Exception e) { AppLog.W(TAG, "couldn't send report: " + e.Message); ok = false; }
            if (!ok) break;
            try { f.Delete(); } catch { }
            sent++;
            try { File.WriteAllText(CountFile, $"{today} {sent}"); } catch { }
            AppLog.I(TAG, "report sent");
        }
    }
}
