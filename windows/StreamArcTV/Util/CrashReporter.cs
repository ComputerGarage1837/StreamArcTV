using System.IO;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using StreamArcTV.Data;

namespace StreamArcTV.Util;

/// <summary>
/// Sends a report to a Discord channel (through a webhook) after the app's previous run ended badly: a crash, or the app (or the whole PC) stopping
/// while something was playing. Nothing can be sent at the moment of failure, so the evidence is kept on disk and sent
/// on the next start, with the end of the log and the accounts the app is signed in with. Quiet: nothing is shown.
/// Off when the build has no webhook address.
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
    private static bool Enabled => !string.IsNullOrWhiteSpace(BuildInfo.ReportWebhook);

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

    private static JsonObject BuildReport(List<Finding> found)
    {
        var prefs = Prefs.Instance;
        var live = prefs.Account(Service.LIVE);
        var vod = prefs.Account(Service.VOD);
        var head = $"**{string.Join(" + ", found.Select(f => f.Summary))}**\n" +
                   $"Live: `{live?.Username ?? "-"}` / `{live?.Password ?? "-"}`   VOD: `{vod?.Username ?? "-"}` / `{vod?.Password ?? "-"}`\n" +
                   $"Windows {Environment.OSVersion.Version} · {Environment.MachineName} · app {BuildInfo.VersionName} · {DateTime.Now:yyyy-MM-dd HH:mm}\n";
        // What fits in one Discord message (2000 characters); the full text goes in the attached file.
        var details = string.Join("\n", found.Select(f => $"- {f.Kind}: {string.Join(" | ", f.Details.Split('\n').Take(6))}"));
        var content = head + details;
        if (content.Length > 1990) content = content[..1990];
        var full = head + "\n" + string.Concat(found.Select(f => $"==== {f.Kind} ====\n{f.Details}\n\n"));
        var log = AppLog.Text();
        if (log.Length > LogTailChars) log = log[^LogTailChars..];
        var who = Regex.Replace(live?.Username ?? vod?.Username ?? "unknown", "[^A-Za-z0-9_-]", "_");
        var report = new JsonObject
        {
            ["content"] = content,
            ["files"] = new JsonArray(new JsonObject { ["name"] = $"streamarc-{who}-log.txt", ["text"] = full + "\n==== log ====\n" + log }),
        };
        return report;
    }

    private static void Queue(List<Finding> found)
    {
        File.WriteAllText(Path.Combine(Dir, DateTime.UtcNow.Ticks + ".json"), BuildReport(found).ToJsonString());
        foreach (var old in new DirectoryInfo(Dir).GetFiles("*.json").OrderByDescending(f => f.LastWriteTimeUtc).Skip(MaxQueued))
            try { old.Delete(); } catch { }
    }

    /// Posts one report to the webhook. True on success, or on a permanent refusal (not worth retrying).
    private static async Task<bool> Post(HttpClient http, JsonObject report)
    {
        using var form = new MultipartFormDataContent();
        form.Add(new StringContent(new JsonObject { ["username"] = "Stream Arc TV", ["content"] = report["content"]?.GetValue<string>() ?? "" }.ToJsonString(), Encoding.UTF8, "application/json"), "payload_json");
        var i = 0;
        foreach (var a in report["files"] as JsonArray ?? new JsonArray())
        {
            var part = new ByteArrayContent(Encoding.UTF8.GetBytes(a?["text"]?.GetValue<string>() ?? ""));
            part.Headers.ContentType = new MediaTypeHeaderValue("text/plain");
            form.Add(part, $"files[{i++}]", a?["name"]?.GetValue<string>() ?? "log.txt");
        }
        try
        {
            using var resp = await http.PostAsync(BuildInfo.ReportWebhook.Trim(), form);
            var code = (int)resp.StatusCode;
            if (!resp.IsSuccessStatusCode) AppLog.W(TAG, $"report webhook answered HTTP {code}");
            // 429: Discord is rate-limiting, try again later. Other refusals won't improve by retrying.
            return resp.IsSuccessStatusCode || (code >= 400 && code < 500 && code != 429);
        }
        catch (Exception e) { AppLog.W(TAG, "couldn't send report: " + e.Message); return false; }
    }

    /// Sends the current log to the support channel now, at the user's request from Settings (not a failure).
    /// Bypasses the daily limit, since the user asked for it.
    public static async Task<bool> SendLog()
    {
        if (!Enabled) return false;
        try
        {
            var report = BuildReport(new List<Finding> { new("log-export", "Log sent from the app", "manual", "Sent by hand from Settings.") });
            using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(60) };
            return await Post(http, report);
        }
        catch (Exception e) { AppLog.W(TAG, "manual log send failed: " + e.Message); return false; }
    }

    private static async Task SendQueued()
    {
        if (!Enabled) return;
        var files = new DirectoryInfo(Dir).GetFiles("*.json").OrderBy(f => f.LastWriteTimeUtc).ToList();
        if (files.Count == 0) return;
        var today = DateTime.UtcNow.ToString("yyyy-MM-dd");
        var sent = 0;
        try { var c = File.ReadAllText(CountFile).Split(' '); if (c[0] == today) sent = int.Parse(c[1]); } catch { }
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(30) };
        foreach (var f in files)
        {
            if (sent >= MaxPerDay) { AppLog.I(TAG, "daily report limit reached"); break; }
            JsonObject? report;
            try { report = JsonNode.Parse(await File.ReadAllTextAsync(f.FullName)) as JsonObject; } catch { report = null; }
            if (report == null) { try { f.Delete(); } catch { } continue; }
            if (!await Post(http, report)) break;
            try { f.Delete(); } catch { }
            sent++;
            try { File.WriteAllText(CountFile, $"{today} {sent}"); } catch { }
            AppLog.I(TAG, "report sent");
        }
    }
}
