package com.wisdom.tv.dns;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.AppComponentFactory;
import android.app.Application;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.Window;
import android.widget.EditText;
import android.widget.Toast;

import androidx.core.app.CoreComponentFactory;

import java.io.*;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;

/**
 * Replaces androidx CoreComponentFactory (same-length name swap in the manifest).
 * Delegates everything to the real one, and on Application creation:
 *   1) starts a local HTTP/CONNECT proxy on 127.0.0.1 that resolves names via DNS-over-TLS
 *   2) points the JVM proxy properties at it (Cronet/Chromium reads them)
 *   3) shows a "DNS hostname" dialog on first launch (re-open: press MENU / INFO / RED x3)
 */
public class WisdomDnsCompFactory extends AppComponentFactory {
    private final CoreComponentFactory core = new CoreComponentFactory();

    @Override
    public Application instantiateApplication(ClassLoader cl, String name)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        Application app = core.instantiateApplication(cl, name);
        try { DnsHook.install(app); } catch (Throwable t) { /* never break the app */ }
        return app;
    }

    @Override
    public Activity instantiateActivity(ClassLoader cl, String name, Intent i)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return core.instantiateActivity(cl, name, i);
    }

    @Override
    public BroadcastReceiver instantiateReceiver(ClassLoader cl, String name, Intent i)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return core.instantiateReceiver(cl, name, i);
    }

    @Override
    public Service instantiateService(ClassLoader cl, String name, Intent i)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return core.instantiateService(cl, name, i);
    }

    @Override
    public ContentProvider instantiateProvider(ClassLoader cl, String name)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return core.instantiateProvider(cl, name);
    }
}

/* ------------------------------------------------------------------ */
/* Hook + UI                                                           */
/* ------------------------------------------------------------------ */
final class DnsHook {
    static final String DEFAULT_DNS = "@@DEFAULT_DNS@@";
    static volatile Application app;
    static volatile boolean loaded;
    static volatile boolean asked;
    static volatile Dialog_ current;

    // tiny holder so we can track the open dialog without importing android.app.Dialog twice
    static final class Dialog_ { android.app.Dialog d; }

    static void install(Application a) {
        app = a;
        DotResolver.lazyInit = new Runnable() { public void run() { ensureLoaded(); } };
        int port = LocalProxy.start();
        if (port > 0) {
            String h = "127.0.0.1", p = String.valueOf(port);
            System.setProperty("http.proxyHost", h);
            System.setProperty("http.proxyPort", p);
            System.setProperty("https.proxyHost", h);
            System.setProperty("https.proxyPort", p);
            System.setProperty("http.nonProxyHosts", "localhost|127.*|[::1]");
            System.setProperty("https.nonProxyHosts", "localhost|127.*|[::1]");
        }
        a.registerActivityLifecycleCallbacks(new Callbacks());
    }

    static synchronized void ensureLoaded() {
        if (loaded) return;
        Application a = app;
        if (a == null || a.getBaseContext() == null) return;   // not attached yet
        try {
            SharedPreferences sp = a.getSharedPreferences("wisdom_dns", 0);
            String h = sp.getString("host", "");
            DotResolver.host = (h == null || h.length() == 0) ? null : h;
            asked = sp.getBoolean("asked", false);
            loaded = true;
        } catch (Throwable t) { /* try again later */ }
    }

    static void save(String host) {
        try {
            SharedPreferences.Editor e = app.getSharedPreferences("wisdom_dns", 0).edit();
            e.putString("host", host == null ? "" : host);
            e.putBoolean("asked", true);
            e.apply();
        } catch (Throwable t) { }
        DotResolver.host = (host == null || host.length() == 0) ? null : host;
        asked = true;
    }

    /** "c67df3", "c67df3.dns.nextdns.io", "https://dns.nextdns.io/c67df3", "tls://x.y:853" -> hostname or null */
    static String normalize(String in) {
        if (in == null) return null;
        String s = in.trim().toLowerCase(Locale.US);
        if (s.length() == 0) return "";
        int i = s.indexOf("://");
        if (i >= 0) s = s.substring(i + 3);
        String path = "";
        i = s.indexOf('/');
        if (i >= 0) { path = s.substring(i + 1); s = s.substring(0, i); }
        i = s.indexOf(':');
        if (i >= 0) s = s.substring(0, i);
        if (s.equals("dns.nextdns.io") && path.length() > 0) {
            int j = path.indexOf('/');
            if (j >= 0) path = path.substring(0, j);
            s = path + ".dns.nextdns.io";
        }
        if (s.matches("[0-9a-f]{6}")) s = s + ".dns.nextdns.io";
        if (!s.matches("[a-z0-9]([a-z0-9.-]*[a-z0-9])?") || s.indexOf('.') < 0) return null;
        return s;
    }

    static boolean isHotKey(int k) {
        return k == KeyEvent.KEYCODE_MENU || k == KeyEvent.KEYCODE_INFO || k == KeyEvent.KEYCODE_PROG_RED;
    }

    static void showDialog(final Activity act, boolean force) {
        try {
            if (act == null || act.isFinishing()) return;
            if (current != null && current.d != null && current.d.isShowing()) return;
            ensureLoaded();
            if (!force && (!loaded || asked)) return;

            final EditText et = new EditText(act);
            et.setSingleLine(true);
            et.setHint("c67df3.dns.nextdns.io");
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            String cur = DotResolver.host;
            et.setText(cur != null && cur.length() > 0 ? cur : DEFAULT_DNS);

            AlertDialog.Builder b = new AlertDialog.Builder(act);
            b.setTitle("Private DNS (NextDNS)");
            b.setMessage("DNS hostname daalo, jaise c67df3.dns.nextdns.io\n"
                    + "Khaali chhodke Save = DNS band.\n"
                    + "Baad mein badalne ke liye: MENU / INFO / RED button 3 baar dabao.");
            b.setView(et);
            b.setPositiveButton("Save", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) {
                    String raw = et.getText().toString();
                    String n = normalize(raw);
                    if (n == null) {
                        Toast.makeText(act, "Galat hostname: " + raw, Toast.LENGTH_LONG).show();
                        return;
                    }
                    save(n);
                    if (n.length() == 0) {
                        Toast.makeText(act, "DNS band (normal DNS)", Toast.LENGTH_LONG).show();
                    } else {
                        testAsync(act, n);
                    }
                }
            });
            b.setNegativeButton("Skip", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) { save(DotResolver.host); }
            });
            b.setCancelable(true);
            android.app.Dialog dlg = b.create();
            Dialog_ h = new Dialog_();
            h.d = dlg;
            current = h;
            dlg.show();
        } catch (Throwable t) { }
    }

    static void testAsync(final Activity act, final String host) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                String msg;
                try {
                    InetAddress[] r = DotResolver.testLookup(host, "example.com");
                    msg = "DNS chalu: " + host + " (example.com -> " + r[0].getHostAddress() + ")";
                } catch (Throwable e) {
                    msg = "DNS test fail (" + e.getMessage() + "). Port 853 band ho sakta hai; abhi normal DNS chalega.";
                }
                final String m = msg;
                try { act.runOnUiThread(new Runnable() { public void run() {
                    Toast.makeText(act, m, Toast.LENGTH_LONG).show(); } }); } catch (Throwable e) { }
            }
        }, "wdns-test");
        t.setDaemon(true);
        t.start();
    }

    static void wrapKeys(final Activity act) {
        try {
            final Window w = act.getWindow();
            final Window.Callback orig = w.getCallback();
            if (orig == null || Proxy.isProxyClass(orig.getClass())) return;
            Window.Callback p = (Window.Callback) Proxy.newProxyInstance(
                    Window.Callback.class.getClassLoader(), new Class<?>[]{Window.Callback.class},
                    new InvocationHandler() {
                        long t0; int n;
                        public Object invoke(Object o, Method m, Object[] a) throws Throwable {
                            if (a != null && a.length == 1 && a[0] instanceof KeyEvent
                                    && "dispatchKeyEvent".equals(m.getName())) {
                                KeyEvent e = (KeyEvent) a[0];
                                if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0
                                        && isHotKey(e.getKeyCode())) {
                                    long now = System.currentTimeMillis();
                                    if (now - t0 > 1500) n = 0;
                                    t0 = now;
                                    if (++n >= 3) { n = 0; showDialog(act, true); }
                                }
                            }
                            try { return m.invoke(orig, a); }
                            catch (InvocationTargetException ex) { throw ex.getCause() != null ? ex.getCause() : ex; }
                        }
                    });
            w.setCallback(p);
        } catch (Throwable t) { }
    }

    static final class Callbacks implements Application.ActivityLifecycleCallbacks {
        public void onActivityCreated(Activity a, Bundle b) { wrapKeys(a); }
        public void onActivityStarted(Activity a) { }
        public void onActivityResumed(Activity a) {
            // ShellActivity is a noHistory trampoline; wait for the real screen.
            if (a.getClass().getSimpleName().equals("ShellActivity")) return;
            showDialog(a, false);
        }
        public void onActivityPaused(Activity a) { }
        public void onActivityStopped(Activity a) { }
        public void onActivitySaveInstanceState(Activity a, Bundle b) { }
        public void onActivityDestroyed(Activity a) { }
    }
}

/* ------------------------------------------------------------------ */
/* DNS-over-TLS resolver (port 853, SNI = hostname, like Private DNS)  */
/* ------------------------------------------------------------------ */
final class DotResolver {
    static volatile String host;          // null/"" -> system DNS
    static volatile Runnable lazyInit;
    static int port = 853;                // overridable for tests
    static SSLSocketFactory factory;      // overridable for tests
    static HostnameVerifier verifier;     // overridable for tests

    static final class Blocked extends IOException {
        Blocked(String m) { super(m); }
    }

    private static final class Cached {
        final InetAddress[] addrs; final long exp;
        Cached(InetAddress[] a, long e) { addrs = a; exp = e; }
    }
    private static final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<String, Cached>();
    private static final Random RND = new Random();

    static boolean isIpLiteral(String n) {
        if (n.indexOf(':') >= 0) return true;
        return n.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }

    static InetAddress[] resolve(String name) throws IOException {
        Runnable li = lazyInit;
        if (li != null) { try { li.run(); } catch (Throwable t) { } }
        if (isIpLiteral(name)) return new InetAddress[]{InetAddress.getByName(name)};
        String h = host;
        if (h == null || h.length() == 0 || name.equalsIgnoreCase(h) || name.equalsIgnoreCase("localhost"))
            return InetAddress.getAllByName(name);
        String key = h + "|" + name.toLowerCase(Locale.US);
        long now = System.currentTimeMillis();
        Cached c = cache.get(key);
        if (c != null && c.exp > now) return c.addrs;
        try {
            int[] ttl = new int[]{300};
            InetAddress[] r = lookup(h, name, ttl);
            if (cache.size() > 4000) cache.clear();
            cache.put(key, new Cached(r, now + Math.max(20, Math.min(300, ttl[0])) * 1000L));
            return r;
        } catch (Blocked b) {
            throw new UnknownHostException(name + " (blocked/NXDOMAIN)");
        } catch (IOException e) {
            // DoT server unreachable (e.g. port 853 filtered) -> fail open to system DNS
            return InetAddress.getAllByName(name);
        }
    }

    /** For the "Save" test: no fallback, errors are visible. */
    static InetAddress[] testLookup(String h, String name) throws IOException {
        return lookup(h, name, new int[]{300});
    }

    private static InetAddress[] lookup(String h, String name, int[] ttlOut) throws IOException {
        Socket raw = new Socket();
        SSLSocket s = null;
        try {
            raw.connect(new InetSocketAddress(h, port), 5000);
            raw.setTcpNoDelay(true);
            raw.setSoTimeout(5000);
            SSLSocketFactory f = factory != null ? factory : (SSLSocketFactory) SSLSocketFactory.getDefault();
            s = (SSLSocket) f.createSocket(raw, h, port, true);
            s.setSoTimeout(5000);
            s.startHandshake();
            HostnameVerifier v = verifier != null ? verifier : HttpsURLConnection.getDefaultHostnameVerifier();
            if (!v.verify(h, s.getSession())) throw new IOException("DoT certificate mismatch");

            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            int idA = RND.nextInt(0x10000), idB = (idA + 1 + RND.nextInt(0xfffe)) & 0xffff;
            send(out, buildQuery(idA, name, 1));
            send(out, buildQuery(idB, name, 28));
            out.flush();

            List<InetAddress> v4 = new ArrayList<InetAddress>(), v6 = new ArrayList<InetAddress>();
            boolean negative = false;
            int got = 0;
            for (int i = 0; i < 2; i++) {
                byte[] m;
                try { m = recv(in); }
                catch (IOException e) { if (v4.size() + v6.size() > 0) break; throw e; }
                int[] r = parse(m, v4, v6);   // {id, rcode, minTtl}
                if (r[0] != idA && r[0] != idB) throw new IOException("DoT id mismatch");
                if (r[1] == 3 || r[1] == 5) negative = true;
                else if (r[1] != 0) throw new IOException("DoT rcode " + r[1]);
                if (r[2] >= 0) ttlOut[0] = Math.min(ttlOut[0], r[2]);
                got++;
            }
            List<InetAddress> all = new ArrayList<InetAddress>();
            for (InetAddress a : v4) if (!a.isAnyLocalAddress()) all.add(a);
            for (InetAddress a : v6) if (!a.isAnyLocalAddress()) all.add(a);
            if (all.isEmpty()) {
                if (negative || v4.size() + v6.size() > 0) throw new Blocked("blocked/NXDOMAIN");
                throw new Blocked("no address");
            }
            return all.toArray(new InetAddress[0]);
        } finally {
            try { if (s != null) s.close(); } catch (Throwable t) { }
            try { raw.close(); } catch (Throwable t) { }
        }
    }

    static byte[] buildQuery(int id, String name, int type) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(id >> 8); b.write(id);
        b.write(0x01); b.write(0x00);        // RD
        b.write(0); b.write(1);              // QDCOUNT
        b.write(0); b.write(0); b.write(0); b.write(0); b.write(0); b.write(0);
        String n = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        for (String label : n.split("\\.")) {
            byte[] lb = label.getBytes("US-ASCII");
            if (lb.length == 0 || lb.length > 63) throw new IOException("bad label");
            b.write(lb.length); b.write(lb);
        }
        b.write(0);
        b.write(type >> 8); b.write(type);
        b.write(0); b.write(1);              // IN
        return b.toByteArray();
    }

    private static void send(DataOutputStream o, byte[] m) throws IOException {
        o.writeShort(m.length); o.write(m);
    }

    private static byte[] recv(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        if (len < 12) throw new IOException("short DNS reply");
        byte[] m = new byte[len];
        in.readFully(m);
        return m;
    }

    private static int u16(byte[] m, int p) throws IOException {
        if (p + 2 > m.length) throw new IOException("truncated");
        return ((m[p] & 0xff) << 8) | (m[p + 1] & 0xff);
    }

    private static int skipName(byte[] m, int p) throws IOException {
        for (int guard = 0; guard < 130; guard++) {
            if (p >= m.length) throw new IOException("truncated name");
            int l = m[p] & 0xff;
            if (l == 0) return p + 1;
            if ((l & 0xC0) == 0xC0) return p + 2;
            p += l + 1;
        }
        throw new IOException("bad name");
    }

    /** returns {id, rcode, minTtl(-1 if no answers)} and appends A/AAAA records */
    static int[] parse(byte[] m, List<InetAddress> v4, List<InetAddress> v6) throws IOException {
        int id = u16(m, 0), flags = u16(m, 2), rcode = flags & 0xf;
        int qd = u16(m, 4), an = u16(m, 6), p = 12, minTtl = -1;
        for (int i = 0; i < qd; i++) { p = skipName(m, p) + 4; }
        for (int i = 0; i < an; i++) {
            p = skipName(m, p);
            int type = u16(m, p);
            if (p + 10 > m.length) throw new IOException("truncated rr");
            long ttl = ((m[p + 4] & 0xffL) << 24) | ((m[p + 5] & 0xff) << 16) | ((m[p + 6] & 0xff) << 8) | (m[p + 7] & 0xff);
            int rdlen = u16(m, p + 8);
            p += 10;
            if (p + rdlen > m.length) throw new IOException("truncated rdata");
            if ((type == 1 && rdlen == 4) || (type == 28 && rdlen == 16)) {
                byte[] a = new byte[rdlen];
                System.arraycopy(m, p, a, 0, rdlen);
                (type == 1 ? v4 : v6).add(InetAddress.getByAddress(a));
                int t = (int) Math.min(ttl, 86400L);
                minTtl = minTtl < 0 ? t : Math.min(minTtl, t);
            }
            p += rdlen;
        }
        return new int[]{id, rcode, minTtl};
    }
}

/* ------------------------------------------------------------------ */
/* Local HTTP proxy (CONNECT + plain http) using DotResolver           */
/* ------------------------------------------------------------------ */
final class LocalProxy {
    private static final ExecutorService POOL = Executors.newCachedThreadPool(new ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "wdns-conn");
            t.setDaemon(true);
            return t;
        }
    });

    static int start() {
        try {
            final ServerSocket ss = new ServerSocket(0, 128, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
            Thread t = new Thread(new Runnable() {
                public void run() {
                    for (;;) {
                        try {
                            final Socket c = ss.accept();
                            POOL.execute(new Conn(c));
                        } catch (IOException e) {
                            if (ss.isClosed()) return;
                        } catch (Throwable e) { }
                    }
                }
            }, "wdns-accept");
            t.setDaemon(true);
            t.start();
            return ss.getLocalPort();
        } catch (Throwable e) {
            return -1;
        }
    }

    static final class Conn implements Runnable {
        final Socket client;
        Conn(Socket c) { client = c; }

        public void run() {
            Socket up = null;
            try {
                client.setTcpNoDelay(true);
                client.setSoTimeout(30000);
                InputStream cin = new BufferedInputStream(client.getInputStream(), 16384);
                OutputStream cout = client.getOutputStream();
                String head = readHead(cin);
                if (head == null) return;
                int eol = head.indexOf("\r\n");
                String line = head.substring(0, eol);
                String[] parts = line.split(" ");
                if (parts.length < 3) { reply(cout, "400 Bad Request"); return; }
                String method = parts[0], target = parts[1];
                String host; int port; byte[] firstBytes = null;
                boolean tunnel = method.equalsIgnoreCase("CONNECT");
                if (tunnel) {
                    String[] hp = splitHostPort(target, 443);
                    host = hp[0]; port = Integer.parseInt(hp[1]);
                } else {
                    String lower = target.toLowerCase(Locale.US);
                    if (!lower.startsWith("http://")) { reply(cout, "400 Bad Request"); return; }
                    String rest = target.substring(7);
                    int slash = rest.indexOf('/');
                    String auth = slash >= 0 ? rest.substring(0, slash) : rest;
                    String path = slash >= 0 ? rest.substring(slash) : "/";
                    String[] hp = splitHostPort(auth, 80);
                    host = hp[0]; port = Integer.parseInt(hp[1]);
                    StringBuilder sb = new StringBuilder();
                    sb.append(method).append(' ').append(path).append(' ').append(parts[2]).append("\r\n");
                    for (String h : head.substring(eol + 2).split("\r\n")) {
                        if (h.length() == 0) continue;
                        String hl = h.toLowerCase(Locale.US);
                        if (hl.startsWith("proxy-") || hl.startsWith("connection:")) continue;
                        sb.append(h).append("\r\n");
                    }
                    sb.append("Connection: close\r\n\r\n");
                    firstBytes = sb.toString().getBytes("ISO-8859-1");
                }
                try {
                    up = connect(host, port);
                } catch (IOException e) {
                    reply(cout, "502 Bad Gateway");
                    return;
                }
                client.setSoTimeout(0);
                if (tunnel) {
                    cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes("ISO-8859-1"));
                    cout.flush();
                } else {
                    up.getOutputStream().write(firstBytes);
                }
                pipe(cin, cout, client, up);
            } catch (Throwable e) {
                try { reply(client.getOutputStream(), "502 Bad Gateway"); } catch (Throwable x) { }
            } finally {
                try { client.close(); } catch (Throwable x) { }
                try { if (up != null) up.close(); } catch (Throwable x) { }
            }
        }
    }

    static String[] splitHostPort(String s, int defPort) {
        String h = s; String p = String.valueOf(defPort);
        if (s.startsWith("[")) {
            int e = s.indexOf(']');
            h = s.substring(1, e);
            if (s.length() > e + 2 && s.charAt(e + 1) == ':') p = s.substring(e + 2);
        } else {
            int c = s.lastIndexOf(':');
            if (c >= 0 && s.indexOf(':') == c) { h = s.substring(0, c); p = s.substring(c + 1); }
        }
        return new String[]{h, p};
    }

    static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0, c;
        while ((c = in.read()) >= 0) {
            b.write(c);
            if (b.size() > 32768) return null;
            if ((state == 0 || state == 2) && c == '\r') state++;
            else if ((state == 1 || state == 3) && c == '\n') state++;
            else state = (c == '\r') ? 1 : 0;
            if (state == 4) return new String(b.toByteArray(), "ISO-8859-1");
        }
        return null;
    }

    static void reply(OutputStream o, String status) throws IOException {
        o.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes("ISO-8859-1"));
        o.flush();
    }

    static Socket connect(String host, int port) throws IOException {
        InetAddress[] addrs = DotResolver.resolve(host);
        IOException last = null;
        for (InetAddress a : addrs) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(a, port), 8000);
                s.setTcpNoDelay(true);
                return s;
            } catch (IOException e) {
                last = e;
                try { s.close(); } catch (Throwable t) { }
            }
        }
        throw last != null ? last : new UnknownHostException(host);
    }

    static void pipe(final InputStream cin, final OutputStream cout, final Socket client, final Socket up)
            throws IOException {
        final OutputStream uout = up.getOutputStream();
        final InputStream uin = up.getInputStream();
        Future<?> f = POOL.submit(new Runnable() {
            public void run() {
                copy(cin, uout);
                try { up.shutdownOutput(); } catch (Throwable e) { }
            }
        });
        copy(uin, cout);
        try { client.shutdownOutput(); } catch (Throwable e) { }
        try { f.get(30, TimeUnit.SECONDS); } catch (Throwable e) { }
    }

    static void copy(InputStream in, OutputStream out) {
        byte[] b = new byte[16384];
        try {
            int n;
            while ((n = in.read(b)) >= 0) { out.write(b, 0, n); out.flush(); }
        } catch (IOException e) { }
    }
}
