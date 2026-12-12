using System.Buffers.Binary;
using System.Text;
using System.Text.Json.Nodes;

namespace MouseTether.Server.Net;

/// <summary>Протокол MouseTether v1 (см. protocol/PROTOCOL.md).</summary>
public static class Proto
{
    public const int Version = 1;
    public const byte Magic = 0xB7;
    public const int HeaderSize = 10;
    public const int PacketSize = 18;

    public const byte TypeMove = 1;
    public const byte TypeScroll = 2;

    public const byte FrameJson = 1;
    public const byte FramePacket = 2;

    public const string DiscoverRequest = "MOUSETETHER_DISCOVER 1";

    public static bool TryParse(ReadOnlySpan<byte> b, out InputPacket p)
    {
        p = default;
        if (b.Length < PacketSize || b[0] != Magic) return false;
        p = new InputPacket(b[1],
            BinaryPrimitives.ReadUInt32BigEndian(b[2..]),
            BinaryPrimitives.ReadUInt32BigEndian(b[6..]),
            BinaryPrimitives.ReadSingleBigEndian(b[10..]),
            BinaryPrimitives.ReadSingleBigEndian(b[14..]));
        return true;
    }

    public static byte[] MakePacket(byte type, uint session, uint seq, float a, float b)
    {
        var p = new byte[PacketSize];
        p[0] = Magic; p[1] = type;
        BinaryPrimitives.WriteUInt32BigEndian(p.AsSpan(2), session);
        BinaryPrimitives.WriteUInt32BigEndian(p.AsSpan(6), seq);
        BinaryPrimitives.WriteSingleBigEndian(p.AsSpan(10), a);
        BinaryPrimitives.WriteSingleBigEndian(p.AsSpan(14), b);
        return p;
    }

    public static byte[] MakeFrame(byte kind, ReadOnlySpan<byte> payload)
    {
        if (payload.Length > ushort.MaxValue) throw new ArgumentException("frame too large");
        var f = new byte[3 + payload.Length];
        f[0] = kind;
        BinaryPrimitives.WriteUInt16BigEndian(f.AsSpan(1), (ushort)payload.Length);
        payload.CopyTo(f.AsSpan(3));
        return f;
    }

    public static byte[] MakeJsonFrame(JsonObject o) => MakeFrame(FrameJson, Encoding.UTF8.GetBytes(o.ToJsonString()));
}

/// <summary>Пакет MOVE (A=dx, B=dy) или SCROLL (A=вертикаль, B=горизонталь).</summary>
public readonly record struct InputPacket(byte Type, uint Session, uint Seq, float A, float B);
