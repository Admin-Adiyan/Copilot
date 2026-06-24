/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.github.copilot;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.copilot.generated.rpc.McpServerStatus;
import com.github.copilot.generated.rpc.SessionMcpListToolsParams;
import com.github.copilot.rpc.McpAuthResult;
import com.github.copilot.rpc.McpAuthToken;
import com.github.copilot.rpc.McpHttpServerConfig;
import com.github.copilot.rpc.PermissionHandler;
import com.github.copilot.rpc.SessionConfig;

public class McpOAuthE2ETest {
    private static final String EXPECTED_TOKEN = "sdk-host-token";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static E2ETestContext ctx;

    @BeforeAll
    static void setup() throws Exception {
        ctx = E2ETestContext.create();
    }

    @AfterAll
    static void teardown() throws Exception {
        if (ctx != null) {
            ctx.close();
        }
    }

    @Test
    void testShouldSatisfyMcpOauthUsingHostProvidedToken() throws Exception {
        try (var oauthServer = OAuthMcpServer.start(ctx.getRepoRoot())) {
            var serverName = "oauth-protected-mcp";
            var observedRequest = new java.util.concurrent.atomic.AtomicReference<com.github.copilot.rpc.McpAuthRequest>();

            try (var client = ctx.createClient();
                    var session = client.createSession(new SessionConfig()
                            .setOnPermissionRequest(PermissionHandler.APPROVE_ALL).setOnMcpAuthRequest(request -> {
                                observedRequest.set(request);
                                return java.util.concurrent.CompletableFuture.completedFuture(
                                        McpAuthResult.token(new McpAuthToken(EXPECTED_TOKEN, "Bearer", null, 3600L)));
                            }).setMcpServers(Map.of(serverName, new McpHttpServerConfig()
                                    .setUrl(oauthServer.url() + "/mcp").setTools(List.of("*")))))
                            .get()) {
                waitForMcpServerStatus(session, serverName, McpServerStatus.CONNECTED, observedRequest);
                var tools = session.getRpc().mcp.listTools(new SessionMcpListToolsParams(null, serverName)).get(30,
                        TimeUnit.SECONDS);
                assertTrue(tools.tools().stream().anyMatch(tool -> "whoami".equals(tool.name())));
            }

            var request = observedRequest.get();
            assertNotNull(request, "MCP auth handler should be invoked");
            assertEquals(serverName, request.serverName());
            assertEquals(oauthServer.url() + "/mcp", request.serverUrl());
            assertNotNull(request.wwwAuthenticateParams());
            assertEquals(oauthServer.url() + "/.well-known/oauth-protected-resource",
                    request.wwwAuthenticateParams().resourceMetadataUrl());
            assertEquals("mcp.read", request.wwwAuthenticateParams().scope());
            assertEquals("invalid_token", request.wwwAuthenticateParams().error());
            assertEquals(oauthServer.url() + "/mcp",
                    MAPPER.readTree(request.resourceMetadata()).path("resource").asText());

            var requests = oauthServer.requests();
            assertTrue(requests.stream().anyMatch(record -> record.authorization() == null));
            assertTrue(
                    requests.stream().anyMatch(record -> ("Bearer " + EXPECTED_TOKEN).equals(record.authorization())));
        }
    }

    private static void waitForMcpServerStatus(CopilotSession session, String serverName, McpServerStatus status,
            java.util.concurrent.atomic.AtomicReference<com.github.copilot.rpc.McpAuthRequest> observedRequest)
            throws Exception {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        var lastStatus = "<not listed>";
        while (System.nanoTime() < deadline) {
            var result = session.getRpc().mcp.list().get(5, TimeUnit.SECONDS);
            var server = result.servers().stream().filter(candidate -> serverName.equals(candidate.name())).findFirst();
            if (server.isPresent()) {
                lastStatus = String.valueOf(server.get().status());
            }
            if (server.isPresent() && status.equals(server.get().status())) {
                return;
            }
            Thread.sleep(200);
        }
        fail(serverName + " did not reach " + status + "; last status was " + lastStatus + "; auth handler invoked="
                + (observedRequest.get() != null));
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record OAuthMcpRequest(String authorization) {
    }

    private record OAuthMcpServer(Process process, String url) implements AutoCloseable {
        static OAuthMcpServer start(Path repoRoot) throws Exception {
            var script = repoRoot.resolve("test").resolve("harness").resolve("test-mcp-oauth-server.mjs");
            var processBuilder = new ProcessBuilder("node", script.toString());
            processBuilder.environment().put("EXPECTED_TOKEN", EXPECTED_TOKEN);
            var process = processBuilder.start();
            var stderr = new StringBuilder();
            Thread stderrThread = new Thread(() -> {
                try (var reader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                    reader.lines().forEach(stderr::append);
                } catch (IOException ex) {
                    stderr.append(ex.getMessage());
                }
            });
            stderrThread.setDaemon(true);
            stderrThread.start();
            try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline) {
                    if (reader.ready()) {
                        var line = reader.readLine();
                        if (line != null && line.startsWith("Listening: ")) {
                            return new OAuthMcpServer(process, line.substring("Listening: ".length()));
                        }
                    }
                    Thread.sleep(50);
                }
            }
            process.destroyForcibly();
            throw new AssertionError("Timed out waiting for OAuth MCP server: " + stderr);
        }

        List<OAuthMcpRequest> requests() throws Exception {
            var client = HttpClient.newHttpClient();
            var response = client.send(HttpRequest.newBuilder(URI.create(url + "/__requests"))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            return MAPPER.readValue(response.body(), new TypeReference<List<OAuthMcpRequest>>() {
            });
        }

        @Override
        public void close() {
            process.destroyForcibly();
        }
    }
}
