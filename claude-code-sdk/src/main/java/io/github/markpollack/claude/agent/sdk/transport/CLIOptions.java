/*
 * Copyright 2024 Mark Pollack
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

import io.github.markpollack.claude.agent.sdk.config.OutputFormat;
import io.github.markpollack.claude.agent.sdk.config.PermissionMode;
import io.github.markpollack.claude.agent.sdk.config.PluginConfig;
import io.github.markpollack.claude.agent.sdk.mcp.McpServerConfig;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Configuration options for Claude CLI commands. Corresponds to ClaudeAgentOptions in
 * Python SDK.
 */
public record CLIOptions(String model, String systemPrompt, Integer maxTokens, Integer maxThinkingTokens,
		Duration timeout, List<String> tools, List<String> allowedTools, List<String> disallowedTools,
		PermissionMode permissionMode, boolean interactive, OutputFormat outputFormat, List<String> settingSources,
		String agents, boolean forkSession, boolean includePartialMessages, Map<String, Object> jsonSchema,
		Map<String, McpServerConfig> mcpServers, Integer maxTurns, Double maxBudgetUsd, String fallbackModel,
		String appendSystemPrompt,
		// Session resume options
		boolean continueConversation, String resume,
		// Advanced options for full Python SDK parity
		List<Path> addDirs, String settings, String permissionPromptToolName, Map<String, String> extraArgs,
		List<PluginConfig> plugins, Map<String, String> env, Integer maxBufferSize, String user,
		StderrHandler stderrHandler, ToolPermissionCallback toolPermissionCallback,
		// Stream content options
		boolean forwardSubagentText, boolean includeHookEvents, Consumer<String> rawLineListener,
		// CLI-side conversation and posture policy
		String autocompact, boolean safeMode, TransportByteObserver transportByteObserver) {

	/** Default maximum buffer size for JSON parsing (1MB). */
	public static final int DEFAULT_MAX_BUFFER_SIZE = 1024 * 1024;

	// ============================================================
	// Model ID Constants
	// ============================================================

	/** Claude Haiku 4.5 - Fast and cost-effective model. */
	public static final String MODEL_HAIKU = "claude-haiku-4-5-20251001";

	/** Claude Sonnet 4.5 - Balanced performance model. */
	public static final String MODEL_SONNET = "claude-sonnet-4-5-20250929";

	/** Claude Opus 4.5 - Most capable model. */
	public static final String MODEL_OPUS = "claude-opus-4-5-20251101";

	public CLIOptions {
		// Validation
		if (timeout == null) {
			timeout = Duration.ofMinutes(2);
		}
		// tools can be null (don't add --tools flag), empty list (--tools ""), or list of
		// tool names
		if (allowedTools == null) {
			allowedTools = List.of();
		}
		if (disallowedTools == null) {
			disallowedTools = List.of();
		}
		if (permissionMode == null) {
			permissionMode = PermissionMode.DEFAULT;
		}
		if (outputFormat == null) {
			outputFormat = OutputFormat.JSON; // Default to JSON for non-reactive
		}
		// settingSources can be null (unset: no --setting-sources flag, so the CLI loads its
		// default user, project and local settings), an empty list (--setting-sources "":
		// no filesystem settings, so the workspace CLAUDE.md is ignored), or a list of
		// sources
		if (mcpServers == null) {
			mcpServers = Map.of();
		}
		// Advanced options defaults
		if (addDirs == null) {
			addDirs = List.of();
		}
		if (extraArgs == null) {
			extraArgs = Map.of();
		}
		if (plugins == null) {
			plugins = List.of();
		}
		if (env == null) {
			env = Map.of();
		}
	}

	public static Builder builder() {
		return new Builder();
	}

	public static CLIOptions defaultOptions() {
		return new CLIOptions(null, null, null, null, Duration.ofMinutes(2), null, List.of(), List.of(),
				PermissionMode.DANGEROUSLY_SKIP_PERMISSIONS, false, OutputFormat.JSON, null, null, false, false,
				null, Map.of(), null, null, null, null, false, null, List.of(), null, null, Map.of(), List.of(),
				Map.of(), null, null, null, null, false, false, null, null, false, null);
	}

	// Convenience getters
	public Duration getTimeout() {
		return timeout;
	}

	public String getModel() {
		return model;
	}

	public String getSystemPrompt() {
		return systemPrompt;
	}

	public Integer getMaxTokens() {
		return maxTokens;
	}

	public Integer getMaxThinkingTokens() {
		return maxThinkingTokens;
	}

	public List<String> getTools() {
		return tools;
	}

	public List<String> getAllowedTools() {
		return allowedTools;
	}

	public List<String> getDisallowedTools() {
		return disallowedTools;
	}

	public PermissionMode getPermissionMode() {
		return permissionMode;
	}

	public boolean isInteractive() {
		return interactive;
	}

	public OutputFormat getOutputFormat() {
		return outputFormat;
	}

	/**
	 * Returns the setting sources the CLI should load.
	 * @return null when unset, in which case the CLI loads its default user, project and
	 * local settings; an empty list when explicitly set to load none; otherwise the
	 * sources
	 * @see #isSettingSourcesSet()
	 */
	public List<String> getSettingSources() {
		return settingSources;
	}

	/**
	 * Returns whether setting sources were set explicitly. When they were not, no
	 * {@code --setting-sources} flag is sent and the CLI's default applies.
	 * @return true if setting sources were set, including to an empty list
	 */
	public boolean isSettingSourcesSet() {
		return settingSources != null;
	}

	public String getAgents() {
		return agents;
	}

	public boolean isForkSession() {
		return forkSession;
	}

	public boolean isIncludePartialMessages() {
		return includePartialMessages;
	}

	public Map<String, Object> getJsonSchema() {
		return jsonSchema;
	}

	public Map<String, McpServerConfig> getMcpServers() {
		return mcpServers;
	}

	public Integer getMaxTurns() {
		return maxTurns;
	}

	public Double getMaxBudgetUsd() {
		return maxBudgetUsd;
	}

	public String getFallbackModel() {
		return fallbackModel;
	}

	public String getAppendSystemPrompt() {
		return appendSystemPrompt;
	}

	public boolean isContinueConversation() {
		return continueConversation;
	}

	public String getResume() {
		return resume;
	}

	// Advanced options getters
	public List<Path> getAddDirs() {
		return addDirs;
	}

	public String getSettings() {
		return settings;
	}

	public String getPermissionPromptToolName() {
		return permissionPromptToolName;
	}

	public Map<String, String> getExtraArgs() {
		return extraArgs;
	}

	public List<PluginConfig> getPlugins() {
		return plugins;
	}

	public Map<String, String> getEnv() {
		return env;
	}

	public Integer getMaxBufferSize() {
		return maxBufferSize;
	}

	public int getEffectiveMaxBufferSize() {
		return maxBufferSize != null ? maxBufferSize : DEFAULT_MAX_BUFFER_SIZE;
	}

	public String getUser() {
		return user;
	}

	public StderrHandler getStderrHandler() {
		return stderrHandler;
	}

	public ToolPermissionCallback getToolPermissionCallback() {
		return toolPermissionCallback;
	}

	public boolean isForwardSubagentText() {
		return forwardSubagentText;
	}

	public boolean isIncludeHookEvents() {
		return includeHookEvents;
	}

	public String getAutocompact() {
		return autocompact;
	}

	public boolean isSafeMode() {
		return safeMode;
	}

	public static class Builder {

		private String model;

		private String systemPrompt;

		private Integer maxTokens;

		private Integer maxThinkingTokens;

		private Duration timeout = Duration.ofMinutes(2);

		private List<String> tools; // null = don't add --tools, empty = --tools "",
									// non-empty = --tools "Read,Edit"

		private List<String> allowedTools = List.of();

		private List<String> disallowedTools = List.of();

		private PermissionMode permissionMode = PermissionMode.BYPASS_PERMISSIONS;

		private boolean interactive = false;

		private OutputFormat outputFormat = OutputFormat.JSON;

		private List<String> settingSources;

		private String agents;

		private boolean forkSession = false;

		private boolean includePartialMessages = false;

		private Map<String, Object> jsonSchema;

		private Map<String, McpServerConfig> mcpServers = Map.of();

		private Integer maxTurns;

		private Double maxBudgetUsd;

		private String fallbackModel;

		private String appendSystemPrompt;

		private boolean continueConversation = false;

		private String resume;

		// Advanced options for full Python SDK parity
		private List<Path> addDirs = List.of();

		private String settings;

		private String permissionPromptToolName;

		private Map<String, String> extraArgs = Map.of();

		private List<PluginConfig> plugins = List.of();

		private Map<String, String> env = Map.of();

		private Integer maxBufferSize;

		private String user;

		private StderrHandler stderrHandler;

		private ToolPermissionCallback toolPermissionCallback;

		private boolean forwardSubagentText = false;

		private boolean includeHookEvents = false;

		private Consumer<String> rawLineListener;

		private TransportByteObserver transportByteObserver;

		private String autocompact;

		private boolean safeMode = false;

		public Builder model(String model) {
			this.model = model;
			return this;
		}

		public Builder systemPrompt(String systemPrompt) {
			this.systemPrompt = systemPrompt;
			return this;
		}

		public Builder maxTokens(Integer maxTokens) {
			this.maxTokens = maxTokens;
			return this;
		}

		public Builder maxThinkingTokens(Integer maxThinkingTokens) {
			this.maxThinkingTokens = maxThinkingTokens;
			return this;
		}

		public Builder timeout(Duration timeout) {
			this.timeout = timeout;
			return this;
		}

		/**
		 * Sets the base set of tools available. This is different from allowedTools which
		 * filters the available tools.
		 * @param tools list of tool names, empty list for no tools, or null to use
		 * defaults
		 * @return this builder
		 */
		public Builder tools(List<String> tools) {
			this.tools = tools != null ? List.copyOf(tools) : null;
			return this;
		}

		public Builder allowedTools(List<String> allowedTools) {
			this.allowedTools = allowedTools != null ? List.copyOf(allowedTools) : List.of();
			return this;
		}

		public Builder disallowedTools(List<String> disallowedTools) {
			this.disallowedTools = disallowedTools != null ? List.copyOf(disallowedTools) : List.of();
			return this;
		}

		public Builder permissionMode(PermissionMode permissionMode) {
			this.permissionMode = permissionMode;
			return this;
		}

		public Builder interactive(boolean interactive) {
			this.interactive = interactive;
			return this;
		}

		public Builder outputFormat(OutputFormat outputFormat) {
			this.outputFormat = outputFormat;
			return this;
		}

		/**
		 * Sets which filesystem setting sources the CLI loads ({@code --setting-sources}).
		 *
		 * <p>
		 * Left unset, or set to null, no flag is sent and the CLI loads its default user,
		 * project and local settings, including the workspace {@code CLAUDE.md}. An
		 * empty list sends {@code --setting-sources ""}, so the CLI loads no filesystem
		 * settings: use it to keep the operator's settings and {@code CLAUDE.md} out of
		 * the session. A non-empty list, such as {@code List.of("project")}, loads only
		 * those sources.
		 * </p>
		 * @param settingSources the sources ({@code user}, {@code project},
		 * {@code local}), an empty list for none, or null for the CLI default
		 * @return this builder
		 */
		public Builder settingSources(List<String> settingSources) {
			this.settingSources = settingSources != null ? List.copyOf(settingSources) : null;
			return this;
		}

		public Builder agents(String agents) {
			this.agents = agents;
			return this;
		}

		public Builder forkSession(boolean forkSession) {
			this.forkSession = forkSession;
			return this;
		}

		public Builder includePartialMessages(boolean includePartialMessages) {
			this.includePartialMessages = includePartialMessages;
			return this;
		}

		public Builder jsonSchema(Map<String, Object> jsonSchema) {
			this.jsonSchema = jsonSchema != null ? Map.copyOf(jsonSchema) : null;
			return this;
		}

		/**
		 * Sets all MCP servers for this session.
		 * @param mcpServers map of server name to configuration
		 * @return this builder
		 */
		public Builder mcpServers(Map<String, McpServerConfig> mcpServers) {
			this.mcpServers = mcpServers != null ? Map.copyOf(mcpServers) : Map.of();
			return this;
		}

		/**
		 * Adds a single MCP server to this session.
		 * @param name the server name (used in tool naming: mcp__{name}__{tool})
		 * @param config the server configuration
		 * @return this builder
		 */
		public Builder mcpServer(String name, McpServerConfig config) {
			if (this.mcpServers.isEmpty()) {
				this.mcpServers = new HashMap<>();
			}
			else if (!(this.mcpServers instanceof HashMap)) {
				this.mcpServers = new HashMap<>(this.mcpServers);
			}
			this.mcpServers.put(name, config);
			return this;
		}

		/**
		 * Sets the maximum number of agentic turns for this session.
		 * @param maxTurns maximum turns before stopping
		 * @return this builder
		 */
		public Builder maxTurns(Integer maxTurns) {
			this.maxTurns = maxTurns;
			return this;
		}

		/**
		 * Sets the maximum budget in USD for this session.
		 * @param maxBudgetUsd maximum cost before stopping
		 * @return this builder
		 */
		public Builder maxBudgetUsd(Double maxBudgetUsd) {
			this.maxBudgetUsd = maxBudgetUsd;
			return this;
		}

		/**
		 * Sets the fallback model to use if the primary model is unavailable.
		 * @param fallbackModel the fallback model ID
		 * @return this builder
		 */
		public Builder fallbackModel(String fallbackModel) {
			this.fallbackModel = fallbackModel;
			return this;
		}

		/**
		 * Sets additional text to append to the system prompt (uses preset with append).
		 * @param appendSystemPrompt text to append to the default system prompt
		 * @return this builder
		 */
		public Builder appendSystemPrompt(String appendSystemPrompt) {
			this.appendSystemPrompt = appendSystemPrompt;
			return this;
		}

		/**
		 * Sets whether to continue the most recent conversation (--continue flag).
		 * @param continueConversation true to continue most recent session
		 * @return this builder
		 */
		public Builder continueConversation(boolean continueConversation) {
			this.continueConversation = continueConversation;
			return this;
		}

		/**
		 * Sets a session ID to resume (--resume flag).
		 * @param resume the session ID to resume
		 * @return this builder
		 */
		public Builder resume(String resume) {
			this.resume = resume;
			return this;
		}

		// ============================================================
		// Advanced options for full Python SDK parity
		// ============================================================

		/**
		 * Sets additional directories to include in Claude's context.
		 * @param addDirs list of directory paths to add
		 * @return this builder
		 */
		public Builder addDirs(List<Path> addDirs) {
			this.addDirs = addDirs != null ? List.copyOf(addDirs) : List.of();
			return this;
		}

		/**
		 * Adds a single directory to Claude's context.
		 * @param dir directory path to add
		 * @return this builder
		 */
		public Builder addDir(Path dir) {
			if (this.addDirs.isEmpty()) {
				this.addDirs = new ArrayList<>();
			}
			else if (!(this.addDirs instanceof ArrayList)) {
				this.addDirs = new ArrayList<>(this.addDirs);
			}
			this.addDirs.add(dir);
			return this;
		}

		/**
		 * Sets a custom settings file path.
		 * @param settings path to the settings file
		 * @return this builder
		 */
		public Builder settings(String settings) {
			this.settings = settings;
			return this;
		}

		/**
		 * Sets the permission prompt tool name for interactive permission handling.
		 * @param permissionPromptToolName the tool name (e.g., "stdio")
		 * @return this builder
		 */
		public Builder permissionPromptToolName(String permissionPromptToolName) {
			this.permissionPromptToolName = permissionPromptToolName;
			return this;
		}

		/**
		 * Sets arbitrary extra CLI arguments.
		 * @param extraArgs map of flag name to value (null value for boolean flags)
		 * @return this builder
		 */
		public Builder extraArgs(Map<String, String> extraArgs) {
			// Note: Cannot use Map.copyOf() because it doesn't allow null values,
			// but null values are used for boolean flags (--flag without value)
			this.extraArgs = extraArgs != null ? new HashMap<>(extraArgs) : Map.of();
			return this;
		}

		/**
		 * Adds a single extra CLI argument.
		 * @param flag the flag name (without --)
		 * @param value the flag value (null for boolean flags)
		 * @return this builder
		 */
		public Builder extraArg(String flag, String value) {
			if (this.extraArgs.isEmpty()) {
				this.extraArgs = new HashMap<>();
			}
			else if (!(this.extraArgs instanceof HashMap)) {
				this.extraArgs = new HashMap<>(this.extraArgs);
			}
			this.extraArgs.put(flag, value);
			return this;
		}

		/**
		 * Sets plugin configurations.
		 * @param plugins list of plugin configs
		 * @return this builder
		 */
		public Builder plugins(List<PluginConfig> plugins) {
			this.plugins = plugins != null ? List.copyOf(plugins) : List.of();
			return this;
		}

		/**
		 * Adds a single plugin.
		 * @param plugin the plugin configuration
		 * @return this builder
		 */
		public Builder plugin(PluginConfig plugin) {
			if (this.plugins.isEmpty()) {
				this.plugins = new ArrayList<>();
			}
			else if (!(this.plugins instanceof ArrayList)) {
				this.plugins = new ArrayList<>(this.plugins);
			}
			this.plugins.add(plugin);
			return this;
		}

		/**
		 * Sets custom environment variables for the CLI process.
		 * @param env map of environment variable name to value
		 * @return this builder
		 */
		public Builder env(Map<String, String> env) {
			this.env = env != null ? Map.copyOf(env) : Map.of();
			return this;
		}

		/**
		 * Adds a single environment variable.
		 * @param name the environment variable name
		 * @param value the environment variable value
		 * @return this builder
		 */
		public Builder env(String name, String value) {
			if (this.env.isEmpty()) {
				this.env = new HashMap<>();
			}
			else if (!(this.env instanceof HashMap)) {
				this.env = new HashMap<>(this.env);
			}
			this.env.put(name, value);
			return this;
		}

		/**
		 * Sets the maximum buffer size for JSON parsing.
		 * @param maxBufferSize maximum bytes (default 1MB)
		 * @return this builder
		 */
		public Builder maxBufferSize(Integer maxBufferSize) {
			this.maxBufferSize = maxBufferSize;
			return this;
		}

		/**
		 * Sets the Unix user to run the CLI process as.
		 * @param user the Unix username (requires sudo configuration)
		 * @return this builder
		 */
		public Builder user(String user) {
			this.user = user;
			return this;
		}

		/**
		 * Sets the stderr handler for capturing CLI diagnostic output.
		 * @param stderrHandler handler for stderr lines
		 * @return this builder
		 */
		public Builder stderrHandler(StderrHandler stderrHandler) {
			this.stderrHandler = stderrHandler;
			return this;
		}

		/**
		 * Sets the tool permission callback for dynamic permission decisions.
		 * @param toolPermissionCallback callback for tool permission checks
		 * @return this builder
		 */
		public Builder toolPermissionCallback(ToolPermissionCallback toolPermissionCallback) {
			this.toolPermissionCallback = toolPermissionCallback;
			return this;
		}

		// ============================================================
		// Stream content options
		// ============================================================

		/**
		 * Sets whether subagent text and thinking are forwarded into the message stream
		 * (--forward-subagent-text).
		 *
		 * <p>
		 * When enabled, text and thinking produced by subagents launched through the Task
		 * tool are surfaced in the stream rather than summarised away, so a consumer of
		 * {@code AgentDefinition}-based subagents observes their intermediate output.
		 * </p>
		 * @param forwardSubagentText true to forward subagent text and thinking
		 * @return this builder
		 */
		public Builder forwardSubagentText(boolean forwardSubagentText) {
			this.forwardSubagentText = forwardSubagentText;
			return this;
		}

		/**
		 * Sets a listener that receives every line the CLI writes to standard output
		 * before the SDK trims, skips or parses it. Blank lines, message types the SDK
		 * does not know, lines that fail to parse and the partial last line of a killed
		 * process all reach the listener. Each line arrives as the transport's reader
		 * delivers it: decoded to text with its line terminator removed, otherwise
		 * unchanged, so a consumer can keep the CLI's output character for character. A
		 * partial last line is delivered like any other. The listener runs on the
		 * transport's reader thread, so it should return quickly; an exception it throws
		 * is logged and does not stop the stream.
		 * @param rawLineListener the listener, or null for none
		 * @return this builder
		 */
		public Builder rawLineListener(Consumer<String> rawLineListener) {
			this.rawLineListener = rawLineListener;
			return this;
		}

		/**
		 * Observes original process bytes, independently of message parsing. See
		 * {@link TransportByteObserver} for ownership, concurrency and failure semantics.
		 * @param observer the observer, or null to disable byte observation
		 * @return this builder
		 */
		public Builder transportByteObserver(TransportByteObserver observer) {
			this.transportByteObserver = observer;
			return this;
		}

		/**
		 * Sets whether hook lifecycle events are included in the message stream
		 * (--include-hook-events).
		 *
		 * <p>
		 * Gives consumers visibility into hook execution that the SDK's
		 * {@code HookRegistry} otherwise handles without surfacing.
		 * </p>
		 * @param includeHookEvents true to emit hook lifecycle events in the stream
		 * @return this builder
		 */
		public Builder includeHookEvents(boolean includeHookEvents) {
			this.includeHookEvents = includeHookEvents;
			return this;
		}

		// ============================================================
		// CLI-side conversation and posture policy
		// ============================================================

		/**
		 * Sets the auto-compact window sizing policy (--autocompact).
		 *
		 * <p>
		 * Accepts {@code "auto"} or a token count. This is a CLI-side conversation
		 * policy; no SDK behaviour depends on it.
		 * </p>
		 * @param autocompact {@code "auto"} or a token count, or null to leave the flag
		 * off
		 * @return this builder
		 */
		public Builder autocompact(String autocompact) {
			this.autocompact = autocompact;
			return this;
		}

		/**
		 * Sets whether the session starts with all customizations disabled (--safe-mode).
		 *
		 * <p>
		 * Useful for a locked-down programmatic session that should not pick up local
		 * hooks, plugins, or other customizations.
		 * </p>
		 * @param safeMode true to start with all customizations disabled
		 * @return this builder
		 */
		public Builder safeMode(boolean safeMode) {
			this.safeMode = safeMode;
			return this;
		}

		public CLIOptions build() {
			return new CLIOptions(model, systemPrompt, maxTokens, maxThinkingTokens, timeout, tools, allowedTools,
					disallowedTools, permissionMode, interactive, outputFormat, settingSources, agents, forkSession,
					includePartialMessages, jsonSchema, mcpServers, maxTurns, maxBudgetUsd, fallbackModel,
					appendSystemPrompt, continueConversation, resume, addDirs, settings, permissionPromptToolName,
					extraArgs, plugins, env, maxBufferSize, user, stderrHandler, toolPermissionCallback,
					forwardSubagentText, includeHookEvents, rawLineListener, autocompact, safeMode,
					transportByteObserver);
		}

	}
}