package org.dynmap.web;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.dynmap.DynmapCore;
import org.dynmap.DynmapWorld;
import org.dynmap.InternalClientUpdateComponent;
import org.dynmap.Log;
import org.dynmap.servlet.ClientUpdateServlet;
import org.dynmap.servlet.LoginServlet;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

/**
 * WebSocket server that pushes world updates to web clients in real time,
 * replacing the old AJAX polling of the update servlet (up/world/&lt;world&gt;/&lt;since&gt;).
 *
 * Protocol: a client sends {"action":"subscribe","world":"&lt;name&gt;","token":"&lt;tok&gt;","since":&lt;ms&gt;}
 * (and optionally {"action":"unsubscribe"}). The token is obtained from the wstoken
 * endpoint (it is tied to the client's web session); the server then pushes the same
 * JSON payload that the update servlet would return for that client, filtered per client.
 */
public class DynmapWebSocketServer extends WebSocketServer {
    private static class ClientConnection {
        String user = null;      /* null = guest (no/invalid token) */
        String world = null;
        long lastTs = 0;
    }
    private static class TokenEntry {
        final String user;
        final long created;
        TokenEntry(String user) {
            this.user = user;
            this.created = System.currentTimeMillis();
        }
    }
    private static final long TOKEN_TTL_MS = 5 * 60 * 1000;

    private final DynmapCore core;
    private final ConcurrentHashMap<WebSocket, ClientConnection> connections = new ConcurrentHashMap<WebSocket, ClientConnection>();
    private final ConcurrentHashMap<String, TokenEntry> tokens = new ConcurrentHashMap<String, TokenEntry>();
    private final JSONParser jsonParser = new JSONParser();

    public DynmapWebSocketServer(DynmapCore core, InetSocketAddress addr) {
        super(addr);
        this.core = core;
        setDaemon(true);
    }

    /* --- Connection tokens (single use, short-lived) --- */
    public String createWsToken(String user) {
        purgeExpiredTokens();
        String token = UUID.randomUUID().toString();
        tokens.put(token, new TokenEntry(user));
        return token;
    }
    public String resolveWsToken(String token) {
        if (token == null)
            return null;
        TokenEntry e = tokens.remove(token);
        if (e == null)
            return null;
        if (System.currentTimeMillis() - e.created > TOKEN_TTL_MS)
            return null;
        if (LoginServlet.USERID_GUEST.equals(e.user))
            return null;   /* Guests count as unauthenticated */
        return e.user;
    }
    private void purgeExpiredTokens() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, TokenEntry> e : tokens.entrySet()) {
            if (now - e.getValue().created > TOKEN_TTL_MS)
                tokens.remove(e.getKey());
        }
    }

    /* --- Server lifecycle callbacks --- */
    @Override
    public void onStart() {
        /* Server socket is bound and listening */
    }
    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        connections.put(conn, new ClientConnection());
    }
    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        connections.remove(conn);
    }
    @Override
    public void onError(WebSocket conn, Exception ex) {
        Log.verboseinfo("WebSocket connection error: " + ex.toString());
    }
    @Override
    public void onMessage(WebSocket conn, String message) {
        ClientConnection cc = connections.get(conn);
        if (cc == null)
            return;
        try {
            JSONObject msg = (JSONObject) jsonParser.parse(message);
            String action = (String) msg.get("action");
            if ("subscribe".equals(action)) {
                String world = (String) msg.get("world");
                Object since = msg.get("since");
                cc.user = resolveWsToken((String) msg.get("token"));
                if ((world != null) && (world.length() > 0)) {
                    cc.world = world;
                    cc.lastTs = (since instanceof Number) ? ((Number) since).longValue() : 0;
                    pushWorldUpdate(world, cc);   /* Send current state right away */
                }
            }
            else if ("unsubscribe".equals(action)) {
                cc.world = null;
            }
        }
        catch (Exception e) {
            Log.verboseinfo("Bad WebSocket message: " + e.toString());
        }
    }

    /* --- Update pushes --- */

    /* Push the cached updates of all worlds to subscribed clients (called on every update cycle) */
    public void broadcastWorldUpdates() {
        if (core.mapManager == null)
            return;
        for (DynmapWorld world : core.mapManager.getWorlds()) {
            pushWorldUpdate(world.getName(), null);
        }
    }

    private void pushWorldUpdate(String worldName, ClientConnection only) {
        JSONObject cached = InternalClientUpdateComponent.getWorldUpdate(worldName);
        if (cached == null)
            return;
        for (Map.Entry<WebSocket, ClientConnection> e : connections.entrySet()) {
            ClientConnection cc = e.getValue();
            if ((only != null) && (cc != only))
                continue;
            if ((cc.world == null) || (!cc.world.equals(worldName)))
                continue;
            try {
                JSONObject resp = ClientUpdateServlet.buildUpdateResponse(core, cc.user, cached, cc.lastTs);
                if (resp != null) {
                    e.getKey().send(resp.toJSONString());
                    /* Advance the client's 'since' to this cycle's timestamp */
                    Object ts = cached.get("timestamp");
                    if (ts instanceof Number)
                        cc.lastTs = ((Number) ts).longValue();
                }
            }
            catch (Exception x) {
                Log.verboseinfo("WebSocket update push failed: " + x.toString());
            }
        }
    }
}