using System.Globalization;
using System.Net.Http;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace PhoneBridge.Core.Updates;

/// <summary>GitHub 发布附件（Windows 安装包 / 便携版）。</summary>
public sealed class ReleaseAsset
{
    public string Name { get; set; } = string.Empty;
    public string DownloadUrl { get; set; } = string.Empty;
    public long SizeBytes { get; set; }
}

/// <summary>电脑端更新检查结果（与手机端 UpdateChecker.ReleaseInfo 对齐）。</summary>
public sealed class ReleaseInfo
{
    public string CurrentVersion { get; set; } = string.Empty;
    /// <summary>规范化后的版本号，如 1.3.0 或 1.3.0-beta.1。</summary>
    public string VersionName { get; set; } = string.Empty;
    /// <summary>原始 tag，如 v1.3.0。</summary>
    public string TagName { get; set; } = string.Empty;
    public string Title { get; set; } = string.Empty;
    public string Notes { get; set; } = string.Empty;
    public string HtmlUrl { get; set; } = UpdateChecker.ReleasesPageUrl;
    public bool Prerelease { get; set; }
    public bool HasUpdate { get; set; }
    /// <summary>仅从网页/Atom 兜底拿到版本号，没有 API 附件直链。</summary>
    public bool FromFallback { get; set; }
    public ReleaseAsset? Installer { get; set; }
    public ReleaseAsset? Portable { get; set; }

    public string DisplayVersion()
    {
        if (VersionName.Length == 0) return string.Empty;
        return (VersionName[0] == 'v' || VersionName[0] == 'V') ? VersionName : "v" + VersionName;
    }

    public static string SizeText(long bytes)
    {
        if (bytes <= 0) return string.Empty;
        double mb = bytes / (1024.0 * 1024.0);
        if (mb >= 1.0) return mb.ToString("0.0", CultureInfo.InvariantCulture) + " MB";
        return (bytes / 1024.0).ToString("0", CultureInfo.InvariantCulture) + " KB";
    }
}

/// <summary>
/// 电脑端（Windows）更新检查：读取 GitHub Releases（含预发布，跳过 draft），
/// 语义化版本比较，挑选 Windows 安装包（PhoneBridge-Setup-*.exe）与便携版（*-portable.zip）；
/// API 受限时退到 releases.atom / releases 页面只取版本号与发布页链接（与手机端一致的双通道兜底）。
/// </summary>
public static class UpdateChecker
{
    public const string RepoOwner = "David-chinese-wei";
    public const string RepoName = "PhoneBridge";
    public const string ReleasesPageUrl = "https://github.com/David-chinese-wei/PhoneBridge/releases";
    public const string ReleasesApiUrl = "https://api.github.com/repos/David-chinese-wei/PhoneBridge/releases?per_page=30";
    public const string ReleasesAtomUrl = "https://github.com/David-chinese-wei/PhoneBridge/releases.atom";
    private const string UserAgent = "PhoneBridge-Windows-Updater";

    private static readonly HttpClient SharedHttp = CreateHttp();

    private static HttpClient CreateHttp()
    {
        var c = new HttpClient { Timeout = TimeSpan.FromSeconds(20) };
        c.DefaultRequestHeaders.TryAddWithoutValidation("User-Agent", UserAgent);
        c.DefaultRequestHeaders.TryAddWithoutValidation("Accept", "application/vnd.github+json, application/atom+xml, text/html;q=0.9, */*;q=0.8");
        return c;
    }

    /// <summary>去掉前导 v/V 与空白、忽略 +build 元数据。</summary>
    public static string CleanVersion(string? raw)
    {
        if (raw == null) return string.Empty;
        string s = raw.Trim();
        if (s.StartsWith("v", StringComparison.OrdinalIgnoreCase)) s = s.Substring(1).Trim();
        int plus = s.IndexOf('+');
        if (plus >= 0) s = s.Substring(0, plus);
        return s;
    }

    /// <summary>
    /// 语义化版本比较：负数 a &lt; b，0 相等，正数 a &gt; b。
    /// 数字段逐段比较；同数字段时正式版 &gt; 预发布版；预发布标识按 token 比较（数字 token 小于字母 token）。
    /// </summary>
    public static int CompareVersions(string? aRaw, string? bRaw)
    {
        string a = CleanVersion(aRaw);
        string b = CleanVersion(bRaw);
        if (a == b) return 0;

        SplitCorePre(a, out string aCore, out string aPre);
        SplitCorePre(b, out string bCore, out string bPre);
        string[] aNums = aCore.Split('.');
        string[] bNums = bCore.Split('.');
        int maxSeg = Math.Max(aNums.Length, bNums.Length);
        for (int i = 0; i < maxSeg; i++)
        {
            long na = i < aNums.Length ? ParseLeadingLong(aNums[i]) : 0L;
            long nb = i < bNums.Length ? ParseLeadingLong(bNums[i]) : 0L;
            if (na != nb) return na < nb ? -1 : 1;
        }

        if (aPre.Length == 0 && bPre.Length == 0) return 0;
        if (aPre.Length == 0) return 1;
        if (bPre.Length == 0) return -1;

        List<string> ta = TokenizePre(aPre);
        List<string> tb = TokenizePre(bPre);
        int n = Math.Min(ta.Count, tb.Count);
        for (int i = 0; i < n; i++)
        {
            string x = ta[i];
            string y = tb[i];
            if (string.Equals(x, y, StringComparison.Ordinal)) continue;
            bool xd = IsDigits(x);
            bool yd = IsDigits(y);
            if (xd && yd)
            {
                long nx = ParseLongSafe(x);
                long ny = ParseLongSafe(y);
                if (nx != ny) return nx < ny ? -1 : 1;
            }
            else if (xd != yd)
            {
                return xd ? -1 : 1;
            }
            else
            {
                int c = string.Compare(x, y, StringComparison.OrdinalIgnoreCase);
                if (c != 0) return c < 0 ? -1 : 1;
            }
        }
        if (ta.Count != tb.Count) return ta.Count < tb.Count ? -1 : 1;
        return string.Compare(a, b, StringComparison.Ordinal);
    }

    public static bool IsNewer(string? remoteVersion, string? currentVersion) => CompareVersions(remoteVersion, currentVersion) > 0;

    private static void SplitCorePre(string v, out string core, out string pre)
    {
        int dash = v.IndexOf('-');
        if (dash >= 0)
        {
            core = v.Substring(0, dash);
            pre = v.Substring(dash + 1);
        }
        else
        {
            core = v;
            pre = string.Empty;
        }
    }

    private static long ParseLeadingLong(string s)
    {
        var sb = new StringBuilder();
        for (int i = 0; i < s.Length; i++)
        {
            char c = s[i];
            if (c >= '0' && c <= '9') sb.Append(c);
            else break;
        }
        return sb.Length == 0 ? 0L : ParseLongSafe(sb.ToString());
    }

    private static long ParseLongSafe(string digits)
    {
        return long.TryParse(digits, NumberStyles.None, CultureInfo.InvariantCulture, out long v) ? v : long.MaxValue;
    }

    private static bool IsDigits(string s)
    {
        if (s.Length == 0) return false;
        for (int i = 0; i < s.Length; i++)
        {
            if (s[i] < '0' || s[i] > '9') return false;
        }
        return true;
    }

    private static List<string> TokenizePre(string pre)
    {
        var list = new List<string>();
        var cur = new StringBuilder();
        int kind = -1; // 1 = digit, 2 = letter/other
        for (int i = 0; i < pre.Length; i++)
        {
            char c = pre[i];
            if (c == '.' || c == '_' || c == '-')
            {
                if (cur.Length > 0) { list.Add(cur.ToString()); cur.Clear(); }
                kind = -1;
                continue;
            }
            int k = (c >= '0' && c <= '9') ? 1 : 2;
            if (kind != -1 && k != kind && cur.Length > 0)
            {
                list.Add(cur.ToString());
                cur.Clear();
            }
            cur.Append(c);
            kind = k;
        }
        if (cur.Length > 0) list.Add(cur.ToString());
        return list;
    }

    /// <summary>把 GitHub Release 的 Markdown 说明整理成纯文本（去 # 标题符号、* 强调、列表符号，保留换行）。</summary>
    public static string FormatNotes(string? raw)
    {
        if (string.IsNullOrEmpty(raw)) return string.Empty;
        string norm = raw.Replace("\r\n", "\n").Replace('\r', '\n');
        var sb = new StringBuilder();
        bool prevBlank = true;
        foreach (string ln in norm.Split('\n'))
        {
            string t = ln.Trim();
            if (t.Length == 0)
            {
                if (!prevBlank && sb.Length > 0) sb.Append('\n');
                prevBlank = true;
                continue;
            }
            prevBlank = false;
            t = Regex.Replace(t, "^#{1,6}\\s*", "【") + (Regex.IsMatch(ln.Trim(), "^#{1,6}\\s*") ? "】" : string.Empty);
            t = Regex.Replace(t, "^[-*+]\\s+", "· ");
            t = Regex.Replace(t, "\\*\\*(.+?)\\*\\*", "$1");
            t = Regex.Replace(t, "`([^`]+)`", "$1");
            t = Regex.Replace(t, "\\[(.+?)\\]\\((.+?)\\)", "$1");
            sb.Append(t).Append('\n');
        }
        return sb.ToString().Trim();
    }

    /// <summary>从 GitHub /releases JSON 数组解析最新版本与 Windows 附件；无可用 release 返回 null。</summary>
    public static ReleaseInfo? ParseReleasesJson(string json, string? currentVersion)
    {
        using JsonDocument doc = JsonDocument.Parse(json);
        IEnumerable<JsonElement> items;
        if (doc.RootElement.ValueKind == JsonValueKind.Array)
        {
            items = doc.RootElement.EnumerateArray();
        }
        else if (doc.RootElement.ValueKind == JsonValueKind.Object)
        {
            items = new[] { doc.RootElement };
        }
        else
        {
            return null;
        }

        JsonElement? best = null;
        string bestVer = string.Empty;
        foreach (JsonElement o in items)
        {
            if (o.ValueKind != JsonValueKind.Object) continue;
            if (o.TryGetProperty("draft", out JsonElement draft) && draft.ValueKind == JsonValueKind.True) continue;
            string tag = GetString(o, "tag_name").Trim();
            if (tag.Length == 0) continue;
            string ver = CleanVersion(tag);
            if (ver.Length == 0) continue;
            if (best == null || CompareVersions(ver, bestVer) > 0)
            {
                best = o;
                bestVer = ver;
            }
        }
        if (best == null) return null;
        JsonElement rel = best.Value;

        var info = new ReleaseInfo
        {
            TagName = GetString(rel, "tag_name").Trim(),
            VersionName = bestVer,
            CurrentVersion = CleanVersion(currentVersion),
            Prerelease = rel.TryGetProperty("prerelease", out JsonElement pre) && pre.ValueKind == JsonValueKind.True,
        };
        string name = GetString(rel, "name").Trim();
        info.Title = name.Length > 0 ? name : info.TagName;
        info.Notes = FormatNotes(GetString(rel, "body"));
        string html = GetString(rel, "html_url").Trim();
        info.HtmlUrl = html.Length > 0 ? html : ReleasesPageUrl;
        info.HasUpdate = IsNewer(info.VersionName, currentVersion);

        if (rel.TryGetProperty("assets", out JsonElement assets) && assets.ValueKind == JsonValueKind.Array)
        {
            int exeScore = int.MinValue;
            int zipScore = int.MinValue;
            foreach (JsonElement a in assets.EnumerateArray())
            {
                if (a.ValueKind != JsonValueKind.Object) continue;
                string aname = GetString(a, "name");
                string lower = aname.ToLowerInvariant();
                string url = GetString(a, "browser_download_url").Trim();
                if (url.Length == 0) continue;
                long size = 0;
                if (a.TryGetProperty("size", out JsonElement sz) && sz.ValueKind == JsonValueKind.Number) size = sz.GetInt64();
                var asset = new ReleaseAsset { Name = aname, DownloadUrl = url, SizeBytes = size };
                if (lower.EndsWith(".exe"))
                {
                    int score = 0;
                    if (lower.StartsWith("phonebridge")) score += 4;
                    if (lower.Contains("setup")) score += 3;
                    if (bestVer.Length > 0 && lower.Contains(bestVer.ToLowerInvariant())) score += 3;
                    if (score > exeScore) { exeScore = score; info.Installer = asset; }
                }
                else if (lower.EndsWith(".zip"))
                {
                    int score = 0;
                    if (lower.StartsWith("phonebridge")) score += 4;
                    if (lower.Contains("win")) score += 2;
                    if (lower.Contains("portable")) score += 2;
                    if (bestVer.Length > 0 && lower.Contains(bestVer.ToLowerInvariant())) score += 3;
                    if (score > zipScore) { zipScore = score; info.Portable = asset; }
                }
            }
        }
        return info;
    }

    private static string GetString(JsonElement obj, string prop)
    {
        return obj.TryGetProperty(prop, out JsonElement v) && v.ValueKind == JsonValueKind.String ? (v.GetString() ?? string.Empty) : string.Empty;
    }

    /// <summary>Atom 兜底：从 releases.atom 提取最新 release 的 tag 与链接（不含附件直链）。</summary>
    public static ReleaseInfo? ParseAtomFallback(string atomXml, string? currentVersion)
    {
        if (string.IsNullOrEmpty(atomXml)) return null;
        string? bestTag = null;
        string bestVer = string.Empty;
        string bestLink = ReleasesPageUrl;
        foreach (Match m in Regex.Matches(atomXml, "<entry[^>]*>(.*?)</entry>", RegexOptions.Singleline | RegexOptions.IgnoreCase))
        {
            string entry = m.Groups[1].Value;
            string tag = string.Empty;
            foreach (Match tm in Regex.Matches(entry, "<title[^>]*>(.*?)</title>", RegexOptions.Singleline | RegexOptions.IgnoreCase))
            {
                tag = System.Net.WebUtility.HtmlDecode(tm.Groups[1].Value).Trim();
                break;
            }
            string link = ReleasesPageUrl;
            Match lm = Regex.Match(entry, "href=\"([^\"]+)\"", RegexOptions.IgnoreCase);
            if (lm.Success) link = lm.Groups[1].Value;
            string ver = CleanVersion(tag);
            if (ver.Length == 0) continue;
            if (bestTag == null || CompareVersions(ver, bestVer) > 0)
            {
                bestTag = tag;
                bestVer = ver;
                bestLink = link;
            }
        }
        if (bestTag == null) return null;
        return new ReleaseInfo
        {
            TagName = bestTag,
            VersionName = bestVer,
            Title = bestTag,
            HtmlUrl = bestLink,
            CurrentVersion = CleanVersion(currentVersion),
            HasUpdate = IsNewer(bestVer, currentVersion),
            FromFallback = true,
        };
    }

    /// <summary>检查更新：先走 GitHub API（拿附件直链），失败退到 Atom（只拿版本号与发布页链接）。</summary>
    public static async Task<ReleaseInfo> CheckAsync(string? currentVersion, HttpClient? http = null, CancellationToken ct = default)
    {
        HttpClient client = http ?? SharedHttp;
        Exception? apiError = null;
        try
        {
            string json = await client.GetStringAsync(ReleasesApiUrl, ct).ConfigureAwait(false);
            ReleaseInfo? info = ParseReleasesJson(json, currentVersion);
            if (info != null) return info;
            apiError = new InvalidOperationException("发布列表为空或没有可用版本");
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            apiError = ex;
        }

        try
        {
            string atom = await client.GetStringAsync(ReleasesAtomUrl, ct).ConfigureAwait(false);
            ReleaseInfo? info = ParseAtomFallback(atom, currentVersion);
            if (info != null) return info;
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            throw new HttpRequestException($"GitHub API 与 releases.atom 均不可用：{apiError?.Message}；{ex.Message}", ex);
        }
        throw new HttpRequestException($"检查更新失败：{apiError?.Message ?? "无可用发布信息"}", apiError);
    }
}
