package e2e

import (
	"bufio"
	"encoding/json"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	copilot "github.com/github/copilot-sdk/go"
	"github.com/github/copilot-sdk/go/internal/e2e/testharness"
	"github.com/github/copilot-sdk/go/rpc"
)

const expectedMCPOAuthToken = "sdk-host-token"

func TestMCPOAuthE2E(t *testing.T) {
	ctx := testharness.NewTestContext(t)
	client := ctx.NewClient()
	t.Cleanup(func() { client.ForceStop() })

	t.Run("satisfy MCP OAuth using host-provided token", func(t *testing.T) {
		baseURL := startOAuthMCPServer(t)
		serverName := "oauth-protected-mcp"
		tokenType := "Bearer"
		expiresIn := int64(3600)
		var observedRequest copilot.MCPAuthRequest

		session, err := client.CreateSession(t.Context(), &copilot.SessionConfig{
			OnPermissionRequest: copilot.PermissionHandler.ApproveAll,
			OnMCPAuthRequest: func(request copilot.MCPAuthRequest, _ copilot.MCPAuthInvocation) (*copilot.MCPAuthResult, error) {
				observedRequest = request
				return &copilot.MCPAuthResult{
					Kind: "token",
					Token: &copilot.MCPAuthToken{
						AccessToken: expectedMCPOAuthToken,
						TokenType:   &tokenType,
						ExpiresIn:   &expiresIn,
					},
				}, nil
			},
			MCPServers: map[string]copilot.MCPServerConfig{
				serverName: copilot.MCPHTTPServerConfig{
					URL:   baseURL + "/mcp",
					Tools: []string{"*"},
				},
			},
		})
		if err != nil {
			t.Fatalf("Failed to create session: %v", err)
		}
		t.Cleanup(func() { session.Disconnect() })

		waitForMCPServerStatus(t, session, serverName, rpc.MCPServerStatusConnected)
		tools, err := session.RPC.MCP.ListTools(t.Context(), &rpc.MCPListToolsRequest{ServerName: serverName})
		if err != nil {
			t.Fatalf("Failed to list MCP tools: %v", err)
		}
		if len(tools.Tools) != 1 || tools.Tools[0].Name != "whoami" {
			t.Fatalf("Expected whoami tool, got %#v", tools.Tools)
		}

		if observedRequest.ServerName != serverName {
			t.Fatalf("Expected serverName %q, got %q", serverName, observedRequest.ServerName)
		}
		if observedRequest.ServerURL != baseURL+"/mcp" {
			t.Fatalf("Expected serverUrl %q, got %q", baseURL+"/mcp", observedRequest.ServerURL)
		}
		if observedRequest.WwwAuthenticateParams == nil {
			t.Fatal("Expected WWW-Authenticate params")
		}
		if observedRequest.WwwAuthenticateParams.ResourceMetadataURL != baseURL+"/.well-known/oauth-protected-resource" {
			t.Fatalf("Unexpected resource metadata URL: %q", observedRequest.WwwAuthenticateParams.ResourceMetadataURL)
		}
		if observedRequest.WwwAuthenticateParams.Scope != "mcp.read" || observedRequest.WwwAuthenticateParams.Error != "invalid_token" {
			t.Fatalf("Unexpected WWW-Authenticate params: %#v", observedRequest.WwwAuthenticateParams)
		}

		var metadata map[string]any
		if err := json.Unmarshal([]byte(observedRequest.ResourceMetadata), &metadata); err != nil {
			t.Fatalf("Failed to parse resource metadata: %v", err)
		}
		if metadata["resource"] != baseURL+"/mcp" {
			t.Fatalf("Expected resource %q, got %#v", baseURL+"/mcp", metadata["resource"])
		}

		requests := fetchOAuthMCPRequests(t, baseURL)
		if !hasAuthorization(requests, "") {
			t.Fatal("Expected at least one unauthenticated MCP request")
		}
		if !hasAuthorization(requests, "Bearer "+expectedMCPOAuthToken) {
			t.Fatal("Expected at least one MCP request with host-provided token")
		}
	})
}

type oauthMCPRequest struct {
	Authorization *string `json:"authorization"`
}

func startOAuthMCPServer(t *testing.T) string {
	t.Helper()

	serverPath, err := filepath.Abs("../../../test/harness/test-mcp-oauth-server.mjs")
	if err != nil {
		t.Fatalf("Failed to resolve OAuth MCP server path: %v", err)
	}
	cmd := exec.Command("node", serverPath)
	cmd.Env = append(os.Environ(), "EXPECTED_TOKEN="+expectedMCPOAuthToken)
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatalf("Failed to pipe OAuth MCP server stdout: %v", err)
	}
	var stderr strings.Builder
	cmd.Stderr = &stderr
	if err := cmd.Start(); err != nil {
		t.Fatalf("Failed to start OAuth MCP server: %v", err)
	}
	t.Cleanup(func() {
		if cmd.ProcessState != nil && cmd.ProcessState.Exited() {
			return
		}
		_ = cmd.Process.Kill()
		_, _ = cmd.Process.Wait()
	})

	lines := make(chan string, 1)
	go func() {
		scanner := bufio.NewScanner(stdout)
		for scanner.Scan() {
			lines <- scanner.Text()
			return
		}
		close(lines)
	}()

	select {
	case line, ok := <-lines:
		if !ok {
			t.Fatalf("OAuth MCP server exited before listening: %s", stderr.String())
		}
		const prefix = "Listening: "
		if !strings.HasPrefix(line, prefix) {
			t.Fatalf("Unexpected OAuth MCP server startup line %q. stderr=%s", line, stderr.String())
		}
		return strings.TrimPrefix(line, prefix)
	case <-time.After(10 * time.Second):
		t.Fatalf("Timed out waiting for OAuth MCP server: %s", stderr.String())
	}
	return ""
}

func fetchOAuthMCPRequests(t *testing.T, baseURL string) []oauthMCPRequest {
	t.Helper()

	response, err := http.Get(baseURL + "/__requests")
	if err != nil {
		t.Fatalf("Failed to fetch OAuth MCP requests: %v", err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		t.Fatalf("Failed to fetch OAuth MCP requests: %s", response.Status)
	}
	var requests []oauthMCPRequest
	if err := json.NewDecoder(response.Body).Decode(&requests); err != nil {
		t.Fatalf("Failed to decode OAuth MCP requests: %v", err)
	}
	return requests
}

func hasAuthorization(requests []oauthMCPRequest, expected string) bool {
	for _, request := range requests {
		if request.Authorization == nil && expected == "" {
			return true
		}
		if request.Authorization != nil && *request.Authorization == expected {
			return true
		}
	}
	return false
}
