using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using MouseTether.Server;
using MouseTether.Server.Input;
using MouseTether.Server.Net;

// Самопроверка сервера MouseTether. Клавиатуру по-настоящему не жмёт (печатала бы в активное окно):
// ввод пишется в журнал. По-настоящему двигается только курсор, и он возвращается на место.

int failed = 0, passed = 0;
void Check(bool ok, string what)
{
    if (ok) { passed++; Console.WriteLine("  ok   " + what); }
    else { failed++; Console.ForegroundColor = ConsoleColor.Red; Console.WriteLine("  FAIL " + what); Console.ResetColor(); }
}

Console.OutputEncoding = Encoding.UTF8;

// ───────── 1. Клавиши ─────────
Console.WriteLine("Клавиши:");
Check(KeyMap.Resolve("c", out _) == 0x43, "c → VK_C");
Check(KeyMap.Resolve("с", out _) == 0x43, "кириллическая с → VK_C (Ctrl+С = Ctrl+C)");
Check(KeyMap.Resolve("Я", out _) == 0x5A, "Я → VK_Z");
Check(KeyMap.Resolve("f5", out _) == 0x74 && KeyMap.Resolve("F12", out _) == 0x7B, "f5, F12");
Check(KeyMap.Resolve("enter", out _) == 0x0D && KeyMap.Resolve("win", out _) == 0x5B && KeyMap.Resolve("volup", out _) == 0xAF, "enter, win, volup");
Check(KeyMap.Resolve("nonsense", out _) == null, "неизвестное имя → null");
{
    bool sh;
    Check(KeyMap.Resolve(".", out sh) == 0xBE && !sh && KeyMap.Resolve(",", out sh) == 0xBC && !sh, "«.» и «,» — свои клавиши (Ctrl+. не превращается в Ctrl+/)");
    Check(KeyMap.Resolve("[", out sh) == 0xDB && !sh && KeyMap.Resolve("'", out _) == 0xDE && KeyMap.Resolve("`", out _) == 0xC0, "[ ' ` находятся при любой раскладке ПК");
    Check(KeyMap.Resolve("?", out sh) == 0xBF && sh && KeyMap.Resolve("@", out sh) == 0x32 && sh, "? и @ — с Shift");
    Check(KeyMap.Resolve("х", out _) == 0xDB && KeyMap.Resolve("Ж", out sh) == 0xBA && !sh && KeyMap.Resolve("ё", out _) == 0xC0, "х ж ё → [ ; `");
}

// ───────── 2. Контекст ввода ─────────
Console.WriteLine("Контекст ввода:");
{
    var rec = new Recorder();
    var ctx = new InputContext(rec);
    ctx.Move(0.4f, 0); ctx.Move(0.4f, 0); Check(rec.Count == 0, "дробный сдвиг копится");
    ctx.Move(0.4f, -2.5f); Check(rec.Last == "move 1 -2", $"…и выдаётся целыми пикселями ({rec.Last})");
    rec.Clear();
    ctx.KeyPress("c", new[] { "ctrl" });
    Check(rec.Joined == "key 11 down|key 43 down|key 43 up|key 11 up", "Ctrl+C: " + rec.Joined);
    rec.Clear();
    ctx.KeyHold("alt", true); ctx.KeyPress("tab", new[] { "alt" });
    Check(rec.Joined == "key 12 down|key 9 down|key 9 up", "Alt удерживается, Tab не отпускает Alt: " + rec.Joined);
    rec.Clear();
    ctx.Button(MouseButton.Left, "down");
    ctx.ReleaseAll();
    Check(rec.Joined.Contains("btn Left up") && rec.Joined.Contains("key 12 up"), "ReleaseAll отпускает кнопку и Alt: " + rec.Joined);
    rec.Clear();
    ctx.Text("Hi\nЯ");
    Check(rec.Joined == "char H|char i|key D down|key D up|char Я", "текст с переводом строки: " + rec.Joined);
    rec.Clear();
    ctx.Scroll(50, 0); ctx.Scroll(50, 0); ctx.Scroll(20.5f, -7);
    Check(rec.Joined == "wheel 50 0|wheel 50 0|wheel 20 -7", "плавная прокрутка: " + rec.Joined);
}

// ───────── 3. Протокол ─────────
Console.WriteLine("Протокол:");
int port = 47000 + Random.Shared.Next(0, 2000);
var settings = new AppSettings { NoSave = true, Port = port, DiscoveryPort = port + 1, RequireApproval = true, ServerName = "SELFTEST" };
var sink = new Recorder();
var server = new InputServer(settings, sink);
bool allow = true;
int asked = 0;
server.ApprovalHandler = async s => { Interlocked.Increment(ref asked); await Task.Delay(100); return allow; };
server.Start();

try
{
    // обнаружение
    using (var u = new UdpClient())
    {
        var req = Encoding.ASCII.GetBytes(Proto.DiscoverRequest);
        u.Send(req, req.Length, new IPEndPoint(IPAddress.Loopback, port + 1));
        u.Client.ReceiveTimeout = 2000;
        IPEndPoint? ep = null;
        var reply = JsonNode.Parse(Encoding.UTF8.GetString(u.Receive(ref ep)))!;
        Check((string?)reply["t"] == "server" && (int?)reply["port"] == port && (string?)reply["name"] == "SELFTEST", "обнаружение отвечает");
    }

    // новое устройство: pending → разрешено → welcome с токеном
    string token;
    uint session;
    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 1, ["device"] = "Test Phone", ["id"] = "dev-1", ["ver"] = "1.0" });
        var m1 = await c.Read();
        Check((string?)m1["t"] == "pending", "новое устройство ждёт разрешения");
        c.SendJson(new JsonObject { ["t"] = "btn", ["b"] = "left", ["a"] = "click" });
        await Task.Delay(30);
        Check(sink.Count == 0, "ввод до разрешения игнорируется");
        var m2 = await c.Read();
        Check((string?)m2["t"] == "welcome" && !string.IsNullOrEmpty((string?)m2["token"]), "после разрешения — welcome с токеном");
        token = (string)m2["token"]!;
        session = (uint)m2["session"]!;
        Check(asked == 1, "пользователя спросили один раз");

        // UDP-движение
        using var udp = new UdpClient();
        for (uint i = 1; i <= 5; i++) udp.Send(Proto.MakePacket(Proto.TypeMove, session, i, 2, 1), Proto.PacketSize, new IPEndPoint(IPAddress.Loopback, port));
        udp.Send(Proto.MakePacket(Proto.TypeMove, session, 3, 100, 100), Proto.PacketSize, new IPEndPoint(IPAddress.Loopback, port)); // повтор seq
        udp.Send(Proto.MakePacket(Proto.TypeMove, session + 1, 99, 100, 100), Proto.PacketSize, new IPEndPoint(IPAddress.Loopback, port)); // чужая сессия
        await Task.Delay(150);
        Check(sink.Joined == "move 2 1|move 2 1|move 2 1|move 2 1|move 2 1", "UDP: 5 сдвигов, повтор и чужая сессия отброшены: " + sink.Joined);
        sink.Clear();
        udp.Send(Proto.MakePacket(Proto.TypeMove, session, 20, 10, 0), Proto.PacketSize, new IPEndPoint(IPAddress.Loopback, port));
        await Task.Delay(50);
        udp.Send(Proto.MakePacket(Proto.TypeMove, session, 17, 0, 10), Proto.PacketSize, new IPEndPoint(IPAddress.Loopback, port)); // опоздал
        udp.Send(Proto.MakePacket(Proto.TypeMove, session, 17, 0, 10), Proto.PacketSize, new IPEndPoint(IPAddress.Loopback, port)); // повтор опоздавшего
        await Task.Delay(150);
        Check(sink.Joined == "move 10 0|move 0 10", "опоздавший пакет не теряется, его повтор — отброшен: " + sink.Joined);

        c.SendJson(new JsonObject { ["t"] = "ping", ["ts"] = 42 });
        var pong = await c.Read();
        Check((string?)pong["t"] == "pong" && (long?)pong["udp"] >= 6 && (int?)pong["ts"] == 42, $"pong сообщает число UDP-пакетов ({pong["udp"]})");

        // TCP-кадр с пакетом (запасной путь) + клики, клавиши, текст
        sink.Clear();
        c.SendFrame(Proto.FramePacket, Proto.MakePacket(Proto.TypeScroll, session, 10, 120, 0));
        c.SendJson(new JsonObject { ["t"] = "btn", ["b"] = "right", ["a"] = "click" });
        c.SendJson(new JsonObject { ["t"] = "key", ["k"] = "с", ["m"] = new JsonArray("ctrl") });
        c.SendJson(new JsonObject { ["t"] = "text", ["s"] = "ок" });
        c.SendJson(new JsonObject { ["t"] = "keydown", ["k"] = "alt" });
        await Task.Delay(150);
        Check(sink.Joined == "wheel 120 0|btn Right down|btn Right up|key 11 down|key 43 down|key 43 up|key 11 up|char о|char к|key 12 down",
            "TCP: прокрутка, правый клик, Ctrl+С, текст, Alt: " + sink.Joined);
        sink.Clear();
    } // разрыв без bye
    await Task.Delay(300);
    Check(sink.Joined == "key 12 up", "при разрыве удерживаемый Alt отпущен: " + sink.Joined);
    Check(server.Sessions.Length == 0, "сессия удалена");

    // повторное подключение с токеном — без вопроса
    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 1, ["device"] = "Test Phone", ["id"] = "dev-1", ["token"] = token });
        var m = await c.Read();
        Check((string?)m["t"] == "welcome" && (string?)m["token"] == token && asked == 1, "известное устройство пускается сразу");
        c.SendJson(new JsonObject { ["t"] = "text", ["s"] = 123 });    // поле не того типа
        c.SendJson(new JsonObject { ["t"] = "key", ["k"] = new JsonArray() });
        c.SendJson(new JsonObject { ["t"] = "ping", ["ts"] = 7 });
        var pg = await c.Read();
        Check((string?)pg["t"] == "pong", "сообщение с полем не того типа не рвёт соединение");
        c.SendJson(new JsonObject { ["t"] = "bye" });
    }

    // чужой токен + отказ
    allow = false;
    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 1, ["device"] = "Stranger", ["id"] = "dev-1", ["token"] = "wrong" });
        var m1 = await c.Read();
        var m2 = await c.Read();
        Check((string?)m1["t"] == "pending" && (string?)m2["t"] == "error" && (string?)m2["code"] == "denied", "поддельный токен → запрос → отказ");
    }
    int askedBefore = asked;
    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 1, ["device"] = "Stranger", ["id"] = "dev-x" });
        var m = await c.Read();
        Check((string?)m["t"] == "error" && asked == askedBefore, "после отказа тот же IP 30 с не может снова вызвать окно «Разрешить»");
    }
    {
        var t1 = settings.Trust("dev-z", "Z");
        var t2 = settings.Trust("dev-z", "Z");
        Check(t1 != t2 && !settings.IsTrusted("dev-z", t1) && settings.IsTrusted("dev-z", t2), "каждое разрешение выдаёт новый токен, старый не действует");
    }

    // ключ из QR-кода: пока QR не показан — не действует
    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 1, ["device"] = "QR Phone", ["id"] = "dev-qr0", ["pair"] = settings.PairKey });
        var m = await c.Read();
        Check((string?)m["t"] != "welcome", "ключ из QR-кода не действует, если QR не открывали");
    }
    settings.OpenPairWindow(TimeSpan.FromMinutes(1));
    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 1, ["device"] = "QR Phone", ["id"] = "dev-qr", ["pair"] = settings.PairKey });
        var m = await c.Read();
        Check((string?)m["t"] == "welcome" && settings.IsTrusted("dev-qr", (string?)m["token"]), "ключ из QR-кода → сразу доверенное устройство");
    }

    // старая версия протокола
    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 99, ["id"] = "x" });
        var m = await c.Read();
        Check((string?)m["t"] == "error" && (string?)m["code"] == "proto", "чужая версия протокола → error");
    }

    // молчащий клиент отключается
    using (var c = await Client.Connect(port))
    {
        await Task.Delay(200);
        Check(server.Sessions.Length == 1, "молчащий клиент подключён…");
        await Task.Delay(7500);
        Check(server.Sessions.Length == 0, "…и отключён через 5–6 с");
    }

    // соединение, которое только пингует и не представляется, место не держит
    using (var c = await Client.Connect(port))
    {
        for (int i = 0; i < 7; i++) { c.SendJson(new JsonObject { ["t"] = "ping", ["ts"] = i }); await Task.Delay(1000); }
        Check(server.Sessions.Length == 0, "пинги без hello не держат соединение");
    }
}
catch (Exception ex)
{
    Check(false, "исключение: " + ex);
}
finally { server.Stop(); }

// ───────── 4. Настоящий курсор ─────────
Console.WriteLine("Курсор Windows (двигается и возвращается на место):");
{
    var (ox, oy) = WinInput.CursorPos();
    var vs = System.Windows.Forms.SystemInformation.VirtualScreen;
    var primary = System.Windows.Forms.Screen.PrimaryScreen!.Bounds;
    int cx = primary.X + primary.Width / 2, cy = primary.Y + primary.Height / 2;
    var w = WinInput.Instance;
    bool allOk = true;
    var report = new List<string>();
    void Step(int dx, int dy)
    {
        var (x0, y0) = WinInput.CursorPos();
        w.Move(dx, dy);
        var (x1, y1) = WinInput.CursorPos();
        int ex = Math.Clamp(x0 + dx, vs.Left, vs.Right - 1), ey = Math.Clamp(y0 + dy, vs.Top, vs.Bottom - 1);
        if (x1 != ex || y1 != ey) { allOk = false; report.Add($"({x0},{y0})+({dx},{dy}) → ({x1},{y1}), ждали ({ex},{ey})"); }
    }
    WinInput.SetCursor(cx, cy);
    foreach (var (dx, dy) in new[] { (1, 0), (0, 1), (-1, 0), (0, -1), (1, 1), (-1, -1), (137, -59), (-300, 211), (3, 3), (-2, 5) }) Step(dx, dy);
    for (int i = 0; i < 40; i++) Step(1, 0); // медленное движение по пикселю
    for (int i = 0; i < 40; i++) Step(0, -1);
    WinInput.SetCursor(ox, oy);
    Check(allOk, "абсолютное позиционирование точно до пикселя" + (allOk ? "" : ": " + string.Join("; ", report.Take(5))));
}

Console.WriteLine();
Console.WriteLine(failed == 0 ? $"ВСЁ ОК: {passed} проверок" : $"ОШИБОК: {failed} из {passed + failed}");
return failed == 0 ? 0 : 1;

sealed class Recorder : IInputSink
{
    readonly List<string> _log = new();
    void Add(string s) { lock (_log) _log.Add(s); }
    public int Count { get { lock (_log) return _log.Count; } }
    public string Last { get { lock (_log) return _log.LastOrDefault() ?? ""; } }
    public string Joined { get { lock (_log) return string.Join("|", _log); } }
    public void Clear() { lock (_log) _log.Clear(); }
    public void Move(int dx, int dy) => Add($"move {dx} {dy}");
    public void Wheel(int v, int h) => Add($"wheel {v} {h}");
    public void Button(MouseButton b, bool down) => Add($"btn {b} {(down ? "down" : "up")}");
    public void Key(ushort vk, bool down) => Add($"key {vk:X} {(down ? "down" : "up")}");
    public void Unicode(char c) => Add($"char {c}");
}

sealed class Client : IDisposable
{
    readonly TcpClient _tcp;
    readonly NetworkStream _s;
    Client(TcpClient t) { _tcp = t; _tcp.NoDelay = true; _s = t.GetStream(); }

    public static async Task<Client> Connect(int port)
    {
        var t = new TcpClient();
        await t.ConnectAsync(IPAddress.Loopback, port);
        return new Client(t);
    }

    public void SendFrame(byte kind, byte[] payload) => _s.Write(Proto.MakeFrame(kind, payload));
    public void SendJson(JsonObject o) => SendFrame(Proto.FrameJson, Encoding.UTF8.GetBytes(o.ToJsonString()));

    public async Task<JsonNode> Read()
    {
        using var cts = new CancellationTokenSource(3000);
        var head = new byte[3];
        await _s.ReadExactlyAsync(head, cts.Token);
        int len = BinaryPrimitives.ReadUInt16BigEndian(head.AsSpan(1));
        var buf = new byte[len];
        await _s.ReadExactlyAsync(buf, cts.Token);
        return JsonNode.Parse(Encoding.UTF8.GetString(buf))!;
    }

    public void Dispose() => _tcp.Dispose();
}
