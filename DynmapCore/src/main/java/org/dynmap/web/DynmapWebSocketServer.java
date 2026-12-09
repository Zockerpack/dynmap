package org.dynmap.web;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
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
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.slf4j.Logger;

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
        double[] view = null;    /* current view rect of this client [minx,minz,maxx,maxz] (world space) */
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
        installDynmapLogger();
    }

    /* Java-WebSocket logs all server failures through slf4j. The game ships no slf4j binding,
     * so the shaded slf4j-api runs as a NOP logger and silently swallows everything (a failed
     * bind would leave the server dead with no trace). Install a proxy logger that routes all
     * levels into Dynmap's log instead. */
    private void installDynmapLogger() {
        try {
            final Logger proxy = (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(),
                    new Class<?>[] { Logger.class }, new InvocationHandler() {
                @Override
                public Object invoke(Object p, Method m, Object[] args) {
                    String name = m.getName();
                    if (name.equals("toString"))
                        return "DynmapWebSocketLogger";
                    if (name.equals("hashCode"))
                        return Integer.valueOf(System.identityHashCode(p));
                    if (name.equals("equals"))
                        return Boolean.valueOf(p == ((args != null) && (args.length > 0) ? args[0] : null));
                    if (name.equals("isErrorEnabled") || name.equals("isWarnEnabled") || name.equals("isInfoEnabled"))
                        return Boolean.TRUE;
                    if (name.startsWith("is") && (m.getReturnType() == Boolean.TYPE))
                        return Boolean.FALSE;
                    String msg = ((args != null) && (args.length > 0) && (args[0] != null)) ? args[0].toString() : "";
                    Throwable t = ((args != null) && (args.length > 1) && (args[args.length - 1] instanceof Throwable))
                            ? (Throwable) args[args.length - 1] : null;
                    if (name.equals("error")) {
                        Log.severe("[WebSocket] " + msg + ((t != null) ? (" - " + t.toString()) : ""));
                        if (t != null)
                            t.printStackTrace();
                    }
                    else if (name.equals("warn")) {
                        Log.warning("[WebSocket] " + msg + ((t != null) ? (" - " + t.toString()) : ""));
                    }
                    else if (name.equals("info")) {
                        Log.info("[WebSocket] " + msg);
                    }
                    else if (name.equals("debug") || name.equals("trace")) {
                        Log.verboseinfo("[WebSocket] " + msg);
                    }
                    if (m.getReturnType() == Logger.class)
                        return p;
                    return null;
                }
            });
            for (Class<?> c = getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField("log");
                    f.setAccessible(true);
                    f.set(this, proxy);    /* instance-final fields are writable via reflection on Java 8 */
                    Log.verboseinfo("Installed Dynmap logger into " + c.getName() + ".log");
                }
                catch (NoSuchFieldException e) {
                    /* no log field at this level - keep walking up the hierarchy */
                }
                catch (Exception e) {
                    Log.warning("Could not install Dynmap WebSocket logger into " + c.getName() + ": " + e.toString());
                }
            }
        }
        catch (Throwable t) {
            Log.warning("Could not install Dynmap WebSocket logger: " + t.toString());
        }
    }

    @Override
    public void run() {
        Log.info("WebSocket server thread starting");
        try {
            super.run();
            Log.info("WebSocket server thread finished");
        }
        catch (Throwable t) {
            Log.severe("WebSocket server thread died: " + t.toString());
            t.printStackTrace();
        }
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
        ClientConnection cc = connections.remove(conn);
        if ((cc != null) && (cc.view != null))
            updateWorldViews(cc.world);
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
                    updateWorldViews(cc.world);   /* pick up any view rect already reported */
                }
            }
            else if ("view".equals(action)) {
                Object minx = msg.get("minx"), minz = msg.get("minz"), maxx = msg.get("maxx"), maxz = msg.get("maxz");
                if ((minx instanceof Number) && (minz instanceof Number) && (maxx instanceof Number) && (maxz instanceof Number)) {
                    cc.view = new double[] { ((Number) minx).doubleValue(), ((Number) minz).doubleValue(),
                            ((Number) maxx).doubleValue(), ((Number) maxz).doubleValue() };
                    updateWorldViews(cc.world);
                }
            }
            else if ("unsubscribe".equals(action)) {
                if (cc.view != null) {
                    updateWorldViews(cc.world);
                    cc.view = null;
                }
                cc.world = null;
            }
        }
        catch (Exception e) {
            Log.verboseinfo("Bad WebSocket message: " + e.toString());
        }
    }

    /* --- Render feedback + view prioritization --- */

    /* Rebuild the set of view rects for a world from all its subscribed connections
     * and hand it to the MapManager (render prioritization) */
    private void updateWorldViews(String worldName) {
        if ((core.mapManager == null) || (worldName == null))
            return;
        List<double[]> views = new ArrayList<double[]>();
        for (ClientConnection cc : connections.values()) {
            if (worldName.equals(cc.world) && (cc.view != null))
                views.add(cc.view);
        }
        core.mapManager.setViewerViews(worldName, views);
    }

    /* Push the set of tiles currently being rendered (world-space rects) to a world's subscribers */
    public void broadcastRendering(String worldName, List<double[]> rects) {
        JSONObject msg = new JSONObject();
        msg.put("action", "rendering");
        msg.put("world", worldName);
        JSONArray tiles = new JSONArray();
        for (double[] r : rects) {
            JSONArray t = new JSONArray();
            for (double d : r)
                t.add(Double.valueOf(d));
            tiles.add(t);
        }
        msg.put("tiles", tiles);
        String s = msg.toJSONString();
        for (Map.Entry<WebSocket, ClientConnection> e : connections.entrySet()) {
            ClientConnection cc = e.getValue();
            if (worldName.equals(cc.world)) {
                try {
                    e.getKey().send(s);
                }
                catch (Exception x) {
                    Log.verboseinfo("WebSocket rendering broadcast failed: " + x.toString());
                }
            }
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