package es.jannus.api;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * API HTTP local del mod. Solo escucha en 127.0.0.1: la app no habla con ella
 * directamente, sino a través del agente (que reenvía /api/game/...).
 *
 * <pre>
 * GET  /info                                   TPS, jugadores, versión
 * GET  /players                                jugadores conectados
 * GET  /players/{nombre|uuid}/inventory        inventario y cofre de ender
 * POST /players/{p}/inventory/remove?container=inventory|ender&slot=N[&count=M]
 * POST /players/{p}/inventory/clear?container=inventory|ender|all
 * POST /players/{p}/inventory/give?item=minecraft:diamond&count=N
 * GET  /chat?since=N                           mensajes desde el N
 * POST /chat?from=Nombre                       cuerpo = mensaje
 * </pre>
 */
public class ApiHttpServer {

    private static final Gson GSON = new Gson();

    private final MinecraftServer server;
    private final int port;
    private final byte[] token;
    private HttpServer http;
    private ExecutorService executor;

    public ApiHttpServer(MinecraftServer server, int port, String token) {
        this.server = server;
        this.port = port;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    public void start() throws IOException {
        // 127.0.0.1 explícito (IPv4): getLoopbackAddress() puede devolver ::1 (IPv6) y entonces
        // el agente, que se conecta a 127.0.0.1, no lo encuentra.
        http = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port), 0);
        http.createContext("/", this::handle);
        executor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "Jannus API HTTP");
            t.setDaemon(true);
            return t;
        });
        http.setExecutor(executor);
        http.start();
    }

    public String address() {
        return String.valueOf(http.getAddress());
    }

    public void stop() {
        if (http != null) {
            http.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private void handle(HttpExchange ex) throws IOException {
        JannusApi.LOGGER.debug("[Jannus API] {} {}", ex.getRequestMethod(), ex.getRequestURI());
        try {
            if (!authorized(ex)) {
                send(ex, 401, error("Token incorrecto"));
                return;
            }
            String method = ex.getRequestMethod();
            String[] parts = ex.getRequestURI().getPath().replaceAll("^/+|/+$", "").split("/");
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            JsonObject result = route(method, parts, q, ex);
            send(ex, 200, result);
        } catch (GameData.NotFoundException e) {
            send(ex, 404, error(e.getMessage()));
        } catch (GameData.BadRequestException | IllegalArgumentException e) {
            send(ex, 400, error(e.getMessage()));
        } catch (TimeoutException e) {
            send(ex, 503, error("El servidor está muy ocupado y no ha respondido a tiempo"));
        } catch (Throwable e) {
            // Throwable y no Exception: si se escapa un Error, la petición se quedaría colgada.
            JannusApi.LOGGER.error("[Jannus API] Error atendiendo {}", ex.getRequestURI(), e);
            try {
                send(ex, 500, error(e.toString()));
            } catch (Throwable ignored) {
                // La conexión ya está rota.
            }
        } finally {
            ex.close();
        }
    }

    private JsonObject route(String method, String[] p, Map<String, String> q, HttpExchange ex) throws Exception {
        String first = p.length > 0 ? p[0] : "";

        if (first.equals("info") && p.length == 1 && method.equals("GET")) {
            return onServerThread(() -> GameData.info(server));
        }

        if (first.equals("chat") && p.length == 1) {
            if (method.equals("GET")) {
                return ChatLog.since(parseLong(q.get("since"), 0));
            }
            if (method.equals("POST")) {
                String text = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String from = q.get("from");
                return onServerThread(() -> GameData.sendChat(server, from, text));
            }
        }

        if (first.equals("players")) {
            if (p.length == 1 && method.equals("GET")) {
                return onServerThread(() -> GameData.players(server));
            }
            if (p.length >= 3 && p[2].equals("inventory")) {
                String who = p[1];
                if (p.length == 3 && method.equals("GET")) {
                    return onServerThread(() -> GameData.inventory(server, GameData.findPlayer(server, who)));
                }
                if (p.length == 4 && method.equals("POST")) {
                    switch (p[3]) {
                        case "remove" -> {
                            int slot = parseInt(q.get("slot"));
                            Integer count = q.containsKey("count") ? parseInt(q.get("count")) : null;
                            return onServerThread(() -> {
                                ServerPlayer pl = GameData.findPlayer(server, who);
                                return GameData.remove(pl, q.get("container"), slot, count);
                            });
                        }
                        case "clear" -> {
                            return onServerThread(() ->
                                    GameData.clear(GameData.findPlayer(server, who), q.get("container")));
                        }
                        case "give" -> {
                            int count = q.containsKey("count") ? parseInt(q.get("count")) : 1;
                            return onServerThread(() ->
                                    GameData.give(GameData.findPlayer(server, who), q.get("item"), count));
                        }
                        default -> {
                        }
                    }
                }
            }
        }
        throw new GameData.NotFoundException("Ruta desconocida: " + method + " " + String.join("/", p));
    }

    /** Ejecuta en el hilo del servidor y espera el resultado (máx. 10 s). */
    private JsonObject onServerThread(Supplier<JsonObject> task) throws Exception {
        try {
            return server.submit(task).get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw e;
        }
    }

    private boolean authorized(HttpExchange ex) {
        String header = ex.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return false;
        }
        return MessageDigest.isEqual(header.substring(7).strip().getBytes(StandardCharsets.UTF_8), token);
    }

    private static JsonObject error(String message) {
        JsonObject o = new JsonObject();
        o.addProperty("error", message);
        return o;
    }

    private static void send(HttpExchange ex, int code, JsonObject body) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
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

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException | NullPointerException e) {
            throw new GameData.BadRequestException("Número no válido: " + s);
        }
    }

    private static long parseLong(String s, long def) {
        try {
            return s == null ? def : Long.parseLong(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
