using System.Security.Cryptography;
using System.Text.Json;

namespace MouseTether.Server;

/// <summary>Доверенный телефон: ему не нужно подтверждение при подключении.</summary>
public sealed class TrustedDevice
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string Token { get; set; } = "";
    public DateTime LastSeen { get; set; }
}

/// <summary>Настройки. Хранятся в %APPDATA%\MouseTether\settings.json.</summary>
public sealed class AppSettings
{
    public int Port { get; set; } = 59120;
    public int DiscoveryPort { get; set; } = 59121;
    public string? ServerName { get; set; }
    public string ServerId { get; set; } = Guid.NewGuid().ToString("N");

    /// <summary>Новое устройство подключается только после подтверждения на ПК (или по QR-коду).</summary>
    public bool RequireApproval { get; set; } = true;
    /// <summary>Секрет в QR-коде: телефон, отсканировавший его, сразу становится доверенным.</summary>
    public string PairKey { get; set; } = NewSecret(12);
    public List<TrustedDevice> Trusted { get; set; } = new();

    public bool StartWithWindows { get; set; }
    public bool MinimizeToTray { get; set; } = true;
    public bool AutoStartServer { get; set; } = true;
    public bool FirewallPrompted { get; set; }

    [System.Text.Json.Serialization.JsonIgnore] public bool NoSave { get; set; }

    public string EffectiveName => string.IsNullOrWhiteSpace(ServerName) ? Environment.MachineName : ServerName!;

    static readonly JsonSerializerOptions JsonOpts = new() { WriteIndented = true };
    readonly object _lock = new();

    public static string Dir => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "MouseTether");
    public static string FilePath => Path.Combine(Dir, "settings.json");

    public static string NewSecret(int bytes) => Convert.ToHexString(RandomNumberGenerator.GetBytes(bytes)).ToLowerInvariant();

    public static AppSettings Load()
    {
        try
        {
            if (File.Exists(FilePath))
            {
                var s = JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(FilePath), JsonOpts);
                if (s != null) { s.Sanitize(); return s; }
            }
        }
        catch { }
        var d = new AppSettings();
        d.Save();
        return d;
    }

    public void Save()
    {
        if (NoSave) return;
        lock (_lock)
        {
            try
            {
                Directory.CreateDirectory(Dir);
                var tmp = FilePath + ".tmp";
                File.WriteAllText(tmp, JsonSerializer.Serialize(this, JsonOpts));
                File.Move(tmp, FilePath, true);
            }
            catch { }
        }
    }

    void Sanitize()
    {
        if (Port is < 1024 or > 65534) Port = 59120;
        if (DiscoveryPort is < 1024 or > 65535 || DiscoveryPort == Port) DiscoveryPort = Port + 1;
        if (string.IsNullOrEmpty(ServerId)) ServerId = Guid.NewGuid().ToString("N");
        if (string.IsNullOrEmpty(PairKey) || PairKey.Length < 16) PairKey = NewSecret(12);
        Trusted ??= new();
        Trusted.RemoveAll(t => string.IsNullOrEmpty(t.Id) || string.IsNullOrEmpty(t.Token));
    }

    // ── доверенные устройства (вызываются из сетевых потоков) ──

    public bool IsTrusted(string id, string? token)
    {
        if (string.IsNullOrEmpty(token)) return false;
        lock (_lock)
        {
            var t = Trusted.Find(x => x.Id == id);
            return t != null && CryptographicOperations.FixedTimeEquals(
                System.Text.Encoding.UTF8.GetBytes(t.Token), System.Text.Encoding.UTF8.GetBytes(token));
        }
    }

    /// <summary>Добавляет устройство (или обновляет имя) и возвращает его токен.</summary>
    public string Trust(string id, string name)
    {
        string token;
        lock (_lock)
        {
            var t = Trusted.Find(x => x.Id == id);
            if (t == null) { t = new TrustedDevice { Id = id, Token = NewSecret(16) }; Trusted.Add(t); }
            t.Name = name;
            t.LastSeen = DateTime.Now;
            token = t.Token;
        }
        Save();
        return token;
    }

    public void Touch(string id, string name)
    {
        lock (_lock)
        {
            var t = Trusted.Find(x => x.Id == id);
            if (t == null) return;
            t.Name = name;
            t.LastSeen = DateTime.Now;
        }
        Save();
    }

    public void Forget(string id)
    {
        lock (_lock) Trusted.RemoveAll(x => x.Id == id);
        Save();
    }

    public TrustedDevice[] TrustedSnapshot() { lock (_lock) return Trusted.ToArray(); }
}
