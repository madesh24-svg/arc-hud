package io.archud;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ARC LINK: a tiny web page served by the TV on the home network. A phone opens it in any browser,
 * enters the PIN shown in ARC SETTINGS and sends a YouTube link (opens in SmartTube) or a web address
 * (opens in the browser). Off by default; switched on in ARC SETTINGS.
 *
 * Safety: only private/loopback client addresses are served, every action needs the PIN (5 wrong tries
 * lock it for a minute), requests are size- and time-limited, and nothing is stored or sent anywhere.
 * The server lives as long as the app's process, which the home screen keeps running.
 */
final class LinkServer {
    static final int PORT = 8765;
    private static final int MAX_HEAD = 8192;
    private static final int MAX_BODY = 4096;
    private static final String YOUTUBE = "com.google.android.youtube.tv";
    private static final int MAX_FAILS = 5;
    private static final long LOCK_MS = 60_000;
    /** Largest video accepted; the TV's free storage usually limits it first. */
    private static final long MAX_VIDEO = 450L * 1024 * 1024;
    /** Space always left free on the TV after a video is stored. */
    private static final long RESERVE = 100L * 1024 * 1024;
    static final String VIDEO_PREFIX = "arclink-video-";
    /** Largest photo accepted; the phone sends TV-sized JPEGs, normally a few hundred KB. */
    private static final long MAX_IMAGE = 4L * 1024 * 1024;
    /** Largest song accepted (a normal MP3 or AAC is 3 to 12 MB) and largest cover picture. */
    private static final long MAX_AUDIO = 32L * 1024 * 1024;
    private static final long MAX_COVER = 512L * 1024;

    private static LinkServer instance;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ServerSocket server;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private volatile boolean closed;
    private int fails;
    private boolean uploading;
    private long lockedUntil;

    private LinkServer(Context app, ServerSocket server) {
        this.app = app;
        this.server = server;
    }

    // ---------------------------------------------------------------- lifecycle

    /** Starts or stops the server so it matches the ARC LINK switch. Safe to call at any time. */
    static synchronized void sync(Context context) {
        Context app = context.getApplicationContext();
        boolean wanted = Prefs.get(app).getBoolean(Prefs.LINK_ON, false);
        open(app, wanted);
        // the service is what keeps the process alive when another app is in front
        if (wanted) {
            LinkService.start(app);
            WatchdogJob.schedule(app);
        } else {
            LinkService.stop(app);
            WatchdogJob.cancel(app);
        }
    }

    /** Opens or closes the listening socket only; LinkService calls this one. */
    static synchronized void open(Context context, boolean wanted) {
        Context app = context.getApplicationContext();
        if (wanted && instance == null) {
            try {
                cleanStale(app);
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new java.net.InetSocketAddress(PORT));
                instance = new LinkServer(app, ss);
                Thread t = new Thread(instance::acceptLoop, "arclink-accept");
                t.setDaemon(true);
                t.start();
                Announcer.start(app);
            } catch (IOException e) {
                instance = null;
            }
        } else if (!wanted && instance != null) {
            instance.close();
            instance = null;
            Announcer.stop();
        }
    }

    static synchronized boolean running() {
        return instance != null;
    }

    private void close() {
        closed = true;
        pool.shutdownNow();
        try {
            server.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                final Socket s = server.accept();
                pool.execute(() -> handle(s));
            } catch (IOException | RuntimeException e) {
                if (!closed) {
                    // the socket died on its own (network change): forget it so LinkService reopens it
                    synchronized (LinkServer.class) {
                        if (instance == this) {
                            instance = null;
                        }
                    }
                    close();
                }
                return;
            }
        }
    }

    // ---------------------------------------------------------------- PIN

    /** The 4-digit PIN, created on first use. */
    static String pin(Context c) {
        String p = Prefs.get(c).getString(Prefs.LINK_PIN, "");
        if (p.length() != 4) {
            p = newPin(c);
        }
        return p;
    }

    static String newPin(Context c) {
        String p = String.format(Locale.US, "%04d", new SecureRandom().nextInt(10000));
        Prefs.get(c).edit().putString(Prefs.LINK_PIN, p).apply();
        return p;
    }

    /** What to type into the phone's browser, or null when the TV has no local address. */
    static String address() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        return "http://" + a.getHostAddress() + ":" + PORT;
                    }
                }
            }
        } catch (IOException ignored) {
            // no address
        }
        return null;
    }

    /** 0 = accepted; otherwise the HTTP status to answer with (403 wrong PIN, 429 locked). */
    private synchronized int check(String given, Socket s) {
        long now = System.currentTimeMillis();
        if (now < lockedUntil) {
            return 429;
        }
        String expected = pin(app);
        if (given != null && MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8))) {
            fails = 0;
            Heartbeat.noteContact(s.getInetAddress().getHostAddress());
            return 0;
        }
        if (++fails >= MAX_FAILS) {
            fails = 0;
            lockedUntil = now + LOCK_MS;
        }
        return 403;
    }

    // ---------------------------------------------------------------- HTTP

    private void handle(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(5000);
            if (!NetPolicy.isLocal(s.getInetAddress())) {
                return;
            }
            InputStream in = new BufferedInputStream(s.getInputStream());
            String head = readHead(in);
            if (head == null) {
                return;
            }
            String[] lines = head.split("\r\n");
            String[] request = lines[0].split(" ");
            if (request.length < 2) {
                reply(s, 400, "text/plain", "Bad request");
                return;
            }
            long length = 0;
            long size = 0;
            String pin = null;
            String fileName = null;
            String session = "";
            long imagePos = 0;
            long imageTotal = 0;
            String songTitle = "";
            String songArtist = "";
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c <= 0) {
                    continue;
                }
                String name = lines[i].substring(0, c).trim().toLowerCase(Locale.US);
                String value = lines[i].substring(c + 1).trim();
                if ("content-length".equals(name)) {
                    try {
                        length = Long.parseLong(value);
                    } catch (NumberFormatException e) {
                        length = -1;
                    }
                } else if ("x-pin".equals(name)) {
                    pin = value;
                } else if ("x-name".equals(name)) {
                    fileName = value;
                } else if ("x-session".equals(name)) {
                    session = value;
                } else if ("x-pos".equals(name)) {
                    imagePos = number(value, 0, 9999);
                } else if ("x-total".equals(name)) {
                    imageTotal = number(value, 0, 9999);
                } else if ("x-title".equals(name)) {
                    songTitle = value;
                } else if ("x-artist".equals(name)) {
                    songArtist = value;
                } else if ("x-size".equals(name)) {
                    try {
                        size = Long.parseLong(value);
                    } catch (NumberFormatException e) {
                        size = -1;
                    }
                }
            }
            String method = request[0];
            String path = request[1];
            if ("GET".equals(method) && ("/".equals(path) || path.startsWith("/?"))) {
                reply(s, 200, "text/html; charset=utf-8", page());
            } else if ("POST".equals(method) && "/open".equals(path)) {
                if (length < 0 || length > MAX_BODY) {
                    reply(s, 400, "text/plain", "Too long.");
                    return;
                }
                int gate = check(pin, s);
                if (gate == 429) {
                    reply(s, 429, "text/plain", "Too many wrong PINs. Wait a minute.");
                    return;
                }
                if (gate != 0) {
                    reply(s, 403, "text/plain", "Wrong PIN.");
                    return;
                }
                String body = readBody(in, (int) length);
                open(s, form(body, "url"));
            } else if ("POST".equals(method) && ("/videocheck".equals(path) || "/video".equals(path))) {
                int gate = check(pin, s);
                if (gate == 429) {
                    reply(s, 429, "text/plain", "Too many wrong PINs. Wait a minute.");
                    return;
                }
                if (gate != 0) {
                    reply(s, 403, "text/plain", "Wrong PIN.");
                    return;
                }
                if ("/videocheck".equals(path)) {
                    String problem = videoRoom(size);
                    reply(s, problem == null ? 200 : 413, "text/plain", problem == null ? "OK" : problem);
                } else {
                    upload(s, in, length, fileName);
                }
            } else if ("POST".equals(method) && "/play".equals(path)) {
                if (length < 0 || length > MAX_BODY) {
                    reply(s, 400, "text/plain", "Too long.");
                    return;
                }
                int gate = check(pin, s);
                if (gate == 429) {
                    reply(s, 429, "text/plain", "Too many wrong PINs. Wait a minute.");
                    return;
                }
                if (gate != 0) {
                    reply(s, 403, "text/plain", "Wrong PIN.");
                    return;
                }
                play(s, readBody(in, (int) length));
            } else if ("POST".equals(method) && path.startsWith("/image")) {
                if (!authorized(s, pin)) {
                    return;
                }
                image(s, in, path, length, session, (int) imagePos, (int) imageTotal);
            } else if ("POST".equals(method)
                    && ("/apps".equals(path) || "/launch".equals(path) || "/ytplay".equals(path)
                    || "/key".equals(path) || "/adbenable".equals(path)
                    || "/type".equals(path) || "/ytsearch".equals(path) || "/state".equals(path))) {
                if (length < 0 || length > MAX_BODY) {
                    reply(s, 400, "text/plain", "Too long.");
                    return;
                }
                if (!authorized(s, pin)) {
                    return;
                }
                String body = readBody(in, (int) length);
                if ("/apps".equals(path)) {
                    apps(s);
                } else if ("/launch".equals(path)) {
                    launch(s, form(body, "package"));
                } else if ("/key".equals(path)) {
                    key(s, form(body, "k"), (int) number(form(body, "n"), 0, 300));
                } else if ("/adbenable".equals(path)) {
                    adbEnable(s);
                } else if ("/type".equals(path)) {
                    atvType(s, form(body, "text"));
                } else if ("/ytsearch".equals(path)) {
                    atvYoutube(s, form(body, "q"));
                } else if ("/state".equals(path)) {
                    atvState(s);
                } else {
                    ytplay(s, form(body, "q"), (int) number(form(body, "n"), 0, 19));
                }
            } else if ("POST".equals(method) && path.startsWith("/audio")) {
                if (!authorized(s, pin)) {
                    return;
                }
                audio(s, in, path, length, session, (int) imagePos, (int) imageTotal, songTitle, songArtist, fileName);
            } else if ("POST".equals(method) && ("/beacon/list".equals(path) || "/beacon/send".equals(path))) {
                if (length < 0 || length > MAX_BODY) {
                    reply(s, 400, "text/plain", "Too long.");
                    return;
                }
                if (!authorized(s, pin)) {
                    return;
                }
                String body = readBody(in, (int) length);
                if ("/beacon/list".equals(path)) {
                    beaconList(s);
                } else {
                    beaconSend(s, form(body, "name"), form(body, "k"), (int) number(form(body, "n"), 0, 300));
                }
            } else {
                reply(s, 404, "text/plain", "Not found");
            }
        } catch (IOException | RuntimeException e) {
            // a bad or dropped connection is simply ignored
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (buf.size() < MAX_HEAD) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            buf.write(b);
            if ((state == 0 || state == 2) && b == '\r') {
                state++;
            } else if ((state == 1 || state == 3) && b == '\n') {
                state++;
            } else {
                state = b == '\r' ? 1 : 0;
            }
            if (state == 4) {
                return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
            }
        }
        return null;
    }

    private static String readBody(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int got = 0;
        while (got < length) {
            int n = in.read(data, got, length - got);
            if (n < 0) {
                break;
            }
            got += n;
        }
        return new String(data, 0, got, StandardCharsets.UTF_8);
    }

    /** Starts the one-time authorization of ARC's adb key; the TV then shows an ALLOW dialog to tap. */
    private void adbEnable(Socket s) throws IOException {
        if (!AdbClient.available()) {
            reply(s, 409, "text/plain", "This TV does not offer network adb, so real keys are not available here.");
            return;
        }
        AdbClient.startEnabling(app);
        reply(s, 200, "text/plain", "Look at the TV: tick Always allow and tap ALLOW.");
    }

    /** Types text: YouTube gets a search link; any other app gets the text put into its selected text box. */
    private void atvType(Socket s, String text) throws IOException {
        if (text.isEmpty()) {
            reply(s, 400, "text/plain", "Nothing to type.");
        } else if (YOUTUBE.equals(ArcAccessibility.foreground())) {
            searchYoutube(s, text.trim());
        } else {
            String done = ArcAccessibility.setText(text);
            if (done == null) {
                reply(s, 409, "text/plain", "Turn on ARC remote control under Settings > Accessibility > Services "
                        + "to type into text boxes.");
            } else {
                reply(s, 200, "text/plain", done);
            }
        }
    }

    private void atvYoutube(Socket s, String query) throws IOException {
        if (query.isEmpty()) {
            reply(s, 400, "text/plain", "Nothing to search for.");
        } else {
            searchYoutube(s, query);
        }
    }

    /** Opens YouTube's results by starting the YouTube TV app with a link; spaces must be %20 (a "+" is literal). */
    private void searchYoutube(Socket s, String query) throws IOException {
        String q = java.net.URLEncoder.encode(query, "UTF-8").replace("+", "%20");
        Intent open = new Intent(Intent.ACTION_VIEW,
                android.net.Uri.parse("https://www.youtube.com/results?search_query=" + q));
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (app.getPackageManager().getLaunchIntentForPackage(YOUTUBE) != null) {
            open.setPackage(YOUTUBE);
        }
        try {
            app.startActivity(open);
            reply(s, 200, "text/plain", "Searching YouTube on the TV.");
        } catch (android.content.ActivityNotFoundException e) {
            reply(s, 404, "text/plain", "YouTube is not installed on this TV.");
        }
    }

    /** What the phone's REMOTE screen shows: whether real keys are possible and enabled, the front app, the volume. */
    private void atvState(Socket s) throws IOException {
        boolean module = AdbClient.available();
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        String front = ArcAccessibility.foreground();
        reply(s, 200, "text/plain", "module=" + (module ? 1 : 0)
                + "\npaired=" + (AdbClient.authorized(app) ? 1 : 0)
                + "\nwaiting=" + (AdbClient.state() == AdbClient.WAITING ? 1 : 0)
                + "\ntvid=" + Announcer.id(app)
                + "\ntvname=" + Announcer.name(app)
                + "\ntvmac=" + Announcer.mac()
                + "\nscreen=" + Announcer.screen(app)
                + "\ncaps=" + Capabilities.tokens(app)
                + "\nforeground=" + (front == null ? "" : front)
                + "\nvolume=" + cur + "/" + max
                + "\nmuted=" + (am.isStreamMute(AudioManager.STREAM_MUSIC) ? 1 : 0)
                + "\nerror=" + AdbClient.lastError() + "\n");
    }

    private static String form(String body, String key) {
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim();
                } catch (IOException e) {
                    return "";
                }
            }
        }
        return "";
    }

    private String page() throws IOException {
        try (InputStream in = app.getAssets().open("arclink.html")) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[2048];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void reply(Socket s, int code, String type, String body) throws IOException {
        String status = code == 200 ? "OK" : (code == 400 ? "Bad Request" : (code == 403 ? "Forbidden"
                : (code == 404 ? "Not Found" : (code == 429 ? "Too Many Requests" : (code == 413 ? "Payload Too Large" : "Error")))));
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + status + "\r\nContent-Type: " + type
                + "\r\nContent-Length: " + data.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.flush();
    }

    // ---------------------------------------------------------------- video upload

    /** Deletes video files left behind earlier, except the one the player is showing. */
    static void cleanStale(Context c) {
        File[] files = c.getCacheDir().listFiles();
        if (files == null) {
            return;
        }
        String playing = PlayerActivity.current();
        boolean photos = ImageStore.isOpen();
        boolean songs = AudioStore.isOpen();
        for (File f : files) {
            if (f.getName().startsWith(VIDEO_PREFIX) && !f.getAbsolutePath().equals(playing)) {
                f.delete();
            } else if (f.getName().startsWith(ImageStore.PREFIX) && !photos) {
                f.delete();
            } else if (f.getName().startsWith(AudioStore.PREFIX) && !songs) {
                f.delete();
            }
        }
    }

    /** null = a video of this size can be stored now; otherwise what to tell the phone. */
    private String videoRoom(long size) {
        if (size <= 0) {
            return "Empty or unknown file size.";
        }
        if (size > MAX_VIDEO) {
            return "Too big. The TV can take about " + (MAX_VIDEO / 1048576) + " MB at most.";
        }
        synchronized (this) {
            if (uploading) {
                return "Another upload is still running.";
            }
            cleanStale(app);
        }
        long free = app.getCacheDir().getUsableSpace();
        if (size + RESERVE > free) {
            return "Not enough free space on the TV (" + (free / 1048576) + " MB free). "
                    + "Press BACK on the TV to close the current video, or send a smaller file.";
        }
        return null;
    }

    private static String videoExtension(String rawName) {
        String name = decode(rawName);
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.US) : "";
        for (String ok : new String[] {"mp4", "mkv", "webm", "mov", "m4v", "3gp", "avi", "ts"}) {
            if (ok.equals(ext)) {
                return ext;
            }
        }
        return "mp4";
    }

    private static String decode(String raw) {
        if (raw == null) {
            return "video";
        }
        try {
            String s = URLDecoder.decode(raw, "UTF-8");
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < s.length() && out.length() < 80; i++) {
                char ch = s.charAt(i);
                out.append(ch < 32 ? ' ' : ch);
            }
            return out.length() == 0 ? "video" : out.toString();
        } catch (IOException | RuntimeException e) {
            return "video";
        }
    }

    private void upload(Socket s, InputStream in, long length, String rawName) throws IOException {
        String problem = videoRoom(length);
        if (problem != null) {
            reply(s, 413, "text/plain", problem);
            return;
        }
        synchronized (this) {
            if (uploading) {
                reply(s, 413, "text/plain", "Another upload is still running.");
                return;
            }
            uploading = true;
        }
        long stamp = System.currentTimeMillis();
        File part = new File(app.getCacheDir(), VIDEO_PREFIX + stamp + ".part");
        File done = new File(app.getCacheDir(), VIDEO_PREFIX + stamp + "." + videoExtension(rawName));
        boolean ok = false;
        try {
            s.setSoTimeout(30000);
            try (FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[65536];
                long left = length;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) {
                        break;
                    }
                    out.write(buf, 0, n);
                    left -= n;
                }
                if (left > 0) {
                    throw new IOException("upload ended early");
                }
            }
            if (!part.renameTo(done)) {
                throw new IOException("could not store the file");
            }
            ok = true;
            app.startActivity(new Intent(app, PlayerActivity.class)
                    .putExtra(PlayerActivity.EXTRA_FILE, done.getAbsolutePath())
                    .putExtra(PlayerActivity.EXTRA_TITLE, decode(rawName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            reply(s, 200, "text/plain", "Playing on the TV.");
        } catch (IOException e) {
            part.delete();
            try {
                reply(s, 500, "text/plain", "Upload failed: " + e.getMessage());
            } catch (IOException ignored) {
                // the phone has already gone
            }
        } finally {
            synchronized (this) {
                uploading = false;
            }
            if (!ok) {
                part.delete();
            }
        }
    }

    // ---------------------------------------------------------------- photos from the phone

    /** Checks the PIN; on failure the reply has already been sent and false is returned. */
    private boolean authorized(Socket s, String given) throws IOException {
        int gate = check(given, s);
        if (gate == 0) {
            return true;
        }
        if (gate == 429) {
            reply(s, 429, "text/plain", "Too many wrong PINs. Wait a minute.");
        } else {
            reply(s, 403, "text/plain", "Wrong PIN.");
        }
        return false;
    }

    /**
     * ARC PHOTOS. /imageput stores one TV-sized photo (headers X-Session, X-Pos, X-Total; body = JPEG),
     * /imageshow puts a stored photo on screen, /imagestate tells the phone what is on screen (so a remote
     * LEFT/RIGHT on the TV is followed), /imagestop closes the viewer.
     */
    private void image(Socket s, InputStream in, String path, long length, String session, int place,
            int count) throws IOException {
        if ("/imagestate".equals(path)) {
            reply(s, 200, "text/plain", ImageStore.state());
            return;
        }
        if ("/imagestop".equals(path)) {
            ImageActivity.closeIfOpen();
            reply(s, 200, "text/plain", "Closed.");
            return;
        }
        boolean put = "/imageput".equals(path);
        if (!put && !"/imageshow".equals(path)) {
            reply(s, 404, "text/plain", "Not found");
            return;
        }
        if (!session.matches("[A-Za-z0-9]{4,24}") || place < 1 || count < place) {
            reply(s, 400, "text/plain", "Bad photo request.");
            return;
        }
        if (!put) {
            if (!ImageStore.show(session, place, count)) {
                reply(s, 409, "text/plain", "That photo is not on the TV yet.");
                return;
            }
            app.startActivity(new Intent(app, ImageActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            reply(s, 200, "text/plain", "Showing on the TV.");
            return;
        }
        if (length <= 0 || length > MAX_IMAGE) {
            reply(s, 413, "text/plain", "Photo too large.");
            return;
        }
        if (length + RESERVE > app.getCacheDir().getUsableSpace()) {
            reply(s, 413, "text/plain", "Not enough free space on the TV.");
            return;
        }
        File part = new File(app.getCacheDir(), ImageStore.PREFIX + session + "-" + place + ".part");
        File done = ImageStore.file(app, session, place);
        boolean ok = false;
        try {
            s.setSoTimeout(15000);
            try (FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[32768];
                long left = length;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) {
                        break;
                    }
                    out.write(buf, 0, n);
                    left -= n;
                }
                if (left > 0) {
                    throw new IOException("photo ended early");
                }
            }
            if (done.exists() && !done.delete()) {
                throw new IOException("could not replace the photo");
            }
            if (!part.renameTo(done)) {
                throw new IOException("could not store the photo");
            }
            ImageStore.add(session, place, count, done);
            ok = true;
            reply(s, 200, "text/plain", "OK");
        } finally {
            if (!ok) {
                part.delete();
            }
        }
    }

    // ---------------------------------------------------------------- voice commands from the phone

    /** The apps that can be opened from the TV's home, one "name TAB package" per line. */
    private void apps(Socket s) throws IOException {
        PackageManager pm = app.getPackageManager();
        Map<String, String> found = new LinkedHashMap<>();
        for (String category : new String[] {Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            List<ResolveInfo> list = pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(category), 0);
            for (ResolveInfo ri : list) {
                String name = ri.activityInfo.packageName;
                if (!found.containsKey(name) && found.size() < 150) {
                    found.put(name, String.valueOf(ri.loadLabel(pm)).replace('\t', ' ').replace('\n', ' '));
                }
            }
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : found.entrySet()) {
            out.append(e.getValue()).append('\t').append(e.getKey()).append('\n');
        }
        reply(s, 200, "text/plain; charset=utf-8", out.toString());
    }

    /**
     * Pause, play, forward and rewind for whatever app is playing (they go to its media session, 10 seconds per
     * forward or rewind press), and the TV's volume. k = play, pause, forward, rewind, up, down, set, mute, unmute;
     * n = presses for forward and rewind, percent for the volume.
     */
    private void key(Socket s, String k, int n) throws IOException {
        // lighting the screen needs neither adb nor accessibility: ARC does it itself (this is the end of POWER ON)
        if ("screenon".equals(k)) {
            String woke = ScreenControl.wake(app);
            reply(s, ScreenControl.DONE.equals(woke) ? 200 : 409, "text/plain", woke);
            return;
        }
        // real key presses for every app through the TV's own adb, once the user has tapped ALLOW for ARC's key
        int adbCode = AdbClient.keycode(k);
        if (adbCode != 0 && AdbClient.authorized(app)) {
            try {
                int times = k.startsWith("nav") || k.startsWith("scroll") ? Math.max(1, Math.min(20, n)) : 1;
                for (int i = 0; i < times; i++) {
                    AdbClient.key(app, adbCode);
                    if (i < times - 1) {
                        Thread.sleep(150);
                    }
                }
                reply(s, 200, "text/plain", "Done.");
                return;
            } catch (IOException e) {
                // fall through to the older routes below
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                reply(s, 200, "text/plain", "Interrupted.");
                return;
            }
        }
        if ("volup".equals(k)) {
            k = "up";
        } else if ("voldown".equals(k)) {
            k = "down";
        }
        if (ArcAccessibility.handles(k)) {
            String done = ArcAccessibility.run(k, n);
            if (done == null) {
                reply(s, 409, "text/plain", "Remote control is off on the TV. Turn on ARC remote control under "
                        + "Settings > Accessibility > Services.");
            } else {
                reply(s, 200, "text/plain", done);
            }
            return;
        }
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        int code = 0;
        switch (k) {
            case "play":
                code = KeyEvent.KEYCODE_MEDIA_PLAY;
                break;
            case "pause":
                code = KeyEvent.KEYCODE_MEDIA_PAUSE;
                break;
            case "forward":
                code = KeyEvent.KEYCODE_MEDIA_FAST_FORWARD;
                break;
            case "rewind":
                code = KeyEvent.KEYCODE_MEDIA_REWIND;
                break;
            default:
                break;
        }
        if (code != 0) {
            int times = code == KeyEvent.KEYCODE_MEDIA_PLAY || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                    ? 1 : Math.max(1, Math.min(30, n));
            for (int i = 0; i < times; i++) {
                long t = SystemClock.uptimeMillis();
                am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0));
                am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0));
                if (i < times - 1) {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
            reply(s, 200, "text/plain", "Done.");
            return;
        }
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int target;
        switch (k) {
            case "up":
                target = cur + Math.max(1, Math.round((n == 0 ? 10 : n) * max / 100f));
                break;
            case "down":
                target = cur - Math.max(1, Math.round((n == 0 ? 10 : n) * max / 100f));
                break;
            case "set":
                target = Math.round(Math.min(100, n) * max / 100f);
                break;
            case "mute":
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI);
                reply(s, 200, "text/plain", "Muted.");
                return;
            case "unmute":
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE,
                        AudioManager.FLAG_SHOW_UI);
                reply(s, 200, "text/plain", "Sound on.");
                return;
            default:
                reply(s, 400, "text/plain", "Unknown control.");
                return;
        }
        target = Math.max(0, Math.min(max, target));
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI);
        reply(s, 200, "text/plain", "Volume " + Math.round(100f * target / max) + " percent.");
    }

    /** Opens an installed app by package name. */
    private void launch(Socket s, String pkg) throws IOException {
        if (!pkg.matches("[A-Za-z0-9._]{3,100}")) {
            reply(s, 400, "text/plain", "Bad app name.");
            return;
        }
        PackageManager pm = app.getPackageManager();
        Intent open = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (open == null) {
            open = pm.getLaunchIntentForPackage(pkg);
        }
        if (open == null) {
            reply(s, 404, "text/plain", "That app is not installed on the TV.");
            return;
        }
        app.startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        reply(s, 200, "text/plain", "Opened.");
    }

    /**
     * Searches SmartTube (through its own search provider, no internet needed from ARC) and plays result
     * number n; the answer names what is playing. When SmartTube gives no result its search screen opens.
     */
    private void ytplay(Socket s, String query, int n) throws IOException {
        if (query.isEmpty() || query.length() > 120) {
            reply(s, 400, "text/plain", "Nothing to search for.");
            return;
        }
        List<SearchResult> results;
        try {
            results = new SmartTubeProvider().search(app, query);
        } catch (IOException e) {
            reply(s, 502, "text/plain", "SmartTube did not answer. Is it installed on the TV?");
            return;
        }
        SearchResult pick = null;
        SearchResult all = null;
        int seen = 0;
        for (SearchResult r : results) {
            if (r.pinned) {
                all = r;
            } else if (seen++ == n) {
                pick = r;
            }
        }
        if (pick == null && seen > 0 && n >= seen) {
            reply(s, 404, "text/plain", "There are no more results.");
            return;
        }
        SearchResult chosen = pick != null ? pick : all;
        if (chosen == null) {
            reply(s, 404, "text/plain", "SmartTube found nothing.");
            return;
        }
        app.startActivity(new Intent(chosen.intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        reply(s, 200, "text/plain; charset=utf-8", pick != null ? "Playing " + pick.title
                : "Opened SmartTube's search for " + query);
    }

    // ---------------------------------------------------------------- songs from the phone

    /**
     * ARC AUDIO. /audioput stores one song (headers X-Session, X-Pos, X-Total, X-Title, X-Artist, X-Name;
     * body = the audio file), /audiocover stores its cover picture, /audioplay makes a stored song the
     * current one, /audiotoggle /audionext /audioprev /audioseek (X-Pos = seconds) control playback,
     * /audiostate tells the phone what is playing (so the TV remote is followed), /audiostop closes it.
     */
    private void audio(Socket s, InputStream in, String path, long length, String session, int place, int count,
            String rawTitle, String rawArtist, String rawName) throws IOException {
        if ("/audiostate".equals(path)) {
            reply(s, 200, "text/plain", AudioStore.state());
            return;
        }
        if ("/audiostop".equals(path)) {
            AudioActivity.closeIfOpen();
            reply(s, 200, "text/plain", "Closed.");
            return;
        }
        if ("/audiotoggle".equals(path) || "/audionext".equals(path) || "/audioprev".equals(path)
                || "/audioseek".equals(path)) {
            if (!AudioStore.isOpen()) {
                reply(s, 409, "text/plain", "Nothing is playing.");
                return;
            }
            AudioActivity.command(path.substring(6), place);
            reply(s, 200, "text/plain", "OK");
            return;
        }
        boolean put = "/audioput".equals(path);
        boolean cover = "/audiocover".equals(path);
        if (!put && !cover && !"/audioplay".equals(path)) {
            reply(s, 404, "text/plain", "Not found");
            return;
        }
        if (!session.matches("[A-Za-z0-9]{4,24}") || place < 1 || count < place) {
            reply(s, 400, "text/plain", "Bad song request.");
            return;
        }
        if (!put && !cover) {
            if (!AudioStore.show(session, place, count)) {
                reply(s, 409, "text/plain", "That song is not on the TV yet.");
                return;
            }
            app.startActivity(new Intent(app, AudioActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            reply(s, 200, "text/plain", "Playing on the TV.");
            return;
        }
        if (length <= 0 || length > (put ? MAX_AUDIO : MAX_COVER)) {
            reply(s, 413, "text/plain", put ? "Song too large. The TV takes about 32 MB at most." : "Cover too large.");
            return;
        }
        if (length + RESERVE > app.getCacheDir().getUsableSpace()) {
            reply(s, 413, "text/plain", "Not enough free space on the TV.");
            return;
        }
        File part = new File(app.getCacheDir(), AudioStore.PREFIX + session + "-" + place + (cover ? "c" : "") + ".part");
        File done = AudioStore.file(app, session, place, cover ? "c.jpg" : audioExtension(rawName));
        boolean ok = false;
        try {
            s.setSoTimeout(15000);
            try (FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[32768];
                long left = length;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) {
                        break;
                    }
                    out.write(buf, 0, n);
                    left -= n;
                }
                if (left > 0) {
                    throw new IOException("the file ended early");
                }
            }
            if (done.exists() && !done.delete()) {
                throw new IOException("could not replace the file");
            }
            if (!part.renameTo(done)) {
                throw new IOException("could not store the file");
            }
            if (cover) {
                if (!AudioStore.setCover(session, place, done)) {
                    done.delete();
                    reply(s, 409, "text/plain", "That song is not on the TV.");
                    return;
                }
            } else {
                AudioStore.add(session, place, count, new AudioStore.Track(done, songText(rawTitle, "Song " + place),
                        songText(rawArtist, "")));
            }
            ok = true;
            reply(s, 200, "text/plain", "OK");
        } finally {
            if (!ok) {
                part.delete();
            }
        }
    }

    private static String songText(String raw, String fallback) {
        if (raw == null || raw.isEmpty()) {
            return fallback;
        }
        return decode(raw);
    }

    private static String audioExtension(String rawName) {
        String name = rawName == null ? "" : decode(rawName);
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.US) : "";
        for (String ok : new String[] {"mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "amr", "mid"}) {
            if (ok.equals(ext)) {
                return ext;
            }
        }
        return "mp3";
    }

    // ---------------------------------------------------------------- BEACON: relay to other mapped devices

    /** The names this device can relay commands to; never the addresses or PINs behind them. */
    private void beaconList(Socket s) throws IOException {
        StringBuilder out = new StringBuilder();
        for (BeaconMap.Entry e : BeaconMap.list(app)) {
            out.append(e.name).append('\n');
        }
        reply(s, 200, "text/plain; charset=utf-8", out.toString());
    }

    /** Relays k/n to the named device's own ARC LINK server, using the PIN stored for it here. The caller
     * never learns that PIN; it only ever has to pair with this device. */
    private void beaconSend(Socket s, String name, String k, int n) throws IOException {
        BeaconMap.Entry e = BeaconMap.find(app, name);
        if (e == null) {
            reply(s, 404, "text/plain", "Not mapped: " + name);
            return;
        }
        try {
            BeaconClient.Reply r = BeaconClient.post(e.ip, "/key", e.pin, "k=" + k + "&n=" + n);
            reply(s, r.code == 0 ? 502 : r.code, "text/plain", r.text.isEmpty() ? "Done." : r.text);
        } catch (IOException ex) {
            reply(s, 502, "text/plain", "Could not reach " + name + ".");
        }
    }

    // ---------------------------------------------------------------- video that stays on the phone

    /**
     * The ARC phone app asks the TV to play a file it serves itself. The TV only ever connects back to
     * the address that sent this request, on the port and path given, with the token given.
     */
    private void play(Socket s, String body) throws IOException {
        String port = form(body, "port");
        String path = form(body, "path");
        String token = form(body, "token");
        int portNumber;
        try {
            portNumber = Integer.parseInt(port);
        } catch (NumberFormatException e) {
            portNumber = 0;
        }
        if (portNumber < 1024 || portNumber > 65535 || !path.matches("/[A-Za-z0-9/_.~%-]{1,200}")
                || !token.matches("[A-Za-z0-9]{8,64}")) {
            reply(s, 400, "text/plain", "Bad play request.");
            return;
        }
        Intent play = new Intent(app, PlayerActivity.class)
                .putExtra(PlayerActivity.EXTRA_HOST, s.getInetAddress().getHostAddress())
                .putExtra(PlayerActivity.EXTRA_PORT, portNumber)
                .putExtra(PlayerActivity.EXTRA_PATH, path)
                .putExtra(PlayerActivity.EXTRA_TOKEN, token)
                .putExtra(PlayerActivity.EXTRA_TITLE, decode(form(body, "title")));
        if ("ts".equals(form(body, "mode"))) {
            // the phone repackages the video as a stream it can start anywhere (see PhoneStream)
            long durationMs = number(form(body, "duration"), 0, 1000L * 3600 * 100);
            if (durationMs > 0) {
                play.putExtra(PlayerActivity.EXTRA_MODE, "ts")
                        .putExtra(PlayerActivity.EXTRA_DURATION, durationMs)
                        .putExtra(PlayerActivity.EXTRA_BPS, number(form(body, "bps"), 0, 1L << 30))
                        .putExtra(PlayerActivity.EXTRA_NOTE, decode(form(body, "note")));
            }
        }
        app.startActivity(play.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        reply(s, 200, "text/plain", "Playing on the TV.");
    }

    /** A whole number from text, kept between 0 and max (0 when it is not a number). */
    private static long number(String text, long min, long max) {
        try {
            return Math.max(min, Math.min(max, Long.parseLong(text.trim())));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- opening links

    private void open(Socket s, String raw) throws IOException {
        String link = raw;
        if (link.isEmpty() || link.length() > 2000 || link.indexOf(' ') >= 0) {
            reply(s, 400, "text/plain", "That does not look like a link.");
            return;
        }
        String lower = link.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            if (link.contains("://") || link.indexOf('.') < 0) {
                reply(s, 400, "text/plain", "Only web and YouTube links work.");
                return;
            }
            link = "https://" + link;
        }
        String id = youtubeId(link);
        try {
            if (id != null) {
                app.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube://" + id))
                        .setPackage(SmartTubeProvider.PACKAGE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                toast("ARC LINK: playing in SmartTube");
                reply(s, 200, "text/plain", "Playing on the TV in SmartTube.");
            } else {
                app.startActivity(Browsers.view(app, link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                toast("ARC LINK: opening in the browser");
                reply(s, 200, "text/plain", "Opening in the TV browser.");
            }
        } catch (ActivityNotFoundException e) {
            reply(s, 502, "text/plain", id != null ? "SmartTube is not installed on the TV."
                    : "The TV has no app that can open this.");
        }
    }

    /** The 11-character video id of a YouTube watch, share, shorts, live or embed link, else null. */
    static String youtubeId(String link) {
        Uri u = Uri.parse(link);
        String host = u.getHost();
        if (host == null) {
            return null;
        }
        host = host.toLowerCase(Locale.US);
        String id = null;
        if (host.equals("youtu.be")) {
            id = u.getPathSegments().isEmpty() ? null : u.getPathSegments().get(0);
        } else if (host.equals("youtube.com") || host.endsWith(".youtube.com")) {
            java.util.List<String> seg = u.getPathSegments();
            if (!seg.isEmpty() && seg.get(0).equals("watch")) {
                id = u.getQueryParameter("v");
            } else if (seg.size() >= 2 && (seg.get(0).equals("shorts") || seg.get(0).equals("live")
                    || seg.get(0).equals("embed"))) {
                id = seg.get(1);
            }
        }
        return id != null && id.matches("[A-Za-z0-9_-]{11}") ? id : null;
    }

    private void toast(String text) {
        main.post(() -> Toast.makeText(app, text, Toast.LENGTH_LONG).show());
    }
}
