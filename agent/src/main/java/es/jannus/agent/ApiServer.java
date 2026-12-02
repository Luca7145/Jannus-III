package es.jannus.agent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * API HTTP para la app. Todas las rutas piden la cabecera
 * {@code Authorization: Bearer <apiToken>}.
 *
 * <pre>
 * GET  /api/status                  estado del servidor, operación en curso y copias
 * GET  /api/console?since=N         líneas de consola desde la N
 * POST /api/command                 cuerpo = comando (texto plano)
 * POST /api/server/start|stop|restart
 * GET  /api/backups                 lista de copias
 * POST /api/backups                 crear copia manual
 * POST /api/backups/restore?name=X  restaurar una copia
 * *    /api/game/...                 se reenvía al mod jannus-api (chat, jugadores, inventarios)
 * </pre>
 */
public final class ApiServer {

    private final Agent agent;
    private final byte[] token;
    private final List<HttpServer> servers = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.ExecutorService executor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "API");
        t.setDaemon(true);
        return t;
    });
    private final HttpClient modClient = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public ApiServer(Agent agent) {
        this.agent = agent;
        this.token = agent.config.apiToken.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Abre la API en cada dirección de apiBind. La primera tiene que funcionar
     * (si no, el agente se cierra: suele ser que ya hay otro agente abierto). Las
     * demás (p. ej. la IP de Tailscale) se reintentan cada 30 s si aún no existen.
     */
    public void start() throws IOException {
        Config c = agent.config;
        List<String> addresses = new ArrayList<>();
        for (String a : c.apiBind.split(",")) {
            if (!a.isBlank()) {
                addresses.add(a.strip());
            }
        }
        if (addresses.isEmpty()) {
            addresses.add("127.0.0.1");
        }
        bind(addresses.get(0));
        for (String address : addresses.subList(1, addresses.size())) {
            try {
                bind(address);
            } catch (IOException e) {
                Log.agent("Aún no puedo escuchar en " + address + " (" + e.getMessage()
                        + "). ¿Tailscale está conectado? Lo reintento cada 30 s.");
                retryLater(address);
            }
        }
    }

    private void bind(String address) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(address, agent.config.apiPort), 0);
        server.createContext("/api/", this::handle);
        server.setExecutor(executor);
        server.start();
        servers.add(server);
        Log.agent("API escuchando en http://" + address + ":" + agent.config.apiPort + "/api/");
    }

    private void retryLater(String address) {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(30_000);
                    bind(address);
                    return;
                } catch (InterruptedException e) {
                    return;
                } catch (IOException ignored) {
                    // Seguimos esperando a que la dirección exista.
                }
            }
        }, "Reintento API " + address);
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        for (HttpServer s : servers) {
            s.stop(0);
        }
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            if (!authorized(ex)) {
                send(ex, 401, Map.of("error", "Token incorrecto"));
                return;
            }
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());

            switch (method + " " + path) {
                case "GET /api/status" -> send(ex, 200, status());
                case "GET /api/console" -> {
                    long since = parseLong(query.get("since"), 0);
                    Log.Slice slice = Log.since(since);
                    send(ex, 200, Map.of("next", slice.next(), "lines", slice.lines()));
                }
                case "POST /api/command" -> {
                    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    agent.server.sendCommand(body);
                    send(ex, 200, Map.of("ok", true));
                }
                case "POST /api/server/start" -> accepted(ex, agent.submit("Arrancar servidor", () -> {
                    agent.server.start();
                    return "Servidor arrancando";
                }));
                case "POST /api/server/stop" -> accepted(ex, agent.submit("Parar servidor", () -> {
                    agent.server.stop();
                    return "Servidor parado";
                }));
                case "POST /api/server/restart" -> accepted(ex, agent.submit("Reiniciar servidor", () -> {
                    agent.restart();
                    return "Servidor reiniciado";
                }));
                case "GET /api/backups" -> send(ex, 200, Map.of("backups", backups()));
                case "POST /api/backups" -> accepted(ex, agent.submit("Copia manual", () ->
                        "Copia creada: " + agent.backups.backup(true).getFileName()));
                case "POST /api/backups/restore" -> {
                    String name = query.get("name");
                    accepted(ex, agent.submit("Restaurar " + name, () -> {
                        agent.backups.restore(name);
                        return "Copia " + name + " restaurada";
                    }));
                }
                default -> {
                    if (path.startsWith("/api/game/")) {
                        proxyToMod(ex, method);
                        return;
                    }
                    send(ex, 404, Map.of("error", "Ruta desconocida: " + method + " " + path));
                }
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            send(ex, 409, Map.of("error", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            send(ex, 500, Map.of("error", String.valueOf(e.getMessage())));
        } finally {
            ex.close();
        }
    }

    /**
     * Reenvía /api/game/... al mod jannus-api, que escucha dentro del servidor de
     * Minecraft en 127.0.0.1:modPort.
     */
    private void proxyToMod(HttpExchange ex, String method) throws IOException {
        if (!agent.server.isRunning()) {
            send(ex, 503, Map.of("error", "El servidor no está en marcha (estado: " + agent.server.state() + ")"));
            return;
        }
        String rest = ex.getRequestURI().getRawPath().substring("/api/game".length());
        String query = ex.getRequestURI().getRawQuery();
        URI target = URI.create("http://127.0.0.1:" + agent.config.modPort + rest + (query == null ? "" : "?" + query));
        byte[] body = ex.getRequestBody().readAllBytes();
        HttpRequest request = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + agent.server.modToken())
                .header("Content-Type", "text/plain; charset=utf-8")
                .method(method, body.length == 0 ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<byte[]> response;
        try {
            response = modClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            send(ex, 503, Map.of("error", "Interrumpido"));
            return;
        } catch (IOException e) {
            Log.agent("No se pudo hablar con el mod en " + target + ": " + e);
            send(ex, 503, Map.of("error", "El mod jannus-api no responde: " + e));
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(response.statusCode(), response.body().length == 0 ? -1 : response.body().length);
        if (response.body().length > 0) {
            try (OutputStream os = ex.getResponseBody()) {
                os.write(response.body());
            }
        }
    }

    private boolean authorized(HttpExchange ex) {
        String header = ex.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return false;
        }
        byte[] given = header.substring(7).strip().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(given, token);
    }

    private Map<String, Object> status() throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        ServerManager s = agent.server;
        m.put("state", s.state().name());
        Instant started = s.startedAt();
        m.put("uptimeSeconds", started == null ? null : Duration.between(started, Instant.now()).toSeconds());
        m.put("operation", agent.operationStatus());
        m.put("nextBackup", agent.nextBackup() == null ? null : agent.nextBackup().toString());
        m.put("backups", backups());
        return m;
    }

    private List<Map<String, Object>> backups() throws IOException {
        List<Map<String, Object>> list = new ArrayList<>();
        for (BackupManager.Backup b : agent.backups.list()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", b.name());
            m.put("type", b.manual() ? "manual" : "auto");
            m.put("created", b.created().toString());
            m.put("sizeBytes", b.size());
            list.add(m);
        }
        return list;
    }

    private void accepted(HttpExchange ex, String message) throws IOException {
        send(ex, 202, Map.of("ok", true, "message", message));
    }

    private static void send(HttpExchange ex, int code, Object body) throws IOException {
        byte[] bytes = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return m;
        }
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            String k = eq < 0 ? part : part.substring(0, eq);
            String v = eq < 0 ? "" : part.substring(eq + 1);
            m.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return m;
    }

    private static long parseLong(String s, long def) {
        try {
            return s == null ? def : Long.parseLong(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
