package ph.opendtv.server;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import ph.opendtv.source.SignalStatus;
import ph.opendtv.ts.ServiceFilter;
import ph.opendtv.ts.ServiceInfo;
import ph.opendtv.ts.TsDemux;
import ph.opendtv.ts.TsPipe;
import ph.opendtv.tv.TunerHub;

/** Minimal HTTP/MPEG-TS server for IPTV clients on the local network. */
final class HttpTvServer implements AutoCloseable {
    private static final String TAG = "OpenDTV-HTTP";
    static final int PORT = 8787;
    private static final int[] QUICK_SCAN_KHZ = {
            479143, 497143, 503143, 509143, 515143, 545143, 551143, 563143,
            569143, 581143, 587143, 593143, 599143, 611143, 617143, 623143,
            629143, 641143, 647143, 659143, 683143, 689143, 695143
    };

    private final Context app;
    private final TunerHub hub;
    private final SharedPreferences preferences;
    private final ExecutorService httpWorkers = Executors.newFixedThreadPool(12);
    private final ExecutorService tunerWorker = Executors.newSingleThreadExecutor();
    private final Object streamLock = new Object();
    private volatile boolean running;
    private volatile String message = "Waiting for tuner";
    private volatile String scanMessage = "";
    private volatile int scanIndex;
    private volatile int scanCount;
    private volatile boolean scanning;
    private volatile ServerSocket serverSocket;
    private volatile StreamState currentStream;

    HttpTvServer(Context context, TunerHub hub) {
        this.app = context.getApplicationContext();
        this.hub = hub;
        this.preferences = app.getSharedPreferences("opendtv_server", Context.MODE_PRIVATE);
    }

    void start() {
        if (running) return;
        running = true;
        Thread acceptThread = new Thread(this::acceptLoop, "OpenDtvHttpAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    @Override
    public void close() {
        running = false;
        ServerSocket socket = serverSocket;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                Log.w(TAG, "Closing HTTP listener failed", e);
            }
        }
        closeCurrentStream();
        httpWorkers.shutdownNow();
        tunerWorker.shutdownNow();
    }

    void onTunerPreempted() {
        message = "Tuner is being used by another app.";
        closeCurrentStream();
    }

    private void acceptLoop() {
        try (ServerSocket listener = new ServerSocket(PORT)) {
            serverSocket = listener;
            message = "HTTP server listening on port " + PORT;
            while (running) {
                Socket client = listener.accept();
                httpWorkers.execute(() -> handleClient(client));
            }
        } catch (IOException e) {
            if (running) {
                message = "HTTP listener failed: " + e.getMessage();
                Log.e(TAG, message, e);
            }
        } finally {
            serverSocket = null;
        }
    }

    private void handleClient(Socket socket) {
        try (Socket client = socket;
             BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
             BufferedOutputStream out = new BufferedOutputStream(client.getOutputStream())) {
            client.setSoTimeout(15_000);
            String first = in.readLine();
            if (first == null || first.length() > 4096) return;
            String[] request = first.split(" ", 3);
            if (request.length != 3) {
                respond(out, 400, "Bad Request", "application/json", jsonError("Malformed request"));
                return;
            }
            String method = request[0];
            String target = request[1];
            if (!target.startsWith("/") || target.length() > 8192) {
                respond(out, 400, "Bad Request", "application/json", jsonError("Invalid request path"));
                return;
            }
            String host = null;
            String header;
            while ((header = in.readLine()) != null && !header.isEmpty()) {
                if (header.length() > 8192) {
                    respond(out, 431, "Request Header Fields Too Large", "application/json", jsonError("Header too large"));
                    return;
                }
                int colon = header.indexOf(':');
                if (colon > 0 && "host".equalsIgnoreCase(header.substring(0, colon).trim())) {
                    host = header.substring(colon + 1).trim();
                }
            }
            int queryAt = target.indexOf('?');
            String path = queryAt < 0 ? target : target.substring(0, queryAt);
            Map<String, String> query = parseQuery(queryAt < 0 ? "" : target.substring(queryAt + 1));
            route(method, path, query, host, out, client);
        } catch (IOException e) {
            Log.d(TAG, "HTTP client disconnected: " + e.getMessage());
        } catch (RuntimeException e) {
            Log.e(TAG, "Request failed", e);
        }
    }

    private void route(String method, String path, Map<String, String> query, String host,
                       BufferedOutputStream out, Socket client) throws IOException {
        if ("GET".equals(method) && "/".equals(path)) {
            try (java.io.InputStream asset = app.getAssets().open("server/index.html")) {
                byte[] body = readAll(asset);
                respond(out, 200, "OK", "text/html; charset=utf-8", body);
            }
            return;
        }
        if ("GET".equals(method) && "/api/status".equals(path)) {
            respond(out, 200, "OK", "application/json; charset=utf-8", statusJson().getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("GET".equals(method) && "/api/channels".equals(path)) {
            respond(out, 200, "OK", "application/json; charset=utf-8", channelsJson().getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("GET".equals(method) && "/api/playlist.m3u".equals(path)) {
            String playlistHost = safeHost(host, client);
            respond(out, 200, "OK", "audio/x-mpegurl; charset=utf-8",
                    playlist(playlistHost).getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("POST".equals(method) && "/api/scan".equals(path)) {
            String mode = query.getOrDefault("mode", "quick");
            if (!"quick".equals(mode) && !"full".equals(mode)) {
                respond(out, 400, "Bad Request", "application/json", jsonError("mode must be quick or full"));
            } else if (!startScan("full".equals(mode))) {
                respond(out, 409, "Conflict", "application/json", jsonError("A scan is already running"));
            } else {
                respond(out, 202, "Accepted", "application/json; charset=utf-8",
                        "{\"running\":true}".getBytes(StandardCharsets.UTF_8));
            }
            return;
        }
        if ("GET".equals(method) && "/stream".equals(path)) {
            Integer frequency = parseInteger(query.get("frequencyKhz"), 470_000, 800_000);
            Integer serviceId = parseInteger(query.get("serviceId"), 1, 65_535);
            if (frequency == null || serviceId == null) {
                respond(out, 400, "Bad Request", "application/json", jsonError("frequencyKhz and serviceId are required"));
                return;
            }
            stream(frequency, serviceId, out);
            return;
        }
        respond(out, 404, "Not Found", "application/json", jsonError("Not found"));
    }

    private void stream(int frequencyKhz, int serviceId, BufferedOutputStream out) throws IOException {
        if (scanning) {
            respond(out, 409, "Conflict", "application/json", jsonError("Tuner scan in progress"));
            return;
        }
        Future<StreamState> future = null;
        try {
            future = tunerWorker.submit(() -> prepareStream(frequencyKhz, serviceId));
            StreamState state = future.get(60, TimeUnit.SECONDS);
            StreamClient subscriber = state.subscribe();
            try {
                writeHeaders(out, 200, "OK", "video/mp2t", null);
                while (running && !subscriber.closed && state.active.get()) {
                    byte[] data = subscriber.queue.poll(2, TimeUnit.SECONDS);
                    if (data != null) {
                        out.write(data);
                        out.flush();
                    }
                }
            } finally {
                state.unsubscribe(subscriber);
            }
        } catch (java.util.concurrent.TimeoutException e) {
            if (future != null) future.cancel(true);
            respond(out, 504, "Gateway Timeout", "application/json", jsonError("Tuner did not become ready in time"));
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            String error = cause == null ? "Unable to tune" : cause.getMessage();
            respond(out, 503, "Service Unavailable", "application/json", jsonError(error == null ? "Unable to tune" : error));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private StreamState prepareStream(int frequencyKhz, int serviceId) throws Exception {
        synchronized (streamLock) {
            StreamState existing = currentStream;
            if (existing != null && existing.frequencyKhz == frequencyKhz && existing.serviceId == serviceId
                    && existing.active.get()) return existing;
        }
        closeCurrentStream();
        message = String.format(Locale.US, "Tuning to %d kHz, service %d", frequencyKhz, serviceId);
        if (!hub.ensureTuned(frequencyKhz, () -> false)) {
            message = hub.lastMessage();
            throw new IOException(message);
        }
        TsDemux demux = hub.demux();
        ServiceInfo service = null;
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            for (ServiceInfo candidate : demux.getServices()) {
                if (candidate.serviceId == serviceId && candidate.pmtSeen) {
                    service = candidate;
                    break;
                }
            }
            if (service != null) break;
            Thread.sleep(200);
        }
        if (service == null) {
            throw new IOException("Service " + serviceId + " not found on " + frequencyKhz + " kHz");
        }

        synchronized (streamLock) {
            closeCurrentStreamLocked();
            TsPipe pipe = new TsPipe(2 * 1024 * 1024);
            StreamState next = new StreamState(frequencyKhz, serviceId, pipe);
            ServiceFilter filter = new ServiceFilter(pipe, demux.getTsId(), service);
            currentStream = next;
            demux.setPacketSink(filter);
            next.start();
            message = "Streaming " + service.name + " (" + frequencyKhz + " kHz)";
            return next;
        }
    }

    private boolean startScan(boolean full) {
        synchronized (this) {
            if (scanning) return false;
            scanning = true;
            scanIndex = 0;
            scanCount = full ? 38 : QUICK_SCAN_KHZ.length;
            scanMessage = "Preparing scan";
        }
        try {
            tunerWorker.execute(() -> scan(full));
            return true;
        } catch (RuntimeException e) {
            scanning = false;
            scanMessage = "Unable to start scan: " + e.getMessage();
            return false;
        }
    }

    private void scan(boolean full) {
        List<Integer> frequencies = new ArrayList<>();
        if (full) {
            for (int f = 473143; f <= 695143; f += 6000) frequencies.add(f);
        } else {
            for (int frequency : QUICK_SCAN_KHZ) frequencies.add(frequency);
        }
        List<Channel> found = new ArrayList<>();
        try {
            closeCurrentStream();
            for (int i = 0; i < frequencies.size() && running; i++) {
                int frequency = frequencies.get(i);
                scanIndex = i + 1;
                scanMessage = "Scanning " + frequency + " kHz";
                if (!hub.ensureTuned(frequency, () -> !running)) {
                    String tunerMessage = hub.lastMessage();
                    if (!hub.isTunerPresent() || tunerMessage.startsWith("No USB permission")
                            || tunerMessage.startsWith("Tuner init failed")) {
                        throw new IOException(tunerMessage);
                    }
                    continue;
                }
                TsDemux demux = hub.demux();
                long start = System.currentTimeMillis();
                long firstSeen = 0;
                while (System.currentTimeMillis() - start < 15_000 && running) {
                    List<ServiceInfo> services = demux.getServices();
                    boolean allNamed = true;
                    for (ServiceInfo service : services) {
                        if (service.pmtSeen && (service.serviceType == 0x01 || service.hasVideo())) {
                            found.add(new Channel(frequency, service.serviceId, service.name, service.virtualNumber));
                            if (service.name.isEmpty()) allNamed = false;
                        }
                    }
                    long now = System.currentTimeMillis();
                    if (!services.isEmpty() && firstSeen == 0) firstSeen = now;
                    if (firstSeen != 0 && ((allNamed && demux.hasRemoteKey() && now - firstSeen > 1500)
                            || now - firstSeen > 12_000)) break;
                    Thread.sleep(250);
                }
            }
            List<Channel> channels = deduplicate(found);
            saveChannels(channels);
            scanMessage = "Scan complete: " + channels.size() + " channel(s)";
            message = scanMessage;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            scanMessage = "Scan interrupted";
            message = scanMessage;
        } catch (IOException | JSONException e) {
            scanMessage = "Scan failed: " + e.getMessage();
            message = scanMessage;
            Log.e(TAG, scanMessage, e);
        } finally {
            scanning = false;
        }
    }

    private JSONObject statusJsonObject() throws JSONException {
        JSONObject status = new JSONObject();
        status.put("running", running);
        status.put("port", PORT);
        status.put("tunerPresent", hub.isTunerPresent());
        status.put("message", message);
        status.put("scanning", scanning);
        status.put("scanIndex", scanIndex);
        status.put("scanCount", scanCount);
        status.put("scanMessage", scanMessage);
        SignalStatus signal = hub.signal();
        if (signal != null) {
            status.put("locked", signal.locked);
            status.put("strengthPercent", signal.strengthPercent);
            status.put("qualityPercent", signal.qualityPercent);
        }
        return status;
    }

    private String statusJson() {
        try {
            return statusJsonObject().toString();
        } catch (JSONException e) {
            Log.e(TAG, "Could not encode status", e);
            return new String(jsonError("Could not encode status"), StandardCharsets.UTF_8);
        }
    }

    private String channelsJson() {
        try {
            JSONArray channels = new JSONArray();
            for (Channel channel : loadChannels()) channels.put(channel.toJson());
            return new JSONObject().put("channels", channels).toString();
        } catch (JSONException e) {
            Log.e(TAG, "Could not encode channel list", e);
            return new String(jsonError("Could not encode channel list"), StandardCharsets.UTF_8);
        }
    }

    private String playlist(String host) {
        StringBuilder m3u = new StringBuilder("#EXTM3U\n");
        for (Channel channel : loadChannels()) {
            String name = channel.name.replace("\r", " ").replace("\n", " ").replace("\"", "'");
            m3u.append("#EXTINF:-1 tvg-id=\"").append(channel.frequencyKhz).append('-').append(channel.serviceId)
                    .append("\" tvg-chno=\"").append(channel.virtualNumber)
                    .append("\",").append(name).append('\n')
                    .append("http://").append(host).append("/stream?frequencyKhz=")
                    .append(channel.frequencyKhz).append("&serviceId=").append(channel.serviceId).append('\n');
        }
        return m3u.toString();
    }

    private List<Channel> loadChannels() {
        String raw = preferences.getString("channels", "[]");
        List<Channel> channels = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.getJSONObject(i);
                channels.add(new Channel(object.getInt("frequencyKhz"), object.getInt("serviceId"),
                        object.optString("name", ""), object.optString("virtualNumber", "--")));
            }
        } catch (JSONException e) {
            Log.e(TAG, "Saved channel list is invalid", e);
            message = "Saved channel list is invalid; run a new scan.";
        }
        return channels;
    }

    private void saveChannels(List<Channel> channels) throws JSONException {
        JSONArray array = new JSONArray();
        for (Channel channel : channels) array.put(channel.toJson());
        preferences.edit().putString("channels", array.toString()).apply();
    }

    private static List<Channel> deduplicate(List<Channel> channels) {
        java.util.LinkedHashMap<String, Channel> unique = new java.util.LinkedHashMap<>();
        for (Channel channel : channels) unique.put(channel.frequencyKhz + ":" + channel.serviceId, channel);
        return new ArrayList<>(unique.values());
    }

    private void closeCurrentStream() {
        synchronized (streamLock) {
            closeCurrentStreamLocked();
        }
    }

    private void closeCurrentStreamLocked() {
        StreamState old = currentStream;
        currentStream = null;
        if (old != null) old.close();
        hub.demux().setPacketSink(null);
    }

    private static void respond(BufferedOutputStream out, int code, String reason, String contentType, byte[] body)
            throws IOException {
        writeHeaders(out, code, reason, contentType, body.length);
        out.write(body);
        out.flush();
    }

    private static void writeHeaders(BufferedOutputStream out, int code, String reason, String contentType, Integer length)
            throws IOException {
        StringBuilder headers = new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason)
                .append("\r\nContent-Type: ").append(contentType)
                .append("\r\nConnection: close\r\nCache-Control: no-store\r\n");
        if (length != null) headers.append("Content-Length: ").append(length).append("\r\n");
        headers.append("\r\n");
        out.write(headers.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static Map<String, String> parseQuery(String query) {
        java.util.HashMap<String, String> result = new java.util.HashMap<>();
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int equals = pair.indexOf('=');
            String key = decode(equals < 0 ? pair : pair.substring(0, equals));
            String value = decode(equals < 0 ? "" : pair.substring(equals + 1));
            result.put(key, value);
        }
        return result;
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8.name());
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    private static Integer parseInteger(String value, int min, int max) {
        if (value == null || value.length() > 10) return null;
        try {
            int parsed = Integer.parseInt(value);
            return parsed >= min && parsed <= max ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String safeHost(String host, Socket client) {
        if (host != null && host.matches("[A-Za-z0-9.\\-\\[\\]:]+")) return host;
        return client.getLocalAddress().getHostAddress() + ":" + PORT;
    }

    private static byte[] jsonError(String text) {
        try {
            return new JSONObject().put("error", text).toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            return "{\"error\":\"Request failed\"}".getBytes(StandardCharsets.UTF_8);
        }
    }

    private static byte[] readAll(java.io.InputStream input) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        return output.toByteArray();
    }

    private static final class Channel {
        final int frequencyKhz;
        final int serviceId;
        final String name;
        final String virtualNumber;

        Channel(int frequencyKhz, int serviceId, String name, String virtualNumber) {
            this.frequencyKhz = frequencyKhz;
            this.serviceId = serviceId;
            this.name = name == null ? "" : name;
            this.virtualNumber = virtualNumber == null ? "--" : virtualNumber;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("frequencyKhz", frequencyKhz).put("serviceId", serviceId)
                    .put("name", name).put("virtualNumber", virtualNumber);
        }
    }

    private final class StreamState {
        final int frequencyKhz;
        final int serviceId;
        final TsPipe pipe;
        final CopyOnWriteArrayList<StreamClient> subscribers = new CopyOnWriteArrayList<>();
        final AtomicBoolean active = new AtomicBoolean(true);

        StreamState(int frequencyKhz, int serviceId, TsPipe pipe) {
            this.frequencyKhz = frequencyKhz;
            this.serviceId = serviceId;
            this.pipe = pipe;
        }

        void start() {
            Thread relay = new Thread(this::relay, "OpenDtvStreamRelay");
            relay.setDaemon(true);
            relay.start();
        }

        StreamClient subscribe() {
            StreamClient client = new StreamClient(this);
            subscribers.add(client);
            return client;
        }

        void unsubscribe(StreamClient client) {
            client.closed = true;
            subscribers.remove(client);
        }

        void close() {
            if (!active.compareAndSet(true, false)) return;
            pipe.close();
            for (StreamClient client : subscribers) {
                client.closed = true;
                client.queue.clear();
            }
            subscribers.clear();
        }

        private void relay() {
            byte[] buffer = new byte[188 * 64];
            try {
                while (active.get()) {
                    int n = pipe.read(buffer, 0, buffer.length, 1000);
                    if (n <= 0) continue;
                    byte[] batch = java.util.Arrays.copyOf(buffer, n);
                    for (StreamClient client : subscribers) {
                        if (!client.queue.offer(batch)) {
                            client.closed = true;
                            client.queue.clear();
                            subscribers.remove(client);
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class StreamClient {
        final StreamState state;
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(32);
        volatile boolean closed;

        StreamClient(StreamState state) {
            this.state = state;
        }
    }
}
