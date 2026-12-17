using System.Buffers.Binary;
using System.IO;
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
{
    var recorder = new Recorder();
    var a = new InputContext(recorder);
    var b = new InputContext(recorder);
    foreach (var client in new[] { a, b })
    {
        client.KeyHold("ctrl", true);
        client.Button(MouseButton.Left, "down");
    }
    a.ReleaseAll();
    Check(recorder.Joined == "key 11 down|btn Left down", "второй телефон продолжает удержание");
    b.ReleaseAll();
    Check(recorder.Joined.EndsWith("|btn Left up|key 11 up"), "последний владелец отпускает ввод");
}

if (args.Contains("--usb"))
{
    var record = new Recorder();
    using var usb = new InputServer(new AppSettings { NoSave = true, Port = 49160, DiscoveryPort = 49161, ServerName = "USB Test" }, record);
    usb.ApprovalHandler = s => Task.FromResult(IPAddress.IsLoopback(s.Remote.Address));
    usb.Start();
    Console.WriteLine("USB READY");
    var expected = string.Concat(Enumerable.Repeat("char x|", 501))
        + string.Concat(Enumerable.Repeat("key 8 down|key 8 up|", 501))
        + string.Join("|", ("я".PadRight(4095, 'я') + "😀Z").Select(c => $"char {c}"))
        + "|key 11 down|key 11 up|move 27 -3|wheel 120 0|key 22 down|key 22 up";
    for (int i = 0; i < 900 && record.Count < 5607; i++) await Task.Delay(100);
    Check(record.Joined == expected, $"Android → Windows, получено событий {record.Count}");
    return failed;
}

int port = 47000 + Random.Shared.Next(0, 2000);
var settings = new AppSettings { NoSave = true, Port = port, DiscoveryPort = port + 1, RequireApproval = true, ServerName = "SELFTEST" };
var sink = new Recorder();
var server = new InputServer(settings, sink);
bool allow = true;
int asked = 0;
server.ApprovalHandler = async s => { Interlocked.Increment(ref asked); await Task.Delay(100); return allow; };
server.Start();
var udpTo = new IPEndPoint(IPAddress.Loopback, port);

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
        Check((string?)reply["t"] == "server" && (int?)reply["port"] == port && (string?)reply["name"] == "SELFTEST" && (int?)reply["proto"] == 2,
            "обнаружение отвечает (proto 2)");
    }

    // новое устройство: challenge → auth (без секрета) → pending с кодом сверки → разрешено → welcome с токеном
    string token;
    uint session;
    byte[] sniffedFirst;
    using (var c = await Client.Connect(port))
    {
        var ch = await c.Login("dev-1", "Test Phone", Handshake.ModeNew, null);
        Check((string?)ch["t"] == "challenge" && (string?)ch["id"] == settings.ServerId, "hello → challenge с id сервера");
        var m1 = await c.Read();
        Check((string?)m1["t"] == "pending" && c.Encrypted, "новое устройство ждёт разрешения (ответ уже зашифрован)");
        var ss = server.Sessions.FirstOrDefault();
        Check(ss != null && ss.PairCode == c.Sas && c.Sas!.Length == 7, $"код сверки на ПК и телефоне совпадает ({c.Sas})");
        c.SendJson(new JsonObject { ["t"] = "btn", ["b"] = "left", ["a"] = "click" });
        await Task.Delay(30);
        Check(sink.Count == 0, "ввод до разрешения игнорируется");
        var m2 = await c.Read();
        Check((string?)m2["t"] == "welcome" && !string.IsNullOrEmpty((string?)m2["token"]), "после разрешения — welcome с токеном");
        token = (string)m2["token"]!;
        session = (uint)m2["session"]!;
        Check(asked == 1, "пользователя спросили один раз");

        // UDP-движение: зашифровано ключом сессии
        using var udp = new UdpClient();
        void U(byte[] p) => udp.Send(p, p.Length, udpTo);
        for (uint i = 1; i <= 5; i++) U(c.Packet(Proto.TypeMove, session, i, 2, 1));
        U(c.Packet(Proto.TypeMove, session, 3, 100, 100)); // повтор seq
        await Task.Delay(150);
        Check(sink.Joined == "move 2 1|move 2 1|move 2 1|move 2 1|move 2 1", "UDP: 5 сдвигов, повтор отброшен: " + sink.Joined);
        sink.Clear();

        // подделки: чужой ключ, изменённый шифртекст, изменённый заголовок, открытый пакет v1
        using (var alien = new PacketCipher(Handshake.Random(32))) U(alien.Seal(Proto.TypeMove, session, 40, 100, 100));
        var t1 = c.Packet(Proto.TypeMove, session, 41, 100, 100); t1[12] ^= 1; U(t1);
        var t2 = c.Packet(Proto.TypeMove, session, 42, 100, 100); t2[Proto.PacketSize - 1] ^= 0x80; U(t2);
        var t3 = c.Packet(Proto.TypeMove, session, 43, 100, 100); t3[8] ^= 1; U(t3); // seq подменён — nonce и AAD не сходятся
        var v1 = new byte[18]; v1[0] = 0xB7; v1[1] = 1; BinaryPrimitives.WriteUInt32BigEndian(v1.AsSpan(2), session); U(v1);
        await Task.Delay(150);
        Check(sink.Count == 0, "подделанные и чужие UDP-пакеты отброшены: " + sink.Joined);

        U(c.Packet(Proto.TypeMove, session, 50, 10, 0));
        await Task.Delay(50);
        U(c.Packet(Proto.TypeMove, session, 47, 0, 10)); // опоздал
        U(c.Packet(Proto.TypeMove, session, 47, 0, 10)); // повтор опоздавшего
        await Task.Delay(150);
        Check(sink.Joined == "move 10 0|move 0 10", "опоздавший пакет не теряется, его повтор — отброшен: " + sink.Joined);

        c.SendJson(new JsonObject { ["t"] = "ping", ["ts"] = 42 });
        var pong = await c.Read();
        Check((string?)pong["t"] == "pong" && (long?)pong["udp"] == 7 && (int?)pong["ts"] == 42, $"pong считает только подлинные UDP-пакеты ({pong["udp"]})");

        // TCP-кадр с пакетом (запасной путь) + клики, клавиши, текст
        sink.Clear();
        c.SendSealed(Proto.FramePacket, c.Packet(Proto.TypeScroll, session, 60, 120, 0));
        c.SendJson(new JsonObject { ["t"] = "btn", ["b"] = "right", ["a"] = "click" });
        c.SendJson(new JsonObject { ["t"] = "key", ["k"] = "с", ["m"] = new JsonArray("ctrl") });
        c.SendJson(new JsonObject { ["t"] = "text", ["s"] = "ок" });
        c.SendJson(new JsonObject { ["t"] = "keydown", ["k"] = "alt" });
        await Task.Delay(150);
        Check(sink.Joined == "wheel 120 0|btn Right down|btn Right up|key 11 down|key 43 down|key 43 up|key 11 up|char о|char к|key 12 down",
            "TCP: прокрутка, правый клик, Ctrl+С, текст, Alt: " + sink.Joined);
        sink.Clear();
        sniffedFirst = c.Sniffed;
    } // разрыв без bye
    await Task.Delay(300);
    Check(sink.Joined == "key 12 up", "при разрыве удерживаемый Alt отпущен: " + sink.Joined);
    Check(server.Sessions.Length == 0, "сессия удалена");
    Check(!Contains(sniffedFirst, Encoding.UTF8.GetBytes(token)) && !Contains(sniffedFirst, Encoding.UTF8.GetBytes("ctrl")) &&
          !Contains(sniffedFirst, Encoding.UTF8.GetBytes("\"text\"")), "в перехваченном трафике сопряжения нет ни токена, ни нажатий");

    // повторное подключение: вход по запросу-ответу, токен по сети не идёт
    byte[] helloFrame, authFrame, sniffed;
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-1", "Test Phone", Handshake.ModeToken, token);
        var m = await c.Read();
        Check((string?)m["t"] == "welcome" && m["token"] == null && asked == 1, "известное устройство пускается сразу, без нового токена");
        c.SendJson(new JsonObject { ["t"] = "text", ["s"] = 123 });    // поле не того типа
        c.SendJson(new JsonObject { ["t"] = "key", ["k"] = new JsonArray() });
        c.SendJson(new JsonObject { ["t"] = "ping", ["ts"] = 7 });
        var pg = await c.Read();
        Check((string?)pg["t"] == "pong", "сообщение с полем не того типа не рвёт соединение");
        c.SendJson(new JsonObject { ["t"] = "bye" });
        helloFrame = c.SentFrames[0];
        authFrame = c.SentFrames[1];
        sniffed = c.Sniffed;
    }
    Check(!Contains(sniffed, Encoding.UTF8.GetBytes(token)), "токен не передаётся при входе");

    // перехваченные hello и auth, отправленные заново, не пускают: у сервера новый nonce и ключ ECDH
    await Task.Delay(100);
    using (var c = await Client.Connect(port))
    {
        c.SendRaw(helloFrame);
        var ch = await c.Read();
        c.SendRaw(authFrame);
        var m = await c.Read();
        Check((string?)ch["t"] == "challenge" && (string?)m["t"] == "error" && (string?)m["code"] == "auth", "повтор перехваченного входа → error auth");
        Check(await c.IsClosed(), "…и соединение закрыто");
    }

    // id телефона известен, токен — нет
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-1", "Stranger", Handshake.ModeToken, "wrong");
        var m = await c.Read();
        Check((string?)m["t"] == "error" && (string?)m["code"] == "auth", "чужой токен → error auth, без окна «Разрешить»");
    }
    // токен из v1 открытым текстом: старый клиент сразу получает error proto
    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 1, ["device"] = "Old", ["id"] = "dev-1", ["token"] = token });
        var m = await c.Read();
        Check((string?)m["t"] == "error" && (string?)m["code"] == "proto", "hello v1 с настоящим токеном → error proto");
    }
    // ключ раскрыт не тот, что обещан в commit (подмена посредником)
    using (var c = await Client.Connect(port))
    {
        c.BreakCommit = true;
        await c.Login("dev-1", "Test Phone", Handshake.ModeToken, token);
        var m = await c.Read();
        Check((string?)m["t"] == "error" && (string?)m["code"] == "auth", "ключ не совпал с commit → error auth");
    }

    // испорченный зашифрованный кадр рвёт соединение; открытый кадр после рукопожатия — тоже
    sink.Clear();
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-1", "Test Phone", Handshake.ModeToken, token);
        await c.Read();
        c.TamperNext = true;
        c.SendJson(new JsonObject { ["t"] = "key", ["k"] = "a" });
        Check(await c.IsClosed() && sink.Count == 0, "изменённый TCP-кадр → соединение разорвано, клавиша не нажата: " + sink.Joined);
    }
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-1", "Test Phone", Handshake.ModeToken, token);
        await c.Read();
        c.SendRaw(Proto.MakeJsonFrame(new JsonObject { ["t"] = "key", ["k"] = "a" }));
        Check(await c.IsClosed() && sink.Count == 0, "открытый кадр после рукопожатия → соединение разорвано");
    }

    // новое устройство + отказ
    allow = false;
    await Task.Delay(200);
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-x", "Stranger", Handshake.ModeNew, null);
        var m1 = await c.Read();
        var m2 = await c.Read();
        Check((string?)m1["t"] == "pending" && (string?)m2["t"] == "error" && (string?)m2["code"] == "denied", "новое устройство → запрос → отказ");
    }
    int askedBefore = asked;
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-y", "Stranger", Handshake.ModeNew, null);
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
        var ch = await c.Login("dev-qr0", "QR Phone", Handshake.ModePair, settings.PairKey);
        var m = await c.Read();
        Check((bool?)ch["pair"] == false && (string?)m["t"] == "error", "ключ из QR-кода не действует, если QR не открывали");
    }
    settings.OpenPairWindow(TimeSpan.FromMinutes(1));
    using (var c = await Client.Connect(port))
    {
        await c.Login("dev-qr1", "QR Phone", Handshake.ModePair, "0123456789abcdef0123456789abcdef");
        var m = await c.Read();
        Check((string?)m["t"] == "error" && (string?)m["code"] == "auth", "неверный ключ из QR → error auth");
    }
    using (var c = await Client.Connect(port))
    {
        var ch = await c.Login("dev-qr", "QR Phone", Handshake.ModePair, settings.PairKey);
        var m = await c.Read();
        Check((bool?)ch["pair"] == true && (string?)m["t"] == "welcome" && settings.IsTrusted("dev-qr", (string?)m["token"]),
            "ключ из QR-кода → сразу доверенное устройство");
        Check(!Contains(c.Sniffed, Encoding.UTF8.GetBytes(settings.PairKey)), "ключ из QR-кода по сети не передаётся");
    }

    // чужая версия протокола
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
        var started = Environment.TickCount64;
        for (int i = 0; i < 7; i++)
        {
            try { c.SendJson(new JsonObject { ["t"] = "ping", ["ts"] = i }); }
            catch (IOException) when (Environment.TickCount64 - started >= 5000) { break; }
            await Task.Delay(1000);
        }
        await Task.Delay(150); // allow the reader to remove the closed session
        Check(server.Sessions.Length == 0, "пинги без hello не держат соединение");
    }

    // hello без auth: рукопожатие не завершено за 10 с — отключение, даже если клиент шлёт пинги
    using (var c = await Client.Connect(port))
    {
        c.SendJson(new JsonObject { ["t"] = "hello", ["proto"] = 2, ["id"] = "dev-slow", ["commit"] = Proto.B64(Handshake.Random(32)) });
        await c.Read();
        var started = Environment.TickCount64;
        for (int i = 0; i < 11; i++)
        {
            try { c.SendJson(new JsonObject { ["t"] = "ping", ["ts"] = i }); }
            catch (IOException) when (Environment.TickCount64 - started >= 10000) { break; }
            await Task.Delay(1000);
        }
        await Task.Delay(150); // allow the reader to remove the closed session
        Check(server.Sessions.Length == 0, "незавершённое рукопожатие не держит соединение дольше 10 с");
    }
}
catch (Exception ex)
{
    Check(false, "исключение: " + ex);
}
finally { server.Stop(); }

static bool Contains(byte[] hay, byte[] needle) => hay.AsSpan().IndexOf(needle) >= 0;

// ───────── 4. Настоящий курсор ─────────
if (!args.Contains("--headless"))
{
    Console.WriteLine("Курсор Windows (двигается и возвращается на место):");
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
    try
    {
        WinInput.SetCursor(cx, cy);
        foreach (var (dx, dy) in new[] { (1, 0), (0, 1), (-1, 0), (0, -1), (1, 1), (-1, -1), (137, -59), (-300, 211), (3, 3), (-2, 5) }) Step(dx, dy);
        for (int i = 0; i < 40; i++) Step(1, 0); // медленное движение по пикселю
        for (int i = 0; i < 40; i++) Step(0, -1);
    }
    finally { WinInput.SetCursor(ox, oy); }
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

/// <summary>Телефон для самопроверки: рукопожатие v2, шифрованные кадры, запись всего трафика («перехват»).</summary>
sealed class Client : IDisposable
{
    readonly TcpClient _tcp;
    readonly NetworkStream _s;
    readonly MemoryStream _sniff = new();
    FrameCipher? _tx, _rx;
    PacketCipher? _udp;
    Client(TcpClient t) { _tcp = t; _tcp.NoDelay = true; _s = t.GetStream(); }

    public List<byte[]> SentFrames { get; } = new();
    public byte[] Sniffed { get { lock (_sniff) return _sniff.ToArray(); } }
    public string? Sas { get; private set; }
    public bool Encrypted { get; private set; }
    /// <summary>Испортить следующий шифрованный кадр.</summary>
    public bool TamperNext;
    /// <summary>Раскрыть в auth не тот ключ, что обещан в hello.</summary>
    public bool BreakCommit;

    public static async Task<Client> Connect(int port)
    {
        var t = new TcpClient();
        await t.ConnectAsync(IPAddress.Loopback, port);
        return new Client(t);
    }

    public void SendRaw(byte[] f)
    {
        lock (_sniff) _sniff.Write(f);
        SentFrames.Add(f);
        _s.Write(f);
    }

    public void SendJson(JsonObject o)
    {
        var j = Proto.Json(o);
        if (_tx != null) SendSealed(Proto.FrameJson, j);
        else SendRaw(Proto.MakeFrame(Proto.FrameJson, j));
    }

    public void SendSealed(byte kind, byte[] data)
    {
        var f = _tx!.Seal(kind, data);
        if (TamperNext) { TamperNext = false; f[^1] ^= 1; }
        SendRaw(f);
    }

    public byte[] Packet(byte type, uint session, uint seq, float a, float b) => _udp!.Seal(type, session, seq, a, b);

    /// <summary>hello → challenge → auth. Возвращает challenge (или error, если сервер ответил им).</summary>
    public async Task<JsonNode> Login(string id, string device, string mode, string? psk)
    {
        using var ecdh = new EcdhKey();
        var nc = Handshake.Random(Handshake.NonceLen);
        var epk = ecdh.Public;
        var hello = Proto.Json(new JsonObject
        {
            ["t"] = "hello", ["proto"] = Proto.Version, ["app"] = "SelfTest", ["ver"] = "2", ["device"] = device, ["id"] = id,
            ["commit"] = Proto.B64(Handshake.Commit(epk, nc)),
        });
        SendRaw(Proto.MakeFrame(Proto.FrameJson, hello));
        var (_, chBytes) = await ReadFrame();
        var ch = JsonNode.Parse(Encoding.UTF8.GetString(chBytes))!;
        if ((string?)ch["t"] != "challenge") return ch;
        var dh = ecdh.Agree(Proto.FromB64((string?)ch["epk"], Handshake.PubLen)!);
        if (BreakCommit) { using var other = new EcdhKey(); epk = other.Public; }
        var keys = Handshake.Derive(dh, mode, psk, Handshake.Transcript(hello, chBytes, epk, nc));
        SendJson(new JsonObject
        {
            ["t"] = "auth", ["mode"] = mode, ["epk"] = Proto.B64(epk), ["nc"] = Proto.B64(nc), ["proof"] = Proto.B64(keys.Proof),
        });
        _tx = new FrameCipher(keys.C2S);
        _rx = new FrameCipher(keys.S2C);
        _udp = new PacketCipher(keys.Udp);
        Sas = keys.Sas;
        return ch;
    }

    async Task<(byte[] head, byte[] data)> ReadFrame()
    {
        using var cts = new CancellationTokenSource(3000);
        var head = new byte[3];
        await _s.ReadExactlyAsync(head, cts.Token);
        int len = BinaryPrimitives.ReadUInt16BigEndian(head.AsSpan(1));
        var buf = new byte[len];
        await _s.ReadExactlyAsync(buf, cts.Token);
        lock (_sniff) { _sniff.Write(head); _sniff.Write(buf); }
        return (head, buf);
    }

    public async Task<JsonNode> Read()
    {
        var (head, data) = await ReadFrame();
        if (head[0] == Proto.FrameSealed)
        {
            if (_rx == null || !_rx.TryOpen(head, data, out _, out data)) throw new InvalidDataException("кадр не расшифровался");
            Encrypted = true;
        }
        return JsonNode.Parse(Encoding.UTF8.GetString(data))!;
    }

    /// <summary>Сервер закрыл соединение (в течение 2 с).</summary>
    public async Task<bool> IsClosed()
    {
        using var cts = new CancellationTokenSource(2000);
        var b = new byte[256];
        try { while (true) if (await _s.ReadAsync(b, cts.Token) == 0) return true; }
        catch (OperationCanceledException) { return false; }
        catch (IOException) { return true; }
    }

    public void Dispose() => _tcp.Dispose();
}
