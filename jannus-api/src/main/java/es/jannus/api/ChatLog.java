package es.jannus.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayDeque;

/**
 * Últimos mensajes del chat y eventos (entradas, salidas, muertes). Cada entrada
 * tiene un número que solo crece, para que la app pida "lo nuevo desde N".
 */
public final class ChatLog {

    private static final int MAX = 500;
    private static final ArrayDeque<JsonObject> entries = new ArrayDeque<>();
    private static long nextId = 0;

    private ChatLog() {
    }

    /** type: chat, join, leave, death, app */
    public static void add(String type, ServerPlayer player, String text) {
        add(type, player == null ? null : player.getGameProfile().getName(),
                player == null ? null : player.getUUID().toString(), text);
    }

    public static synchronized void add(String type, String playerName, String uuid, String text) {
        JsonObject e = new JsonObject();
        e.addProperty("id", nextId++);
        e.addProperty("time", System.currentTimeMillis());
        e.addProperty("type", type);
        e.addProperty("player", playerName);
        e.addProperty("uuid", uuid);
        e.addProperty("text", text);
        entries.addLast(e);
        if (entries.size() > MAX) {
            entries.removeFirst();
        }
    }

    public static synchronized JsonObject since(long from) {
        JsonArray list = new JsonArray();
        for (JsonObject e : entries) {
            if (e.get("id").getAsLong() >= from) {
                list.add(e);
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("next", nextId);
        result.add("messages", list);
        return result;
    }
}
