package org.dynmap.servlet;

import static org.dynmap.JSONUtils.s;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Date;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

import org.dynmap.DynmapCore;
import org.dynmap.web.DynmapWebSocketServer;
import org.dynmap.web.HttpField;
import org.json.simple.JSONObject;

/**
 * Issues single-use tokens for the WebSocket update server. The token is bound to the
 * user of the current web session (guest if not logged in), so WebSocket pushes can be
 * filtered per client exactly like the polled update servlet does.
 */
@SuppressWarnings("serial")
public class WsTokenServlet extends HttpServlet {
    private DynmapCore core;
    private Charset cs_utf8 = Charset.forName("UTF-8");

    public WsTokenServlet(DynmapCore core) {
        this.core = core;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        byte[] bytes;
        HttpSession sess = req.getSession(true);
        String user = (String) sess.getAttribute(LoginServlet.USERID_ATTRIB);
        if(user == null) user = LoginServlet.USERID_GUEST;
        DynmapWebSocketServer wss = core.getUpdateWebSocketServer();
        JSONObject json = new JSONObject();
        if(wss == null) {
            s(json, "error", "websocket-disabled");
        }
        else {
            s(json, "token", wss.createWsToken(user));
        }
        bytes = json.toJSONString().getBytes(cs_utf8);

        String dateStr = new Date().toString();
        resp.addHeader(HttpField.Date, dateStr);
        resp.addHeader(HttpField.ContentType, "text/plain; charset=utf-8");
        resp.addHeader(HttpField.Expires, "Thu, 01 Dec 1994 16:00:00 GMT");
        resp.addHeader(HttpField.LastModified, dateStr);
        resp.addHeader(HttpField.ContentLength, Integer.toString(bytes.length));

        resp.getOutputStream().write(bytes);
    }
}