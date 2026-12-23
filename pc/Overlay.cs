using System.Diagnostics;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.Runtime.InteropServices;

/// <summary>
/// A layered window drawn on the CPU and only when a reading arrives. It needs no 3D device and does not
/// hook the game, so it costs only its own few hundred KB of pixels and anti-cheat has nothing to object to.
/// </summary>
class Overlay : Form
{
    static readonly Color[] Zones = [.. new[] { "#8f3334", "#bd4748", "#eb6263", "#f29a9a", "#fad2d2" }.Select(ColorTranslator.FromHtml)];
    static readonly string[] Names = ["Calm", "Active", "Tense", "Hard", "Very hard"];

    readonly Settings settings;
    readonly State state = new();
    readonly Feed feed;
    readonly NotifyIcon tray;
    readonly System.Windows.Forms.Timer stale = new() { Interval = 21_000 };
    readonly System.Windows.Forms.Timer noteEnd = new() { Interval = 2_500 };
    CancellationTokenSource stop = new();
    bool moving;
    string? note;
    Point grab;

    public Overlay(Settings settings)
    {
        this.settings = settings;
        feed = new(settings);
        FormBorderStyle = FormBorderStyle.None;
        ShowInTaskbar = false;
        StartPosition = FormStartPosition.Manual;
        Text = "HeartMon";
        var place = new Point(settings.X, settings.Y);
        // A screen that is gone would leave the overlay unreachable.
        Location = Screen.AllScreens.Any(s => s.Bounds.Contains(place)) ? place : new(40, 40);
        tray = new() { Icon = MakeIcon(), Text = "HeartMon", Visible = true, ContextMenuStrip = new() };
        tray.ContextMenuStrip.Opening += (_, e) => { BuildMenu(); e.Cancel = false; };
        tray.DoubleClick += (_, _) => OpenTimeline();
        BuildMenu();
        stale.Tick += (_, _) => { stale.Stop(); Draw(); };
        noteEnd.Tick += (_, _) => { noteEnd.Stop(); note = null; Draw(); };
    }

    protected override bool ShowWithoutActivation => true;

    protected override CreateParams CreateParams
    {
        get
        {
            var p = base.CreateParams;
            p.ExStyle |= WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE;
            return p;
        }
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        var ok = RegisterHotKey(Handle, 1, MOD_CTRL_ALT_ONCE, (uint)settings.MarkerKey) & RegisterHotKey(Handle, 2, MOD_CTRL_ALT_ONCE, (uint)settings.HideKey);
        if (!ok) tray.ShowBalloonTip(5000, "HeartMon", "Another program uses one of the hotkeys. Change MarkerKey or HideKey in settings.json.", ToolTipIcon.Warning);
    }

    protected override void OnShown(EventArgs e)
    {
        base.OnShown(e);
        Draw();
        Connect();
    }

    void Connect()
    {
        stop.Cancel();
        stop = new();
        _ = feed.Run(json => OnUi(() => Receive(json)), () => OnUi(Draw), stop.Token);
    }

    void OnUi(Action action) { if (IsHandleCreated && !IsDisposed) BeginInvoke(action); }

    void Receive(string json)
    {
        try
        {
            if (state.Apply(json) is { } marker) Note(marker == "" ? "Marker set" : "Marker: " + marker);
        }
        catch (Exception e) when (e is System.Text.Json.JsonException or KeyNotFoundException or InvalidOperationException) { Trace.WriteLine(e); }
        stale.Stop();
        stale.Interval = (int)(state.StaleAfter * 1000) + 1000;
        stale.Start();
        Draw();
    }

    void Note(string text) { note = text; noteEnd.Stop(); noteEnd.Start(); Draw(); }

    async void Command(string path, string extra)
    {
        if (await feed.Post(path, extra) is { } error) Note(error);
    }

    void Draw()
    {
        if (!Visible || IsDisposed) return;
        var scale = (float)settings.Scale * DeviceDpi / 96f;
        int w = (int)(210 * scale), h = (int)((settings.Graph ? 104 : 62) * scale);
        using var bitmap = new Bitmap(w, h, System.Drawing.Imaging.PixelFormat.Format32bppPArgb);
        using (var g = Graphics.FromImage(bitmap))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            // ClearType needs an opaque background, which a layered window does not have.
            g.TextRenderingHint = TextRenderingHint.AntiAliasGridFit;
            g.ScaleTransform(scale, scale);
            Render(g, w / scale, h / scale);
        }
        Push(bitmap);
    }

    void Render(Graphics g, float w, float h)
    {
        var bpm = state.Samples.Count > 0 && state.Fresh ? state.Samples.GetValueAtIndex(state.Samples.Count - 1) : 0;
        var alert = bpm > 0 && state.Alert > 0 && bpm >= state.Alert;
        using var back = new SolidBrush(Color.FromArgb((int)(Math.Clamp(settings.Opacity, 0, 1) * 255), 20, 20, 20));
        using var panel = Round(new(1, 1, w - 2, h - 2), 9);
        g.FillPath(back, panel);
        if (moving || alert)
        {
            using var edge = new Pen(moving ? Color.White : Zones[2], 2) { DashStyle = moving ? DashStyle.Dash : DashStyle.Solid };
            g.DrawPath(edge, panel);
        }
        using var big = new Font("Segoe UI Semibold", 38, GraphicsUnit.Pixel);
        using var small = new Font("Segoe UI", 13, GraphicsUnit.Pixel);
        using var dim = new SolidBrush(Color.FromArgb(190, 190, 190));
        using var tight = new StringFormat(StringFormat.GenericTypographic);
        g.DrawString(bpm > 0 ? $"{bpm}" : "--", big, bpm > 0 ? Brushes.White : dim, 14, 4, tight);
        string top, bottom;
        if (bpm > 0)
        {
            var zone = state.Zone(bpm);
            var trend = state.Trend();
            using var dot = new SolidBrush(Zones[zone]);
            g.FillEllipse(dot, 94, 15, 9, 9);
            top = "    " + Names[zone] + (alert ? " !" : "");
            bottom = trend switch { >= 3 => $"▲ {trend} bpm in 30 s", <= -3 => $"▼ {-trend} bpm in 30 s", _ => "Steady" };
        }
        else (top, bottom) = feed.Status == "Connected" ? (state.Recording ? "Waiting" : "Not recording", state.Recording ? "for the watch" : "Start in tray menu") : (feed.Status, "");
        if (moving) bottom = "Drag to move";
        if (note != null) bottom = note;
        g.DrawString(top, small, Brushes.White, 94, 10, tight);
        g.DrawString(bottom, small, dim, new RectangleF(94, 30, w - 100, 18), new StringFormat(tight) { Trimming = StringTrimming.EllipsisCharacter, FormatFlags = StringFormatFlags.NoWrap });
        if (settings.Graph && state.Samples.Count > 1) PaintGraph(g, new(12, 58, w - 24, h - 68));
    }

    void PaintGraph(Graphics g, RectangleF r)
    {
        var end = state.Samples.GetKeyAtIndex(state.Samples.Count - 1);
        int lo = state.Samples.Values.Min(), hi = Math.Max(state.Samples.Values.Max(), lo + 20);
        using var pen = new Pen(state.Fresh ? Zones[2] : Color.Gray, 1.6f) { LineJoin = LineJoin.Round };
        var run = new List<PointF>();
        void Flush() { if (run.Count > 1) g.DrawLines(pen, [.. run]); run.Clear(); }
        long before = 0;
        foreach (var (t, bpm) in state.Samples)
        {
            if (t - before > 15_000) Flush();
            run.Add(new(r.Right - (end - t) / 300_000f * r.Width, r.Bottom - (float)(bpm - lo) / (hi - lo) * r.Height));
            before = t;
        }
        Flush();
    }

    static GraphicsPath Round(RectangleF r, float c)
    {
        var p = new GraphicsPath();
        p.AddArc(r.X, r.Y, c * 2, c * 2, 180, 90);
        p.AddArc(r.Right - c * 2, r.Y, c * 2, c * 2, 270, 90);
        p.AddArc(r.Right - c * 2, r.Bottom - c * 2, c * 2, c * 2, 0, 90);
        p.AddArc(r.X, r.Bottom - c * 2, c * 2, c * 2, 90, 90);
        p.CloseFigure();
        return p;
    }

    void Push(Bitmap bitmap)
    {
        var screen = GetDC(0);
        var memory = CreateCompatibleDC(screen);
        var image = bitmap.GetHbitmap(Color.FromArgb(0));
        var old = SelectObject(memory, image);
        Point at = Location, zero = default;
        var size = bitmap.Size;
        var blend = new Blend { Alpha = 255, Format = 1 };
        UpdateLayeredWindow(Handle, screen, ref at, ref size, memory, ref zero, 0, ref blend, 2);
        SelectObject(memory, old);
        DeleteObject(image);
        DeleteDC(memory);
        ReleaseDC(0, screen);
        // Games that go borderless put themselves on top; take the place back without stealing focus.
        SetWindowPos(Handle, -1, 0, 0, 0, 0, SWP_NOSIZE | SWP_NOMOVE | SWP_NOACTIVATE);
    }

    void SetMoving(bool on)
    {
        moving = on;
        var style = GetWindowLongPtr(Handle, GWL_EXSTYLE);
        SetWindowLongPtr(Handle, GWL_EXSTYLE, on ? style & ~WS_EX_TRANSPARENT : style | WS_EX_TRANSPARENT);
        if (on && !Visible) Show();
        if (!on) { (settings.X, settings.Y) = (Left, Top); settings.Save(); }
        Draw();
    }

    protected override void OnMouseDown(MouseEventArgs e) => grab = e.Location;
    protected override void OnMouseMove(MouseEventArgs e)
    {
        if (moving && e.Button == MouseButtons.Left) Location = new(Left + e.X - grab.X, Top + e.Y - grab.Y);
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WM_HOTKEY && m.WParam == 1) Command("/mark", "");
        else if (m.Msg == WM_HOTKEY && m.WParam == 2) Toggle();
        else base.WndProc(ref m);
    }

    void Toggle() { Visible = !Visible; Draw(); }

    void OpenTimeline() => Process.Start(new ProcessStartInfo(feed.Page) { UseShellExecute = true })?.Dispose();

    void BuildMenu()
    {
        var items = tray.ContextMenuStrip!.Items;
        items.Clear();
        ToolStripMenuItem Item(string text, Action run, bool on = false) => new(text, null, (_, _) => run()) { Checked = on };
        ToolStripMenuItem Choice(string text, (string, double)[] options, double now, Action<double> set)
        {
            var menu = new ToolStripMenuItem(text);
            foreach (var (name, value) in options) menu.DropDownItems.Add(Item(name, () => { set(value); settings.Save(); Draw(); }, value == now));
            return menu;
        }
        items.Add(new ToolStripMenuItem(feed.Status) { Enabled = false });
        items.Add(state.Recording ? Item("Stop recording", () => Command("/record", "&on=0")) : Item("Start recording", () => Command("/record", "&on=1")));
        items.Add(Item($"Set marker (Ctrl+Alt+{settings.MarkerKey})", () => Command("/mark", "")));
        items.Add(Item("Open timeline in browser", OpenTimeline));
        items.Add(new ToolStripSeparator());
        items.Add(Item($"Show overlay (Ctrl+Alt+{settings.HideKey})", Toggle, Visible));
        items.Add(Item("Move overlay", () => SetMoving(!moving), moving));
        items.Add(Item("Show graph", () => { settings.Graph = !settings.Graph; settings.Save(); Draw(); }, settings.Graph));
        items.Add(Choice("Update rate", [("Every second (most battery)", 1), ("Every 5 seconds", 5), ("Every 30 seconds (least battery)", 30)], state.Rate,
            v => Command("/settings", $"&rest={state.Rest}&max={state.Max}&alert={state.Alert}&rate={(int)v}")));
        items.Add(Choice("Size", [("Small", .75), ("Normal", 1), ("Large", 1.5), ("Second screen", 3)], settings.Scale, v => settings.Scale = v));
        items.Add(Choice("Background", [("None", 0), ("Light", .5), ("Strong", .85), ("Solid", 1)], settings.Opacity, v => settings.Opacity = v));
        items.Add(new ToolStripSeparator());
        items.Add(Item("Pairing code…", () => { if (Program.AskCode(settings)) { settings.Host = ""; settings.Save(); Connect(); } }));
        items.Add(Item("Exit", Close));
    }

    static Icon MakeIcon()
    {
        using var b = new Bitmap(32, 32);
        using (var g = Graphics.FromImage(b))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            using var red = new SolidBrush(Zones[2]);
            g.FillEllipse(red, 2, 4, 15, 15);
            g.FillEllipse(red, 15, 4, 15, 15);
            g.FillPolygon(red, new PointF[] { new(3.6f, 15.5f), new(28.4f, 15.5f), new(16, 29) });
        }
        return Icon.FromHandle(b.GetHicon());
    }

    protected override void OnFormClosed(FormClosedEventArgs e)
    {
        stop.Cancel();
        tray.Dispose();
        base.OnFormClosed(e);
    }

    const int WS_EX_LAYERED = 0x80000, WS_EX_TRANSPARENT = 0x20, WS_EX_TOPMOST = 8, WS_EX_TOOLWINDOW = 0x80, WS_EX_NOACTIVATE = 0x8000000;
    const int GWL_EXSTYLE = -20, WM_HOTKEY = 0x312;
    const uint MOD_CTRL_ALT_ONCE = 0x4003, SWP_NOSIZE = 1, SWP_NOMOVE = 2, SWP_NOACTIVATE = 0x10;

    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    struct Blend { public byte Op, Flags, Alpha, Format; }

    [DllImport("user32")] static extern bool RegisterHotKey(nint window, int id, uint modifiers, uint key);
    [DllImport("user32")] static extern nint GetDC(nint window);
    [DllImport("user32")] static extern int ReleaseDC(nint window, nint dc);
    [DllImport("gdi32")] static extern nint CreateCompatibleDC(nint dc);
    [DllImport("gdi32")] static extern bool DeleteDC(nint dc);
    [DllImport("gdi32")] static extern nint SelectObject(nint dc, nint item);
    [DllImport("gdi32")] static extern bool DeleteObject(nint item);
    [DllImport("user32")] static extern bool UpdateLayeredWindow(nint window, nint screen, ref Point at, ref Size size, nint source, ref Point from, int key, ref Blend blend, int flags);
    [DllImport("user32")] static extern bool SetWindowPos(nint window, nint after, int x, int y, int w, int h, uint flags);
    [DllImport("user32", EntryPoint = "GetWindowLongPtrW")] static extern nint GetWindowLongPtr(nint window, int index);
    [DllImport("user32", EntryPoint = "SetWindowLongPtrW")] static extern nint SetWindowLongPtr(nint window, int index, nint value);
}
