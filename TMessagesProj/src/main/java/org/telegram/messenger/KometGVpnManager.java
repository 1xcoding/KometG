package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.utils.proxy.ProxySettings;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.HttpsURLConnection;

/**
 * KometG built-in VPN/proxy manager.
 * Fetches server lists from https://github.com/igareck/vpn-configs-for-russia,
 * pings candidates, and auto-selects the best available server.
 *
 * Configs are refreshed on every app launch.
 */
public class KometGVpnManager {

    public static final String PREFS = "kometg_vpn";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_LAST_URL = "last_url";
    public static final String KEY_LAST_HOST = "last_host";
    public static final String KEY_LAST_PORT = "last_port";
    public static final String KEY_LAST_PING = "last_ping";
    public static final String KEY_LAST_NAME = "last_name";
    public static final String KEY_LAST_CHECK = "last_check";
    public static final String KEY_LAST_TYPE = "last_type";

    // Sources from igareck/vpn-configs-for-russia (raw). Refreshed on every launch.
    private static final String[] CONFIG_URLS = new String[] {
            "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/Vless-Reality-White-Lists-Rus-Mobile.txt",
            "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_VLESS_RUS.txt",
            "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_SS%2BAll_RUS.txt",
            "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_SS_WEAK_DPI_RUS.txt"
    };

    private static final int MAX_CANDIDATES = 30;
    private static final int PING_SAMPLE = 12;
    private static final int CONNECT_TIMEOUT_MS = 2500;

    private static volatile String state = "Idle";
    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static final ExecutorService executor = Executors.newSingleThreadExecutor();

    public static String getState() {
        return state;
    }

    public static boolean isEnabled() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return true;
        }
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(boolean enabled) {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return;
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply();
        if (enabled) {
            autoConnectAsync(true);
        } else {
            setState("Disabled");
            disableOwnedProxy();
        }
    }

    /**
     * Called on every app launch. Refreshes configs from GitHub and picks the best server.
     */
    public static void autoConnectAsync(boolean force) {
        if (!isEnabled()) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        executor.submit(() -> {
            try {
                autoConnectInternal();
            } catch (Throwable t) {
                FileLog.e(t);
                setState("Error");
            } finally {
                running.set(false);
            }
        });
    }

    private static void setState(String s) {
        state = s;
        FileLog.d("KometG VPN: " + s);
    }

    private static void autoConnectInternal() throws Exception {
        setState("Updating configs...");
        ArrayList<ServerEntry> all = new ArrayList<>();
        for (int i = 0; i < CONFIG_URLS.length; i++) {
            String url = CONFIG_URLS[i];
            try {
                List<ServerEntry> entries = fetchEntries(url);
                all.addAll(entries);
            } catch (Throwable t) {
                FileLog.e("KometG fetch failed " + url, t);
            }
        }
        if (all.isEmpty()) {
            if (applySavedProxy()) {
                setState("Connected (saved)");
                return;
            }
            setState("No servers");
            return;
        }

        // de-dup by host:port:type and cap
        ArrayList<ServerEntry> uniq = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < all.size(); i++) {
            ServerEntry e = all.get(i);
            String k = e.host + ":" + e.port + ":" + e.type;
            if (seen.add(k)) {
                uniq.add(e);
            }
            if (uniq.size() >= MAX_CANDIDATES) {
                break;
            }
        }

        setState("Pinging servers...");
        ArrayList<ServerEntry> sample = new ArrayList<>();
        int limit = Math.min(PING_SAMPLE, uniq.size());
        for (int i = 0; i < limit; i++) {
            sample.add(uniq.get(i));
        }

        ArrayList<ServerEntry> ok = new ArrayList<>();
        for (int i = 0; i < sample.size(); i++) {
            ServerEntry e = sample.get(i);
            long ping = tcpPing(e.host, e.port, CONNECT_TIMEOUT_MS);
            e.ping = ping;
            if (ping > 0) {
                ok.add(e);
            }
        }

        ServerEntry best;
        if (ok.isEmpty()) {
            // Fallback: use first parsed server.
            best = uniq.get(0);
            best.ping = -1;
        } else {
            Collections.sort(ok, new Comparator<ServerEntry>() {
                @Override
                public int compare(ServerEntry o1, ServerEntry o2) {
                    return Long.compare(o1.ping, o2.ping);
                }
            });
            best = ok.get(0);
        }

        applyEntry(best);
        if (best.ping > 0) {
            setState("Selected: " + best.displayName() + " (" + best.ping + " ms)");
        } else {
            setState("Selected: " + best.displayName());
        }
    }

    private static void applyEntry(final ServerEntry best) {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null || best == null) {
            return;
        }

        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(KEY_LAST_URL, best.original)
                .putString(KEY_LAST_HOST, best.host)
                .putInt(KEY_LAST_PORT, best.port)
                .putString(KEY_LAST_NAME, best.name != null ? best.name : "")
                .putString(KEY_LAST_TYPE, best.type != null ? best.type : "")
                .putLong(KEY_LAST_PING, best.ping)
                .putLong(KEY_LAST_CHECK, System.currentTimeMillis())
                .putBoolean(KEY_ENABLED, true)
                .apply();

        // VLESS/SS/Trojan configs: selected and saved on every launch.
        // If a local VPN engine exposes a SOCKS5 port, route Telegram through it.
        final int localPort = prefs.getInt("local_socks_port", 10808);
        if (isLocalPortOpen(localPort)) {
            final ProxySettings local = ProxySettings.builder()
                    .setType(ProxySettings.Type.SOCKS5)
                    .setAddress("127.0.0.1")
                    .setPort(localPort)
                    .build();
            AndroidUtilities.runOnUIThread(() -> applyTelegramProxy(local));
        } else {
            FileLog.d("KometG VPN: selected " + best.type + " " + best.host + ":" + best.port + " (engine bridge not active)");
        }
    }

    private static boolean applySavedProxy() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return false;
        }
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String url = prefs.getString(KEY_LAST_URL, null);
        if (TextUtils.isEmpty(url)) {
            return false;
        }
        ServerEntry e = parseLine(url);
        if (e == null) {
            return false;
        }
        e.ping = prefs.getLong(KEY_LAST_PING, -1);
        final int localPort = prefs.getInt("local_socks_port", 10808);
        if (isLocalPortOpen(localPort)) {
            final ProxySettings local = ProxySettings.builder().setType(ProxySettings.Type.SOCKS5).setAddress("127.0.0.1").setPort(localPort).build();
            AndroidUtilities.runOnUIThread(() -> applyTelegramProxy(local));
            return true;
        }
        return false;
    }

    private static void applyTelegramProxy(ProxySettings settings) {
        if (settings == null || !settings.isValid()) {
            return;
        }
        SharedConfig.ProxyInfo info = SharedConfig.addProxy(new SharedConfig.ProxyInfo(settings));
        SharedConfig.currentProxy = info;
        SharedConfig.saveProxyList();

        SharedPreferences preferences = MessagesController.getGlobalMainSettings();
        SharedPreferences.Editor editor = preferences.edit();
        editor.putBoolean("proxy_enabled", true);
        editor.putString("proxy_ip", settings.getAddress());
        editor.putString("proxy_pass", settings.getPassword());
        editor.putString("proxy_user", settings.getUser());
        editor.putInt("proxy_port", settings.getPort());
        editor.putString("proxy_secret", settings.getSecret());
        editor.putInt("proxy_type", ProxySettings.typeToInt(settings.getType()));
        editor.apply();

        ConnectionsManager.setProxySettings(true, settings);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyChangedByRotation);
    }

    private static void disableOwnedProxy() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return;
        }
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String host = prefs.getString(KEY_LAST_HOST, "");
        if (SharedConfig.currentProxy != null && SharedConfig.currentProxy.settings != null) {
            final String curHost = SharedConfig.currentProxy.settings.getAddress();
            if ("127.0.0.1".equals(curHost) || (curHost != null && curHost.equals(host))) {
                AndroidUtilities.runOnUIThread(() -> {
                    SharedPreferences preferences = MessagesController.getGlobalMainSettings();
                    SharedPreferences.Editor editor = preferences.edit();
                    editor.putBoolean("proxy_enabled", false);
                    editor.apply();
                    ConnectionsManager.setProxySettings(false, SharedConfig.currentProxy.settings);
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                });
            }
        }
    }

    private static boolean isLocalPortOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static long tcpPing(String host, int port, int timeoutMs) {
        if (TextUtils.isEmpty(host) || port <= 0) {
            return -1;
        }
        long start = SystemClock.elapsedRealtime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return Math.max(1, SystemClock.elapsedRealtime() - start);
        } catch (Throwable e) {
            return -1;
        }
    }

    private static List<ServerEntry> fetchEntries(String urlStr) throws Exception {
        ArrayList<ServerEntry> out = new ArrayList<>();
        HttpsURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("User-Agent", "KometG/1.0");
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new RuntimeException("HTTP " + code);
            }
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
            try {
                String line;
                int count = 0;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    ServerEntry e = parseLine(line);
                    if (e != null) {
                        out.add(e);
                        count++;
                        if (count >= 200) {
                            break;
                        }
                    }
                }
            } finally {
                br.close();
            }
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return out;
    }

    private static ServerEntry parseLine(String line) {
        try {
            String lower = line.toLowerCase();
            if (lower.startsWith("vless://") || lower.startsWith("trojan://") || lower.startsWith("ss://")) {
                URI uri = URI.create(line);
                String host = uri.getHost();
                int port = uri.getPort();
                if ((host == null || port <= 0) && line.contains("@")) {
                    // fallback manual parse: scheme://...@host:port
                    String afterAt = line.substring(line.indexOf('@') + 1);
                    int slash = afterAt.indexOf('/');
                    int q = afterAt.indexOf('?');
                    int end = slash >= 0 ? slash : (q >= 0 ? q : afterAt.length());
                    if (q >= 0 && (slash < 0 || q < slash)) end = q;
                    String hostPort = afterAt.substring(0, end);
                    int colon = hostPort.lastIndexOf(':');
                    if (colon > 0) {
                        host = hostPort.substring(0, colon);
                        port = Utilities.parseInt(hostPort.substring(colon + 1));
                    }
                }
                if (host == null || port <= 0) {
                    return null;
                }
                ServerEntry e = new ServerEntry();
                e.type = lower.substring(0, lower.indexOf("://"));
                e.original = line;
                e.host = host;
                e.port = port;
                e.name = uri.getFragment() != null ? urlDecode(uri.getFragment()) : host;
                return e;
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Throwable e) {
            return s;
        }
    }

    static class ServerEntry {
        String type;
        String original;
        String host;
        int port;
        String name;
        long ping = -1;

        String displayName() {
            if (!TextUtils.isEmpty(name)) {
                return name;
            }
            return host + ":" + port;
        }
    }
}
