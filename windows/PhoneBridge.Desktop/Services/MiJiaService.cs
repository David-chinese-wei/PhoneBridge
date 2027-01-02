using System.IO;
using System.Globalization;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;
using QRCoder;

namespace PhoneBridge.Desktop.Services;

/// <summary>米家登录状态（来自本地凭证文件，不外发 token）。</summary>
public sealed class MiJiaLoginStatus
{
    public bool LoggedIn { get; init; }
    /// <summary>凭证过期时间（Unix 毫秒，0 表示未登录）。</summary>
    public long ExpireMs { get; init; }
    public string? Error { get; init; }
}

/// <summary>开始扫码登录的结果：loginUrl 为二维码内容，QrPng 为已渲染好的 PNG 字节。</summary>
public sealed class MiJiaLoginStart
{
    public bool Ok { get; init; }
    public bool AlreadyLoggedIn { get; init; }
    public string? LoginUrl { get; init; }
    public byte[]? QrPng { get; init; }
    public string? Error { get; init; }
}

/// <summary>扫码轮询结果：pending / ok / expired / error。</summary>
public sealed class MiJiaPollResult
{
    public string Status { get; init; } = "pending";
    public string? Error { get; init; }
}

/// <summary>MIoT 属性读写结果（value 为服务端原样返回的属性值）。</summary>
public sealed class MiJiaPropResult
{
    public bool Ok { get; init; }
    public JsonElement? Value { get; init; }
    public string? Error { get; init; }
}

/// <summary>
/// 米家（小米智能家居）云端接入：二维码登录（serviceToken）、家庭设备列表、MIoT 属性读写。
/// 协议移植自已验证的 Node 实现（sid=xiaomiio）：
///  - 登录链路：serviceLogin → longPolling/loginUrl → 长轮询 lp → GET location 取 Set-Cookie 里的 serviceToken；
///  - 家庭接口：MIHOME-ENCRYPT-ALGORITHM: ENCRYPT-RC4（RC4-drop1024 逐字段加密 + SHA1 签名）；
///  - 控制接口：明文 HMAC-SHA256 签名（form 提交 _nonce/data/signature）。
/// 凭证保存在 AppPaths.DataDirectory/mijia-auth.json，日志不打印 token/ssecurity。
/// </summary>
public sealed class MiJiaService
{
    private const string Sid = "xiaomiio";
    /// <summary>小米登录二维码约 2 分钟有效，提前 20 秒判过期以便自动换新。</summary>
    private const int QrLifetimeSeconds = 100;
    private static readonly string DefaultUa = "Android;6.2.7;Android12;zh_CN;Xiaomi";
    private static readonly string HmacUserAgent = "APP/com.xiaomi.mihome APPV/6.0.103 iosPassportSDK/3.9.0 iOS/14.4 miHSTS";

    private static readonly HttpClient Http = CreateClient();

    private readonly object _lock = new();
    private readonly string _authFile;
    private MiJiaAuth _auth;
    private PendingLogin? _pending;
    private string _lastDeviceId = string.Empty;
    private int _polling;
    private int _pollErrorStreak;

    public MiJiaService()
    {
        _authFile = Path.Combine(AppPaths.DataDirectory, "mijia-auth.json");
        _auth = LoadAuth();
    }

    internal static string UserAgent => Environment.GetEnvironmentVariable("UA") is { Length: > 0 } ua ? ua : DefaultUa;

    private static HttpClient CreateClient()
    {
        var handler = new SocketsHttpHandler
        {
            AllowAutoRedirect = false, // 重定向由本类手动跟随：需要逐步收集 Set-Cookie
            UseCookies = false,
            ConnectTimeout = TimeSpan.FromSeconds(15),
        };
        return new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(30) };
    }

    // ------------------------------------------------------------------
    // 凭证持久化
    // ------------------------------------------------------------------

    /// <summary>本地凭证（字段名与 Node 版一致，便于互通/排查）。</summary>
    private sealed class MiJiaAuth
    {
        public string Ua { get; set; } = DefaultUa;
        public string DeviceId { get; set; } = string.Empty;
        public string PassO { get; set; } = string.Empty;
        public string UserId { get; set; } = string.Empty;
        public string Ssecurity { get; set; } = string.Empty;
        public string ServiceToken { get; set; } = string.Empty;
        public long ExpireTime { get; set; }

        public bool Valid() =>
            !string.IsNullOrEmpty(Ssecurity) && !string.IsNullOrEmpty(ServiceToken)
            && !string.IsNullOrEmpty(UserId) && !string.IsNullOrEmpty(DeviceId);
    }

    private sealed class PendingLogin
    {
        public MiJiaAuth Auth { get; init; } = new();
        public Dictionary<string, string> Jar { get; init; } = new(StringComparer.Ordinal);
        public string Lp { get; init; } = string.Empty;
        public string LoginUrl { get; init; } = string.Empty;
        /// <summary>二维码过期时刻：到点后返回 expired，由客户端自动申请新二维码。</summary>
        public DateTimeOffset ExpiresAt { get; init; }
    }

    private MiJiaAuth LoadAuth()
    {
        try
        {
            if (File.Exists(_authFile))
            {
                MiJiaAuth? loaded = JsonSerializer.Deserialize<MiJiaAuth>(File.ReadAllText(_authFile));
                if (loaded != null)
                {
                    return loaded;
                }
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"读取米家凭证失败: {ex.Message}");
        }

        return new MiJiaAuth();
    }

    private void SaveAuth(MiJiaAuth auth)
    {
        lock (_lock)
        {
            _auth = auth;
        }

        try
        {
            AppPaths.EnsureDataDirectory();
            File.WriteAllText(_authFile, JsonSerializer.Serialize(auth, new JsonSerializerOptions { WriteIndented = true }));
        }
        catch (Exception ex)
        {
            AppLog.Warn($"保存米家凭证失败: {ex.Message}");
        }
    }

    /// <summary>登录状态：凭证齐全且未过期才算已登录。</summary>
    public MiJiaLoginStatus Status()
    {
        MiJiaAuth auth;
        lock (_lock)
        {
            auth = _auth;
        }

        if (!auth.Valid())
        {
            return new MiJiaLoginStatus { LoggedIn = false, ExpireMs = 0 };
        }

        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (auth.ExpireTime <= now)
        {
            return new MiJiaLoginStatus
            {
                LoggedIn = false,
                ExpireMs = auth.ExpireTime,
                Error = "米家登录已过期，请重新扫码登录",
            };
        }

        return new MiJiaLoginStatus { LoggedIn = true, ExpireMs = auth.ExpireTime };
    }

    /// <summary>退出登录：删除本地凭证与进行中的扫码会话。</summary>
    public void Logout()
    {
        lock (_lock)
        {
            _auth = new MiJiaAuth();
            _pending = null;
            _lastDeviceId = string.Empty;
        }

        try
        {
            if (File.Exists(_authFile))
            {
                File.Delete(_authFile);
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"删除米家凭证失败: {ex.Message}");
        }

        AppLog.Info("米家：已退出登录（本地凭证已清除）");
    }

    // ------------------------------------------------------------------
    // 二维码登录
    // ------------------------------------------------------------------

    /// <summary>
    /// 开始扫码登录：返回二维码内容与 PNG 字节。已登录时返回 AlreadyLoggedIn=true。
    /// forceNew=true 时换新 deviceId 并丢弃旧凭证。
    /// </summary>
    public async Task<MiJiaLoginStart> BeginLoginAsync(bool forceNew = false)
    {
        MiJiaAuth auth;
        string lastDeviceId;
        lock (_lock)
        {
            auth = _auth;
            lastDeviceId = _lastDeviceId;
        }

        if (forceNew || string.IsNullOrEmpty(auth.DeviceId))
        {
            if (forceNew)
            {
                Logout();
                lastDeviceId = string.Empty;
            }

            // 自动刷新二维码时复用同一 deviceId，避免频繁换设备标识触发风控
            string deviceId = !forceNew && lastDeviceId.Length > 0 ? lastDeviceId : RandomString(16);
            auth = new MiJiaAuth { DeviceId = deviceId };
            lock (_lock)
            {
                _lastDeviceId = deviceId;
            }
        }

        var jar = new Dictionary<string, string>(StringComparer.Ordinal)
        {
            ["deviceId"] = auth.DeviceId,
            ["sdkVersion"] = "3.4.1",
        };

        // ① serviceLogin
        string body1;
        try
        {
            body1 = await HttpGetAsync($"https://account.xiaomi.com/pass/serviceLogin?sid={Sid}&_json=true", jar, UserAgent)
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            return new MiJiaLoginStart { Ok = false, Error = "无法连接小米账号服务：" + ex.Message };
        }

        if (!TryParseServiceJson(body1, out JsonElement j1))
        {
            return new MiJiaLoginStart { Ok = false, Error = "serviceLogin 返回内容无法解析（可能被网络拦截）" };
        }

        string location = GetString(j1, "location");
        string sign = GetString(j1, "_sign");
        if (string.IsNullOrEmpty(location) || string.IsNullOrEmpty(sign))
        {
            return new MiJiaLoginStart { Ok = false, Error = "serviceLogin 未返回 location/_sign" };
        }

        // ② 已有凭证免扫码：用 serviceToken 访问 location，返回 ok 说明仍有效
        if (!forceNew && auth.Valid())
        {
            try
            {
                var probeJar = new Dictionary<string, string>(StringComparer.Ordinal)
                {
                    ["PassportDeviceId"] = auth.DeviceId,
                    ["userId"] = auth.UserId,
                    ["serviceToken"] = auth.ServiceToken,
                };
                string probe = await HttpGetAsync(location, probeJar, UserAgent).ConfigureAwait(false);
                if (string.Equals(probe.Trim(), "ok", StringComparison.Ordinal))
                {
                    auth.ExpireTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + 30L * 86400000L;
                    SaveAuth(auth);
                    AppLog.Info("米家：本地凭证仍然有效，无需重新扫码");
                    return new MiJiaLoginStart { Ok = true, AlreadyLoggedIn = true, Error = "已登录米家" };
                }
            }
            catch (Exception ex)
            {
                AppLog.Warn($"米家：凭证有效性探测失败（继续走扫码）: {ex.Message}");
            }
        }

        // ③ loginUrl：拿二维码内容与长轮询地址 lp
        var q = new StringBuilder();
        AppendQuery(q, "_qrsize", "240");
        AppendQuery(q, "qs", GetString(j1, "qs"));
        AppendQuery(q, "bizDeviceType", string.Empty);
        AppendQuery(q, "callback", GetString(j1, "callback"));
        AppendQuery(q, "_json", "true");
        AppendQuery(q, "theme", string.Empty);
        AppendQuery(q, "sid", Sid);
        AppendQuery(q, "needTheme", "false");
        AppendQuery(q, "showActiveX", "false");
        AppendQuery(q, "serviceParam", GetString(j1, "serviceParam"));
        AppendQuery(q, "_local", "zh_CN");
        AppendQuery(q, "_sign", sign);
        AppendQuery(q, "_dc", DateTimeOffset.UtcNow.ToUnixTimeMilliseconds().ToString());

        string body2;
        try
        {
            body2 = await HttpGetAsync("https://account.xiaomi.com/longPolling/loginUrl?" + q, jar, UserAgent)
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            return new MiJiaLoginStart { Ok = false, Error = "获取登录二维码失败：" + ex.Message };
        }

        if (!TryParseServiceJson(body2, out JsonElement j2))
        {
            return new MiJiaLoginStart { Ok = false, Error = "loginUrl 返回内容无法解析（可能被网络拦截）" };
        }

        int code = GetInt(j2, "code", -1);
        string loginUrl = GetString(j2, "loginUrl");
        string lp = GetString(j2, "lp");
        if (code != 0 || string.IsNullOrEmpty(lp) || string.IsNullOrEmpty(loginUrl))
        {
            return new MiJiaLoginStart { Ok = false, Error = $"loginUrl 失败：code={code}" };
        }

        lock (_lock)
        {
            _pending = new PendingLogin
            {
                Auth = auth,
                Jar = jar,
                Lp = lp,
                LoginUrl = loginUrl,
                ExpiresAt = DateTimeOffset.UtcNow.AddSeconds(QrLifetimeSeconds),
            };
            Interlocked.Exchange(ref _pollErrorStreak, 0);
        }

        byte[]? png = RenderQrPng(loginUrl);
        AppLog.Info($"米家：已生成登录二维码（loginUrl {loginUrl.Length} 字符，PNG {(png?.Length ?? 0)} 字节，{QrLifetimeSeconds}s 后自动换新），等待米家 App 扫码");
        return new MiJiaLoginStart { Ok = true, LoginUrl = loginUrl, QrPng = png };
    }

    /// <summary>
    /// 轮询一次扫码结果。未扫码时返回 pending（本方法自带短超时，不会长期占用线程）。
    /// </summary>
    public async Task<MiJiaPollResult> PollScanAsync()
    {
        if (Interlocked.Exchange(ref _polling, 1) == 1)
        {
            return new MiJiaPollResult { Status = "pending" };
        }

        PendingLogin? pending = null;
        try
        {
            lock (_lock)
            {
                pending = _pending;
            }

            if (pending == null)
            {
                return new MiJiaPollResult { Status = "expired", Error = "二维码已过期，正在自动更新" };
            }

            if (DateTimeOffset.UtcNow >= pending.ExpiresAt)
            {
                lock (_lock)
                {
                    if (ReferenceEquals(_pending, pending))
                    {
                        _pending = null;
                    }
                }

                AppLog.Info("米家：二维码已超时，通知客户端自动换新");
                return new MiJiaPollResult { Status = "expired", Error = "二维码已过期，正在自动更新" };
            }

            string body;
            try
            {
                using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(8));
                body = await HttpGetAsync(pending.Lp, pending.Jar, UserAgent, cts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                Interlocked.Exchange(ref _pollErrorStreak, 0);
                return new MiJiaPollResult { Status = "pending" }; // 未扫码：长轮询等待中
            }
            catch (Exception ex)
            {
                // 长轮询偶发 SSL/网络异常时先如实上报并重试；连续失败则丢弃旧会话，
                // 让客户端按 expired 自动申请新二维码，避免二维码卡死。
                if (Interlocked.Increment(ref _pollErrorStreak) >= 3)
                {
                    lock (_lock)
                    {
                        if (ReferenceEquals(_pending, pending))
                        {
                            _pending = null;
                        }
                    }

                    Interlocked.Exchange(ref _pollErrorStreak, 0);
                    AppLog.Warn($"米家：连续轮询失败，自动刷新二维码 — {ex.Message}");
                    return new MiJiaPollResult { Status = "expired", Error = "轮询连接异常，正在自动更新二维码" };
                }

                return new MiJiaPollResult { Status = "error", Error = "轮询失败：" + ex.Message };
            }

            Interlocked.Exchange(ref _pollErrorStreak, 0);

            if (!TryParseServiceJson(body, out JsonElement j3))
            {
                return new MiJiaPollResult { Status = "pending" };
            }

            string loc = GetString(j3, "location");
            if (GetInt(j3, "code", -1) != 0 || string.IsNullOrEmpty(loc))
            {
                return new MiJiaPollResult { Status = "pending" };
            }

            // 回调 location（手动跟随重定向），从 Set-Cookie 里取 serviceToken
            string callbackBody = await HttpGetAsync(loc, pending.Jar, UserAgent).ConfigureAwait(false);
            _ = callbackBody;
            if (!pending.Jar.TryGetValue("serviceToken", out string? serviceToken) || string.IsNullOrEmpty(serviceToken))
            {
                return new MiJiaPollResult { Status = "pending", Error = "未拿到 serviceToken，请用米家 App 扫码后重试" };
            }

            var auth = new MiJiaAuth
            {
                Ua = UserAgent,
                DeviceId = pending.Auth.DeviceId,
                PassO = pending.Auth.PassO,
                UserId = GetString(j3, "userId"),
                Ssecurity = GetString(j3, "ssecurity"),
                ServiceToken = serviceToken,
                ExpireTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + 30L * 86400000L,
            };

            if (!auth.Valid())
            {
                return new MiJiaPollResult { Status = "pending", Error = "凭证不完整（userId/ssecurity 缺失），请重试" };
            }

            SaveAuth(auth);
            lock (_lock)
            {
                _pending = null;
            }

            AppLog.Info("米家：扫码登录成功，serviceToken 已保存到本地凭证文件");
            return new MiJiaPollResult { Status = "ok" };
        }
        finally
        {
            Interlocked.Exchange(ref _polling, 0);
        }
    }

    // ------------------------------------------------------------------
    // 设备列表
    // ------------------------------------------------------------------

    private List<MiJiaDeviceEntry>? _devicesCache;
    private long _devicesCacheAtMs;
    private readonly object _devicesCacheLock = new();

    /// <summary>最近一次成功拉取并回读过开关状态的设备列表（页面秒开用，网络抖动不再白屏 0 台）。</summary>
    public IReadOnlyList<MiJiaDeviceEntry>? CachedDevices
    {
        get
        {
            lock (_devicesCacheLock)
            {
                return _devicesCache == null ? null : new List<MiJiaDeviceEntry>(_devicesCache);
            }
        }
    }

    /// <summary>缓存写入时间（Unix 毫秒，无缓存为 0）。</summary>
    public long CachedDevicesAtMs
    {
        get { lock (_devicesCacheLock) { return _devicesCacheAtMs; } }
    }

    /// <summary>获取全部设备：主路径 /home/device_list（新版 HMAC 协议一次拉全），为空时回退家庭接口逐个拉取。</summary>
    public async Task<(List<MiJiaDeviceEntry> Devices, string? Error)> ListDevicesAsync()
    {
        MiJiaAuth auth = RequireAuth(out string? authError);
        if (authError != null)
        {
            return (new List<MiJiaDeviceEntry>(), authError);
        }

        var devices = new List<MiJiaDeviceEntry>();
        try
        {
            // 主路径：/home/device_list 返回账号下全部可见设备
            JsonElement fb = await MiHomeRequestAsync(auth, "/home/device_list", new JsonObject
            {
                ["getVirtualModel"] = true,
                ["getHuamiDevices"] = 1,
                ["get_split_device"] = false,
                ["support_smart_home"] = true,
            }).ConfigureAwait(false);

            if (TryGetResult(fb, out JsonElement fbResult) && fbResult.ValueKind == JsonValueKind.Object
                && fbResult.TryGetProperty("list", out JsonElement list) && list.ValueKind == JsonValueKind.Array)
            {
                foreach (JsonElement d in list.EnumerateArray())
                {
                    devices.Add(ToDevice(d, false));
                }
            }

            if (devices.Count == 0)
            {
                // 回退：家庭接口逐个拉取（部分共享设备只出现在家庭结构里）
                JsonElement home = await MiHomeRequestAsync(auth, "/v2/homeroom/gethome", new JsonObject
                {
                    ["fg"] = true,
                    ["fetch_share"] = true,
                    ["fetch_share_dev"] = true,
                    ["limit"] = 300,
                    ["app_ver"] = 7,
                }).ConfigureAwait(false);

                if (TryGetResult(home, out JsonElement homeResult) && homeResult.ValueKind == JsonValueKind.Object
                    && homeResult.TryGetProperty("homelist", out JsonElement homelist) && homelist.ValueKind == JsonValueKind.Array)
                {
                    foreach (JsonElement h in homelist.EnumerateArray())
                    {
                        string hid = GetStringOrNumber(h, "id");
                        string owner = GetStringOrNumber(h, "owner");
                        if (string.IsNullOrEmpty(owner))
                        {
                            owner = auth.UserId;
                        }

                        JsonElement listR = await MiHomeRequestAsync(auth, "/v2/home/home_device_list", new JsonObject
                        {
                            ["home_owner"] = owner,
                            ["home_id"] = hid,
                            ["limit"] = 200,
                            ["get_split_device"] = true,
                            ["support_smart_home"] = true,
                        }).ConfigureAwait(false);

                        if (!TryGetResult(listR, out JsonElement listResult) || listResult.ValueKind != JsonValueKind.Object)
                        {
                            continue;
                        }

                        if (!listResult.TryGetProperty("device_info", out JsonElement infos) || infos.ValueKind != JsonValueKind.Array)
                        {
                            continue;
                        }

                        foreach (JsonElement d in infos.EnumerateArray())
                        {
                            devices.Add(ToDevice(d, true));
                        }
                    }
                }
            }

            AppLog.Info($"米家：设备列表已获取，共 {devices.Count} 台");
            return (devices, null);
        }
        catch (MiJiaApiException ex)
        {
            return (devices, ex.Message);
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：获取设备列表异常: {ex.Message}");
            return (devices, "获取设备列表失败：" + ex.Message);
        }
    }

    /// <summary>
    /// 批量回读设备默认开关属性：单次 /miotspec/prop/get 携带全部 params（云端一次往返，
    /// 取代旧版逐台串行请求）。结果写入 entry.HasPower / entry.Power，返回成功读取台数；
    /// 成功后同步更新设备列表缓存（页面与手机端下次秒开）。
    /// </summary>
    public async Task<int> FillSwitchStatesAsync(IReadOnlyList<MiJiaDeviceEntry> devices)
    {
        if (devices == null || devices.Count == 0)
        {
            return 0;
        }

        var targets = new List<MiJiaDeviceEntry>();
        foreach (MiJiaDeviceEntry d in devices)
        {
            // 离线设备读属性必然失败，直接跳过；上限 40 台与界面一致
            if (d.Online && !string.IsNullOrEmpty(d.Did) && targets.Count < 40)
            {
                targets.Add(d);
            }
        }

        if (targets.Count == 0)
        {
            return 0;
        }

        MiJiaAuth auth = RequireAuth(out string? authError);
        if (authError != null)
        {
            return 0;
        }

        var paramsArray = new JsonArray();
        foreach (MiJiaDeviceEntry d in targets)
        {
            paramsArray.Add(new JsonObject { ["did"] = d.Did, ["siid"] = d.Siid, ["piid"] = d.Piid });
        }

        try
        {
            JsonElement resp = await MiHomeRequestAsync(auth, "/miotspec/prop/get", new JsonObject
            {
                ["params"] = paramsArray,
            }).ConfigureAwait(false);

            if (!TryGetResult(resp, out JsonElement result) || result.ValueKind != JsonValueKind.Array)
            {
                return 0;
            }

            int filled = 0;
            int index = 0;
            foreach (JsonElement item in result.EnumerateArray())
            {
                // 回包按 params 顺序返回；个别设备回包缺 did 时按下标对齐
                string did = GetString(item, "did");
                MiJiaDeviceEntry? entry = null;
                if (did.Length > 0)
                {
                    foreach (MiJiaDeviceEntry t in targets)
                    {
                        if (t.Did == did)
                        {
                            entry = t;
                            break;
                        }
                    }
                }

                if (entry == null && index < targets.Count)
                {
                    entry = targets[index];
                }

                index++;
                if (entry == null)
                {
                    continue;
                }

                int code = GetInt(item, "code", 0);
                if (code != 0)
                {
                    continue; // 设备不支持 siid=2/piid=1，保持 HasPower=false（界面显示「状态未知」）
                }

                if (item.TryGetProperty("value", out JsonElement v))
                {
                    entry.HasPower = true;
                    entry.Power = ToBool(v);
                    filled++;
                }
            }

            if (filled > 0)
            {
                lock (_devicesCacheLock)
                {
                    _devicesCache = devices.ToList();
                    _devicesCacheAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                }
            }

            return filled;
        }
        catch (MiJiaApiException ex)
        {
            AppLog.Warn($"米家：批量读取开关属性失败: {ex.Message}");
            return 0;
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：批量读取开关属性异常: {ex.Message}");
            return 0;
        }
    }

    /// <summary>属性值转布尔（布尔/数值/字符串统一处理，与界面 ToBool 口径一致）。</summary>
    private static bool ToBool(JsonElement value) => value.ValueKind switch
    {
        JsonValueKind.True => true,
        JsonValueKind.False => false,
        JsonValueKind.Number => value.TryGetDouble(out double n) && n != 0,
        JsonValueKind.String => bool.TryParse(value.GetString(), out bool b)
            ? b
            : string.Equals(value.GetString(), "on", StringComparison.OrdinalIgnoreCase),
        _ => false,
    };

    private static MiJiaDeviceEntry ToDevice(JsonElement d, bool withOnline)
    {
        bool online = true;
        if (withOnline)
        {
            // home_device_list 用 online；/home/device_list 用 isOnline
            bool found = d.TryGetProperty("isOnline", out JsonElement on1);
            JsonElement on = on1;
            if (!found)
            {
                found = d.TryGetProperty("online", out JsonElement on2);
                on = on2;
            }

            if (found)
            {
                online = on.ValueKind switch
                {
                    JsonValueKind.False => false,
                    JsonValueKind.True => true,
                    _ => true,
                };
            }
        }

        return new MiJiaDeviceEntry
        {
            Did = GetStringOrNumber(d, "did"),
            Name = GetString(d, "name"),
            Model = GetString(d, "model"),
            Online = online,
            LocalIp = GetString(d, "localip"),
            Siid = 2,
            Piid = 1,
        };
    }

    // ------------------------------------------------------------------
    // MIoT 属性读写（明文 HMAC-SHA256 签名）
    // ------------------------------------------------------------------

    public async Task<MiJiaPropResult> GetPropAsync(string did, int siid, int piid)
    {
        MiJiaAuth auth = RequireAuth(out string? authError);
        if (authError != null)
        {
            return new MiJiaPropResult { Ok = false, Error = authError };
        }

        if (string.IsNullOrEmpty(did))
        {
            return new MiJiaPropResult { Ok = false, Error = "缺少设备 did" };
        }

        try
        {
            var paramsArray = new JsonArray
            {
                new JsonObject { ["did"] = did, ["siid"] = siid, ["piid"] = piid },
            };
            JsonElement resp = await MiHomeRequestAsync(auth, "/miotspec/prop/get", new JsonObject
            {
                ["params"] = paramsArray,
            }).ConfigureAwait(false);

            if (!TryGetResult(resp, out JsonElement result))
            {
                return new MiJiaPropResult { Ok = false, Error = "设备未返回属性结果" };
            }

            if (result.ValueKind == JsonValueKind.Array
                && result.GetArrayLength() > 0)
            {
                JsonElement first = result[0];
                int itemCode = GetInt(first, "code", 0);
                if (itemCode != 0)
                {
                    return new MiJiaPropResult { Ok = false, Error = $"设备返回 code={itemCode}（可能不支持该属性）" };
                }

                if (first.TryGetProperty("value", out JsonElement value))
                {
                    return new MiJiaPropResult { Ok = true, Value = value.Clone() };
                }

                return new MiJiaPropResult { Ok = false, Error = "设备未返回 value" };
            }

            return new MiJiaPropResult { Ok = false, Error = "设备未返回属性结果" };
        }
        catch (MiJiaApiException ex)
        {
            return new MiJiaPropResult { Ok = false, Error = ex.Message };
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：读取属性异常: {ex.Message}");
            return new MiJiaPropResult { Ok = false, Error = "读取属性失败：" + ex.Message };
        }
    }

    public async Task<MiJiaPropResult> SetPropAsync(string did, int siid, int piid, JsonElement value)
    {
        MiJiaAuth auth = RequireAuth(out string? authError);
        if (authError != null)
        {
            return new MiJiaPropResult { Ok = false, Error = authError };
        }

        if (string.IsNullOrEmpty(did))
        {
            return new MiJiaPropResult { Ok = false, Error = "缺少设备 did" };
        }

        JsonNode? node;
        try
        {
            node = JsonNode.Parse(value.GetRawText());
        }
        catch (JsonException)
        {
            node = null;
        }

        if (node == null)
        {
            return new MiJiaPropResult { Ok = false, Error = "属性值不是合法 JSON" };
        }

        try
        {
            var paramsArray = new JsonArray
            {
                new JsonObject { ["did"] = did, ["siid"] = siid, ["piid"] = piid, ["value"] = node },
            };
            JsonElement resp = await MiHomeRequestAsync(auth, "/miotspec/prop/set", new JsonObject
            {
                ["params"] = paramsArray,
            }).ConfigureAwait(false);

            if (!TryGetResult(resp, out JsonElement result))
            {
                return new MiJiaPropResult { Ok = false, Error = "设备未返回设置结果" };
            }

            if (result.ValueKind == JsonValueKind.Array
                && result.GetArrayLength() > 0)
            {
                int itemCode = GetInt(result[0], "code", 0);
                if (itemCode != 0)
                {
                    return new MiJiaPropResult { Ok = false, Error = $"设备返回 code={itemCode}（可能不支持该属性）" };
                }
            }

            return new MiJiaPropResult { Ok = true };
        }
        catch (MiJiaApiException ex)
        {
            return new MiJiaPropResult { Ok = false, Error = ex.Message };
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：设置属性异常: {ex.Message}");
            return new MiJiaPropResult { Ok = false, Error = "设置属性失败：" + ex.Message };
        }
    }

    private MiJiaAuth RequireAuth(out string? error)
    {
        MiJiaAuth auth;
        lock (_lock)
        {
            auth = _auth;
        }

        if (!auth.Valid())
        {
            error = "未登录米家，请点「登录」扫码，或在电脑端「米家」页登录";
            return auth;
        }

        if (auth.ExpireTime <= DateTimeOffset.UtcNow.ToUnixTimeMilliseconds())
        {
            error = "米家登录已过期，请重新扫码登录";
            return auth;
        }

        error = null;
        return auth;
    }

    private sealed class MiJiaApiException : Exception
    {
        public MiJiaApiException(string message) : base(message)
        {
        }
    }

    // ------------------------------------------------------------------
    // 签名 / 加密
    // ------------------------------------------------------------------

    private static string BuildNonce()
    {
        // 与已验证实现（micloud gen_nonce）一致：8 字节随机 + 分钟级时间戳（大端可变长）
        var b = new byte[8];
        RandomNumberGenerator.Fill(b);
        b[0] &= 0x7f; // 保持非负语义
        long minutes = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() / 60000;
        int len = 1;
        for (long m = minutes; (m >>= 8) > 0; len++)
        {
        }

        var buf = new byte[8 + len];
        Buffer.BlockCopy(b, 0, buf, 0, 8);
        for (int i = 0; i < len; i++)
        {
            buf[8 + i] = (byte)(minutes >> (8 * (len - 1 - i)));
        }

        return Convert.ToBase64String(buf);
    }

    private static byte[] ConcatB64(string ssecurity, string nonce) =>
        ConcatBytes(Convert.FromBase64String(ssecurity), Convert.FromBase64String(nonce));

    private static byte[] ConcatBytes(byte[] a, byte[] b)
    {
        var r = new byte[a.Length + b.Length];
        Buffer.BlockCopy(a, 0, r, 0, a.Length);
        Buffer.BlockCopy(b, 0, r, a.Length, b.Length);
        return r;
    }

    private static string SignedNonce(string ssecurity, string nonce) =>
        Convert.ToBase64String(SHA256.HashData(ConcatB64(ssecurity, nonce)));

    /// <summary>RC4-drop1024（先空转 1024 字节再输出），与米家云端一致。</summary>
    internal static byte[] Rc4Drop1024(byte[] key, byte[] data)
    {
        var s = new byte[256];
        for (int i = 0; i < 256; i++)
        {
            s[i] = (byte)i;
        }

        int j = 0;
        for (int i = 0; i < 256; i++)
        {
            j = (j + s[i] + key[i % key.Length]) & 0xFF;
            (s[i], s[j]) = (s[j], s[i]);
        }

        int x = 0;
        int y = 0;
        for (int n = 0; n < 1024; n++)
        {
            x = (x + 1) & 0xFF;
            y = (y + s[x]) & 0xFF;
            (s[x], s[y]) = (s[y], s[x]);
        }

        var output = new byte[data.Length];
        for (int n = 0; n < data.Length; n++)
        {
            x = (x + 1) & 0xFF;
            y = (y + s[x]) & 0xFF;
            (s[x], s[y]) = (s[y], s[x]);
            output[n] = (byte)(data[n] ^ s[(s[x] + s[y]) & 0xFF]);
        }

        return output;
    }

    /// <summary>
    /// 家庭接口请求：新版 HMAC-SHA256 协议（明文 data + signature）。
    /// 经实测，api.io.mi.com 对扫码登录会话只接受该协议；旧版 RC4 协议（rc4_hash__ + 密文 data）一律返回 invalid signature。
    /// signString = "{uri}&{signed_nonce}&{nonce}&data={明文}"，signature = HMAC-SHA256(key=b64decode(signed_nonce))。
    /// </summary>
    private async Task<JsonElement> MiHomeRequestAsync(MiJiaAuth auth, string uri, JsonObject payload)
    {
        string data = payload.ToJsonString();
        string pathOnly = uri.StartsWith('/') ? uri : "/" + uri; // 签名路径必须带前导斜杠
        string nonce = BuildNonce();
        string signed = Convert.ToBase64String(SHA256.HashData(ConcatB64(auth.Ssecurity, nonce)));
        byte[] key = Convert.FromBase64String(signed);

        string msg = $"{pathOnly}&{signed}&{nonce}&data={data}";
        using var hmac = new HMACSHA256(key);
        string signature = Convert.ToBase64String(hmac.ComputeHash(Encoding.UTF8.GetBytes(msg)));

        var form = new List<KeyValuePair<string, string>>
        {
            new("_nonce", nonce),
            new("data", data),
            new("signature", signature),
        };

        using var req = new HttpRequestMessage(HttpMethod.Post, "https://api.io.mi.com/app" + uri);
        req.Headers.TryAddWithoutValidation("User-Agent", HmacUserAgent);
        req.Headers.TryAddWithoutValidation("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2");
        req.Headers.TryAddWithoutValidation("Accept-Encoding", "identity");
        req.Headers.TryAddWithoutValidation("Cookie", BuildHmacCookie(auth));
        req.Content = new StringContent(BuildForm(form), Encoding.UTF8, "application/x-www-form-urlencoded");

        string raw;
        try
        {
            using HttpResponseMessage resp = await Http.SendAsync(req).ConfigureAwait(false);
            raw = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            throw new MiJiaApiException("无法连接米家云端：" + ex.Message);
        }

        // 新协议回明文 JSON；旧协议回包用同一 key RC4 解密，解密失败时回退明文
        try
        {
            using var doc = JsonDocument.Parse(raw);
            return doc.RootElement.Clone();
        }
        catch (Exception)
        {
            try
            {
                byte[] decrypted = Rc4Drop1024(key, Convert.FromBase64String(raw.Trim()));
                using var doc = JsonDocument.Parse(Encoding.UTF8.GetString(decrypted));
                return doc.RootElement.Clone();
            }
            catch (Exception)
            {
                throw new MiJiaApiException("米家云端回包无法解析（网络被拦截或需要重新登录）");
            }
        }
    }

    /// <summary>新版 HMAC 协议的 cookie（与扫码登录反代实现一致）。</summary>
    private static string BuildHmacCookie(MiJiaAuth auth) =>
        $"serviceToken={auth.ServiceToken}; userId={auth.UserId}; PassportDeviceId={auth.DeviceId}";

    private static string BuildForm(List<KeyValuePair<string, string>> fields)
    {
        var sb = new StringBuilder();
        foreach (KeyValuePair<string, string> f in fields)
        {
            if (sb.Length > 0)
            {
                sb.Append('&');
            }

            sb.Append(Uri.EscapeDataString(f.Key)).Append('=').Append(Uri.EscapeDataString(f.Value));
        }

        return sb.ToString();
    }

    // ------------------------------------------------------------------
    // HTTP（手动跟随重定向 + 收集 Set-Cookie）
    // ------------------------------------------------------------------

    private static async Task<string> HttpGetAsync(
        string url,
        Dictionary<string, string> jar,
        string userAgent,
        CancellationToken token = default)
    {
        string current = url;
        string body = string.Empty;
        for (int hop = 0; hop < 6; hop++)
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, current);
            req.Headers.TryAddWithoutValidation("User-Agent", userAgent);
            req.Headers.TryAddWithoutValidation("Accept", "*/*");
            req.Headers.TryAddWithoutValidation("Accept-Language", "zh-CN,zh;q=0.9");
            string cookie = BuildCookieHeader(jar);
            if (cookie.Length > 0)
            {
                req.Headers.TryAddWithoutValidation("Cookie", cookie);
            }

            using HttpResponseMessage resp = await Http.SendAsync(req, HttpCompletionOption.ResponseContentRead, token)
                .ConfigureAwait(false);
            body = await resp.Content.ReadAsStringAsync(token).ConfigureAwait(false);
            CollectCookies(resp, jar);

            if ((int)resp.StatusCode is >= 300 and < 400 && resp.Headers.Location != null)
            {
                current = resp.Headers.Location.IsAbsoluteUri
                    ? resp.Headers.Location.ToString()
                    : new Uri(new Uri(current), resp.Headers.Location).ToString();
                continue;
            }

            return body;
        }

        return body;
    }

    private static void CollectCookies(HttpResponseMessage resp, Dictionary<string, string> jar)
    {
        if (!resp.Headers.TryGetValues("Set-Cookie", out IEnumerable<string>? values))
        {
            return;
        }

        foreach (string line in values)
        {
            int eq = line.IndexOf('=');
            if (eq <= 0)
            {
                continue;
            }

            string name = line[..eq].Trim();
            int semi = line.IndexOf(';', eq);
            string value = (semi > eq ? line[(eq + 1)..semi] : line[(eq + 1)..]).Trim();
            if (name.Length == 0)
            {
                continue;
            }

            if (value.Length == 0 || line.Contains("expires=Thu, 01 Jan 1970", StringComparison.OrdinalIgnoreCase))
            {
                jar.Remove(name);
            }
            else
            {
                jar[name] = value;
            }
        }
    }

    private static string BuildCookieHeader(Dictionary<string, string> jar)
    {
        var sb = new StringBuilder();
        foreach (KeyValuePair<string, string> kv in jar)
        {
            if (sb.Length > 0)
            {
                sb.Append("; ");
            }

            sb.Append(kv.Key).Append('=').Append(kv.Value);
        }

        return sb.ToString();
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static string RandomString(int length)
    {
        const string chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
        var sb = new StringBuilder(length);
        var buf = new byte[length];
        RandomNumberGenerator.Fill(buf);
        foreach (byte b in buf)
        {
            sb.Append(chars[b % chars.Length]);
        }

        return sb.ToString();
    }

    private static void AppendQuery(StringBuilder sb, string key, string value)
    {
        if (sb.Length > 0)
        {
            sb.Append('&');
        }

        sb.Append(key).Append('=').Append(Uri.EscapeDataString(value ?? string.Empty));
    }

    private static bool TryParseServiceJson(string text, out JsonElement root)
    {
        root = default;
        string body = (text ?? string.Empty).Trim();
        const string prefix = "&&&START&&&";
        if (body.StartsWith(prefix, StringComparison.Ordinal))
        {
            body = body[prefix.Length..];
        }

        try
        {
            using var doc = JsonDocument.Parse(body);
            root = doc.RootElement.Clone();
            return true;
        }
        catch (JsonException)
        {
            return false;
        }
    }

    private static string GetString(JsonElement obj, string name)
    {
        if (obj.ValueKind != JsonValueKind.Object || !obj.TryGetProperty(name, out JsonElement el))
        {
            return string.Empty;
        }

        return el.ValueKind switch
        {
            JsonValueKind.String => el.GetString() ?? string.Empty,
            JsonValueKind.Number => el.GetRawText(),
            _ => string.Empty,
        };
    }

    private static string GetStringOrNumber(JsonElement obj, string name) => GetString(obj, name);

    private static int GetInt(JsonElement obj, string name, int fallback)
    {
        if (obj.ValueKind != JsonValueKind.Object || !obj.TryGetProperty(name, out JsonElement el))
        {
            return fallback;
        }

        if (el.ValueKind == JsonValueKind.Number && el.TryGetInt32(out int v))
        {
            return v;
        }

        if (el.ValueKind == JsonValueKind.String && int.TryParse(el.GetString(), out int sv))
        {
            return sv;
        }

        return fallback;
    }

    private static bool TryGetResult(JsonElement reply, out JsonElement result)
    {
        result = default;
        if (reply.ValueKind != JsonValueKind.Object)
        {
            return false;
        }

        int code = GetInt(reply, "code", -1);
        if (code != 0)
        {
            throw new MiJiaApiException(ApiErrorText(reply));
        }

        if (!reply.TryGetProperty("result", out JsonElement r))
        {
            return false;
        }

        // 部分接口（尤其 RC4 加密链路）的 result 是二次 JSON 编码的字符串，需要再解一层
        if (r.ValueKind == JsonValueKind.String)
        {
            string s = r.GetString() ?? string.Empty;
            if (string.IsNullOrWhiteSpace(s) || (s[0] != '{' && s[0] != '['))
            {
                return false;
            }

            try
            {
                using var doc = JsonDocument.Parse(s);
                result = doc.RootElement.Clone();
                return true;
            }
            catch
            {
                return false;
            }
        }

        result = r;
        return true;
    }

    /// <summary>截取 JSON 原文前 400 字符，用于诊断日志。</summary>
    private static string ClipJson(JsonElement el)
    {
        try
        {
            string s = el.GetRawText();
            return s.Length <= 400 ? s : s[..400] + "…";
        }
        catch
        {
            return "<无法序列化>";
        }
    }

    private static string ApiErrorText(JsonElement reply)
    {
        int code = GetInt(reply, "code", -1);
        string message = GetString(reply, "message");
        if (code == 401)
        {
            return "米家登录态已失效（401），请重新扫码登录";
        }

        if (code == -1)
        {
            return "米家云端未返回 code，请重试";
        }

        return string.IsNullOrEmpty(message)
            ? $"米家云端返回错误 code={code}"
            : $"米家云端返回错误 code={code}：{message}";
    }

    /// <summary>把 loginUrl 渲染为 PNG（按 URL 长度自动选版本，保证边长 ≥ 260px）。</summary>
    private static byte[]? RenderQrPng(string url)
    {
        try
        {
            using var generator = new QRCodeGenerator();
            using QRCodeData data = generator.CreateQrCode(url, QRCodeGenerator.ECCLevel.M, forceUtf8: true);
            int modules = data.ModuleMatrix.Count;
            int pixelsPerModule = Math.Max(4, (int)Math.Ceiling(260.0 / Math.Max(1, modules)));
            var png = new PngByteQRCode(data);
            return png.GetGraphic(pixelsPerModule);
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：生成登录二维码失败: {ex.Message}");
            return null;
        }
    }
}
