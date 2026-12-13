using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using MouseTether.Server.Input;

namespace MouseTether.Server.Net;

/// <summary>Подключённый телефон: TCP-управление, сопряжение и разбор команд ввода.</summary>
public sealed class ClientSession
{
    readonly InputServer _server;
    readonly TcpClient _tcp;
    readonly NetworkStream _stream;
    readonly object _writeLock = new();
    readonly CancellationTokenSource _closed = new();
    int _shutdown;

    public uint Id { get; }
    public IPEndPoint Remote { get; }
    public string DeviceName { get; private set; } = "?";
    public string DeviceId { get; private set; } = "";
    public string AppVersion { get; private set; } = "";
    public bool Ready { get; private set; }
    public bool Pending { get; private set; }
    public InputContext Input { get; }
    public DateTime ConnectedAt { get; } = DateTime.Now;
    public long LastRxTicks { get; private set; } = Environment.TickCount64;
    public long LastInputTicks { get; private set; }
    public long UdpPackets;
    public long TcpPackets;
    public long Events;
    uint _lastSeq;
    ulong _seqWindow; // какие из 64 предыдущих seq уже были — опоздавший пакет не теряется, повтор отбрасывается
    bool _haveSeq;
    readonly object _seqLock = new();

    public CancellationToken Closed => _closed.Token;

    /// <summary>Движение идёт по UDP (если от клиента пришёл хоть один UDP-пакет за последние секунды).</summary>
    public long LastUdpTicks { get; private set; }
    public string Transport => LastUdpTicks != 0 && Environment.TickCount64 - LastUdpTicks < 10000 ? "UDP" : "TCP";

    public ClientSession(InputServer server, TcpClient tcp, uint id, IInputSink sink)
    {
        _server = server;
        _tcp = tcp;
        _tcp.NoDelay = true;
        _stream = tcp.GetStream();
        _stream.WriteTimeout = 3000;
        Id = id;
        Remote = (IPEndPoint)tcp.Client.RemoteEndPoint!;
        Input = new InputContext(sink);
    }

    public void Run() => _ = Task.Run(ReadLoop);

    async Task ReadLoop()
    {
        var head = new byte[3];
        var buf = new byte[65536];
        string reason = "соединение закрыто";
        try
        {
            while (!_closed.IsCancellationRequested)
            {
                await _stream.ReadExactlyAsync(head, _closed.Token);
                int len = BinaryPrimitives.ReadUInt16BigEndian(head.AsSpan(1));
                await _stream.ReadExactlyAsync(buf.AsMemory(0, len), _closed.Token);
                LastRxTicks = Environment.TickCount64;
                if (head[0] == Proto.FrameJson)
                {
                    JsonObject? o = null;
                    try { o = JsonNode.Parse(Encoding.UTF8.GetString(buf, 0, len)) as JsonObject; } catch { }
                    bool keep = true;
                    if (o != null)
                    {
                        try { keep = HandleJson(o); }
                        catch (Exception ex) when (ex is InvalidOperationException or FormatException or ArgumentException)
                        { /* поле не того типа — пропускаем сообщение */ }
                    }
                    if (!keep) { reason = "до свидания"; break; }
                }
                else if (head[0] == Proto.FramePacket && Proto.TryParse(buf.AsSpan(0, len), out var p))
                {
                    if (p.Session == Id) { TcpPackets++; HandlePacket(p); }
                }
            }
        }
        catch (EndOfStreamException) { reason = "телефон отключился"; }
        catch (OperationCanceledException) { reason = "закрыто"; }
        catch (IOException) { reason = "связь прервалась"; }
        catch (ObjectDisposedException) { }
        catch (Exception ex) { reason = ex.Message; }
        Shutdown();
        _server.RemoveSession(this, reason);
    }

    /// <summary>Возвращает false, если клиент попрощался.</summary>
    bool HandleJson(JsonObject o)
    {
        string t = Str(o, "t") ?? "";
        switch (t)
        {
            case "hello": OnHello(o); return true;
            case "ping":
                if (!Ready && !Pending && DeviceId.Length == 0) return true; // до hello не отвечаем: пинги не держат слот
                Send(new JsonObject { ["t"] = "pong", ["ts"] = o["ts"]?.DeepClone(), ["udp"] = Interlocked.Read(ref UdpPackets) });
                return true;
            case "bye": return false;
        }
        if (!Ready) return true;
        LastInputTicks = Environment.TickCount64;
        Events++;
        switch (t)
        {
            case "btn":
                var b = Str(o, "b") switch { "right" => MouseButton.Right, "middle" => MouseButton.Middle, _ => MouseButton.Left };
                Input.Button(b, Str(o, "a") ?? "click");
                break;
            case "text":
                var s = Str(o, "s");
                if (!string.IsNullOrEmpty(s) && s.Length <= 4096) Input.Text(s);
                break;
            case "key":
                var mods = (o["m"] as JsonArray)?.Select(x => x is JsonValue v && v.TryGetValue<string>(out var m) ? m : "").ToList();
                if (!Input.KeyPress(Str(o, "k") ?? "", mods)) _server.LogMsg($"{DeviceName}: неизвестная клавиша «{o["k"]}»");
                break;
            case "keydown": Input.KeyHold(Str(o, "k") ?? "", true); break;
            case "keyup": Input.KeyHold(Str(o, "k") ?? "", false); break;
            case "releaseAll": Input.ReleaseAll(); break;
        }
        return true;
    }

    void OnHello(JsonObject o)
    {
        if (Ready || Pending || _helloSeen) return;
        _helloSeen = true;
        int proto = o["proto"] is JsonValue pv && pv.TryGetValue<int>(out var pi) ? pi : 0;
        DeviceName = CleanName(Str(o, "device")) ?? Remote.Address.ToString();
        DeviceId = Trim(Str(o, "id"), 128) ?? "";
        AppVersion = Trim(Str(o, "ver"), 32) ?? "";
        if (proto != Proto.Version)
        {
            Send(new JsonObject { ["t"] = "error", ["code"] = "proto", ["msg"] = "Unsupported protocol version" });
            _ = CloseSoon();
            return;
        }
        if (DeviceId.Length == 0) DeviceId = "anon-" + Remote.Address;
        string? token = Str(o, "token");
        string? pair = Str(o, "pair");
        var s = _server.Settings;

        if (s.IsTrusted(DeviceId, token)) { s.Touch(DeviceId, DeviceName); Accept(token!, "известное устройство"); return; }
        if (s.IsPairKey(pair)) { Accept(s.Trust(DeviceId, DeviceName), "сопряжение по QR-коду"); return; }
        if (!s.RequireApproval) { Accept(s.Trust(DeviceId, DeviceName), "подтверждение отключено"); return; }

        // защита от засыпания окнами «Разрешить»: одно окно на IP и пауза после отказа
        if (!_server.TryBeginPending(this))
        {
            Send(new JsonObject { ["t"] = "error", ["code"] = "denied", ["msg"] = "Too many requests, try later" });
            _ = CloseSoon();
            return;
        }
        Pending = true;
        Send(new JsonObject { ["t"] = "pending" });
        _server.LogMsg($"{DeviceName} ({Remote.Address}) просит доступ — ждём подтверждения на ПК");
        _server.NotifyChanged();
        _ = Task.Run(async () =>
        {
            bool ok = false;
            try { ok = await _server.Approve(this); } catch { }
            Pending = false;
            _server.EndPending(this, ok);
            if (_closed.IsCancellationRequested) return;
            if (ok) Accept(s.Trust(DeviceId, DeviceName), "разрешено на ПК");
            else
            {
                _server.LogMsg($"{DeviceName}: доступ запрещён");
                Send(new JsonObject { ["t"] = "error", ["code"] = "denied", ["msg"] = "Access denied on the PC" });
                await CloseSoon();
            }
        });
    }

    void Accept(string token, string how)
    {
        var s = _server.Settings;
        Send(new JsonObject
        {
            ["t"] = "welcome", ["proto"] = Proto.Version, ["name"] = s.EffectiveName, ["id"] = s.ServerId,
            ["session"] = Id, ["udpPort"] = s.Port, ["token"] = token,
        });
        Ready = true;
        _server.LogMsg($"Подключено: {DeviceName} ({Remote.Address}), {how}");
        _server.NotifyChanged();
    }

    /// <summary>Пакет MOVE/SCROLL из UDP или TCP.</summary>
    public void HandlePacket(InputPacket p)
    {
        if (!Ready) return;
        lock (_seqLock)
        {
            if (!_haveSeq) { _haveSeq = true; _lastSeq = p.Seq; _seqWindow = 1; }
            else
            {
                int d = (int)(p.Seq - _lastSeq);
                if (d > 0)
                {
                    _seqWindow = d >= 64 ? 1 : (_seqWindow << d) | 1;
                    _lastSeq = p.Seq;
                }
                else
                {
                    if (d <= -64) return;               // слишком старый
                    ulong bit = 1UL << -d;
                    if ((_seqWindow & bit) != 0) return; // повтор
                    _seqWindow |= bit;                   // опоздал, но не был — сдвиги складываются
                }
            }
        }
        LastInputTicks = Environment.TickCount64;
        if (p.Type == Proto.TypeMove) Input.Move(p.A, p.B);
        else if (p.Type == Proto.TypeScroll) Input.Scroll(p.A, p.B);
    }

    public void MarkUdp()
    {
        Interlocked.Increment(ref UdpPackets);
        LastUdpTicks = Environment.TickCount64;
    }

    bool _helloSeen;
    public bool HelloSeen => _helloSeen;

    static string? Trim(string? s, int max) => string.IsNullOrWhiteSpace(s) ? null : s.Length > max ? s[..max] : s;

    static string? Str(JsonObject o, string key) => o[key] is JsonValue v && v.TryGetValue<string>(out var s) ? s : null;

    /// <summary>Имя для окна подтверждения: без переводов строк и управляющих символов (в т. ч. bidi).</summary>
    static string? CleanName(string? s)
    {
        if (s == null) return null;
        var sb = new StringBuilder();
        foreach (char c in s)
        {
            var cat = char.GetUnicodeCategory(c);
            if (cat is System.Globalization.UnicodeCategory.Control or System.Globalization.UnicodeCategory.Format
                or System.Globalization.UnicodeCategory.LineSeparator or System.Globalization.UnicodeCategory.ParagraphSeparator) continue;
            sb.Append(c);
        }
        return Trim(sb.ToString().Trim(), 40);
    }

    public void Send(JsonObject o)
    {
        var f = Proto.MakeJsonFrame(o);
        try { lock (_writeLock) _stream.Write(f); }
        catch { Shutdown(); }
    }

    public void Shutdown()
    {
        if (Interlocked.Exchange(ref _shutdown, 1) == 1) return;
        try { _closed.Cancel(); } catch { }
        Input.ReleaseAll();
        try { _tcp.Close(); } catch { }
    }

    /// <summary>Отключить с ПК (кнопка «Отключить»).</summary>
    public void Kick()
    {
        Ready = false; // ввод больше не принимаем
        Input.ReleaseAll();
        Send(new JsonObject { ["t"] = "error", ["code"] = "kicked", ["msg"] = "Disconnected on the PC" });
        _ = CloseSoon();
    }

    /// <summary>
    /// Закрыть так, чтобы последний кадр (error) дошёл: сначала закрываем запись, потом ждём.
    /// Иначе Close() при непрочитанных данных шлёт RST, и телефон видит просто обрыв.
    /// </summary>
    async Task CloseSoon()
    {
        try { _tcp.Client.Shutdown(SocketShutdown.Send); } catch { }
        try { await Task.Delay(300); } catch { }
        Shutdown();
    }
}
