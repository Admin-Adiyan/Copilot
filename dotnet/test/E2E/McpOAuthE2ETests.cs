/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

using GitHub.Copilot.Rpc;
using GitHub.Copilot.Test.Harness;
using System.Diagnostics;
using System.Text.Json;
using Xunit;
using Xunit.Abstractions;

namespace GitHub.Copilot.Test.E2E;

public class McpOAuthE2ETests(E2ETestFixture fixture, ITestOutputHelper output) : E2ETestBase(fixture, "mcp_oauth", output)
{
    private const string ExpectedToken = "sdk-host-token";

    [Fact]
    public async Task Should_Satisfy_MCP_OAuth_Using_Host_Provided_Token()
    {
        await using var oauthServer = await OAuthMcpServer.StartAsync(ExpectedToken);
        var serverName = "oauth-protected-mcp";
        McpAuthContext? observedRequest = null;

        await using var session = await CreateSessionAsync(new SessionConfig
        {
            OnMcpAuthRequest = request =>
            {
                observedRequest = request;
                return Task.FromResult<McpAuthResult?>(McpAuthResult.FromToken(new McpAuthToken
                {
                    AccessToken = ExpectedToken,
                    TokenType = "Bearer",
                    ExpiresIn = 3600
                }));
            },
            McpServers = new Dictionary<string, McpServerConfig>
            {
                [serverName] = new McpHttpServerConfig
                {
                    Url = $"{oauthServer.Url}/mcp",
                    Tools = ["*"]
                }
            }
        });

        await WaitForMcpServerStatusAsync(session, serverName, McpServerStatus.Connected);
        var tools = await session.Rpc.Mcp.ListToolsAsync(serverName);
        Assert.Contains(tools.Tools, tool => tool.Name == "whoami");

        Assert.NotNull(observedRequest);
        Assert.Equal(serverName, observedRequest!.ServerName);
        Assert.Equal($"{oauthServer.Url}/mcp", observedRequest.ServerUrl);
        Assert.NotNull(observedRequest.WwwAuthenticateParams);
        Assert.Equal($"{oauthServer.Url}/.well-known/oauth-protected-resource", observedRequest.WwwAuthenticateParams!.ResourceMetadataUrl);
        Assert.Equal("mcp.read", observedRequest.WwwAuthenticateParams.Scope);
        Assert.Equal("invalid_token", observedRequest.WwwAuthenticateParams.Error);

        using var metadata = JsonDocument.Parse(observedRequest.ResourceMetadata!);
        Assert.Equal($"{oauthServer.Url}/mcp", metadata.RootElement.GetProperty("resource").GetString());

        var requests = await oauthServer.GetRequestsAsync();
        Assert.Contains(requests, request => request.Authorization is null);
        Assert.Contains(requests, request => request.Authorization == $"Bearer {ExpectedToken}");
    }

    private sealed class OAuthMcpServer : IAsyncDisposable
    {
        private readonly Process _process;
        private readonly HttpClient _http = new();

        private OAuthMcpServer(Process process, string url)
        {
            _process = process;
            Url = url;
        }

        public string Url { get; }

        public static async Task<OAuthMcpServer> StartAsync(string expectedToken)
        {
            var repoRoot = FindRepoRoot();
            var script = Path.Combine(repoRoot, "test", "harness", "test-mcp-oauth-server.mjs");
            var startInfo = new ProcessStartInfo
            {
                FileName = "node",
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                UseShellExecute = false
            };
            startInfo.ArgumentList.Add(script);
            startInfo.Environment["EXPECTED_TOKEN"] = expectedToken;

            var process = Process.Start(startInfo)
                ?? throw new InvalidOperationException("Failed to start OAuth MCP server.");
            var stderrTask = process.StandardError.ReadToEndAsync();

            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));
            while (!cts.IsCancellationRequested)
            {
                var line = await process.StandardOutput.ReadLineAsync(cts.Token);
                if (line is null)
                {
                    throw new InvalidOperationException($"OAuth MCP server exited before listening: {await stderrTask}");
                }
                if (line.StartsWith("Listening: ", StringComparison.Ordinal))
                {
                    return new OAuthMcpServer(process, line["Listening: ".Length..]);
                }
            }

            throw new TimeoutException($"Timed out waiting for OAuth MCP server: {await stderrTask}");
        }

        public async Task<List<OAuthMcpRequest>> GetRequestsAsync()
        {
            var json = await _http.GetStringAsync($"{Url}/__requests");
            using var document = JsonDocument.Parse(json);
            return document.RootElement.EnumerateArray()
                .Select(element => new OAuthMcpRequest(
                    element.TryGetProperty("authorization", out var authorization)
                        && authorization.ValueKind is JsonValueKind.String
                            ? authorization.GetString()
                            : null))
                .ToList();
        }

        public async ValueTask DisposeAsync()
        {
            _http.Dispose();
            if (!_process.HasExited)
            {
                _process.Kill(entireProcessTree: true);
                await _process.WaitForExitAsync();
            }
            _process.Dispose();
        }

        private static string FindRepoRoot()
        {
            var dir = new DirectoryInfo(AppContext.BaseDirectory);
            while (dir != null)
            {
                var candidate = Path.Combine(dir.FullName, "test", "harness", "test-mcp-oauth-server.mjs");
                if (File.Exists(candidate))
                    return dir.FullName;
                dir = dir.Parent;
            }
            throw new InvalidOperationException("Could not find repository root.");
        }
    }

    private sealed record OAuthMcpRequest(string? Authorization);
}
