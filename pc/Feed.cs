using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text.Json;

/// <summary>Readings and settings as the phone last sent them. Only touched on the UI thread.</summary>
class State
{
    public readonly SortedList<long, int> Samples = [];
    public int Rest = 60, Max = 190, Alert, Rate = 5;
    public bool Recording;
    public DateTime LastData;

    public bool Fresh => (DateTime.UtcNow - LastData).TotalSeconds < StaleAfter;
    public double StaleAfter => Math.Max(20, Rate * 2.5);

    /// <summary>Applies one message; returns the marker name if it carried one.</summary>
    public string? Apply(string json)
    {
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        if (root.TryGetProperty("set", out var set))
            (Rest, Max, Alert, Rate) = (set.GetProperty("rest").GetInt32(), set.GetProperty("max").GetInt32(), set.GetProperty("alert").GetInt32(), set.GetProperty("rate").GetInt32());
        if (root.TryGetProperty("rec", out var rec)) Recording = rec.GetBoolean();
        if (root.TryGetProperty("s", out var samples) && samples.GetArrayLength() > 0)
        {
            foreach (var s in samples.EnumerateArray()) Samples[s[0].GetInt64()] = s[1].GetInt32();
            while (Samples.GetKeyAtIndex(Samples.Count - 1) - Samples.GetKeyAtIndex(0) > 300_000) Samples.RemoveAt(0);
            // The phone sends old readings on connect; only recent ones count as live.
            var age = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - Samples.GetKeyAtIndex(Samples.Count - 1);
            if (age < 60_000) LastData = DateTime.UtcNow - TimeSpan.FromMilliseconds(Math.Clamp(age, 0, 60_000));
        }
        return root.TryGetProperty("m", out var m) ? m[1].GetString() : null;
    }

    public int Zone(int bpm) => ((double)(bpm - Rest) / (Max - Rest)) switch { < .2 => 0, < .35 => 1, < .5 => 2, < .7 => 3, _ => 4 };

    /// <summary>Change against the average of 25 to 35 seconds earlier.</summary>
    public int Trend()
    {
        if (Samples.Count == 0) return 0;
        var now = Samples.GetKeyAtIndex(Samples.Count - 1);
        var before = Samples.Where(s => now - s.Key is >= 25_000 and <= 35_000).Select(s => s.Value).ToList();
        return before.Count == 0 ? 0 : Samples.GetValueAtIndex(Samples.Count - 1) - (int)Math.Round(before.Average());
    }
}

/// <summary>Connection to the phone. It waits for data and never polls.</summary>
class Feed(Settings settings)
{
    const int Port = 47800;
    readonly HttpClient http = new() { Timeout = Timeout.InfiniteTimeSpan };

    public string Status { get; private set; } = "Connecting…";
    string Url(string path, string extra = "") => $"http://{settings.Host}:{Port}{path}?k={Uri.EscapeDataString(settings.Code)}{extra}";
    public string Page => $"http://{settings.Host}:{Port}/#{settings.Code}";

    public async Task Run(Action<string> message, Action changed, CancellationToken stop)
    {
        var failures = 0;
        while (!stop.IsCancellationRequested)
        {
            try
            {
                if (settings.Host == "" || failures >= 2 && failures % 5 == 2) await Find(stop);
                if (settings.Host != "")
                {
                    using var connect = CancellationTokenSource.CreateLinkedTokenSource(stop);
                    connect.CancelAfter(6000);
                    using var reply = await http.GetAsync(Url("/live"), HttpCompletionOption.ResponseHeadersRead, connect.Token);
                    if (reply.StatusCode == HttpStatusCode.Forbidden) { Set("Wrong pairing code", changed); return; }
                    reply.EnsureSuccessStatusCode();
                    using var lines = new StreamReader(await reply.Content.ReadAsStreamAsync(stop));
                    Set("Connected", changed);
                    failures = 0;
                    var recording = false;
                    while (true)
                    {
                        // While recording, 90 seconds of silence means the connection is dead even if TCP has not noticed.
                        using var wait = CancellationTokenSource.CreateLinkedTokenSource(stop);
                        if (recording) wait.CancelAfter(90_000);
                        var line = await lines.ReadLineAsync(wait.Token);
                        if (line == null) break;
                        if (!line.StartsWith("data: ")) continue;
                        if (line.Contains("\"rec\":")) recording = line.Contains("\"rec\":true");
                        message(line[6..]);
                    }
                }
            }
            catch (Exception e) when (e is HttpRequestException or IOException or OperationCanceledException or SocketException) { }
            if (stop.IsCancellationRequested) return;
            failures++;
            Set("Phone not found", changed);
            await Task.Delay(Math.Min(30, 3 * failures) * 1000, stop).ContinueWith(_ => { }, TaskScheduler.Default);
        }
    }

    void Set(string status, Action changed) { Status = status; changed(); }

    /// <summary>Asks every address in the home network once, so nobody has to type an IP. The code is not sent here.</summary>
    async Task Find(CancellationToken stop)
    {
        var own = NetworkInterface.GetAllNetworkInterfaces()
            .Where(n => n.OperationalStatus == OperationalStatus.Up && n.GetIPProperties().GatewayAddresses.Count > 0)
            .SelectMany(n => n.GetIPProperties().UnicastAddresses)
            .Where(a => a.Address.AddressFamily == AddressFamily.InterNetwork).Select(a => a.Address.GetAddressBytes());
        // shortcut: only the 254 neighbours in the same /24 are tried; larger networks need Host in settings.json.
        var hits = await Task.WhenAll(own.SelectMany(b => Enumerable.Range(1, 254).Select(i => Try($"{b[0]}.{b[1]}.{b[2]}.{i}", stop))));
        if (hits.FirstOrDefault(h => h != null) is { } host) { settings.Host = host; settings.Save(); }
    }

    async Task<string?> Try(string host, CancellationToken stop)
    {
        using var limit = CancellationTokenSource.CreateLinkedTokenSource(stop);
        limit.CancelAfter(2500);
        try { return await http.GetStringAsync($"http://{host}:{Port}/ping", limit.Token) == "heartmon" ? host : null; }
        catch (Exception e) when (e is HttpRequestException or OperationCanceledException) { return null; }
    }

    /// <summary>Sends a command; returns an error for the user or null.</summary>
    public async Task<string?> Post(string path, string extra)
    {
        using var limit = new CancellationTokenSource(17_000);
        try
        {
            using var reply = await http.PostAsync(Url(path, extra), null, limit.Token);
            return reply.IsSuccessStatusCode ? null : await reply.Content.ReadAsStringAsync();
        }
        catch (Exception e) when (e is HttpRequestException or OperationCanceledException or UriFormatException) { return "The phone does not answer."; }
    }
}
