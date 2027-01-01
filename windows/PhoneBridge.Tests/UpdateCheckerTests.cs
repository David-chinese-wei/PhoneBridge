using System.Net;
using System.Net.Http;
using System.Text;
using PhoneBridge.Core.Updates;
using Xunit;

namespace PhoneBridge.Tests;

public class UpdateCheckerTests
{
    private const string ReleasesJson = """
    [
      {
        "tag_name": "v1.2.25",
        "name": "PhoneBridge 1.2.25",
        "body": "old",
        "html_url": "https://github.com/David-chinese-wei/PhoneBridge/releases/tag/v1.2.25",
        "draft": false,
        "prerelease": false,
        "assets": [
          { "name": "PhoneBridge-Setup-1.2.25.exe", "browser_download_url": "https://example.com/1.2.25/Setup.exe", "size": 1000 }
        ]
      },
      {
        "tag_name": "v1.3.0-beta.1",
        "name": "PhoneBridge 1.3.0 Beta 1",
        "body": "## 更新内容\n- **修复** 虚拟摄像头\n- 新增 `关于` 页",
        "html_url": "https://github.com/David-chinese-wei/PhoneBridge/releases/tag/v1.3.0-beta.1",
        "draft": false,
        "prerelease": true,
        "assets": [
          { "name": "PhoneBridge-Setup-1.3.0-beta.1.exe", "browser_download_url": "https://example.com/beta/Setup.exe", "size": 2500000 },
          { "name": "PhoneBridge-1.3.0-beta.1-win-x64-portable.zip", "browser_download_url": "https://example.com/beta/Portable.zip", "size": 1800000 }
        ]
      },
      {
        "tag_name": "v9.9.9",
        "name": "draft should be ignored",
        "body": "",
        "html_url": "https://github.com/David-chinese-wei/PhoneBridge/releases/tag/v9.9.9",
        "draft": true,
        "prerelease": false,
        "assets": []
      }
    ]
    """;

    [Theory]
    [InlineData("1.10", "1.2", 1)]
    [InlineData("v1.2.26", "1.2.26", 0)]
    [InlineData("1.0.0", "1.0.0-beta.1", 1)]
    [InlineData("1.3.0-beta.10", "1.3.0-beta.2", 1)]
    [InlineData("1.3.0-beta.1", "1.3.0", -1)]
    [InlineData("1.2.26", "1.3.0", -1)]
    public void CompareVersions_HandlesSemver(string a, string b, int expectedSign)
    {
        int r = UpdateChecker.CompareVersions(a, b);
        Assert.Equal(expectedSign, Math.Sign(r));
    }

    [Fact]
    public void CleanVersion_StripsPrefixAndBuildMetadata()
    {
        Assert.Equal("1.2.26", UpdateChecker.CleanVersion(" v1.2.26+build.7 "));
        Assert.Equal("1.3.0-beta.1", UpdateChecker.CleanVersion("V1.3.0-beta.1"));
        Assert.Equal(string.Empty, UpdateChecker.CleanVersion(null));
    }

    [Fact]
    public void ParseReleasesJson_PicksHighestNonDraftAndWindowsAssets()
    {
        ReleaseInfo? info = UpdateChecker.ParseReleasesJson(ReleasesJson, "1.2.26");
        Assert.NotNull(info);
        Assert.Equal("1.3.0-beta.1", info!.VersionName);
        Assert.Equal("v1.3.0-beta.1", info.TagName);
        Assert.True(info.Prerelease);
        Assert.True(info.HasUpdate);
        Assert.False(info.FromFallback);
        Assert.Equal("https://example.com/beta/Setup.exe", info.Installer?.DownloadUrl);
        Assert.Equal("PhoneBridge-Setup-1.3.0-beta.1.exe", info.Installer?.Name);
        Assert.Equal(2500000, info.Installer?.SizeBytes);
        Assert.Equal("https://example.com/beta/Portable.zip", info.Portable?.DownloadUrl);
        // Markdown 说明整理为纯文本
        Assert.Contains("【更新内容】", info.Notes);
        Assert.Contains("修复 虚拟摄像头", info.Notes);
        Assert.DoesNotContain("**", info.Notes);
        Assert.DoesNotContain("`", info.Notes);
    }

    [Fact]
    public void ParseReleasesJson_SameVersionHasNoUpdate()
    {
        ReleaseInfo? info = UpdateChecker.ParseReleasesJson(ReleasesJson, "1.3.0-beta.1");
        Assert.NotNull(info);
        Assert.False(info!.HasUpdate);
    }

    [Fact]
    public void ParseReleasesJson_EmptyOrInvalidReturnsNull()
    {
        Assert.Null(UpdateChecker.ParseReleasesJson("[]", "1.0.0"));
        Assert.Null(UpdateChecker.ParseReleasesJson("[{\"tag_name\":\"\",\"draft\":false}]", "1.0.0"));
    }

    [Fact]
    public void ParseAtomFallback_ExtractsLatestTagAndLink()
    {
        const string atom = """
        <feed xmlns="http://www.w3.org/2005/Atom">
          <entry><title>v1.2.26</title><link rel="alternate" href="https://github.com/David-chinese-wei/PhoneBridge/releases/tag/v1.2.26"/></entry>
          <entry><title>v1.3.0</title><link rel="alternate" href="https://github.com/David-chinese-wei/PhoneBridge/releases/tag/v1.3.0"/></entry>
        </feed>
        """;
        ReleaseInfo? info = UpdateChecker.ParseAtomFallback(atom, "1.2.26");
        Assert.NotNull(info);
        Assert.Equal("1.3.0", info!.VersionName);
        Assert.True(info.HasUpdate);
        Assert.True(info.FromFallback);
        Assert.Contains("/releases/tag/v1.3.0", info.HtmlUrl);
        Assert.Null(info.Installer);
    }

    private sealed class StubHandler : HttpMessageHandler
    {
        private readonly Func<HttpRequestMessage, HttpResponseMessage> _responder;
        public StubHandler(Func<HttpRequestMessage, HttpResponseMessage> responder) => _responder = responder;
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
            => Task.FromResult(_responder(request));
    }

    private static HttpResponseMessage Text(string body, HttpStatusCode code = HttpStatusCode.OK)
        => new(code) { Content = new StringContent(body, Encoding.UTF8, "application/json") };

    [Fact]
    public async Task CheckAsync_UsesApiWhenAvailable()
    {
        using var http = new HttpClient(new StubHandler(req =>
        {
            Assert.Contains("/releases?", req.RequestUri!.ToString());
            return Text(ReleasesJson);
        }));
        ReleaseInfo info = await UpdateChecker.CheckAsync("1.2.26", http);
        Assert.Equal("1.3.0-beta.1", info.VersionName);
        Assert.NotNull(info.Installer);
        Assert.False(info.FromFallback);
    }

    [Fact]
    public async Task CheckAsync_FallsBackToAtomWhenApiFails()
    {
        const string atom = """
        <feed xmlns="http://www.w3.org/2005/Atom">
          <entry><title>v1.4.0</title><link rel="alternate" href="https://github.com/David-chinese-wei/PhoneBridge/releases/tag/v1.4.0"/></entry>
        </feed>
        """;
        using var http = new HttpClient(new StubHandler(req =>
        {
            if (req.RequestUri!.ToString().Contains("api.github.com"))
            {
                return new HttpResponseMessage(HttpStatusCode.Forbidden) { Content = new StringContent("rate limited") };
            }
            return new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(atom, Encoding.UTF8, "application/atom+xml") };
        }));
        ReleaseInfo info = await UpdateChecker.CheckAsync("1.2.26", http);
        Assert.Equal("1.4.0", info.VersionName);
        Assert.True(info.HasUpdate);
        Assert.True(info.FromFallback);
        Assert.Null(info.Installer);
    }
}
