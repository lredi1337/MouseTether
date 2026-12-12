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
                    if (o != null && !HandleJson(o)) { reason = "до свидания"; break; }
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
        string t = (string?)o["t"] ?? "";
        switch (t)
        {
            case "hello": OnHello(o); return true;
            case "ping":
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
                var b = (string?)o["b"] switch { "right" => MouseButton.Right, "middle" => MouseButton.Middle, _ => MouseButton.Left };
                Input.Button(b, (string?)o["a"] ?? "click");
                break;
            case "text":
                var s = (string?)o["s"];
                if (!string.IsNullOrEmpty(s) && s.Length <= 4096) Input.Text(s);
                break;
            case "key":
                var mods = (o["m"] as JsonArray)?.Select(x => (string?)x ?? "").ToList();
                if (!Input.KeyPress((string?)o["k"] ?? "", mods)) _server.LogMsg($"{DeviceName}: неизвестная клавиша «{o["k"]}»");
                break;
            case "keydown": Input.KeyHold((string?)o["k"] ?? "", true); break;
            case "keyup": Input.KeyHold((string?)o["k"] ?? "", false); break;
            case "releaseAll": Input.ReleaseAll(); break;
        }
        return true;
    }

    void OnHello(JsonObject o)
    {
        if (Ready || Pending) return;
        int proto = (int?)o["proto"] ?? 0;
        DeviceName = Trim((string?)o["device"], 64) ?? Remote.Address.ToString();
        DeviceId = Trim((string?)o["id"], 128) ?? "";
        AppVersion = Trim((string?)o["ver"], 32) ?? "";
        if (proto != Proto.Version)
        {
            Send(new JsonObject { ["t"] = "error", ["code"] = "proto", ["msg"] = "Unsupported protocol version" });
            Shutdown();
            return;
        }
        if (DeviceId.Length == 0) DeviceId = "anon-" + Remote.Address;
        string? token = (string?)o["token"];
        string? pair = (string?)o["pair"];
        var s = _server.Settings;

        if (s.IsTrusted(DeviceId, token)) { s.Touch(DeviceId, DeviceName); Accept(token!, "известное устройство"); return; }
        if (!string.IsNullOrEmpty(pair) && pair == s.PairKey) { Accept(s.Trust(DeviceId, DeviceName), "сопряжение по QR-коду"); return; }
        if (!s.RequireApproval) { Accept(s.Trust(DeviceId, DeviceName), "подтверждение отключено"); return; }

        Pending = true;
        Send(new JsonObject { ["t"] = "pending" });
        _server.LogMsg($"{DeviceName} ({Remote.Address}) просит доступ — ждём подтверждения на ПК");
        _server.NotifyChanged();
        _ = Task.Run(async () =>
        {
            bool ok = false;
            try { ok = await _server.Approve(this); } catch { }
            Pending = false;
            if (_closed.IsCancellationRequested) return;
            if (ok) Accept(s.Trust(DeviceId, DeviceName), "разрешено на ПК");
            else
            {
                _server.LogMsg($"{DeviceName}: доступ запрещён");
                Send(new JsonObject { ["t"] = "error", ["code"] = "denied", ["msg"] = "Access denied on the PC" });
                await Task.Delay(150);
                Shutdown();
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
            if (_haveSeq && (int)(p.Seq - _lastSeq) <= 0) return; // повтор или сильно опоздавший
            _lastSeq = p.Seq;
            _haveSeq = true;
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

    static string? Trim(string? s, int max) => string.IsNullOrWhiteSpace(s) ? null : s.Length > max ? s[..max] : s;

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
        Send(new JsonObject { ["t"] = "error", ["code"] = "kicked", ["msg"] = "Disconnected on the PC" });
        Shutdown();
    }
}
