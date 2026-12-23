using System.Diagnostics;
using System.Text.Json;

class Settings
{
    static readonly string File = Path.Combine(AppContext.BaseDirectory, "settings.json");
    static readonly JsonSerializerOptions Pretty = new() { WriteIndented = true, Converters = { new System.Text.Json.Serialization.JsonStringEnumConverter() } };

    public string Host { get; set; } = "";
    public string Code { get; set; } = "";
    public int X { get; set; } = 40;
    public int Y { get; set; } = 40;
    public double Scale { get; set; } = 1;
    public double Opacity { get; set; } = .85;
    public bool Graph { get; set; } = true;
    /// <summary>Any name from System.Windows.Forms.Keys, always combined with Ctrl+Alt.</summary>
    public Keys MarkerKey { get; set; } = Keys.M;
    public Keys HideKey { get; set; } = Keys.H;

    public static Settings Load()
    {
        try { return JsonSerializer.Deserialize<Settings>(System.IO.File.ReadAllText(File), Pretty) ?? new(); }
        catch (Exception e) when (e is IOException or JsonException) { return new(); }
    }

    public void Save()
    {
        try { System.IO.File.WriteAllText(File, JsonSerializer.Serialize(this, Pretty)); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { Trace.WriteLine(e); }
    }
}

static class Program
{
    [STAThread]
    static int Main(string[] args)
    {
        if (args is ["--selftest"]) return SelfTest();
        using var single = new Mutex(true, "HeartMonOverlay", out var first);
        if (!first) return 0;
        ApplicationConfiguration.Initialize();
        var settings = Settings.Load();
        if (settings.Code == "" && !AskCode(settings)) return 0;
        Application.Run(new Overlay(settings));
        return 0;
    }

    public static bool AskCode(Settings settings)
    {
        using var form = new Form
        {
            Text = "Connect HeartMon", ClientSize = new(340, 130), FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterScreen, MaximizeBox = false, MinimizeBox = false,
        };
        var box = new TextBox { Left = 16, Top = 48, Width = 308, MaxLength = 8, CharacterCasing = CharacterCasing.Upper, Text = settings.Code };
        var ok = new Button { Text = "Connect", Left = 234, Top = 86, Width = 90, Height = 28, DialogResult = DialogResult.OK };
        form.Controls.AddRange([new Label { Text = "Pairing code from the phone app (Settings and PC):", Left = 16, Top = 20, AutoSize = true }, box, ok]);
        form.AcceptButton = ok;
        if (form.ShowDialog() != DialogResult.OK || box.Text.Trim() == "") return false;
        settings.Code = box.Text.Trim();
        settings.Save();
        return true;
    }

    static int SelfTest()
    {
        var s = new State();
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        s.Apply($$"""{"s":[[{{now - 400_000}},70],[{{now - 30_000}},80],[{{now}},95]],"rec":true,"set":{"rest":60,"max":190,"alert":120,"rate":30} }""");
        var ok = s.Samples.Count == 2 && s.Trend() == 15 && s.Recording && s.Fresh && s.Alert == 120 && s.Rate == 30
            && s.Zone(60) == 0 && s.Zone(110) == 2 && s.Zone(200) == 4
            && s.Apply($$"""{"m":[{{now}},"Lap 1"]}""") == "Lap 1";
        return ok ? 0 : 1;
    }
}
