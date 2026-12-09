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

package io.github.markpollack.claude.agent.sdk.transport;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.github.markpollack.claude.agent.sdk.config.ClaudeCliDiscovery;
import io.github.markpollack.claude.agent.sdk.config.PermissionMode;
import io.github.markpollack.claude.agent.sdk.exceptions.ClaudeSDKException;
import io.github.markpollack.claude.agent.sdk.exceptions.SessionClosedException;
import io.github.markpollack.claude.agent.sdk.exceptions.TransportException;
import io.github.markpollack.claude.agent.sdk.mcp.McpServerConfig;
import io.github.markpollack.claude.agent.sdk.parsing.ControlMessageParser;
import io.github.markpollack.claude.agent.sdk.parsing.ParsedMessage;
import io.github.markpollack.claude.agent.sdk.types.control.ControlRequest;
import io.github.markpollack.claude.agent.sdk.types.control.ControlResponse;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Streaming transport for Claude CLI communication. Manages the subprocess lifecycle and
 * handles JSON message streaming via stdin/stdout.
 *
 * <p>
 * Key features:
 * </p>
 * <ul>
 * <li>Uses --input-format stream-json for sending messages to CLI</li>
 * <li>Uses --output-format stream-json for receiving messages</li>
 * <li>Uses --permission-prompt-tool stdio for hook/permission callbacks</li>
 * <li>Handles both regular messages and control requests</li>
 * <li>Thread-safe response writing with scheduler separation</li>
 * <li>Explicit state machine for lifecycle management</li>
 * <li>Reactive Sinks for message buffering with backpressure</li>
 * <li>Iterator-based API for non-reactive consumers</li>
 * </ul>
 *
 * @see ControlMessageParser
 * @see ControlRequest
 * @see ControlResponse
 */
public class StreamingTransport implements AutoCloseable {

	private static final Logger logger = LoggerFactory.getLogger(StreamingTransport.class);

	// ============================================================
	// State Machine Constants
	// ============================================================

	/** Transport is created but not connected */
	public static final int STATE_DISCONNECTED = 0;

	/** Connection in progress */
	public static final int STATE_CONNECTING = 1;

	/** Connected and ready for communication */
	public static final int STATE_CONNECTED = 2;

	/** Graceful shutdown in progress */
	public static final int STATE_CLOSING = 3;

	/** Fully closed */
	public static final int STATE_CLOSED = 4;

	// ============================================================
	// Configuration
	// ============================================================

	private final String claudeCommand;

	private final Path workingDirectory;

	private final Duration defaultTimeout;

	/** Parser is re-created per session to respect maxBufferSize from options. */
	private ControlMessageParser parser;

	private final ObjectMapper objectMapper;

	// ============================================================
	// State Management (Atomic State Machine)
	// ============================================================

	private final AtomicInteger state = new AtomicInteger(STATE_DISCONNECTED);

	private final AtomicReference<Throwable> sessionError = new AtomicReference<>();

	private final AtomicReference<String> sessionId = new AtomicReference<>();

	/** Flag for clean shutdown - volatile for visibility across threads (MCP pattern) */
	private volatile boolean isClosing = false;

	/**
	 * The exact command handed to {@link ProcessBuilder} by the latest session start,
	 * after any sudo wrapping. Immutable; {@code null} until a launch is attempted.
	 */
	private volatile List<String> launchCommand;

	/** Temp file for MCP config — written before session start, deleted on close. */
	private volatile Path mcpConfigFile;

	/** Stderr handler for the current session (may be null if using default logging). */
	private volatile StderrHandler currentStderrHandler;

	/** Tool permission callback for the current session (may be null). */
	private volatile ToolPermissionCallback currentToolPermissionCallback;

	// ============================================================
	// Scheduler Separation (from MCP SDK pattern)
	// ============================================================

	private final ExecutorService inboundExecutor;

    private final ExecutorService outboundExecutor;

    private final ExecutorService errorExecutor;

    private final Scheduler inboundScheduler;

	private final Scheduler outboundScheduler;

	private final Scheduler errorScheduler;

	// ============================================================
	// Reactive Sinks for Message Buffering
	// ============================================================

	private final Sinks.Many<ParsedMessage> inboundSink;

	private final Sinks.Many<String> outboundSink;

	private final Sinks.One<Map<String, Object>> serverInfoSink;

	// ============================================================
	// Resource Tracking (Disposable.Composite pattern)
	// ============================================================

	private final Disposable.Composite subscriptions = Disposables.composite();

	// ============================================================
	// Process Management
	// ============================================================

	private volatile Process process;

	private volatile BufferedWriter stdinWriter;

	private volatile BufferedReader stdoutReader;

	/**
	 * Receives every stdout line exactly as read, before it is trimmed, skipped or
	 * parsed.
	 */
	private volatile Consumer<String> rawLineListener;

	private volatile BufferedReader stderrReader;

	private volatile TransportByteObserver transportByteObserver;

	private volatile CountDownLatch readersFinished = new CountDownLatch(0);

    private static final Duration CLOSE_BUDGET = Duration.ofSeconds(7);

    private final String connectionId = UUID.randomUUID().toString();
    private final Object acquisitionLock = new Object();
    private final ConcurrentMap<Long, ProcessHandle> ownedProcesses = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, Optional<java.time.Instant>> processStartedAt = new ConcurrentHashMap<>();
    private final java.util.Set<String> cessationIssues = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean enumerationSucceeded = new AtomicBoolean(true);
    private final AtomicReference<CloseAttempt> closeAttempt = new AtomicReference<>();
    private volatile boolean setupInProgress;
    private volatile boolean stdoutAcquired;
    private volatile boolean stderrAcquired;
    private volatile boolean stdoutFinished = true;
    private volatile boolean stderrFinished = true;
    private volatile boolean stdoutEof;
    private volatile boolean stderrEof;
    private volatile boolean streamsClosed;

    private static final class CloseAttempt {
        final long started = System.nanoTime();
        final CountDownLatch finished = new CountDownLatch(1);
        long remainingNanos() {
            return Math.max(0, CLOSE_BUDGET.toNanos() - (System.nanoTime() - started));
        }
    }

	// Synchronization for stdin writes (belt-and-suspenders with outbound scheduler)
	private final Object stdinLock = new Object();

	// ============================================================
	// Constructors
	// ============================================================

	public StreamingTransport(Path workingDirectory) {
		this(workingDirectory, Duration.ofMinutes(10), null);
	}

	public StreamingTransport(Path workingDirectory, Duration defaultTimeout) {
		this(workingDirectory, defaultTimeout, null);
	}

	/**
	 * Creates a StreamingTransport for Claude CLI communication.
	 * @param workingDirectory the working directory for the CLI
	 * @param defaultTimeout default timeout for operations
	 * @param claudePath optional path to Claude CLI executable (auto-discovers if null)
	 * @throws IllegalArgumentException if workingDirectory or defaultTimeout is null
	 */
	public StreamingTransport(Path workingDirectory, Duration defaultTimeout, String claudePath) {
		// MCP SDK pattern: strict validation for required arguments
		if (workingDirectory == null) {
			throw new IllegalArgumentException("workingDirectory must not be null");
		}
		if (defaultTimeout == null) {
			throw new IllegalArgumentException("defaultTimeout must not be null");
		}
		this.workingDirectory = workingDirectory;
		this.defaultTimeout = defaultTimeout;
		this.claudeCommand = claudePath != null ? claudePath : discoverClaudePath();
		this.parser = new ControlMessageParser();
		this.objectMapper = new ObjectMapper();

        this.inboundExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "claude-inbound"));
        this.outboundExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "claude-outbound"));
        this.errorExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "claude-error"));
        this.inboundScheduler = Schedulers.fromExecutorService(inboundExecutor, "inbound");
        this.outboundScheduler = Schedulers.fromExecutorService(outboundExecutor, "outbound");
        this.errorScheduler = Schedulers.fromExecutorService(errorExecutor, "error");

		// Initialize sinks with backpressure
		// Use replay() to buffer messages for late subscribers in multi-turn
		// conversations
		// This ensures messages aren't lost between turns when there's no active
		// subscriber
		this.inboundSink = Sinks.many().replay().all();
		this.outboundSink = Sinks.many().unicast().onBackpressureBuffer();
		this.serverInfoSink = Sinks.one();
	}

	private String discoverClaudePath() {
		try {
			return ClaudeCliDiscovery.discoverClaudePath();
		}
		catch (Exception e) {
			logger.warn("Could not discover Claude CLI path, using 'claude'", e);
			return "claude";
		}
	}

	// ============================================================
	// State Machine Methods
	// ============================================================

	/**
	 * Gets the current state of the transport.
	 */
	public int getState() {
		return state.get();
	}

	/**
	 * Gets the state name for logging/debugging.
	 */
	public String getStateName() {
		return switch (state.get()) {
			case STATE_DISCONNECTED -> "DISCONNECTED";
			case STATE_CONNECTING -> "CONNECTING";
			case STATE_CONNECTED -> "CONNECTED";
			case STATE_CLOSING -> "CLOSING";
			case STATE_CLOSED -> "CLOSED";
			default -> "UNKNOWN";
		};
	}

	/**
	 * Attempts a state transition. Returns true if successful.
	 */
	private boolean transitionTo(int expectedState, int newState) {
		boolean success = state.compareAndSet(expectedState, newState);
		if (success) {
			logger.debug("State transition: {} -> {}", getStateName(expectedState), getStateName(newState));
		}
		return success;
	}

	private String getStateName(int stateValue) {
		return switch (stateValue) {
			case STATE_DISCONNECTED -> "DISCONNECTED";
			case STATE_CONNECTING -> "CONNECTING";
			case STATE_CONNECTED -> "CONNECTED";
			case STATE_CLOSING -> "CLOSING";
			case STATE_CLOSED -> "CLOSED";
			default -> "UNKNOWN";
		};
	}

	// ============================================================
	// Session Lifecycle
	// ============================================================

	/**
	 * Starts a bidirectional session with the Claude CLI.
	 * @param prompt the initial prompt
	 * @param options CLI options (will be modified for bidirectional mode)
	 * @param messageHandler handler for regular messages
	 * @param controlRequestHandler handler for control requests, returns response
	 * @throws ClaudeSDKException if the session fails to start
	 */
	public void startSession(String prompt, CLIOptions options, Consumer<ParsedMessage> messageHandler,
			ControlRequestHandler controlRequestHandler) throws ClaudeSDKException {
		startSession(prompt, options, messageHandler, controlRequestHandler, null);
	}

	/**
	 * Starts a bidirectional session with the Claude CLI.
	 * @param prompt the initial prompt
	 * @param options CLI options (will be modified for bidirectional mode)
	 * @param messageHandler handler for regular messages
	 * @param controlRequestHandler handler for control requests, returns response
	 * @param controlResponseHandler handler for control responses to our outgoing
	 * requests
	 * @throws ClaudeSDKException if the session fails to start
	 */
	public void startSession(String prompt, CLIOptions options, Consumer<ParsedMessage> messageHandler,
			ControlRequestHandler controlRequestHandler, Consumer<ControlResponse> controlResponseHandler)
			throws ClaudeSDKException {

		// State transition: DISCONNECTED -> CONNECTING
		if (!transitionTo(STATE_DISCONNECTED, STATE_CONNECTING)) {
			int currentState = state.get();
			if (currentState == STATE_CLOSED) {
				throw new IllegalStateException("Transport has been closed and cannot be reused");
			}
			throw new IllegalStateException("Cannot start session in state: " + getStateName());
		}

        setupInProgress = true;
		try {
            synchronized (acquisitionLock) {
            if (closeAttempt.get() != null) throw new TransportException("Transport closed during acquisition");
			// Create parser with buffer size from options (buffer overflow protection)
			this.parser = new ControlMessageParser(options.getEffectiveMaxBufferSize());

			// Store stderr handler for this session
			this.currentStderrHandler = options.getStderrHandler();
			this.rawLineListener = options.rawLineListener();
			this.transportByteObserver = options.transportByteObserver();

			// Store tool permission callback for this session
			this.currentToolPermissionCallback = options.getToolPermissionCallback();

			// Build command with bidirectional flags (no prompt - sent via stdin)
			List<String> command = buildStreamingCommand(options);

			// Wrap command with sudo if user is specified (Unix only)
			command = wrapCommandForUser(command, options.getUser());

			// The constructed command carries --system-prompt, --append-system-prompt,
			// --agents, --settings, --json-schema and --mcp-config values. MCP server
			// configuration routinely holds API tokens, so the full command line is a
			// credential and payload disclosure and belongs at DEBUG. INFO gets the
			// executable and the flag names only.
			logger.info("Starting bidirectional session: {} [{} args: {}]", command.get(0), command.size() - 1,
					command.stream().skip(1).filter(a -> a.startsWith("--")).collect(Collectors.joining(" ")));
			logger.debug("Bidirectional session command: {}", command);

			// Build environment variables with MCP-style safe filtering
			Map<String, String> env = buildProcessEnvironment(options);

			// Start process using ProcessBuilder. Keep the exact list it receives so
			// callers can record what was launched without reading the OS back.
			List<String> launched = Collections.unmodifiableList(new ArrayList<>(command));
			this.launchCommand = launched;
			ProcessBuilder pb = new ProcessBuilder(launched);
			pb.directory(workingDirectory.toFile());
			pb.environment().putAll(env);
            if (state.get() != STATE_CONNECTING || closeAttempt.get() != null) {
                throw new TransportException("Transport closed during acquisition");
            }
			process = pb.start();
            rememberProcess(process.toHandle());

			// Setup streams
			OutputStream stdin = process.getOutputStream();
			InputStream stdout = process.getInputStream();
			InputStream stderr = process.getErrorStream();
			if (transportByteObserver != null) {
				stdin = ObservedStreams.output(stdin, this::observeBytes);
				stdout = ObservedStreams.input(stdout, TransportByteObserver.Stream.STDOUT, this::observeBytes);
				stderr = ObservedStreams.input(stderr, TransportByteObserver.Stream.STDERR, this::observeBytes);
			}
			stdinWriter = new BufferedWriter(new OutputStreamWriter(stdin, StandardCharsets.UTF_8));
			stdoutReader = new BufferedReader(new InputStreamReader(stdout, StandardCharsets.UTF_8));
			stderrReader = new BufferedReader(new InputStreamReader(stderr, StandardCharsets.UTF_8));
            stdoutAcquired = true;
            stderrAcquired = true;
			readersFinished = new CountDownLatch(2);
            stdoutFinished = false;
            try {
                inboundScheduler.schedule(() -> processInboundMessages(messageHandler, controlRequestHandler, controlResponseHandler));
            }
            catch (RuntimeException e) {
                stdoutFinished = true;
                readersFinished.countDown();
                readersFinished.countDown();
                throw e;
            }
            stderrFinished = false;
            try { errorScheduler.schedule(this::readStderr); }
            catch (RuntimeException e) {
                stderrFinished = true;
                readersFinished.countDown();
                throw e;
            }

			// Start outbound message processing
			Disposable outboundDisposable = outboundSink.asFlux()
				.publishOn(outboundScheduler)
				.doOnNext(this::writeToStdin)
				.subscribe();
			subscriptions.add(outboundDisposable);

			// State transition: CONNECTING -> CONNECTED
			if (!transitionTo(STATE_CONNECTING, STATE_CONNECTED)) {
				throw new TransportException("Failed to complete connection - unexpected state change");
			}

			// Send initial prompt as JSON via stdin (if provided)
			// Prompt may be null if caller wants to send initialize request first
			if (prompt != null) {
				sendUserMessage(prompt, "default");
			}

            }
		}
		catch (Exception e) {
            state.compareAndSet(STATE_CONNECTING, STATE_DISCONNECTED);
            recordSessionError(e);
            setupInProgress = false;
            if (process != null || closeAttempt.get() != null) {
                close();
            }
			if (e instanceof ClaudeSDKException) {
				throw (ClaudeSDKException) e;
			}
			throw new TransportException("Failed to start bidirectional session", e);
		}
        finally { setupInProgress = false; }
	}

	/**
	 * Builds the command for bidirectional mode. In bidirectional mode, the prompt is
	 * sent via stdin as JSON, not as a command-line argument.
	 */
	List<String> buildStreamingCommand(CLIOptions options) {
		List<String> command = new ArrayList<>();
		command.add(claudeCommand);

		// Bidirectional mode flags (no --print, prompt sent via stdin)
		command.add("--input-format");
		command.add("stream-json");
		command.add("--output-format");
		command.add("stream-json");
		// NOTE: --permission-prompt-tool is NOT added unconditionally
		// This matches Python SDK behavior where it's only added if explicitly configured
		// Adding it unconditionally may affect how --allowedTools restrictions are
		// enforced
		command.add("--verbose");

		// Standard options
		if (options.getModel() != null) {
			command.add("--model");
			command.add(options.getModel());
		}

		// Use --system-prompt to set the system prompt (matching Python SDK behavior)
		// Note: --append-system-prompt adds to the default, --system-prompt replaces it
		if (options.getSystemPrompt() != null) {
			command.add("--system-prompt");
			command.add(options.getSystemPrompt());
		}

		// Handle --tools option (base set of tools) - added in Python SDK v0.1.10
		// null = don't add flag (use CLI defaults)
		// empty list = --tools "" (disable all built-in tools)
		// non-empty list = --tools "Read,Edit,Bash" (specific tools)
		if (options.getTools() != null) {
			command.add("--tools");
			if (options.getTools().isEmpty()) {
				command.add("");
			}
			else {
				command.add(String.join(",", options.getTools()));
			}
		}

		// Use --allowedTools (camelCase) to match Python SDK
		if (!options.getAllowedTools().isEmpty()) {
			command.add("--allowedTools");
			command.add(String.join(",", options.getAllowedTools()));
		}

		// Use --disallowedTools (camelCase) to match Python SDK
		if (!options.getDisallowedTools().isEmpty()) {
			command.add("--disallowedTools");
			command.add(String.join(",", options.getDisallowedTools()));
		}

		if (options.getPermissionMode() != null) {
			if (options.getPermissionMode() == PermissionMode.DANGEROUSLY_SKIP_PERMISSIONS) {
				// DANGEROUSLY_SKIP_PERMISSIONS uses a separate flag, not
				// --permission-mode
				command.add("--dangerously-skip-permissions");
			}
			else {
				command.add("--permission-mode");
				command.add(options.getPermissionMode().getValue());
			}
		}

		// Session resume options
		if (options.isContinueConversation()) {
			command.add("--continue");
		}

		if (options.getResume() != null && !options.getResume().trim().isEmpty()) {
			command.add("--resume");
			command.add(options.getResume());
		}

		// Session forking (creates new session ID when resuming)
		if (options.isForkSession()) {
			command.add("--fork-session");
		}

		// Partial message streaming support
		if (options.isIncludePartialMessages()) {
			command.add("--include-partial-messages");
		}

		// Forward subagent text and thinking into the message stream
		if (options.isForwardSubagentText()) {
			command.add("--forward-subagent-text");
		}

		// Emit hook lifecycle events into the message stream
		if (options.isIncludeHookEvents()) {
			command.add("--include-hook-events");
		}

		// Auto-compact window sizing (CLI-side conversation policy)
		if (options.getAutocompact() != null && !options.getAutocompact().isBlank()) {
			command.add("--autocompact");
			command.add(options.getAutocompact());
		}

		// Start with all customizations disabled
		if (options.isSafeMode()) {
			command.add("--safe-mode");
		}

		// Add agents JSON for multi-agent coordination (Task tool with subagents)
		if (options.getAgents() != null && !options.getAgents().trim().isEmpty()) {
			command.add("--agents");
			command.add(options.getAgents());
		}

		// Add max thinking tokens for extended thinking support
		if (options.getMaxThinkingTokens() != null) {
			command.add("--max-thinking-tokens");
			command.add(String.valueOf(options.getMaxThinkingTokens()));
		}

		// Add JSON schema for structured output support
		if (options.getJsonSchema() != null && !options.getJsonSchema().isEmpty()) {
			try {
				String schemaJson = objectMapper.writeValueAsString(options.getJsonSchema());
				command.add("--json-schema");
				command.add(schemaJson);
			}
			catch (JsonProcessingException e) {
				logger.warn("Failed to serialize JSON schema, skipping --json-schema flag", e);
			}
		}

		// Add MCP server configuration via temp file (avoids shell escaping issues)
		if (options.getMcpServers() != null && !options.getMcpServers().isEmpty()) {
			Path preparedConfig = null;
			try {
				Map<String, Object> serversForCli = buildMcpConfigForCli(options.getMcpServers());
				if (!serversForCli.isEmpty()) {
					String mcpConfigJson = objectMapper.writeValueAsString(Map.of("mcpServers", serversForCli));
					preparedConfig = Files.createTempFile("claude-mcp-", ".json");
					Files.writeString(preparedConfig, mcpConfigJson);
					// Publish ownership only after the complete configuration is written.
					this.mcpConfigFile = preparedConfig;
					command.add("--mcp-config");
					command.add(preparedConfig.toString());
					logger.debug("Wrote MCP config to temp file: {}", preparedConfig);
				}
			}
			catch (IOException e) {
				if (preparedConfig != null) {
					try {
						Files.deleteIfExists(preparedConfig);
					}
					catch (IOException | SecurityException cleanupFailure) {
						e.addSuppressed(cleanupFailure);
					}
				}
				// Requested configuration must never silently disappear before launch.
				throw new TransportException("Failed to prepare required MCP configuration", e);
			}
		}

		// Add max turns for budget control
		if (options.getMaxTurns() != null) {
			command.add("--max-turns");
			command.add(String.valueOf(options.getMaxTurns()));
		}

		// Add max budget USD for cost control
		if (options.getMaxBudgetUsd() != null) {
			command.add("--max-budget-usd");
			command.add(String.valueOf(options.getMaxBudgetUsd()));
		}

		// Add fallback model
		if (options.getFallbackModel() != null && !options.getFallbackModel().isEmpty()) {
			command.add("--fallback-model");
			command.add(options.getFallbackModel());
		}

		// Add append system prompt (uses preset mode with append)
		if (options.getAppendSystemPrompt() != null && !options.getAppendSystemPrompt().isEmpty()) {
			command.add("--append-system-prompt");
			command.add(options.getAppendSystemPrompt());
		}

		// ============================================================
		// Advanced options for full Python SDK parity
		// ============================================================

		// Add directories (repeated flag)
		if (options.getAddDirs() != null && !options.getAddDirs().isEmpty()) {
			for (var dir : options.getAddDirs()) {
				command.add("--add-dir");
				command.add(dir.toString());
			}
		}

		// Custom settings file
		if (options.getSettings() != null && !options.getSettings().isBlank()) {
			command.add("--settings");
			command.add(options.getSettings());
		}

		// Setting sources: unset sends no flag (CLI default loads user, project and local
		// settings); an explicit empty list sends "" so no filesystem settings load
		if (options.isSettingSourcesSet()) {
			command.add("--setting-sources");
			command.add(String.join(",", options.getSettingSources()));
		}

		// Permission prompt tool - matches Python SDK auto-detection pattern
		// Python SDK (client.py lines 68-69): Automatically sets
		// permission_prompt_tool_name="stdio"
		// when a can_use_tool callback is configured
		String permissionPromptTool = options.getPermissionPromptToolName();
		if (permissionPromptTool == null && options.getToolPermissionCallback() != null) {
			// Auto-detect: toolPermissionCallback requires --permission-prompt-tool stdio
			permissionPromptTool = "stdio";
			logger.debug("Auto-enabling --permission-prompt-tool stdio for toolPermissionCallback");
		}
		if (permissionPromptTool != null && !permissionPromptTool.isBlank()) {
			command.add("--permission-prompt-tool");
			command.add(permissionPromptTool);
		}

		// Plugins (repeated flag)
		if (options.getPlugins() != null && !options.getPlugins().isEmpty()) {
			for (var plugin : options.getPlugins()) {
				command.add("--plugin-dir");
				command.add(plugin.path().toString());
			}
		}

		// Extra args (arbitrary flags - MUST BE LAST before return)
		if (options.getExtraArgs() != null && !options.getExtraArgs().isEmpty()) {
			for (var entry : options.getExtraArgs().entrySet()) {
				String flag = entry.getKey();
				String value = entry.getValue();
				if (value == null) {
					// Boolean flag (no value)
					command.add("--" + flag);
				}
				else {
					// Flag with value
					command.add("--" + flag);
					command.add(value);
				}
			}
		}

		return command;
	}

	/**
	 * Builds the MCP config map for CLI serialization. SDK servers have their instances
	 * stripped (not serializable); only type and name are passed.
	 * @param mcpServers the MCP server configuration map
	 * @return map suitable for JSON serialization to CLI
	 */
	private Map<String, Object> buildMcpConfigForCli(Map<String, McpServerConfig> mcpServers) {
		Map<String, Object> serversForCli = new LinkedHashMap<>();
		for (Map.Entry<String, McpServerConfig> entry : mcpServers.entrySet()) {
			McpServerConfig config = entry.getValue();
			if (config instanceof McpServerConfig.McpSdkServerConfig sdk) {
				// SDK servers: pass type and name only, NOT the instance
				serversForCli.put(entry.getKey(), Map.of("type", "sdk", "name", sdk.name()));
			}
			else {
				// External servers (stdio, sse, http): pass as-is
				serversForCli.put(entry.getKey(), config);
			}
		}
		return serversForCli;
	}

	/**
	 * Safe inherited environment variables (MCP SDK pattern). These are the only system
	 * env vars that are inherited by default for security.
	 */
	private static final List<String> SAFE_INHERITED_ENV_VARS_UNIX = List.of("HOME", "LOGNAME", "PATH", "SHELL", "TERM",
			"USER", "LANG", "LC_ALL", "LC_CTYPE");

	private static final List<String> SAFE_INHERITED_ENV_VARS_WINDOWS = List.of("APPDATA", "HOMEDRIVE", "HOMEPATH",
			"LOCALAPPDATA", "PATH", "PROCESSOR_ARCHITECTURE", "SYSTEMDRIVE", "SYSTEMROOT", "TEMP", "USERNAME",
			"USERPROFILE");

	/**
	 * Builds the process environment with MCP-style safe filtering. Follows the MCP SDK
	 * pattern: whitelist safe vars, filter shell functions, add SDK identity, merge user
	 * vars.
	 * @param options CLI options that may contain user-provided env vars
	 * @return environment map for process execution
	 */
	private Map<String, String> buildProcessEnvironment(CLIOptions options) {
		Map<String, String> env = new HashMap<>();

		// 1. Start with safe inherited vars (whitelist approach, MCP pattern)
		List<String> safeVars = System.getProperty("os.name").toLowerCase().contains("win")
				? SAFE_INHERITED_ENV_VARS_WINDOWS : SAFE_INHERITED_ENV_VARS_UNIX;

		for (String key : safeVars) {
			String value = System.getenv(key);
			// Exclude shell functions (start with '()') for security
			if (value != null && !value.startsWith("()")) {
				env.put(key, value);
			}
		}

		// 2. Always pass API key if available
		String apiKey = System.getenv("ANTHROPIC_API_KEY");
		if (apiKey != null) {
			env.put("ANTHROPIC_API_KEY", apiKey);
		}

		// 3. SDK identification
		env.put("CLAUDE_CODE_ENTRYPOINT", "sdk-java");
		env.put("CLAUDE_AGENT_SDK_JAVA_VERSION", getClass().getPackage().getImplementationVersion() != null
				? getClass().getPackage().getImplementationVersion() : "dev");

		// 4. User-provided env vars override (last wins)
		if (options.getEnv() != null && !options.getEnv().isEmpty()) {
			env.putAll(options.getEnv());
		}

		return env;
	}

	/**
	 * Wraps a command with sudo for user switching (Unix only). On Windows, user
	 * switching is not supported and a warning is logged.
	 * @param command the original command
	 * @param user the Unix user to run as (null or blank to skip)
	 * @return the wrapped command, or original if no wrapping needed
	 */
	private List<String> wrapCommandForUser(List<String> command, String user) {
		if (user == null || user.isBlank()) {
			return command;
		}

		// Check if running on Unix
		if (!System.getProperty("os.name").toLowerCase().contains("win")) {
			List<String> wrapped = new ArrayList<>();
			wrapped.add("sudo");
			wrapped.add("-u");
			wrapped.add(user);
			wrapped.addAll(command);
			logger.info("Wrapping command for user '{}' with sudo", user);
			return wrapped;
		}

		logger.warn("User switching not supported on Windows, ignoring user: {}", user);
		return command;
	}

	// ============================================================
	// Message Processing
	// ============================================================

	/**
	 * Processes inbound messages from stdout, dispatching to appropriate handlers.
	 */
	private void processInboundMessages(Consumer<ParsedMessage> messageHandler,
			ControlRequestHandler controlRequestHandler, Consumer<ControlResponse> controlResponseHandler) {
		try {
			String line;
			// Use isClosing flag for clean shutdown (MCP pattern)
			logger.debug("Starting message processing loop, isClosing={}", isClosing);
			while ((line = readLine(stdoutReader, true)) != null) {
				if (isClosing) {
					// Capture remaining bytes while closing, without dispatching more
					// protocol work.
					continue;
				}
				Consumer<String> rawListener = rawLineListener;
				if (rawListener != null) {
					try {
						rawListener.accept(line);
					}
					catch (RuntimeException e) {
						logger.warn("Raw line listener failed (continuing): {}", e.getMessage());
					}
				}
				line = line.trim();
				if (line.isEmpty()) {
					continue;
				}

				try {
					ParsedMessage parsed = parser.parse(line);

					// Skip unrecognized message types (forward-compatibility)
					if (parsed == null) {
						continue;
					}

					// Emit to sink for reactive consumers
					Sinks.EmitResult emitResult = inboundSink.tryEmitNext(parsed);
					if (!emitResult.isSuccess()) {
						if (!isClosing) {
							logger.error("Failed to emit inbound message: result={}", emitResult);
						}
						break;
					}

					if (parsed.isControlRequest()) {
						// Handle control request from CLI (hooks, can_use_tool, etc.)
						ControlRequest request = parsed.asControlRequest();
						logger.debug("Received control request: type={}, requestId={}",
								request.request() != null ? request.request().subtype() : "null", request.requestId());

						// Get response from handler
						ControlResponse response = controlRequestHandler.handle(request);

						// Send response back to CLI via outbound sink
						sendResponse(response);
					}
					else if (parsed.isControlResponse()) {
						// Handle control response to our outgoing request
						ControlResponse response = parsed.asControlResponse();
						String requestId = response.response() != null ? response.response().requestId() : null;
						String subtype = response.response() != null ? response.response().subtype() : null;
						logger.debug("Received control response: requestId={}, subtype={}", requestId, subtype);

						// Route to response handler if provided
						if (controlResponseHandler != null) {
							controlResponseHandler.accept(response);
						}
					}
					else {
						// Regular message - pass to handler
						messageHandler.accept(parsed);
					}
				}
				catch (Exception e) {
					if (!isClosing) {
						logger.error("Failed to process message (continuing): {}",
								line.substring(0, Math.min(200, line.length())), e);
					}
				}
			}

			// Log why loop ended
			if (isClosing) {
				logger.debug("Message processing loop ended: isClosing=true");
			}
			else if (process != null && !process.isAlive()) {
				logger.debug("Message processing loop ended: process exited with code {}", process.exitValue());
			}
			else {
				logger.debug("Message processing loop ended: stdout closed");
			}
		}
		catch (IOException e) {
			if (!isClosing || transportByteObserver != null) {
				recordSessionError(e);
				logger.error("Error reading from stdout", e);
			}
		}
		finally {
			logger.debug("processInboundMessages finally block, setting isClosing=true");
			isClosing = true;
			inboundSink.tryEmitComplete();
			// Signal the message handler that the session has ended so iterators
			// stop polling immediately, rather than waiting for close() to be called.
			try {
				messageHandler.accept(ParsedMessage.EndOfStream.INSTANCE);
			}
			catch (Exception e) {
				logger.debug("Error signaling session end to message handler", e);
			}
            finally {
                stdoutFinished = true;
                readersFinished.countDown();
            }
		}
	}

	/**
	 * Writes a message directly to stdin. Called on the outbound scheduler.
	 */
	private void writeToStdin(String message) {
		synchronized (stdinLock) {
			try {
				if (stdinWriter == null || isClosing) {
					logger.debug("Dropping message - transport closing or closed");
					return;
				}

				stdinWriter.write(message);
				stdinWriter.newLine();
				stdinWriter.flush();
			}
			catch (IOException e) {
				logger.error("Error writing to stdin", e);
				recordSessionError(e);
			}
		}
	}

	/**
	 * Reads and logs stderr output.
	 */
	private void readStderr() {
		try {
			String line;
			while ((line = readLine(stderrReader, false)) != null) {
				if (isClosing) {
					continue;
				}
				// Use custom handler if provided, otherwise log at warn level
				if (currentStderrHandler != null) {
					currentStderrHandler.handle(line);
				}
				else {
					logger.warn("CLI stderr: {}", line);
				}
			}
		}
		catch (IOException e) {
			if (transportByteObserver != null) {
				recordSessionError(e);
			}
			if (!isClosing) {
				logger.debug("Error reading stderr", e);
			}
		}
		finally {
            stderrFinished = true;
			readersFinished.countDown();
		}
	}

    private String readLine(BufferedReader reader, boolean stdout) throws IOException {
        String line = reader.readLine();
        if (line == null) {
            if (stdout) stdoutEof = true;
            else stderrEof = true;
        }
        return line;
    }

	private void recordSessionError(Throwable error) {
		if (transportByteObserver == null) {
			sessionError.set(error);
		}
		else {
			sessionError.compareAndSet(null, error);
		}
	}

	private void observeBytes(TransportByteObserver.Stream stream, byte[] bytes) throws IOException {
		try {
			transportByteObserver.onBytes(stream, bytes);
		}
		catch (IOException | RuntimeException failure) {
			IOException error = new IOException("Byte observer failed for " + stream, failure);
			// Retain capture errors even during close, before the I/O loop handles them.
			sessionError.compareAndSet(null, error);
			throw error;
		}
	}

	private boolean awaitObservedReaders(long timeoutNanos) throws InterruptedException {
		return transportByteObserver == null || readersFinished.await(Math.max(0, timeoutNanos), TimeUnit.NANOSECONDS);
	}

	// ============================================================
	// Message Sending
	// ============================================================

	/**
	 * Sends a user message to the CLI via stdin.
	 * @param content the message content
	 * @param sid the session ID (use "default" for initial session)
	 * @throws ClaudeSDKException if sending fails
	 */
	public void sendUserMessage(String content, String sid) throws ClaudeSDKException {
		assertConnected();

		Map<String, Object> message = new HashMap<>();
		message.put("type", "user");
		message.put("session_id", sid != null ? sid : "default");

		Map<String, Object> innerMessage = new HashMap<>();
		innerMessage.put("role", "user");
		innerMessage.put("content", content);
		message.put("message", innerMessage);

		try {
			String json = objectMapper.writeValueAsString(message);
			logger.debug("Sending user message: {}", json);

			// Emit to outbound sink for async processing
			Sinks.EmitResult result = outboundSink.tryEmitNext(json);
			if (result.isFailure()) {
				throw new TransportException("Failed to queue user message: " + result);
			}
		}
		catch (IOException e) {
			throw new TransportException("Failed to serialize user message", e);
		}
	}

	/**
	 * Sends a control response back to the CLI via stdin.
	 * @param response the response to send
	 * @throws ClaudeSDKException if sending fails
	 */
	public void sendResponse(ControlResponse response) throws ClaudeSDKException {
		assertConnected();

		try {
			String json = objectMapper.writeValueAsString(response);
			logger.debug("Sending control response: {}", json);

			Sinks.EmitResult result = outboundSink.tryEmitNext(json);
			if (result.isFailure()) {
				throw new TransportException("Failed to queue control response: " + result);
			}
		}
		catch (IOException e) {
			throw new TransportException("Failed to serialize control response", e);
		}
	}

	/**
	 * Sends a raw message to the CLI via stdin.
	 * @param message the message JSON to send
	 * @throws ClaudeSDKException if sending fails
	 */
	public void sendMessage(String message) throws ClaudeSDKException {
		assertConnected();

		logger.debug("Sending message: {}", message);
		Sinks.EmitResult result = outboundSink.tryEmitNext(message);
		if (result.isFailure()) {
			throw new TransportException("Failed to queue message: " + result);
		}
	}

	private void assertConnected() {
		int currentState = state.get();
		if (currentState != STATE_CONNECTED) {
			if (currentState == STATE_CLOSED || currentState == STATE_CLOSING) {
				throw new SessionClosedException("Transport is closed");
			}
			throw new IllegalStateException("Transport not connected. State: " + getStateName());
		}
	}

	// ============================================================
	// Reactive API
	// ============================================================

	/**
	 * Returns a Flux of all inbound messages. This is the reactive API for message
	 * consumption.
	 */
	public Flux<ParsedMessage> receiveMessages() {
		return inboundSink.asFlux();
	}

	/**
	 * Returns the inbound message Flux. Alias for {@link #receiveMessages()} for
	 * consistency with internal naming.
	 * @return Flux of parsed messages from the CLI
	 */
	public Flux<ParsedMessage> getInboundFlux() {
		return inboundSink.asFlux();
	}

	/**
	 * Returns a Mono that completes when the server info is received.
	 */
	public Mono<Map<String, Object>> getServerInfo() {
		return serverInfoSink.asMono();
	}

	// ============================================================
	// Iterator API (Critical - not in MCP/ACP)
	// ============================================================

	/**
	 * Returns an iterator over inbound messages. This enables non-reactive consumers to
	 * process messages using standard Iterator/Iterable patterns.
	 *
	 * <p>
	 * Usage:
	 * </p>
	 *
	 * <pre>{@code
	 * try (StreamingTransport transport = new StreamingTransport(...)) {
	 *     transport.startSession(...);
	 *     for (ParsedMessage message : transport.messageIterable()) {
	 *         handleMessage(message);
	 *     }
	 * }
	 * }</pre>
	 */
	public Iterator<ParsedMessage> messageIterator() {
		return inboundSink.asFlux().toIterable().iterator();
	}

	/**
	 * Returns an iterable over inbound messages for use with for-each loops.
	 */
	public Iterable<ParsedMessage> messageIterable() {
		return inboundSink.asFlux().toIterable();
	}

	// ============================================================
	// Status and Lifecycle
	// ============================================================

	/**
	 * Waits for the session to complete.
	 * @param timeout maximum time to wait
	 * @return true if completed within timeout, false otherwise
	 * @throws ClaudeSDKException if the session failed with an error
	 */
	public boolean waitForCompletion(Duration timeout) throws ClaudeSDKException {
		if (process == null) {
			return true;
		}

		try {
			long started = System.nanoTime();
			boolean completed = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
			if (completed) {
				completed = awaitObservedReaders(timeout.toNanos() - (System.nanoTime() - started));
			}

			if (completed) {
				int exitCode = process.exitValue();
				if (exitCode != 0) {
					throw TransportException.withExitCode("CLI process failed", exitCode);
				}
			}

			Throwable err = sessionError.get();
			if (err != null) {
				throw new TransportException("Session error", err);
			}

			return completed;
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new TransportException("Wait interrupted", e);
		}
	}

	/**
	 * Checks if the session is currently running.
	 */
	public boolean isRunning() {
		return state.get() == STATE_CONNECTED && process != null && process.isAlive();
	}

	/**
	 * Gets any error that occurred during the session.
	 */
	public Throwable getSessionError() {
		return sessionError.get();
	}

	/**
	 * Gets the session ID if assigned.
	 */
	public String getSessionId() {
		return sessionId.get();
	}

	/**
	 * Interrupts the current session.
	 */
	public void interrupt() {
		if (state.get() == STATE_CONNECTED) {
			transitionTo(STATE_CONNECTED, STATE_CLOSING);
		}
		if (process != null) {
            rememberDescendants();
			process.destroy();
		}
	}

	// ============================================================
	// Graceful Shutdown (from MCP SDK pattern)
	// ============================================================

	/**
	 * Initiates graceful shutdown. Returns a Mono that completes when shutdown is done.
	 */
    public Mono<Void> closeGracefully() {
        return Mono.<Void>fromRunnable(this::close).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Starts one close attempt and waits at most its original seven-second allowance.
     * Subsequent calls do not restart the allowance. Consult {@link #resourceSnapshot()}
     * for positively observed cessation; return alone is not proof. Cleanup retains
     * ownership and may finish later if an uncooperative callback or I/O operation returns.
     */
    @Override
    public void close() {
        CloseAttempt attempt = closeAttempt.get();
        if (attempt == null) {
            CloseAttempt candidate = new CloseAttempt();
            if (closeAttempt.compareAndSet(null, candidate)) {
                isClosing = true;
                state.set(STATE_CLOSING);
                Thread worker = new Thread(() -> closeOwnedResources(candidate), "claude-close-" + connectionId);
                worker.setDaemon(true);
                worker.start();
                attempt = candidate;
            }
            else attempt = closeAttempt.get();
        }
        boolean interrupted = false;
        while (attempt.finished.getCount() != 0 && attempt.remainingNanos() > 0) {
            try { attempt.finished.await(attempt.remainingNanos(), TimeUnit.NANOSECONDS); }
            catch (InterruptedException e) { interrupted = true; }
        }
        if (attempt.finished.getCount() != 0) {
            cessationIssues.add("Close allowance expired with cleanup still running");
            sessionError.compareAndSet(null, new IOException("Transport cleanup allowance expired"));
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void closeOwnedResources(CloseAttempt attempt) {
        try {
            synchronized (acquisitionLock) {
                // Freeze acquisition before terminating processes. No callback or sink
                // completion is allowed to prevent targeted process teardown.
                destroyProcessTree(attempt);
                try { readersFinished.await(attempt.remainingNanos(), TimeUnit.NANOSECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                inboundScheduler.dispose();
                outboundScheduler.dispose();
                errorScheduler.dispose();
                subscriptions.dispose();
                closeStreams();
                cleanupMcpConfig();
                inboundSink.tryEmitComplete();
                outboundSink.tryEmitComplete();
                awaitExecutor(inboundExecutor, attempt);
                awaitExecutor(outboundExecutor, attempt);
                awaitExecutor(errorExecutor, attempt);
                state.set(STATE_CLOSED);
            }
        }
        catch (RuntimeException e) {
            cessationIssues.add("Cleanup failed: " + e.getClass().getSimpleName());
            sessionError.compareAndSet(null, e);
        }
        finally { attempt.finished.countDown(); }
    }

    private void awaitExecutor(ExecutorService executor, CloseAttempt attempt) {
        try { executor.awaitTermination(attempt.remainingNanos(), TimeUnit.NANOSECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void rememberProcess(ProcessHandle handle) {
        processStartedAt.computeIfAbsent(handle.pid(), pid -> {
            try { return handle.info().startInstant(); }
            catch (RuntimeException e) { return Optional.empty(); }
        });
        ownedProcesses.putIfAbsent(handle.pid(), handle);
    }

    private void rememberDescendants() {
        // Retained handles survive root exit/reparenting. Discovery is an observation,
        // not a claim of OS containment or of detecting already-detached processes.
        for (ProcessHandle owner : List.copyOf(ownedProcesses.values())) {
            try (var descendants = owner.descendants()) {
                descendants.forEach(this::rememberProcess);
            }
            catch (RuntimeException e) {
                enumerationSucceeded.set(false);
                cessationIssues.add("Process enumeration failed: " + e.getClass().getSimpleName());
            }
        }
    }

    private void destroyProcessTree(CloseAttempt attempt) {
        if (process == null) return;
        rememberDescendants();
        // Descendants first, with their handles retained before the root can disappear.
        signalProcesses(false, false);
        long graceEnd = System.nanoTime() + Math.min(TimeUnit.MILLISECONDS.toNanos(250), attempt.remainingNanos());
        while (System.nanoTime() < graceEnd && anyProcessAlive(false)) sleepBriefly();
        rememberDescendants();
        signalProcesses(true, false);
        signalProcesses(false, true);
        long rootGraceEnd = System.nanoTime() + Math.min(TimeUnit.MILLISECONDS.toNanos(250), attempt.remainingNanos());
        while (System.nanoTime() < rootGraceEnd && anyProcessAlive(true)) sleepBriefly();
        rememberDescendants();
        signalProcesses(true, false);
        signalProcesses(true, true);
        long exitEnd = System.nanoTime() + Math.min(TimeUnit.SECONDS.toNanos(2), attempt.remainingNanos());
        while (System.nanoTime() < exitEnd && anyProcessAlive(null)) sleepBriefly();
        if (anyProcessAlive(null)) cessationIssues.add("Observed process exit remains unconfirmed after escalation");
    }

    private void signalProcesses(boolean force, boolean root) {
        for (ProcessHandle handle : List.copyOf(ownedProcesses.values())) {
            if ((process != null && handle.pid() == process.pid()) != root) continue;
            try {
                if (handle.isAlive()) {
                    if (force) handle.destroyForcibly();
                    else handle.destroy();
                }
            }
            catch (RuntimeException e) { cessationIssues.add("Process signal failed for pid " + handle.pid()); }
        }
    }

    private boolean anyProcessAlive(Boolean root) {
        return ownedProcesses.values().stream().filter(p -> root == null || ((p.pid() == process.pid()) == root))
                .anyMatch(p -> processState(p) != TransportResourceSnapshot.ProcessState.EXITED);
    }

    private void sleepBriefly() {
        try { Thread.sleep(10); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private TransportResourceSnapshot.ProcessState processState(ProcessHandle handle) {
        try { return handle.isAlive() ? TransportResourceSnapshot.ProcessState.ALIVE : TransportResourceSnapshot.ProcessState.EXITED; }
        catch (RuntimeException e) { return TransportResourceSnapshot.ProcessState.UNKNOWN; }
    }

	/**
	 * Returns the exact command this transport handed to {@link ProcessBuilder} for its
	 * latest launch: the executable followed by every argument, after any sudo wrapping,
	 * including the path of the MCP configuration file it wrote. The value stays
	 * available after the session closes (the MCP file itself is deleted on close).
	 * <p>
	 * Like the process command line, it carries system prompts, settings and schemas
	 * inline, so treat it as sensitive.
	 * @return the immutable launch command, or empty if no launch has been attempted
	 */
	public Optional<List<String>> launchCommand() {
		return Optional.ofNullable(launchCommand);
	}

    /**
     * Observes owned resources without initiating cleanup or waiting for callbacks.
     * @return a detached immutable snapshot; see its inventory-scope limitations
     */
    public TransportResourceSnapshot resourceSnapshot() {
        rememberDescendants();
        List<TransportResourceSnapshot.OwnedProcess> inventory = ownedProcesses.values().stream().map(p -> {
            Optional<java.time.Instant> started = processStartedAt.getOrDefault(p.pid(), Optional.empty());
            return new TransportResourceSnapshot.OwnedProcess(p.pid(), started, process != null && p.pid() == process.pid(), processState(p));
        }).sorted(Comparator.comparingLong(TransportResourceSnapshot.OwnedProcess::pid)).toList();
        CloseAttempt attempt = closeAttempt.get();
        return new TransportResourceSnapshot(connectionId, setupInProgress, attempt != null,
                attempt != null && attempt.finished.getCount() == 0, CLOSE_BUDGET, inventory,
                enumerationSucceeded.get(),
                new TransportResourceSnapshot.StreamStatus(stdoutAcquired, stdoutFinished, stdoutEof),
                new TransportResourceSnapshot.StreamStatus(stderrAcquired, stderrFinished, stderrEof),
                inboundExecutor.isTerminated() && outboundExecutor.isTerminated() && errorExecutor.isTerminated(),
                streamsClosed, mcpConfigFile == null, cessationIssues.stream().sorted().toList());
    }

    private void closeStreams() {
        boolean stdinClosed = closeQuietly(stdinWriter);
        boolean stdoutClosed = closeQuietly(stdoutReader);
        boolean stderrClosed = closeQuietly(stderrReader);
        streamsClosed = stdinClosed && stdoutClosed && stderrClosed;
    }

    private boolean closeQuietly(Closeable closeable) {
        if (closeable == null) return true;
        try { closeable.close(); return true; }
        catch (IOException | RuntimeException e) {
            cessationIssues.add("Stream close failed: " + e.getClass().getSimpleName());
            sessionError.compareAndSet(null, e);
            return false;
        }
    }

    private void cleanupMcpConfig() {
        if (mcpConfigFile == null) return;
        try { Files.deleteIfExists(mcpConfigFile); mcpConfigFile = null; }
        catch (IOException | RuntimeException e) {
            cessationIssues.add("MCP configuration cleanup failed: " + e.getClass().getSimpleName());
            sessionError.compareAndSet(null, e);
        }
    }

	// ============================================================
	// Functional Interface
	// ============================================================

	/**
	 * Functional interface for handling control requests.
	 */
	@FunctionalInterface
	public interface ControlRequestHandler {

		/**
		 * Handles a control request and returns a response.
		 * @param request the control request from CLI
		 * @return the response to send back
		 */
		ControlResponse handle(ControlRequest request);

	}

	// ============================================================
	// Tool Permission Support
	// ============================================================

	/**
	 * Returns the tool permission callback for this session, if configured.
	 * @return the callback, or null if not configured
	 */
	public ToolPermissionCallback getToolPermissionCallback() {
		return currentToolPermissionCallback;
	}

	/**
	 * Handles a can_use_tool request using the configured callback. This is a convenience
	 * method for ControlRequestHandler implementations.
	 * @param requestId the control request ID
	 * @param request the can_use_tool request payload
	 * @return the control response to send back to CLI
	 */
	public ControlResponse handleCanUseTool(String requestId, ControlRequest.CanUseToolRequest request) {
		if (currentToolPermissionCallback == null) {
			// No callback configured - allow by default
			return ControlResponse.success(requestId, Map.of("decision", "allow"));
		}

		// Create context from request
		ToolPermissionCallback.ToolPermissionContext context = ToolPermissionCallback.ToolPermissionContext
			.of(request.permissionSuggestions(), request.blockedPath());

		try {
			// Invoke callback (synchronously for now, could be enhanced to async)
			ToolPermissionCallback.ToolPermissionResult result = currentToolPermissionCallback
				.canUseTool(request.toolName(), request.input(), context)
				.get(); // Block for result

			// Convert result to response format
			if (result instanceof ToolPermissionCallback.ToolPermissionResult.Allow allow) {
				if (allow.updatedInput() != null) {
					return ControlResponse.success(requestId,
							Map.of("decision", "allow", "updated_input", allow.updatedInput()));
				}
				return ControlResponse.success(requestId, Map.of("decision", "allow"));
			}
			else if (result instanceof ToolPermissionCallback.ToolPermissionResult.Deny deny) {
				Map<String, Object> response = new java.util.HashMap<>();
				response.put("decision", "deny");
				response.put("reason", deny.reason());
				if (deny.interrupt()) {
					response.put("interrupt", true);
				}
				return ControlResponse.success(requestId, response);
			}

			// Should never reach here due to sealed interface
			return ControlResponse.error(requestId, "Unknown permission result type");

		}
		catch (Exception e) {
			logger.error("Error in tool permission callback", e);
			return ControlResponse.error(requestId, "Permission callback error: " + e.getMessage());
		}
	}

}
