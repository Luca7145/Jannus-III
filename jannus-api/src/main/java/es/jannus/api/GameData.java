package es.jannus.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.Map;
import java.util.UUID;

/**
 * Lectura y cambios del estado del juego. Todo lo de aquí se ejecuta en el hilo
 * del servidor (ApiHttpServer se encarga de ello).
 */
public final class GameData {

    private static final int MAX_NBT_LENGTH = 4000;

    private GameData() {
    }

    // ------------------------------------------------------------- servidor

    public static JsonObject info(MinecraftServer server) {
        JsonObject o = new JsonObject();
        double mspt = server.getAverageTickTime();
        o.addProperty("mspt", Math.round(mspt * 10) / 10.0);
        o.addProperty("tps", Math.round(Math.min(20.0, 1000.0 / Math.max(mspt, 1.0)) * 10) / 10.0);
        o.addProperty("players", server.getPlayerCount());
        o.addProperty("maxPlayers", server.getMaxPlayers());
        o.addProperty("version", server.getServerVersion());
        o.addProperty("motd", server.getMotd());
        return o;
    }

    // ------------------------------------------------------------- jugadores

    public static JsonObject players(MinecraftServer server) {
        JsonArray list = new JsonArray();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            list.add(player(server, p));
        }
        JsonObject o = new JsonObject();
        o.add("players", list);
        o.addProperty("maxPlayers", server.getMaxPlayers());
        return o;
    }

    public static JsonObject player(MinecraftServer server, ServerPlayer p) {
        JsonObject o = new JsonObject();
        o.addProperty("name", p.getGameProfile().getName());
        o.addProperty("uuid", p.getUUID().toString());
        o.addProperty("health", round1(p.getHealth()));
        o.addProperty("maxHealth", round1(p.getMaxHealth()));
        o.addProperty("food", p.getFoodData().getFoodLevel());
        o.addProperty("saturation", round1(p.getFoodData().getSaturationLevel()));
        o.addProperty("xpLevel", p.experienceLevel);
        o.addProperty("dimension", p.level().dimension().location().toString());
        o.addProperty("x", round1(p.getX()));
        o.addProperty("y", round1(p.getY()));
        o.addProperty("z", round1(p.getZ()));
        o.addProperty("gameMode", p.gameMode.getGameModeForPlayer().getName());
        o.addProperty("ping", p.latency);
        o.addProperty("op", server.getPlayerList().isOp(p.getGameProfile()));
        return o;
    }

    /** Busca un jugador conectado por nombre o por UUID. */
    public static ServerPlayer findPlayer(MinecraftServer server, String nameOrUuid) {
        ServerPlayer p = null;
        try {
            p = server.getPlayerList().getPlayer(UUID.fromString(nameOrUuid));
        } catch (IllegalArgumentException ignored) {
            // No es un UUID: probamos por nombre.
        }
        if (p == null) {
            p = server.getPlayerList().getPlayerByName(nameOrUuid);
        }
        if (p == null) {
            throw new NotFoundException("El jugador " + nameOrUuid + " no está conectado");
        }
        return p;
    }

    // ----------------------------------------------------------- inventarios

    public static JsonObject inventory(MinecraftServer server, ServerPlayer p) {
        JsonObject o = new JsonObject();
        o.add("player", player(server, p));

        Inventory inv = p.getInventory();
        JsonArray items = new JsonArray();
        for (int slot = 0; slot < inv.getContainerSize(); slot++) {
            ItemStack stack = inv.getItem(slot);
            if (!stack.isEmpty()) {
                JsonObject item = item(stack);
                item.addProperty("slot", slot);
                item.addProperty("section", section(slot));
                items.add(item);
            }
        }
        o.add("inventory", items);

        Container ender = p.getEnderChestInventory();
        JsonArray enderItems = new JsonArray();
        for (int slot = 0; slot < ender.getContainerSize(); slot++) {
            ItemStack stack = ender.getItem(slot);
            if (!stack.isEmpty()) {
                JsonObject item = item(stack);
                item.addProperty("slot", slot);
                enderItems.add(item);
            }
        }
        o.add("ender", enderItems);
        return o;
    }

    /** Huecos del inventario: 0-8 barra rápida, 9-35 mochila, 36-39 armadura (pies a cabeza), 40 segunda mano. */
    private static String section(int slot) {
        if (slot < 9) {
            return "hotbar";
        }
        if (slot < 36) {
            return "main";
        }
        if (slot < 40) {
            return "armor";
        }
        return "offhand";
    }

    public static JsonObject item(ItemStack stack) {
        JsonObject o = new JsonObject();
        ResourceLocation id = ForgeRegistries.ITEMS.getKey(stack.getItem());
        o.addProperty("id", id == null ? "desconocido" : id.toString());
        o.addProperty("count", stack.getCount());
        o.addProperty("maxCount", stack.getMaxStackSize());
        o.addProperty("name", stack.getHoverName().getString());
        o.addProperty("customName", stack.hasCustomHoverName());
        if (stack.isDamageableItem()) {
            o.addProperty("damage", stack.getDamageValue());
            o.addProperty("maxDamage", stack.getMaxDamage());
        }
        Map<Enchantment, Integer> enchants = EnchantmentHelper.getEnchantments(stack);
        if (!enchants.isEmpty()) {
            JsonArray list = new JsonArray();
            for (Map.Entry<Enchantment, Integer> e : enchants.entrySet()) {
                JsonObject en = new JsonObject();
                ResourceLocation eid = ForgeRegistries.ENCHANTMENTS.getKey(e.getKey());
                en.addProperty("id", eid == null ? "desconocido" : eid.toString());
                en.addProperty("level", e.getValue());
                en.addProperty("name", e.getKey().getFullname(e.getValue()).getString());
                list.add(en);
            }
            o.add("enchantments", list);
        }
        CompoundTag tag = stack.getTag();
        if (tag != null) {
            String nbt = tag.toString();
            o.addProperty("nbt", nbt.length() > MAX_NBT_LENGTH ? nbt.substring(0, MAX_NBT_LENGTH) + "…" : nbt);
        }
        return o;
    }

    private static Container container(ServerPlayer p, String name) {
        if (name == null || name.equals("inventory")) {
            return p.getInventory();
        }
        if (name.equals("ender")) {
            return p.getEnderChestInventory();
        }
        throw new BadRequestException("container debe ser 'inventory' o 'ender'");
    }

    /** Quita objetos de un hueco. count = null quita todo el montón. */
    public static JsonObject remove(ServerPlayer p, String containerName, int slot, Integer count) {
        Container c = container(p, containerName);
        if (slot < 0 || slot >= c.getContainerSize()) {
            throw new BadRequestException("Hueco fuera de rango: " + slot);
        }
        ItemStack current = c.getItem(slot);
        if (current.isEmpty()) {
            throw new BadRequestException("El hueco " + slot + " está vacío");
        }
        int amount = count == null ? current.getCount() : Math.max(1, Math.min(count, current.getCount()));
        ItemStack removed = c.removeItem(slot, amount);
        c.setChanged();
        JannusApi.LOGGER.info("[Jannus API] Quitados {} x {} de {} ({}, hueco {})", removed.getCount(),
                removed.getHoverName().getString(), p.getGameProfile().getName(), containerName, slot);
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.add("removed", item(removed));
        return o;
    }

    public static JsonObject clear(ServerPlayer p, String containerName) {
        int removed = 0;
        if (containerName == null || containerName.equals("all")) {
            removed += clearContainer(p.getInventory());
            removed += clearContainer(p.getEnderChestInventory());
        } else {
            removed += clearContainer(container(p, containerName));
        }
        JannusApi.LOGGER.info("[Jannus API] Vaciado ({}) el inventario de {}: {} objetos",
                containerName == null ? "all" : containerName, p.getGameProfile().getName(), removed);
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("removedItems", removed);
        return o;
    }

    private static int clearContainer(Container c) {
        int total = 0;
        for (int i = 0; i < c.getContainerSize(); i++) {
            total += c.getItem(i).getCount();
            c.setItem(i, ItemStack.EMPTY);
        }
        c.setChanged();
        return total;
    }

    /** Da objetos al jugador; si no caben, los suelta a sus pies. */
    public static JsonObject give(ServerPlayer p, String itemId, int count) {
        ResourceLocation id = itemId == null ? null : ResourceLocation.tryParse(itemId.contains(":") ? itemId : "minecraft:" + itemId);
        if (id == null || !ForgeRegistries.ITEMS.containsKey(id)) {
            throw new BadRequestException("No existe el objeto " + itemId);
        }
        Item item = ForgeRegistries.ITEMS.getValue(id);
        if (item == null || new ItemStack(item).isEmpty()) {
            throw new BadRequestException("No se puede dar " + itemId);
        }
        int remaining = Math.max(1, Math.min(count, 64 * 36));
        int given = 0;
        int dropped = 0;
        while (remaining > 0) {
            int n = Math.min(remaining, new ItemStack(item).getMaxStackSize());
            ItemStack stack = new ItemStack(item, n);
            p.getInventory().add(stack);
            given += n - stack.getCount();
            if (!stack.isEmpty()) {
                dropped += stack.getCount();
                p.drop(stack, false);
            }
            remaining -= n;
        }
        JannusApi.LOGGER.info("[Jannus API] Dados {} x {} a {}", given + dropped, id, p.getGameProfile().getName());
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("given", given);
        o.addProperty("dropped", dropped);
        return o;
    }

    // ------------------------------------------------------------------ chat

    public static JsonObject sendChat(MinecraftServer server, String from, String text) {
        String clean = text == null ? "" : text.strip();
        if (clean.isEmpty()) {
            throw new BadRequestException("Mensaje vacío");
        }
        if (clean.length() > 256) {
            clean = clean.substring(0, 256);
        }
        String sender = from == null || from.isBlank() ? "Admin" : from.strip();
        Component message = Component.literal("[App] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(sender + ": ").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(clean).withStyle(ChatFormatting.WHITE));
        server.getPlayerList().broadcastSystemMessage(message, false);
        ChatLog.add("app", sender, null, clean);
        JannusApi.LOGGER.info("[App] {}: {}", sender, clean);
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        return o;
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    public static class BadRequestException extends RuntimeException {
        public BadRequestException(String message) {
            super(message);
        }
    }
}
