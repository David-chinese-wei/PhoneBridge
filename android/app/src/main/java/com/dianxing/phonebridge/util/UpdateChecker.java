package com.dianxing.phonebridge.util;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * GitHub Releases 更新检查与 APK 下载（纯 Java 实现，不依赖 Android UI，方便 JVM 单元测试与本地 HTTP 测试）。
 * 默认读取 David-chinese-wei/PhoneBridge 的 releases 列表（包含 beta 预发布版，跳过 draft），
 * 比较语义化版本号（支持 1.2.1、v1.2.1、1.0.0-beta.1 等），有更新时提供 APK 直链下载。
 */
public final class UpdateChecker {
    public static final String DEFAULT_API_URL =
            "https://api.github.com/repos/David-chinese-wei/PhoneBridge/releases?per_page=30";
    public static final String RELEASES_PAGE_URL =
            "https://github.com/David-chinese-wei/PhoneBridge/releases";
    private static final String USER_AGENT = "PhoneBridge-Android-Updater";

    private UpdateChecker() { }

    public interface ProgressCallback {
        /** totalBytes < 0 表示服务端未给出 Content-Length。 */
        void onProgress(long downloadedBytes, long totalBytes);
    }

    public static final class ReleaseInfo {
        public String versionName;   // 规范化后的版本号，如 1.3.0 或 1.3.0-beta.1
        public String tagName;       // 原始 tag，如 v1.3.0
        public String title;
        public String notes;
        public String htmlUrl;
        public String apkUrl;        // 没有 APK 附件时为 null，UI 回退到打开发布页
        public String apkName;
        public long apkSizeBytes;
        public boolean prerelease;
        public boolean hasUpdate;
        public String currentVersion;

        public String displayVersion() {
            return versionName.startsWith("v") || versionName.startsWith("V") ? versionName : "v" + versionName;
        }

        public String sizeText() {
            if (apkSizeBytes <= 0) return "";
            double mb = apkSizeBytes / (1024.0 * 1024.0);
            if (mb >= 1.0) return String.format(Locale.US, "%.1f MB", mb);
            return String.format(Locale.US, "%.0f KB", apkSizeBytes / 1024.0);
        }
    }

    /** 去掉前导 v/V 与空白、忽略 +build 元数据。 */
    public static String cleanVersion(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1).trim();
        int plus = s.indexOf('+');
        if (plus >= 0) s = s.substring(0, plus);
        return s;
    }

    /**
     * 语义化版本比较：负数表示 a < b，0 表示相等，正数表示 a > b。
     * 规则：数字段逐段比较（1.10 > 1.2）；同数字段时正式版 > 预发布版（1.0.0 > 1.0.0-beta.1）；
     * 预发布标识按 token 比较，数字 token 小于字母 token，数字按数值比较（beta.10 > beta.2）。
     */
    public static int compareVersions(String aRaw, String bRaw) {
        String a = cleanVersion(aRaw);
        String b = cleanVersion(bRaw);
        if (a.equals(b)) return 0;

        String[] aParts = splitCorePre(a);
        String[] bParts = splitCorePre(b);

        String[] aNums = aParts[0].split("\\.");
        String[] bNums = bParts[0].split("\\.");
        int maxSeg = Math.max(aNums.length, bNums.length);
        for (int i = 0; i < maxSeg; i++) {
            long na = i < aNums.length ? parseLeadingLong(aNums[i]) : 0L;
            long nb = i < bNums.length ? parseLeadingLong(bNums[i]) : 0L;
            if (na != nb) return na < nb ? -1 : 1;
        }

        String pa = aParts[1];
        String pb = bParts[1];
        if (pa.isEmpty() && pb.isEmpty()) return 0;
        if (pa.isEmpty()) return 1;   // 正式版优先于 beta/rc
        if (pb.isEmpty()) return -1;

        List<String> ta = tokenizePre(pa);
        List<String> tb = tokenizePre(pb);
        int n = Math.min(ta.size(), tb.size());
        for (int i = 0; i < n; i++) {
            String x = ta.get(i);
            String y = tb.get(i);
            if (x.equals(y)) continue;
            boolean xd = isDigits(x);
            boolean yd = isDigits(y);
            if (xd && yd) {
                long nx = parseLongSafe(x);
                long ny = parseLongSafe(y);
                if (nx != ny) return nx < ny ? -1 : 1;
            } else if (xd != yd) {
                return xd ? -1 : 1;   // 数字标识优先级低于字母标识（SemVer 11.4.4）
            } else {
                int c = x.compareToIgnoreCase(y);
                if (c != 0) return c < 0 ? -1 : 1;
            }
        }
        if (ta.size() != tb.size()) return ta.size() < tb.size() ? -1 : 1;
        return a.compareTo(b);
    }

    public static boolean isNewer(String remoteVersion, String currentVersion) {
        return compareVersions(remoteVersion, currentVersion) > 0;
    }

    private static String[] splitCorePre(String v) {
        int dash = v.indexOf('-');
        if (dash >= 0) return new String[] { v.substring(0, dash), v.substring(dash + 1) };
        return new String[] { v, "" };
    }

    private static long parseLeadingLong(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
            else break;
        }
        return sb.length() == 0 ? 0L : parseLongSafe(sb.toString());
    }

    private static long parseLongSafe(String digits) {
        try {
            return Long.parseLong(digits);
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static List<String> tokenizePre(String pre) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        int kind = -1; // 1 = digit, 2 = letter/other
        for (int i = 0; i < pre.length(); i++) {
            char c = pre.charAt(i);
            if (c == '.' || c == '_' || c == '-') {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                kind = -1;
                continue;
            }
            int k = (c >= '0' && c <= '9') ? 1 : 2;
            if (kind != -1 && k != kind && cur.length() > 0) {
                out.add(cur.toString());
                cur.setLength(0);
            }
            cur.append(c);
            kind = k;
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /**
     * 从 GitHub releases JSON 数组中挑出语义化版本最高的非草稿 release（不盲目信返回顺序），
     * 并在其 assets 中选出最合适的 .apk 附件。没有可用 release 时返回 null。
     */
    public static ReleaseInfo findLatest(JSONArray releases, String currentVersion) {
        if (releases == null || releases.length() == 0) return null;
        JSONObject best = null;
        String bestVer = null;
        for (int i = 0; i < releases.length(); i++) {
            JSONObject o = releases.optJSONObject(i);
            if (o == null || o.optBoolean("draft", false)) continue;
            String tag = o.optString("tag_name", "").trim();
            if (tag.length() == 0) continue;
            String ver = cleanVersion(tag);
            if (ver.length() == 0) continue;
            if (bestVer == null || compareVersions(ver, bestVer) > 0) {
                best = o;
                bestVer = ver;
            }
        }
        if (best == null) return null;

        ReleaseInfo info = new ReleaseInfo();
        info.tagName = best.optString("tag_name", "").trim();
        info.versionName = bestVer;
        String name = best.optString("name", "").trim();
        info.title = name.length() > 0 ? name : info.tagName;
        String body = best.optString("body", "").trim();
        info.notes = formatNotes(body);
        String html = best.optString("html_url", "").trim();
        info.htmlUrl = html.length() > 0 ? html : RELEASES_PAGE_URL;
        info.prerelease = best.optBoolean("prerelease", false);
        info.currentVersion = cleanVersion(currentVersion);
        info.hasUpdate = isNewer(info.versionName, currentVersion);

        JSONArray assets = best.optJSONArray("assets");
        JSONObject bestAsset = null;
        int bestScore = Integer.MIN_VALUE;
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                if (a == null) continue;
                String aname = a.optString("name", "");
                if (!aname.toLowerCase(Locale.US).endsWith(".apk")) continue;
                String lower = aname.toLowerCase(Locale.US);
                String url = a.optString("browser_download_url", "").trim();
                if (url.length() == 0) continue;
                int score = 0;
                if (lower.startsWith("phonebridge")) score += 4;
                if (lower.contains("release")) score += 2;
                if (lower.contains("debug")) score -= 3;
                if (bestVer.length() > 0 && lower.contains(bestVer.toLowerCase(Locale.US))) score += 3;
                if (score > bestScore) {
                    bestScore = score;
                    bestAsset = a;
                }
            }
        }
        if (bestAsset != null) {
            info.apkUrl = bestAsset.optString("browser_download_url", "").trim();
            info.apkName = bestAsset.optString("name", "");
            info.apkSizeBytes = bestAsset.optLong("size", 0L);
        }
        return info;
    }

    /** 支持 JSON 数组（/releases）或单个对象（/releases/latest）两种接口返回。 */
    public static ReleaseInfo parseResponse(String jsonBody, String currentVersion) throws IOException {
        if (jsonBody == null) throw new IOException("更新接口返回为空");
        String trimmed = jsonBody.trim();
        try {
            JSONArray arr;
            if (trimmed.startsWith("[")) {
                arr = new JSONArray(trimmed);
            } else if (trimmed.startsWith("{")) {
                arr = new JSONArray().put(new JSONObject(trimmed));
            } else {
                throw new IOException("更新接口返回格式异常");
            }
            return findLatest(arr, currentVersion);
        } catch (JSONException e) {
            throw new IOException("解析更新信息失败：" + e.getMessage(), e);
        }
    }

    public static final String DEFAULT_WEB_BASE =
            "https://github.com/David-chinese-wei/PhoneBridge";

    /** 生产入口：API 优先，遇到 403 配额限流/超时自动切 GitHub 网页通道（Atom + expanded_assets）。 */
    public static ReleaseInfo checkForUpdates(String currentVersion) throws IOException {
        return checkForUpdatesWithFallback(DEFAULT_API_URL, DEFAULT_WEB_BASE, currentVersion);
    }

    public static ReleaseInfo checkForUpdatesWithFallback(String apiUrl, String webBaseUrl,
                                                         String currentVersion) throws IOException {
        IOException apiErr = null;
        try {
            return checkForUpdates(apiUrl, currentVersion);
        } catch (IOException e) {
            apiErr = e;
        }
        try {
            return checkWeb(webBaseUrl, currentVersion);
        } catch (IOException webErr) {
            String a = apiErr != null && apiErr.getMessage() != null ? apiErr.getMessage() : "API 不可用";
            String w = webErr.getMessage() != null ? webErr.getMessage() : "网页通道不可用";
            if (w.length() > 80) w = w.substring(0, 80);
            throw new IOException("检查更新失败（" + a + "）", webErr);
        }
    }

    public static ReleaseInfo checkForUpdates(String apiUrl, String currentVersion) throws IOException {
        HttpURLConnection conn = openConnection(apiUrl, "application/vnd.github+json", 10000, 15000);
        try {
            int code = conn.getResponseCode();
            String body = readText(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(), 512 * 1024);
            if (code < 200 || code >= 300) {
                throw new IOException(httpErrorMessage(code, body));
            }
            return parseResponse(body, currentVersion);
        } finally {
            conn.disconnect();
        }
    }

    /** 网页兜底通道：优先 releases.atom 取标签，失败退到 releases HTML；有更新时解析 expanded_assets 拿 APK 直链。 */
    public static ReleaseInfo checkWeb(String webBaseUrl, String currentVersion) throws IOException {
        String base = webBaseUrl.endsWith("/") ? webBaseUrl.substring(0, webBaseUrl.length() - 1) : webBaseUrl;
        java.net.URL u = new URL(base);
        final String origin = u.getProtocol() + "://" + u.getAuthority();

        String bestTag = null;
        String notes = "";
        String atomXml = null;
        try {
            atomXml = fetchWebText(base + "/releases.atom", 10 * 1024 * 1024);
        } catch (IOException ignore) { }

        if (atomXml != null) {
            java.util.List<String> tags = parseTagsFromAtom(atomXml);
            bestTag = highestVersionTag(tags);
            if (bestTag != null) notes = formatNotes(extractAtomNotes(atomXml, bestTag));
        }
        if (bestTag == null) {
            String html = fetchWebText(base + "/releases", 4 * 1024 * 1024);
            bestTag = highestVersionTag(parseTagsFromHtml(html));
        }
        if (bestTag == null) throw new IOException("发布列表中未找到版本标签");

        ReleaseInfo info = new ReleaseInfo();
        info.tagName = bestTag;
        info.versionName = cleanVersion(bestTag);
        info.title = info.versionName;
        info.htmlUrl = base + "/releases/tag/" + urlEncodePath(bestTag);
        info.notes = notes;
        info.prerelease = info.versionName.indexOf('-') >= 0;
        info.currentVersion = cleanVersion(currentVersion);
        info.hasUpdate = isNewer(info.versionName, currentVersion);

        if (info.hasUpdate) {
            try {
                String exp = fetchWebText(base + "/releases/expanded_assets/" + urlEncodePath(bestTag), 2 * 1024 * 1024);
                java.util.List<String> apks = extractApkUrls(exp, origin);
                String chosen = chooseBestApkUrl(apks, info.versionName);
                if (chosen != null) {
                    info.apkUrl = chosen;
                    int slash = chosen.lastIndexOf('/');
                    String fname = slash >= 0 ? chosen.substring(slash + 1) : chosen;
                    try { info.apkName = java.net.URLDecoder.decode(fname, "UTF-8"); }
                    catch (Exception e) { info.apkName = fname; }
                }
            } catch (IOException ignore) {
                // 拿不到直链时保留 hasUpdate=true，UI 提供「前往发布页下载」按钮
            }
        }
        return info;
    }

    private static String fetchWebText(String url, int maxBytes) throws IOException {
        HttpURLConnection conn = openConnection(url, "text/html, application/atom+xml, application/xml;q=0.9, */*;q=0.8", 10000, 15000);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("网页请求失败 HTTP " + code);
            }
            return readText(conn.getInputStream(), maxBytes);
        } finally {
            conn.disconnect();
        }
    }

    private static String urlEncodePath(String tag) throws IOException {
        try {
            return java.net.URLEncoder.encode(tag, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            throw new IOException("标签编码失败");
        }
    }

    /** 从 Atom XML 提取所有 /releases/tag/... 链接中的 tag。 */
    public static java.util.List<String> parseTagsFromAtom(String xml) {
        java.util.List<String> out = new ArrayList<String>();
        if (xml == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("/releases/tag/([^\"'<>?#\\s]+)").matcher(xml);
        while (m.find()) {
            String t = decodeEntities(m.group(1)).trim();
            if (!t.isEmpty() && !out.contains(t)) out.add(t);
        }
        return out;
    }

    /** 从 releases 列表 HTML 提取 tag。 */
    public static java.util.List<String> parseTagsFromHtml(String html) {
        return parseTagsFromAtom(html);
    }

    private static String highestVersionTag(java.util.List<String> tags) {
        String best = null;
        String bestVer = null;
        for (String t : tags) {
            String v = cleanVersion(t);
            if (v.isEmpty()) continue;
            if (bestVer == null || compareVersions(v, bestVer) > 0) {
                bestVer = v;
                best = t;
            }
        }
        return best;
    }

    private static String extractAtomNotes(String xml, String tag) {
        try {
            java.util.regex.Matcher em = java.util.regex.Pattern
                    .compile("<entry>([\\s\\S]*?)</entry>").matcher(xml);
            while (em.find()) {
                String entry = em.group(1);
                if (!entry.contains("/releases/tag/" + tag) && !entry.contains("/releases/tag/" + urlEncodeSafe(tag))) {
                    continue;
                }
                java.util.regex.Matcher cm = java.util.regex.Pattern
                        .compile("<content[^>]*>([\\s\\S]*?)</content>").matcher(entry);
                if (cm.find()) {
                    String raw = decodeEntities(cm.group(1));
                    String plain = raw
                            .replaceAll("(?i)<br\\s*/?>", "\n")
                            .replaceAll("(?i)<li[^>]*>", "\n- ")
                            .replaceAll("(?i)</li>", "\n")
                            .replaceAll("(?i)</h[1-6]>", "\n")
                            .replaceAll("(?i)<h[1-6][^>]*>", "")
                            .replaceAll("(?i)</p>", "\n")
                            .replaceAll("(?i)</div>", "\n")
                            .replaceAll("<[^>]+>", "")
                            .replaceAll("\\n{3,}", "\n\n")
                            .trim();
                    return plain;
                }
            }
        } catch (Exception ignore) { }
        return "";
    }

    private static String urlEncodeSafe(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20"); }
        catch (Exception e) { return s; }
    }

    /**
     * 把 GitHub Release 的 Markdown 正文清洗成手机弹窗易读的纯文本：
     * 去掉 #、**、反引号和链接语法，标题变成【标题】，无序列表 - 变成圆点 •，保留全部条目不做字数硬截断。
     */
    public static String formatNotes(String raw) {
        if (raw == null) return "";
        String norm = raw.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = norm.split("\n");
        StringBuilder out = new StringBuilder();
        boolean prevBlank = true;
        for (String ln : lines) {
            String t = ln.trim();
            if (t.isEmpty()) {
                if (!prevBlank && out.length() > 0) out.append('\n');
                prevBlank = true;
                continue;
            }
            prevBlank = false;
            String heading = t.replaceFirst("^#{1,6}\\s*", "");
            if (!heading.equals(t)) {
                heading = inlineClean(heading);
                appendLine(out, "【" + heading + "】");
                prevBlank = false;
                continue;
            }
            String li = t.replaceFirst("^[-*+]\\s+", "");
            if (!li.equals(t)) {
                appendLine(out, "• " + inlineClean(li));
                prevBlank = false;
                continue;
            }
            appendLine(out, inlineClean(t));
        }
        return out.toString().trim();
    }

    private static void appendLine(StringBuilder out, String line) {
        if (out.length() > 0) out.append('\n');
        out.append(line);
    }

    private static String inlineClean(String s) {
        String t = s;
        t = t.replaceAll("\\[([^\\]]+)\\]\\([^)]+\\)", "$1");
        t = t.replace("**", "").replace("__", "").replace("`", "");
        return t.trim();
    }

    private static String decodeEntities(String s) {
        if (s == null) return "";
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&nbsp;", " ").replace("&amp;", "&");
    }

    /** 从 expanded_assets HTML 提取绝对 APK 下载地址（去重保序）。 */
    public static java.util.List<String> extractApkUrls(String html, String origin) {
        java.util.List<String> out = new ArrayList<String>();
        if (html == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("href=\"([^\"]*?/releases/download/[^\"]+?\\.apk)\"",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(html);
        while (m.find()) {
            String href = decodeEntities(m.group(1));
            String full = href.startsWith("http://") || href.startsWith("https://") ? href : origin + href;
            if (!out.contains(full)) out.add(full);
        }
        return out;
    }

    private static String chooseBestApkUrl(java.util.List<String> urls, String versionName) {
        String best = null;
        int bestScore = Integer.MIN_VALUE;
        for (String url : urls) {
            String lower = url.toLowerCase(Locale.US);
            int score = 0;
            String fname = lower.substring(lower.lastIndexOf('/') + 1);
            if (fname.startsWith("phonebridge")) score += 4;
            if (fname.contains("release")) score += 2;
            if (fname.contains("debug")) score -= 3;
            if (versionName != null && !versionName.isEmpty()
                    && fname.contains(versionName.toLowerCase(Locale.US))) score += 3;
            if (score > bestScore) { bestScore = score; best = url; }
        }
        return best;
    }

    private static String httpErrorMessage(int code, String body) {
        if (code == 403 || code == 429) {
            return "检查更新失败（GitHub 访问受限 HTTP " + code + "），可稍后再试或点「打开发布页」";
        }
        String extra = "";
        if (body != null) {
            String b = body.replaceAll("\\s+", " ").trim();
            if (b.length() > 120) b = b.substring(0, 120);
            if (b.length() > 0) extra = "：" + b;
        }
        return "检查更新失败（HTTP " + code + "）" + extra;
    }

    private static String readText(InputStream in, int maxBytes) throws IOException {
        if (in == null) return "";
        InputStream buf = in instanceof BufferedInputStream ? in : new BufferedInputStream(in);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            int total = 0;
            while ((n = buf.read(tmp)) != -1 && total < maxBytes) {
                int len = Math.min(n, maxBytes - total);
                out.write(tmp, 0, len);
                total += len;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try { buf.close(); } catch (Exception ignore) { }
        }
    }

    private static HttpURLConnection openConnection(String url, String accept, int connectMs, int readMs)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        if (accept != null) conn.setRequestProperty("Accept", accept);
        return conn;
    }

    /**
     * 下载 APK 到 targetFile（先写 .part 临时文件，校验 zip/APK 头 PK 后再改名，失败不留半截安装包）。
     * 返回下载字节数。
     */
    public static long downloadApk(String apkUrl, File targetFile, ProgressCallback cb) throws IOException {
        if (apkUrl == null || apkUrl.trim().isEmpty()) throw new IOException("该版本未提供 APK 直链");
        File dir = targetFile.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建更新缓存目录");
        }
        File part = new File(dir, targetFile.getName() + ".part");
        if (part.exists() && !part.delete()) {
            throw new IOException("无法清理旧的临时下载文件");
        }

        HttpURLConnection conn = openConnection(apkUrl, "application/octet-stream", 12000, 20000);
        long total = 0;
        long done = 0;
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("下载失败（HTTP " + code + "）");
            }
            String cl = conn.getHeaderField("Content-Length");
            try { total = cl != null ? Long.parseLong(cl.trim()) : -1L; } catch (NumberFormatException ignore) { total = -1L; }
            InputStream in = new BufferedInputStream(conn.getInputStream());
            FileOutputStream out = new FileOutputStream(part);
            try {
                byte[] buf = new byte[32768];
                int n;
                long lastReport = -1;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    done += n;
                    if (cb != null && (done - lastReport >= 65536 || (total > 0 && done >= total) || lastReport < 0)) {
                        lastReport = done;
                        cb.onProgress(done, total);
                    }
                }
            } finally {
                try { out.close(); } catch (Exception ignore) { }
                try { in.close(); } catch (Exception ignore) { }
            }
            if (done <= 0) throw new IOException("下载文件为空");
            if (total > 0 && done != total) {
                throw new IOException("下载不完整（" + done + "/" + total + " 字节）");
            }
            if (!isZipApk(part)) {
                throw new IOException("下载到的文件不是有效的 APK 安装包");
            }
            if (targetFile.exists() && !targetFile.delete()) {
                throw new IOException("无法覆盖已存在的安装包缓存");
            }
            if (!part.renameTo(targetFile)) {
                throw new IOException("保存安装包失败");
            }
            if (cb != null) cb.onProgress(done, total > 0 ? total : done);
            return done;
        } finally {
            conn.disconnect();
            if (part.exists()) {
                // 成功路径已 rename 走；异常路径删除残留 .part
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
        }
    }

    private static boolean isZipApk(File f) {
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            int b1 = in.read();
            int b2 = in.read();
            return b1 == 0x50 && b2 == 0x4B; // 'P' 'K'
        } catch (Exception e) {
            return false;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Exception ignore) { }
            }
        }
    }
}
