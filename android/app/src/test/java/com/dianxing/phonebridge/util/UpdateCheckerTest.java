package com.dianxing.phonebridge.util;

import java.net.ServerSocket;
import java.net.Socket;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class UpdateCheckerTest {
    private ServerSocket serverSocket;
    private Thread serverThread;
    private volatile boolean running;
    private String baseUrl;
    private final java.util.Map<String, Resp> routes = new java.util.HashMap<String, Resp>();
    private final AtomicReference<String> lastUa = new AtomicReference<String>();
    private final AtomicReference<String> lastPath = new AtomicReference<String>();

    private static final class Resp {
        int code;
        byte[] body;
        String type;
        Resp(int code, byte[] body, String type) { this.code = code; this.body = body; this.type = type; }
    }

    @Before
    public void startServer() throws Exception {
        serverSocket = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));
        running = true;
        baseUrl = "http://127.0.0.1:" + serverSocket.getLocalPort();
        serverThread = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        });
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket sock = serverSocket.accept();
                Thread t = new Thread(new Runnable() {
                    @Override public void run() { handleSocket(sock); }
                });
                t.setDaemon(true);
                t.start();
            } catch (Exception e) {
                if (!running) return;
            }
        }
    }

    private void handleSocket(Socket sock) {
        try {
            java.io.InputStream in = sock.getInputStream();
            java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
            int state = 0;
            while (state < 4) {
                int b = in.read();
                if (b < 0) break;
                head.write(b);
                if ((state == 0 || state == 2) && b == '\r') state++;
                else if ((state == 1 || state == 3) && b == '\n') state++;
                else state = b == '\r' ? 1 : 0;
                if (head.size() > 16384) break;
            }
            String req = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
            String firstLine = req.split("\r\n")[0];
            String[] parts = firstLine.split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            lastPath.set(path);
            for (String line : req.split("\r\n")) {
                int idx = line.indexOf(':');
                if (idx > 0 && line.substring(0, idx).trim().equalsIgnoreCase("User-Agent")) {
                    lastUa.set(line.substring(idx + 1).trim());
                }
            }
            Resp r = routes.get(path);
            OutputStream out = sock.getOutputStream();
            if (r == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            } else {
                String hdr = "HTTP/1.1 " + r.code + " " + (r.code == 200 ? "OK" : "Error")
                        + "\r\nContent-Type: " + r.type
                        + "\r\nContent-Length: " + r.body.length
                        + "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                out.write(r.body);
            }
            out.flush();
            sock.close();
        } catch (Exception ignore) {
        }
    }

    @After
    public void stopServer() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignore) { }
    }

    private void serve(String path, int code, final byte[] body, final String contentType) {
        routes.put(path, new Resp(code, body, contentType));
    }

    private static byte[] makeFakeApk(int payloadSize) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(bos);
        zos.putNextEntry(new ZipEntry("AndroidManifest.xml"));
        zos.write("fake-manifest".getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
        zos.putNextEntry(new ZipEntry("classes.dex"));
        byte[] pad = new byte[payloadSize];
        for (int i = 0; i < pad.length; i++) pad[i] = (byte) (i * 31 % 127);
        zos.write(pad);
        zos.closeEntry();
        zos.close();
        return bos.toByteArray();
    }

    @Test
    public void versionCompare_semverRules() {
        Assert.assertTrue(UpdateChecker.isNewer("1.2.1", "1.2.0"));
        Assert.assertTrue(UpdateChecker.isNewer("v1.3.0", "1.2.1"));
        Assert.assertTrue(UpdateChecker.isNewer("1.10.0", "1.9.9"));
        Assert.assertFalse(UpdateChecker.isNewer("v1.2.0", "1.2.0"));
        Assert.assertFalse(UpdateChecker.isNewer("1.2", "1.2.0"));
        Assert.assertFalse(UpdateChecker.isNewer("1.0.0", "1.2.0"));
        // 预发布优先级：1.0.0-beta.1 < 1.0.0-rc.1 < 1.0.0
        Assert.assertTrue(UpdateChecker.isNewer("1.0.0-rc.1", "1.0.0-beta.1"));
        Assert.assertTrue(UpdateChecker.isNewer("1.0.0", "1.0.0-rc.1"));
        Assert.assertTrue(UpdateChecker.isNewer("v1.0.0-beta.10", "1.0.0-beta.2"));
        Assert.assertTrue(UpdateChecker.isNewer("1.2.0-beta.2", "1.2.0-beta.1"));
        // +build 元数据不影响版本先后
        Assert.assertEquals(0, UpdateChecker.compareVersions("1.2.1+build5", "v1.2.1"));
        // 当前仓库真实场景：线上最新是 v1.0.0-beta.1，本机是 1.2.1 -> 无更新
        Assert.assertFalse(UpdateChecker.isNewer("v1.0.0-beta.1", "1.2.1"));
        Assert.assertTrue(UpdateChecker.isNewer("v1.0.0-beta.1", "0.9.0"));
    }

    @Test
    public void findLatest_skipsDraft_picksHighestSemverAndReleaseApk() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject("{\"tag_name\":\"v9.0.0\",\"draft\":true,\"assets\":[]}"));
        arr.put(new JSONObject("{\"tag_name\":\"v1.2.0\",\"draft\":false,\"assets\":[]}"));
        // 故意把高版本放后面，验证不是简单取第 0 个
        arr.put(new JSONObject("{\"tag_name\":\"v1.3.0-beta.1\",\"draft\":false,\"prerelease\":true,"
                + "\"name\":\"beta\",\"html_url\":\"https://example.com/r/beta\","
                + "\"assets\":[{\"name\":\"source.zip\",\"browser_download_url\":\"https://example.com/s.zip\",\"size\":10},"
                + "{\"name\":\"other.apk\",\"browser_download_url\":\"https://example.com/other.apk\",\"size\":100},"
                + "{\"name\":\"PhoneBridge-1.3.0-beta.1-release.apk\",\"browser_download_url\":\"https://example.com/pb.apk\",\"size\":2048}]}"));
        arr.put(new JSONObject("{\"tag_name\":\"v1.3.0\",\"draft\":false,\"prerelease\":false,"
                + "\"name\":\"stable 1.3.0\",\"html_url\":\"https://example.com/r/stable\",\"body\":\"修复问题\","
                + "\"assets\":[{\"name\":\"PhoneBridge-1.3.0-release.apk\",\"browser_download_url\":\"https://example.com/pb130.apk\",\"size\":4096}]}"));

        UpdateChecker.ReleaseInfo info = UpdateChecker.findLatest(arr, "1.2.1");
        Assert.assertNotNull(info);
        Assert.assertEquals("1.3.0", info.versionName);
        Assert.assertEquals("v1.3.0", info.displayVersion());
        Assert.assertTrue(info.hasUpdate);
        Assert.assertEquals("https://example.com/pb130.apk", info.apkUrl);
        Assert.assertEquals(4096L, info.apkSizeBytes);
        Assert.assertEquals("4 KB", info.sizeText());
        Assert.assertFalse(info.prerelease);
    }

    @Test
    public void findLatest_handlesBetaAndMissingApkAndEmpty() throws Exception {
        JSONArray beta = new JSONArray().put(new JSONObject(
                "{\"tag_name\":\"v1.3.0-beta.1\",\"prerelease\":true,\"assets\":[{\"name\":\"PhoneBridge.apk\",\"browser_download_url\":\"https://x/a.apk\"}]}"));
        UpdateChecker.ReleaseInfo b1 = UpdateChecker.findLatest(beta, "1.2.0");
        Assert.assertTrue(b1.hasUpdate);
        Assert.assertTrue(b1.prerelease);
        // 对更高版本当前用户，beta 不算更新
        Assert.assertFalse(UpdateChecker.findLatest(beta, "1.3.0").hasUpdate);

        JSONArray noApk = new JSONArray().put(new JSONObject(
                "{\"tag_name\":\"v2.0.0\",\"html_url\":\"https://github.com/x/r\",\"assets\":[{\"name\":\"notes.txt\",\"browser_download_url\":\"https://x/n.txt\"}]}"));
        UpdateChecker.ReleaseInfo n = UpdateChecker.findLatest(noApk, "1.2.0");
        Assert.assertTrue(n.hasUpdate);
        Assert.assertNull(n.apkUrl); // UI 回退为「前往发布页下载」

        Assert.assertNull(UpdateChecker.findLatest(new JSONArray(), "1.2.0"));
        JSONArray onlyDraft = new JSONArray().put(new JSONObject("{\"tag_name\":\"v3.0.0\",\"draft\":true}"));
        Assert.assertNull(UpdateChecker.findLatest(onlyDraft, "1.2.0"));
    }

    @Test
    public void checkForUpdates_httpListAndSingleObjectAndUa() throws Exception {
        String listJson = "[{\"tag_name\":\"v1.2.1\",\"assets\":[{\"name\":\"PhoneBridge-1.2.1.apk\",\"browser_download_url\":\""
                + baseUrl + "/dl/app.apk\",\"size\":100}]}]";
        serve("/repos/x/y/releases", 200, listJson.getBytes(StandardCharsets.UTF_8), "application/json");
        UpdateChecker.ReleaseInfo same = UpdateChecker.checkForUpdates(baseUrl + "/repos/x/y/releases", "1.2.1");
        Assert.assertNotNull(lastUa.get());
        Assert.assertTrue("必须带 User-Agent 否则 GitHub API 拒绝", lastUa.get().length() > 0);
        Assert.assertFalse(same.hasUpdate);
        Assert.assertNotNull(same.apkUrl);

        // 单个对象接口 /releases/latest
        serve("/latest", 200, "{\"tag_name\":\"v1.3.0\",\"assets\":[]}".getBytes(StandardCharsets.UTF_8), "application/json");
        UpdateChecker.ReleaseInfo newer = UpdateChecker.checkForUpdates(baseUrl + "/latest", "1.2.1");
        Assert.assertTrue(newer.hasUpdate);
        Assert.assertEquals("1.3.0", newer.versionName);

        // 403 限流给出友好错误
        serve("/limited", 403, "{\"message\":\"API rate limit exceeded\"}".getBytes(StandardCharsets.UTF_8), "application/json");
        try {
            UpdateChecker.checkForUpdates(baseUrl + "/limited", "1.2.1");
            Assert.fail("expected IOException");
        } catch (IOException e) {
            Assert.assertTrue(e.getMessage().contains("HTTP 403"));
        }
    }

    @Test
    public void downloadApk_validZip_streamsWithProgressAndAtomicRename() throws Exception {
        final byte[] apk = makeFakeApk(300 * 1024);
        serve("/app.apk", 200, apk, "application/vnd.android.package-archive");
        File dir = new File(System.getProperty("java.io.tmpdir"), "pb-upd-test-" + System.nanoTime());
        Assert.assertTrue(dir.mkdirs() || dir.isDirectory());
        try {
            File target = new File(dir, "PhoneBridge-1.3.0.apk");
            final List<Long> progress = new ArrayList<Long>();
            long n = UpdateChecker.downloadApk(baseUrl + "/app.apk", target, new UpdateChecker.ProgressCallback() {
                @Override
                public void onProgress(long downloadedBytes, long totalBytes) {
                    Assert.assertEquals(apk.length, totalBytes);
                    progress.add(downloadedBytes);
                }
            });
            Assert.assertEquals(apk.length, n);
            Assert.assertTrue(target.exists());
            Assert.assertFalse(new File(dir, target.getName() + ".part").exists());
            Assert.assertTrue(Arrays.equals(apk, Files.readAllBytes(target.toPath())));
            Assert.assertFalse(progress.isEmpty());
            for (int i = 1; i < progress.size(); i++) {
                Assert.assertTrue(progress.get(i) >= progress.get(i - 1));
            }
            Assert.assertEquals(Long.valueOf(apk.length), progress.get(progress.size() - 1));
        } finally {
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    @Test
    public void downloadApk_rejectsHtmlErrorPageAndHttpFailure() throws Exception {
        serve("/fake.apk", 200, "<html><body>Not Found</body></html>".getBytes(StandardCharsets.UTF_8), "text/html");
        serve("/404.apk", 404, "not found".getBytes(StandardCharsets.UTF_8), "text/plain");
        File dir = new File(System.getProperty("java.io.tmpdir"), "pb-upd-bad-" + System.nanoTime());
        Assert.assertTrue(dir.mkdirs() || dir.isDirectory());
        try {
            File target = new File(dir, "fake.apk");
            try {
                UpdateChecker.downloadApk(baseUrl + "/fake.apk", target, null);
                Assert.fail("HTML 伪装 APK 必须被拒绝");
            } catch (IOException e) {
                Assert.assertTrue(e.getMessage().contains("APK"));
            }
            Assert.assertFalse(target.exists());
            Assert.assertFalse(new File(dir, "fake.apk.part").exists());

            try {
                UpdateChecker.downloadApk(baseUrl + "/404.apk", new File(dir, "404.apk"), null);
                Assert.fail("HTTP 404 必须抛异常");
            } catch (IOException e) {
                Assert.assertTrue(e.getMessage().contains("404"));
            }
            Assert.assertEquals(0, dir.list().length); // 目录里无任何残留临时文件
        } finally {
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    @Test
    public void fallback_api403_switchesToWebAtomAndExpandedAssets() throws Exception {
        serve("/api/releases", 403, "{\"message\":\"API rate limit exceeded\"}".getBytes(StandardCharsets.UTF_8), "application/json");
        String atom = "<?xml version=\"1.0\"?><feed>"
                + "<entry><title>v1.2.0</title><link rel=\"alternate\" href=\"https://github.com/x/y/releases/tag/v1.2.0\"/></entry>"
                + "<entry><title>v1.3.0</title><link rel=\"alternate\" href=\"https://github.com/x/y/releases/tag/v1.3.0\"/>"
                + "<content type=\"html\">&lt;p&gt;1. 优化 UI&lt;br/&gt;2. 新增关于页&lt;/p&gt;</content></entry>"
                + "<entry><title>v0.9.0</title><link rel=\"alternate\" href=\"https://github.com/x/y/releases/tag/v0.9.0\"/></entry>"
                + "</feed>";
        serve("/web/releases.atom", 200, atom.getBytes(StandardCharsets.UTF_8), "application/atom+xml");
        String exp = "<ul><li><a href=\"/x/y/releases/download/v1.3.0/source.txt\">src</a></li>"
                + "<li><a href=\"/x/y/releases/download/v1.3.0/PhoneBridge-1.3.0-release.apk\" rel=\"nofollow\">apk</a></li></ul>";
        serve("/web/releases/expanded_assets/v1.3.0", 200, exp.getBytes(StandardCharsets.UTF_8), "text/html");

        UpdateChecker.ReleaseInfo info = UpdateChecker.checkForUpdatesWithFallback(
                baseUrl + "/api/releases", baseUrl + "/web", "1.2.1");
        Assert.assertTrue(info.hasUpdate);
        Assert.assertEquals("1.3.0", info.versionName);
        Assert.assertEquals(baseUrl + "/x/y/releases/download/v1.3.0/PhoneBridge-1.3.0-release.apk", info.apkUrl);
        Assert.assertEquals("PhoneBridge-1.3.0-release.apk", info.apkName);
        Assert.assertTrue(info.notes.contains("优化 UI"));

        // 无更新时不请求 expanded_assets 也能正常返回 hasUpdate=false
        UpdateChecker.ReleaseInfo cur = UpdateChecker.checkForUpdatesWithFallback(
                baseUrl + "/api/releases", baseUrl + "/web", "1.3.0");
        Assert.assertFalse(cur.hasUpdate);
    }

    @Test
    public void parseTagsFromHtml_dedupAndExtract() {
        String html = "<a href=\"/r/releases/tag/v1.2.0\">1</a><a href=\"/r/releases/tag/v1.10.0\">2</a>"
                + "<a href=\"/r/releases/tag/v1.10.0\">dup</a><a href=\"/r/releases/latest\">latest</a>";
        java.util.List<String> tags = UpdateChecker.parseTagsFromHtml(html);
        Assert.assertEquals(2, tags.size());
        Assert.assertEquals("v1.10.0", tags.get(1));
    }

    @Test
    public void testFormatNotesStripsMarkdownAndKeepsAllItems() {
        String md = "## 更新内容\n\n- **键盘**点击才弹出软键盘\n- 支持 `Ctrl` 快捷键，详见 [文档](https://example.com)\n\n1. 有序项保持原样\n";
        String plain = UpdateChecker.formatNotes(md);
        Assert.assertFalse(plain.contains("**"));
        Assert.assertFalse(plain.contains("##"));
        Assert.assertFalse(plain.contains("`"));
        Assert.assertFalse(plain.contains("https://"));
        Assert.assertTrue(plain.contains("【更新内容】"));
        Assert.assertTrue(plain.contains("• 键盘点击才弹出软键盘"));
        Assert.assertTrue(plain.contains("1. 有序项保持原样"));
        Assert.assertEquals("", UpdateChecker.formatNotes(null));

        // 超长日志不硬截断
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 120; i++) sb.append("- 第").append(i).append("条更新说明\n");
        String longOut = UpdateChecker.formatNotes(sb.toString());
        Assert.assertTrue(longOut.contains("第119条更新说明"));
    }
}
