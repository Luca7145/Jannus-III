package es.jannus.api;

import com.mojang.logging.LogUtils;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.IExtensionPoint;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.network.NetworkConstants;
import org.slf4j.Logger;

/**
 * Jannus API: mod solo de servidor que abre una API HTTP local (127.0.0.1) para
 * que el agente pueda leer el chat, los jugadores y los inventarios.
 *
 * <p>La API solo se activa si el servidor se arranca desde el agente, que le pasa
 * {@code -Djannus.api.token=...} y {@code -Djannus.api.port=...}.
 */
@Mod(JannusApi.MOD_ID)
public class JannusApi {

    public static final String MOD_ID = "jannusapi";
    public static final Logger LOGGER = LogUtils.getLogger();

    private ApiHttpServer http;

    public JannusApi() {
        // Mod solo de servidor: los jugadores no necesitan tenerlo instalado.
        ModLoadingContext.get().registerExtensionPoint(IExtensionPoint.DisplayTest.class,
                () -> new IExtensionPoint.DisplayTest(() -> NetworkConstants.IGNORESERVERONLY, (remote, isServer) -> true));

        MinecraftForge.EVENT_BUS.register(this);
        MinecraftForge.EVENT_BUS.register(new GameEvents());
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        String token = System.getProperty("jannus.api.token");
        if (token == null || token.isBlank()) {
            LOGGER.info("[Jannus API] Sin token (el servidor no se ha arrancado desde el agente). API desactivada.");
            return;
        }
        int port = Integer.getInteger("jannus.api.port", 8766);
        try {
            http = new ApiHttpServer(event.getServer(), port, token);
            http.start();
            LOGGER.info("[Jannus API] Escuchando en {}", http.address());
        } catch (Exception | LinkageError e) {
            // Nunca tumbar el servidor por culpa de la API.
            LOGGER.error("[Jannus API] No se pudo abrir la API en el puerto {}: {}", port, e.toString());
            http = null;
        }
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        if (http != null) {
            http.stop();
            http = null;
        }
    }
}
