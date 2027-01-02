using System.IO;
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
    private static readonly string DefaultMiHomeUa = "MIHOME/6.2.7 (com.xiaomi.mihome;build:6.2.7;Android:12;)";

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

    internal static string MiHomeUserAgent =>
        Environment.GetEnvironmentVariable("MIHOME_UA") is { Length: > 0 } ua ? ua : DefaultMiHomeUa;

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

    /// <summary>获取全部家庭的设备（家庭接口为空时回退明文 /home/device_list）。</summary>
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

                    JsonElement list = await MiHomeRequestAsync(auth, "/v2/home/home_device_list", new JsonObject
                    {
                        ["home_owner"] = owner,
                        ["home_id"] = hid,
                        ["limit"] = 200,
                        ["get_split_device"] = true,
                        ["support_smart_home"] = true,
                    }).ConfigureAwait(false);

                    if (!TryGetResult(list, out JsonElement listResult) || listResult.ValueKind != JsonValueKind.Object)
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

            if (devices.Count == 0)
            {
                JsonElement fb = await MiHomeRequestAsync(auth, "/home/device_list", new JsonObject
                {
                    ["getVirtualModel"] = false,
                    ["getHuamiDevices"] = 0,
                }).ConfigureAwait(false);

                if (TryGetResult(fb, out JsonElement fbResult) && fbResult.ValueKind == JsonValueKind.Object
                    && fbResult.TryGetProperty("list", out JsonElement list) && list.ValueKind == JsonValueKind.Array)
                {
                    foreach (JsonElement d in list.EnumerateArray())
                    {
                        devices.Add(ToDevice(d, false));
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

    private static MiJiaDeviceEntry ToDevice(JsonElement d, bool withOnline)
    {
        bool online = true;
        if (withOnline && d.TryGetProperty("online", out JsonElement on))
        {
            online = on.ValueKind switch
            {
                JsonValueKind.False => false,
                JsonValueKind.True => true,
                _ => true,
            };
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
            JsonElement resp = await MiotRequestAsync(auth, "/miotspec/prop/get", paramsArray).ConfigureAwait(false);

            if (GetInt(resp, "code", -1) != 0)
            {
                return new MiJiaPropResult { Ok = false, Error = ApiErrorText(resp) };
            }

            if (resp.TryGetProperty("result", out JsonElement result) && result.ValueKind == JsonValueKind.Array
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
            JsonElement resp = await MiotRequestAsync(auth, "/miotspec/prop/set", paramsArray).ConfigureAwait(false);

            if (GetInt(resp, "code", -1) != 0)
            {
                return new MiJiaPropResult { Ok = false, Error = ApiErrorText(resp) };
            }

            if (resp.TryGetProperty("result", out JsonElement result) && result.ValueKind == JsonValueKind.Array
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
        var buf = new byte[12];
        RandomNumberGenerator.Fill(buf.AsSpan(0, 8));
        uint minutes = (uint)(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() / 60000);
        buf[8] = (byte)(minutes >> 24);
        buf[9] = (byte)(minutes >> 16);
        buf[10] = (byte)(minutes >> 8);
        buf[11] = (byte)minutes;
        return Convert.ToBase64String(buf);
    }

    private static string SignedNonce(string ssecurity, string nonce)
    {
        byte[] secret = Convert.FromBase64String(ssecurity);
        byte[] nonceBytes = Convert.FromBase64String(nonce);
        var concat = new byte[secret.Length + nonceBytes.Length];
        Buffer.BlockCopy(secret, 0, concat, 0, secret.Length);
        Buffer.BlockCopy(nonceBytes, 0, concat, secret.Length, nonceBytes.Length);
        return Convert.ToBase64String(SHA256.HashData(concat));
    }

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

    /// <summary>家庭接口：RC4 逐字段加密 + SHA1 签名，返回解密后的 JSON。</summary>
    private async Task<JsonElement> MiHomeRequestAsync(MiJiaAuth auth, string uri, JsonObject payload)
    {
        string data = payload.ToJsonString();
        string pathOnly = uri.StartsWith('/') ? uri[1..] : uri;
        string nonce = BuildNonce();
        string signed = SignedNonce(auth.Ssecurity, nonce);
        byte[] key = Convert.FromBase64String(signed);

        string dataEnc = Convert.ToBase64String(Rc4Drop1024(key, Encoding.UTF8.GetBytes(data)));
        string hashSrc = $"POST&{pathOnly}&data={data}&{signed}";
        string rc4Hash = Convert.ToBase64String(SHA1.HashData(Encoding.UTF8.GetBytes(hashSrc)));

        var fields = new List<KeyValuePair<string, string>>
        {
            new("data", dataEnc),
            new("rc4_hash__", rc4Hash),
        };
        var encFields = new List<string>();
        foreach (KeyValuePair<string, string> f in fields)
        {
            string enc = Convert.ToBase64String(Rc4Drop1024(key, Encoding.UTF8.GetBytes(f.Value)));
            encFields.Add($"{f.Key}={enc}");
        }

        string sigSrc = $"POST&{pathOnly}&{string.Join("&", encFields)}&{signed}";
        string signature = Convert.ToBase64String(SHA1.HashData(Encoding.UTF8.GetBytes(sigSrc)));

        var form = new List<KeyValuePair<string, string>>(fields)
        {
            new("signature", signature),
            new("ssecurity", auth.Ssecurity),
            new("_nonce", nonce),
        };

        using var req = new HttpRequestMessage(HttpMethod.Post, "https://api.io.mi.com/app" + uri);
        req.Headers.TryAddWithoutValidation("User-Agent", MiHomeUserAgent);
        req.Headers.TryAddWithoutValidation("MIHOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4");
        req.Headers.TryAddWithoutValidation("MIHOME-ENCRYPT-ALGORITHM", "ENCRYPT-RC4");
        req.Headers.TryAddWithoutValidation("Accept-Encoding", "identity");
        req.Headers.TryAddWithoutValidation("Cookie", BuildTokenCookie(auth));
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

        // 回包用同一 key RC4 解密；解密/解析失败时回退当明文 JSON
        try
        {
            byte[] decrypted = Rc4Drop1024(key, Convert.FromBase64String(raw.Trim()));
            using var doc = JsonDocument.Parse(Encoding.UTF8.GetString(decrypted));
            return doc.RootElement.Clone();
        }
        catch (Exception)
        {
            try
            {
                using var doc = JsonDocument.Parse(raw);
                return doc.RootElement.Clone();
            }
            catch (Exception)
            {
                throw new MiJiaApiException("米家云端回包无法解析（网络被拦截或需要重新登录）");
            }
        }
    }

    /// <summary>控制接口：明文 HMAC-SHA256 签名。</summary>
    private async Task<JsonElement> MiotRequestAsync(MiJiaAuth auth, string uri, JsonArray paramsArray)
    {
        string nonce = BuildNonce();
        string signed = SignedNonce(auth.Ssecurity, nonce);
        string data = new JsonObject { ["params"] = paramsArray }.ToJsonString();
        string msg = $"{uri}&{signed}&{nonce}&data={data}";

        using var hmac = new HMACSHA256(Convert.FromBase64String(signed));
        string signature = Convert.ToBase64String(hmac.ComputeHash(Encoding.UTF8.GetBytes(msg)));

        var form = new List<KeyValuePair<string, string>>
        {
            new("_nonce", nonce),
            new("data", data),
            new("signature", signature),
        };

        using var req = new HttpRequestMessage(HttpMethod.Post, "https://api.io.mi.com/app" + uri);
        req.Headers.TryAddWithoutValidation("User-Agent", MiHomeUserAgent);
        req.Headers.TryAddWithoutValidation("Cookie", BuildTokenCookie(auth));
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

        try
        {
            using var doc = JsonDocument.Parse(raw);
            return doc.RootElement.Clone();
        }
        catch (Exception)
        {
            throw new MiJiaApiException("米家云端回包无法解析（网络被拦截或需要重新登录）");
        }
    }

    private static string BuildTokenCookie(MiJiaAuth auth) =>
        $"PassportDeviceId={auth.DeviceId};userId={auth.UserId};serviceToken={auth.ServiceToken}";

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

        return reply.TryGetProperty("result", out result);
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
