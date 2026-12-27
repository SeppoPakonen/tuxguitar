package app.tuxguitar.mcp;

import app.tuxguitar.app.tools.custom.TGToolItemPlugin;
import app.tuxguitar.util.TGContext;
import app.tuxguitar.util.configuration.TGConfigManager;
import app.tuxguitar.util.plugin.TGPluginException;

/**
 * Plugin entry point: contributes a Tools-menu toggle and owns the embedded
 * MCP server lifecycle. The server itself is OFF by default - enabling it
 * grants any local process full control of the running editor over loopback
 * HTTP, so it must be an explicit, persisted user decision.
 */
public class MCPPlugin extends TGToolItemPlugin {

	private static final String CONFIG_MODULE = "tuxguitar-mcp";
	private static final String KEY_ENABLED = "enabled";
	private static final String KEY_PORT = "port";

	private MCPServer server;
	private TGConfigManager config;

	public String getModuleId() {
		return "tuxguitar-mcp";
	}

	protected String getItemName() throws TGPluginException {
		// resource key resolved through the app's message bundles (share/lang/messages*.properties);
		// returning a literal would show up untranslated and log a "message not found" warning
		return "mcp.server-toggle";
	}

	protected void doAction(TGContext context) {
		boolean next = !isEnabled();
		setEnabled(next);
		if(next){
			startServer();
		}else{
			stopServer();
		}
		StringBuilder message = new StringBuilder("[tuxguitar-mcp] ").append(next ? "enabled" : "disabled");
		if(next && this.server != null){
			message.append(", endpoint http://127.0.0.1:").append(this.server.getPort()).append("/mcp");
		}
		System.err.println(message);
	}

	public void connect(TGContext context) throws TGPluginException {
		MCPTools.init(context);
		super.connect(context); // registers the Tools-menu toggle
		this.config = new TGConfigManager(context, CONFIG_MODULE);
		MCPTools.configEnabled = isEnabled();
		if(isEnabled()){
			startServer();
		}
	}

	public void disconnect(TGContext context) throws TGPluginException {
		stopServer();
		super.disconnect(context);
	}

	// ---------------------------------------------------------------- state

	private boolean isEnabled() {
		return this.config != null && "true".equals(this.config.getStringValue(KEY_ENABLED, "false"));
	}

	private void setEnabled(boolean value) {
		MCPTools.configEnabled = Boolean.valueOf(value);
		if(this.config != null){
			this.config.setValue(KEY_ENABLED, String.valueOf(value));
			this.config.save();
		}
	}

	private int configuredPort() {
		if(this.config == null){
			return MCPServer.DEFAULT_PORT;
		}
		int port = this.config.getIntegerValue(KEY_PORT, MCPServer.DEFAULT_PORT);
		if(port < 0 || port > 65535){
			return MCPServer.DEFAULT_PORT;
		}
		return port;
	}

	private void startServer() {
		if(this.server != null && this.server.isRunning()){
			return;
		}
		try{
			MCPServer started = new MCPServer();
			started.start(configuredPort());
			this.server = started;
			MCPTools.server = started;
		}catch(Exception preferredPortFailure){
			System.err.println("[tuxguitar-mcp] could not bind port " + configuredPort() + " (" + preferredPortFailure + "); trying an ephemeral port");
			try{
				MCPServer started = new MCPServer();
				started.start(0);
				this.server = started;
				MCPTools.server = started;
			}catch(Exception bothFailed){
				System.err.println("[tuxguitar-mcp] server not started: " + bothFailed);
			}
		}
	}

	private void stopServer() {
		if(this.server != null){
			this.server.stop();
			this.server = null;
			MCPTools.server = null;
		}
	}
}