package app.tuxguitar.mcp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal MCP server over Streamable HTTP: a single POST /mcp endpoint that
 * answers JSON-RPC 2.0 requests with plain application/json responses (no SSE
 * streaming, no session state). Bound to the loopback interface only - the
 * endpoint grants full control of the running editor to whatever local process
 * can reach it, so it must never be exposed beyond 127.0.0.1.
 *
 * Implemented surface: initialize, ping, tools/list, tools/call, empty
 * resources/prompts listings, and notification acknowledgment. Everything else
 * gets a clean -32601 so clients degrade gracefully.
 */
public class MCPServer {

	public static final int DEFAULT_PORT = 23456;
	public static final String VERSION = "1.0.0";
	private static final String FALLBACK_PROTOCOL_VERSION = "2024-11-05";
	private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

	private HttpServer server;
	private ExecutorService executor;
	private int port = -1;

	public boolean isRunning() {
		return this.server != null;
	}

	public int getPort() {
		return this.port;
	}

	public void start(int requestedPort) throws IOException {
		if(this.server != null){
			stop();
		}
		// serialized request handling: every tool call ultimately touches the song
		// model on the UI thread, so queuing keeps interactions deterministic
		this.executor = Executors.newSingleThreadExecutor();
		this.server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), requestedPort), 0);
		this.server.setExecutor(this.executor);
		this.server.createContext("/mcp", new com.sun.net.httpserver.HttpHandler(){
			public void handle(HttpExchange exchange) throws IOException {
				handleMcp(exchange);
			}
		});
		this.server.createContext("/", new com.sun.net.httpserver.HttpHandler(){
			public void handle(HttpExchange exchange) throws IOException {
				handleRoot(exchange);
			}
		});
		this.server.start();
		this.port = requestedPort == 0 ? this.server.getAddress().getPort() : requestedPort;
		System.err.println("[tuxguitar-mcp] listening on http://127.0.0.1:" + this.port + "/mcp");
	}

	public void stop() {
		if(this.server != null){
			this.server.stop(0);
			this.server = null;
		}
		if(this.executor != null){
			this.executor.shutdownNow();
			this.executor = null;
		}
		this.port = -1;
		System.err.println("[tuxguitar-mcp] stopped");
	}

	// ---------------------------------------------------------------- endpoints

	private void handleRoot(HttpExchange exchange) throws IOException {
		String body = "tuxguitar-mcp " + VERSION + " - MCP endpoint at /mcp (POST)\n";
		byte[] bytes = body.getBytes("UTF-8");
		exchange.getResponseHeaders().set("Content-Type", "text/plain;charset=UTF-8");
		exchange.sendResponseHeaders(200, bytes.length);
		OutputStream out = exchange.getResponseBody();
		out.write(bytes);
		out.close();
	}

	private void handleMcp(HttpExchange exchange) throws IOException {
		try{
			if(!"POST".equalsIgnoreCase(exchange.getRequestMethod())){
				exchange.getResponseHeaders().set("Allow", "POST");
				sendJson(exchange, 405, MCPJson.stringify(errorObject(null, MCPJsonError.METHOD_NOT_FOUND, "this endpoint accepts POST only")));
				return;
			}
			String body = readBody(exchange.getRequestBody());
			Object parsed;
			try{
				parsed = MCPJson.parse(body);
			}catch(MCPJson.McpJsonException jse){
				sendJson(exchange, 200, MCPJson.stringify(errorObject(null, MCPJsonError.PARSE_ERROR, "invalid JSON: " + jse.getMessage())));
				return;
			}
			if(parsed instanceof List){
				List<Object> responses = new ArrayList<Object>();
				for(Object item : (List<?>)parsed){
					Object response = dispatch(item);
					if(response != null){
						responses.add(response);
					}
				}
				if(responses.isEmpty()){
					sendAccepted(exchange);
				}else{
					sendJson(exchange, 200, MCPJson.stringify(responses));
				}
				return;
			}
			Object response = dispatch(parsed);
			if(response == null){
				sendAccepted(exchange);
			}else{
				sendJson(exchange, 200, MCPJson.stringify(response));
			}
		}catch(Throwable throwable){
			System.err.println("[tuxguitar-mcp] internal error: " + throwable);
			try{
				sendJson(exchange, 200, MCPJson.stringify(successResponse(null, errorObject(null, MCPJsonError.INTERNAL_ERROR, String.valueOf(throwable)))));
			}catch(IOException ignored){
				// connection already gone; nothing left to do
			}
		}
	}

	/** Returns the JSON-RPC response map for a request, or null for notifications. */
	@SuppressWarnings("unchecked")
	private Object dispatch(Object message) {
		if(!(message instanceof Map)){
			return errorObject(null, MCPJsonError.INVALID_REQUEST, "expected a JSON-RPC object");
		}
		Map<String, Object> request = (Map<String, Object>)message;
		Object id = request.get("id");
		String method = request.get("method") instanceof String ? (String)request.get("method") : null;
		if(method == null){
			return errorObject(id, MCPJsonError.INVALID_REQUEST, "missing 'method'");
		}
		boolean notification = id == null && method.startsWith("notifications/");
		Map<String, Object> params = request.get("params") instanceof Map ? (Map<String, Object>)request.get("params") : new LinkedHashMap<String, Object>();

		if(method.startsWith("notifications/") || method.equals("initialized")){
			return null; // accepted silently
		}
		if(method.equals("initialize")){
			String requested = params.get("protocolVersion") instanceof String ? (String)params.get("protocolVersion") : null;
			Map<String, Object> result = new LinkedHashMap<String, Object>();
			result.put("protocolVersion", requested != null ? requested : FALLBACK_PROTOCOL_VERSION);
			Map<String, Object> capabilities = new LinkedHashMap<String, Object>();
			Map<String, Object> toolsCap = new LinkedHashMap<String, Object>();
			toolsCap.put("listChanged", false);
			capabilities.put("tools", toolsCap);
			result.put("capabilities", capabilities);
			Map<String, Object> serverInfo = new LinkedHashMap<String, Object>();
			serverInfo.put("name", "tuxguitar-mcp");
			serverInfo.put("title", "TuxGuitar MCP bridge");
			serverInfo.put("version", VERSION);
			result.put("serverInfo", serverInfo);
			result.put("instructions", "Controls the running TuxGuitar editor. Use get_song_info/list_tracks to orient; edits go through the action system (undoable). Lyrics syllables are indexed against non-rest beats from the track's lyric start measure.");
			return successResponse(id, result);
		}
		if(method.equals("ping")){
			return successResponse(id, new LinkedHashMap<String, Object>());
		}
		if(method.equals("tools/list")){
			List<Object> tools = new ArrayList<Object>();
			for(MCPTools.ToolDef def : MCPTools.tools()){
				Map<String, Object> tool = new LinkedHashMap<String, Object>();
				tool.put("name", def.name);
				tool.put("description", def.description);
				tool.put("inputSchema", def.schema);
				tools.add(tool);
			}
			Map<String, Object> result = new LinkedHashMap<String, Object>();
			result.put("tools", tools);
			return successResponse(id, result);
		}
		if(method.equals("tools/call")){
			String name = params.get("name") instanceof String ? (String)params.get("name") : null;
			if(name == null){
				return errorObject(id, MCPJsonError.INVALID_PARAMS, "missing tool 'name'");
			}
			Map<String, Object> arguments = params.get("arguments") instanceof Map ? (Map<String, Object>)params.get("arguments") : new LinkedHashMap<String, Object>();
			return successResponse(id, MCPTools.call(name, arguments));
		}
		if(method.equals("resources/list") || method.equals("prompts/list")){
			Map<String, Object> result = new LinkedHashMap<String, Object>();
			result.put(method.equals("resources/list") ? "resources" : "prompts", new ArrayList<Object>());
			return successResponse(id, result);
		}
		return successResponse(id, errorObject(id, MCPJsonError.METHOD_NOT_FOUND, "method '" + method + "' is not implemented"));
	}

	// ---------------------------------------------------------------- plumbing

	private static String readBody(InputStream in) throws IOException {
		ByteArrayOutputStream buf = new ByteArrayOutputStream();
		byte[] chunk = new byte[8192];
		int total = 0;
		int read;
		while((read = in.read(chunk)) > 0){
			total += read;
			if(total > MAX_BODY_BYTES){
				throw new IOException("request body exceeds " + MAX_BODY_BYTES + " bytes");
			}
			buf.write(chunk, 0, read);
		}
		return buf.toString("UTF-8");
	}

	private static void sendAccepted(HttpExchange exchange) throws IOException {
		exchange.sendResponseHeaders(202, -1);
		exchange.close();
	}

	private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
		byte[] bytes = json.getBytes("UTF-8");
		exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
		exchange.sendResponseHeaders(status, bytes.length);
		OutputStream out = exchange.getResponseBody();
		out.write(bytes);
		out.close();
	}

	private static Map<String, Object> successResponse(Object id, Object result) {
		Map<String, Object> response = new LinkedHashMap<String, Object>();
		response.put("jsonrpc", "2.0");
		response.put("id", id);
		response.put("result", result);
		return response;
	}

	private static Map<String, Object> errorObject(Object id, int code, String message) {
		Map<String, Object> error = new LinkedHashMap<String, Object>();
		error.put("code", code);
		error.put("message", message);
		Map<String, Object> response = new LinkedHashMap<String, Object>();
		response.put("jsonrpc", "2.0");
		response.put("id", id);
		response.put("error", error);
		return response;
	}

	/** JSON-RPC error codes reused where the spec wants protocol-level errors. */
	private static class MCPJsonError {
		static final int PARSE_ERROR = -32700;
		static final int INVALID_REQUEST = -32600;
		static final int METHOD_NOT_FOUND = -32601;
		static final int INVALID_PARAMS = -32602;
		static final int INTERNAL_ERROR = -32603;
	}
}