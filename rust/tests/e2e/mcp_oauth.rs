use std::collections::HashMap;
use std::path::PathBuf;
use std::process::Stdio;
use std::sync::Arc;

use async_trait::async_trait;
use github_copilot_sdk::handler::{McpAuthHandler, McpAuthRequest, McpAuthResult};
use github_copilot_sdk::rpc::McpListToolsRequest;
use github_copilot_sdk::session::Session;
use github_copilot_sdk::session_events::McpServerStatus;
use github_copilot_sdk::{McpHttpServerConfig, McpServerConfig, RequestId, SessionId};
use parking_lot::Mutex;
use serde::Deserialize;
use serde_json::Value;
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio::process::{Child, Command};

use super::support::{wait_for_condition, with_e2e_context_no_snapshot};

const EXPECTED_TOKEN: &str = "sdk-host-token";

#[tokio::test]
async fn should_satisfy_mcp_oauth_using_host_provided_token() {
    with_e2e_context_no_snapshot(|ctx| {
        Box::pin(async move {
            ctx.set_default_copilot_user();
            let mut oauth_server = OAuthMcpServer::start(
                ctx.repo_root()
                    .join("test/harness/test-mcp-oauth-server.mjs"),
            )
            .await;
            let server_name = "oauth-protected-mcp";
            let handler = Arc::new(TokenAuthHandler::default());
            let client = ctx.start_client().await;
            let session = client
                .create_session(
                    ctx.approve_all_session_config()
                        .with_mcp_auth_handler(handler.clone())
                        .with_mcp_servers(HashMap::from([(
                            server_name.to_string(),
                            McpServerConfig::Http(McpHttpServerConfig {
                                tools: Some(vec!["*".to_string()]),
                                timeout: None,
                                url: format!("{}/mcp", oauth_server.url),
                                headers: HashMap::new(),
                            }),
                        )])),
                )
                .await
                .expect("create session");

            wait_for_mcp_server_status(&session, server_name, McpServerStatus::Connected).await;
            let tools = session
                .rpc()
                .mcp()
                .list_tools(McpListToolsRequest {
                    server_name: server_name.to_string(),
                })
                .await
                .expect("list MCP tools");
            assert!(tools.tools.iter().any(|tool| tool.name == "whoami"));

            let request = handler
                .request
                .lock()
                .clone()
                .expect("MCP auth handler should be invoked");
            assert_eq!(request.server_name, server_name);
            assert_eq!(request.server_url, format!("{}/mcp", oauth_server.url));
            let www_authenticate = request
                .www_authenticate_params
                .expect("WWW-Authenticate params");
            assert_eq!(
                www_authenticate.resource_metadata_url,
                format!("{}/.well-known/oauth-protected-resource", oauth_server.url)
            );
            assert_eq!(www_authenticate.scope.as_deref(), Some("mcp.read"));
            assert_eq!(www_authenticate.error.as_deref(), Some("invalid_token"));
            let metadata: Value = serde_json::from_str(
                request
                    .resource_metadata
                    .as_deref()
                    .expect("resource metadata"),
            )
            .expect("parse resource metadata");
            assert_eq!(metadata["resource"], format!("{}/mcp", oauth_server.url));

            let requests = oauth_server.requests().await;
            assert!(
                requests
                    .iter()
                    .any(|request| request.authorization.is_none())
            );
            assert!(
                requests.iter().any(
                    |request| request.authorization.as_deref() == Some("Bearer sdk-host-token")
                )
            );

            session.disconnect().await.expect("disconnect session");
            client.stop().await.expect("stop client");
            oauth_server.stop().await;
        })
    })
    .await;
}

#[derive(Default)]
struct TokenAuthHandler {
    request: Mutex<Option<McpAuthRequest>>,
}

#[async_trait]
impl McpAuthHandler for TokenAuthHandler {
    async fn handle(
        &self,
        _session_id: SessionId,
        _request_id: RequestId,
        request: McpAuthRequest,
    ) -> McpAuthResult {
        *self.request.lock() = Some(request);
        McpAuthResult::Token {
            access_token: EXPECTED_TOKEN.to_string(),
            token_type: Some("Bearer".to_string()),
            refresh_token: None,
            expires_in: Some(3600),
        }
    }
}

#[derive(Deserialize)]
struct OAuthMcpRequest {
    authorization: Option<String>,
}

struct OAuthMcpServer {
    child: Child,
    url: String,
}

impl OAuthMcpServer {
    async fn start(script: PathBuf) -> Self {
        let mut child = Command::new("node")
            .arg(script)
            .env("EXPECTED_TOKEN", EXPECTED_TOKEN)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true)
            .spawn()
            .expect("start OAuth MCP server");
        let stdout = child.stdout.take().expect("OAuth MCP stdout");
        let mut lines = BufReader::new(stdout).lines();
        let line = tokio::time::timeout(std::time::Duration::from_secs(10), lines.next_line())
            .await
            .expect("OAuth MCP server startup timeout")
            .expect("read OAuth MCP startup line")
            .expect("OAuth MCP server stdout closed");
        let url = line
            .strip_prefix("Listening: ")
            .unwrap_or_else(|| panic!("unexpected OAuth MCP startup line: {line}"))
            .to_string();
        Self { child, url }
    }

    async fn requests(&self) -> Vec<OAuthMcpRequest> {
        let text = reqwest::get(format!("{}/__requests", self.url))
            .await
            .expect("fetch OAuth MCP requests")
            .error_for_status()
            .expect("OAuth MCP request status")
            .text()
            .await
            .expect("read OAuth MCP requests");
        serde_json::from_str(&text).expect("decode OAuth MCP requests")
    }

    async fn stop(&mut self) {
        let _ = self.child.kill().await;
        let _ = self.child.wait().await;
    }
}

async fn wait_for_mcp_server_status(
    session: &Session,
    server_name: &str,
    expected_status: McpServerStatus,
) {
    wait_for_condition("MCP server status", || async {
        session
            .rpc()
            .mcp()
            .list()
            .await
            .expect("list MCP servers")
            .servers
            .iter()
            .any(|server| server.name == server_name && server.status == expected_status)
    })
    .await;
}
