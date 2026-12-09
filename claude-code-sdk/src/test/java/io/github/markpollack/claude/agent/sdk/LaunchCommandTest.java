/*
 * Copyright 2025 Mark Pollack
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.github.markpollack.claude.agent.sdk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import io.github.markpollack.claude.agent.sdk.config.PermissionMode;
import io.github.markpollack.claude.agent.sdk.mcp.McpServerConfig;
import io.github.markpollack.claude.agent.sdk.transport.StreamingTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@code launchCommand()}: the clients expose exactly the command the transport
 * handed to {@link ProcessBuilder}, so callers can record what was launched without
 * reading arguments back from the operating system. Linux reports no arguments for a
 * process whose command line exceeds a page, which a large appended system prompt does.
 *
 * <p>
 * The CLI is a generated shell stub that writes its own argv ({@code $0} and every
 * argument, NUL-separated) and then reads stdin until closed. Nothing here starts a real
 * Claude CLI, needs credentials, or bills model usage.
 * </p>
 */
@DisabledOnOs(OS.WINDOWS)
@DisplayName("launchCommand() equals what the CLI process received")
class LaunchCommandTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	/** Well over one 4 KiB page, like a judge's appended system prompt (~21 KB). */
	private static final String LONG_PROMPT = "Judge the candidate strictly against the rubric. ".repeat(500);

	@TempDir
	Path tempDir;

	private Path argvFile;

	private String stubCli;

	@BeforeEach
	void setUp() throws IOException {
		this.argvFile = tempDir.resolve("argv.bin");
		this.stubCli = writeStubCli();
		assertThat(LONG_PROMPT.length()).isGreaterThan(20_000);
	}

	@Test
	@DisplayName("sync: long appended prompt, MCP config path and plan mode reach the CLI exactly as exposed")
	void syncLaunchCommandEqualsProcessArgv() throws Exception {
		ClaudeSyncClient client = ClaudeClient.sync()
			.workingDirectory(tempDir)
			.claudePath(stubCli)
			.timeout(TIMEOUT)
			.appendSystemPrompt(LONG_PROMPT)
			.permissionMode(PermissionMode.PLAN)
			.mcpServer("remote", new McpServerConfig.McpHttpServerConfig("http://127.0.0.1:1/not-contacted"))
			.build();
		assertThat(client.launchCommand()).describedAs("before connect").isEmpty();
		List<String> received;
		try (client) {
			client.connect();
			received = awaitReceivedArgv();
			assertLaunchCommandMatches(client.launchCommand().orElseThrow(), received);
		}
		assertThat(client.launchCommand()).describedAs("after close").contains(received);
	}

	@Test
	@DisplayName("async: long appended prompt, MCP config path and plan mode reach the CLI exactly as exposed")
	void asyncLaunchCommandEqualsProcessArgv() throws Exception {
		ClaudeAsyncClient client = ClaudeClient.async()
			.workingDirectory(tempDir)
			.claudePath(stubCli)
			.timeout(TIMEOUT)
			.appendSystemPrompt(LONG_PROMPT)
			.permissionMode(PermissionMode.PLAN)
			.mcpServer("remote", new McpServerConfig.McpHttpServerConfig("http://127.0.0.1:1/not-contacted"))
			.build();
		assertThat(client.launchCommand()).describedAs("before connect").isEmpty();
		List<String> received;
		try {
			client.connect().block(TIMEOUT);
			received = awaitReceivedArgv();
			assertLaunchCommandMatches(client.launchCommand().orElseThrow(), received);
		}
		finally {
			client.close().block(TIMEOUT);
		}
		assertThat(client.launchCommand()).describedAs("after close").contains(received);
	}

	@Test
	@DisplayName("transport: empty until a launch is attempted")
	void transportEmptyBeforeLaunch() {
		try (StreamingTransport transport = new StreamingTransport(tempDir, TIMEOUT, stubCli)) {
			assertThat(transport.launchCommand()).isEmpty();
		}
	}

	private void assertLaunchCommandMatches(List<String> launchCommand, List<String> received) {
		assertThat(launchCommand).describedAs("launchCommand() versus the argv the CLI process received")
			.isEqualTo(received);
		assertThat(launchCommand.get(0)).isEqualTo(stubCli);
		assertThat(launchCommand).containsSubsequence("--input-format", "stream-json", "--output-format",
				"stream-json");
		assertThat(launchCommand).containsSubsequence("--append-system-prompt", LONG_PROMPT);
		assertThat(launchCommand).containsSubsequence("--permission-mode", "plan");
		int mcp = launchCommand.indexOf("--mcp-config");
		assertThat(mcp).describedAs("--mcp-config present").isPositive();
		assertThat(launchCommand.get(mcp + 1)).describedAs("the MCP config temp-file path the transport wrote")
			.endsWith(".json");
		assertThat(String.join(" ", launchCommand).length()).describedAs("command line exceeds a page")
			.isGreaterThan(4096);
		assertThatThrownBy(() -> launchCommand.add("--extra")).isInstanceOf(UnsupportedOperationException.class);
	}

	/**
	 * Writes a stand-in for the Claude CLI that records its own argv, NUL-separated,
	 * atomically (write then rename), and then consumes stdin until the SDK closes it.
	 */
	private String writeStubCli() throws IOException {
		Path stub = tempDir.resolve("claude-stub.sh");
		String script = """
				#!/bin/sh
				# Deterministic stand-in for the Claude CLI used by LaunchCommandTest.
				# Records $0 and every argument, NUL-separated; contacts nothing.
				for a in "$0" "$@"; do printf '%%s' "$a"; printf '\\000'; done > '%1$s.tmp'
				mv '%1$s.tmp' '%1$s'
				while IFS= read -r line; do :; done
				""".formatted(argvFile.toAbsolutePath());
		Files.writeString(stub, script, StandardCharsets.UTF_8);
		Files.setPosixFilePermissions(stub, PosixFilePermissions.fromString("rwxr-xr-x"));
		return stub.toAbsolutePath().toString();
	}

	private List<String> awaitReceivedArgv() throws Exception {
		long deadline = System.nanoTime() + TIMEOUT.toNanos();
		while (!Files.exists(argvFile) && System.nanoTime() < deadline) {
			Thread.sleep(25);
		}
		assertThat(argvFile).describedAs("argv recorded by the stub CLI within %s", TIMEOUT).exists();
		String raw = Files.readString(argvFile, StandardCharsets.UTF_8);
		List<String> args = new ArrayList<>();
		int start = 0;
		for (int i = 0; i < raw.length(); i++) {
			if (raw.charAt(i) == '\0') {
				args.add(raw.substring(start, i));
				start = i + 1;
			}
		}
		assertThat(start).describedAs("argv file ends with a NUL terminator").isEqualTo(raw.length());
		return args;
	}

}
