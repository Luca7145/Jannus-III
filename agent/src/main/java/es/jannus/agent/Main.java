package es.jannus.agent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.BindException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Agente de Jannus III. Se queda abierto en una ventana de consola:
 * <ul>
 *   <li>Lo que escribas se envía al servidor como comando.</li>
 *   <li>Lo que empieza por "!" son órdenes para el agente (escribe !ayuda).</li>
 * </ul>
 */
public final class Main {

    private static final String HELP = """
            Órdenes del agente (todo lo demás se envía al servidor como comando):
              !estado              estado del servidor y próxima copia
              !iniciar             arrancar el servidor
              !parar               apagar el servidor
              !reiniciar           reiniciar el servidor
              !backup              hacer una copia manual ahora
              !backups             ver las copias disponibles
              !restaurar <nombre>  volver a una copia (reinicia el servidor)
              !token               mostrar la clave de la API
              !salir               apagar el servidor y cerrar el agente""";

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Path baseDir = baseDir();
        Log.init(baseDir.resolve("agent.log"));
        Log.agent("Agente de Jannus III iniciado en " + baseDir);

        Config config;
        try {
            config = Config.load(baseDir);
        } catch (Exception e) {
            Log.agent("Error en agent.properties: " + e.getMessage());
            Log.flushConsole();
            System.exit(1);
            return;
        }
        if (!Files.isRegularFile(config.serverDir.resolve("server.properties"))
                && !Files.isRegularFile(config.serverDir.resolve("run.bat"))) {
            Log.agent("¡Ojo! " + config.serverDir + " no parece la carpeta del servidor. Revisa serverDir.");
        }

        Agent agent = new Agent(config);
        ApiServer api = new ApiServer(agent);
        try {
            api.start();
        } catch (BindException e) {
            Log.agent("El puerto " + config.apiPort + " está ocupado. ¿Ya hay otro agente abierto? Me cierro.");
            Log.flushConsole();
            System.exit(1);
            return;
        }

        CountDownLatch exit = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (exit.getCount() > 0) {
                // La ventana se ha cerrado con la X: el servidor recibe "stop" y se apaga solo.
                agent.shutdownNow();
            }
        }, "Cierre"));

        agent.startAutomation();
        Log.agent("Escribe !ayuda para ver las órdenes del agente.");

        Thread consoleThread = new Thread(() -> readConsole(agent, exit), "Consola");
        consoleThread.setDaemon(true);
        consoleThread.start();

        exit.await();
        api.stop();
        Log.agent("Agente cerrado.");
        Log.flushConsole();
        System.exit(0);
    }

    private static void readConsole(Agent agent, CountDownLatch exit) {
        Charset cs = System.console() != null ? System.console().charset() : Charset.defaultCharset();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, cs))) {
            String line;
            while ((line = in.readLine()) != null) {
                line = line.strip();
                if (line.isEmpty()) {
                    continue;
                }
                try {
                    if (line.startsWith("!")) {
                        agentCommand(agent, line.substring(1), exit);
                    } else {
                        agent.server.sendCommand(line);
                    }
                } catch (Exception e) {
                    Log.agent(e.getMessage());
                }
            }
        } catch (Exception e) {
            // Sin consola (por ejemplo, arrancado en segundo plano): no pasa nada.
        }
    }

    private static void agentCommand(Agent agent, String input, CountDownLatch exit) throws Exception {
        String[] parts = input.strip().split("\\s+", 2);
        String cmd = parts[0].toLowerCase();
        String arg = parts.length > 1 ? parts[1].strip() : null;
        switch (cmd) {
            case "ayuda", "help" -> System.out.println(HELP);
            case "estado", "status" -> {
                Log.agent("Servidor: " + agent.server.state()
                        + (agent.server.startedAt() != null ? " desde " + agent.server.startedAt().atZone(java.time.ZoneId.systemDefault())
                                .toLocalDateTime().withNano(0) : ""));
                Log.agent("Próxima copia: " + agent.nextBackup());
                if (agent.operationStatus() != null) {
                    Log.agent("Última operación: " + agent.operationStatus());
                }
            }
            case "iniciar", "start" -> Log.agent(agent.submit("Arrancar servidor", () -> {
                agent.server.start();
                return "Servidor arrancando";
            }));
            case "parar", "stop" -> Log.agent(agent.submit("Parar servidor", () -> {
                agent.server.stop();
                return "Servidor parado";
            }));
            case "reiniciar", "restart" -> Log.agent(agent.submit("Reiniciar servidor", () -> {
                agent.restart();
                return "Servidor reiniciado";
            }));
            case "backup" -> Log.agent(agent.submit("Copia manual", () ->
                    "Copia creada: " + agent.backups.backup(true).getFileName()));
            case "backups" -> {
                var list = agent.backups.list();
                if (list.isEmpty()) {
                    Log.agent("No hay copias todavía.");
                }
                for (var b : list) {
                    Log.agent((b.manual() ? "[manual] " : "[auto]   ") + b.name() + "  "
                            + BackupManager.humanSize(b.size()));
                }
            }
            case "restaurar", "restore" -> {
                if (arg == null) {
                    Log.agent("Uso: !restaurar <nombre>   (mira los nombres con !backups)");
                    return;
                }
                Log.agent(agent.submit("Restaurar " + arg, () -> {
                    agent.backups.restore(arg);
                    return "Copia " + arg + " restaurada";
                }));
            }
            case "token" -> Log.agent("Clave de la API: " + agent.config.apiToken);
            case "salir", "exit" -> Log.agent(agent.submit("Cerrar agente", () -> {
                if (agent.server.state() != ServerManager.State.STOPPED) {
                    agent.server.stop();
                }
                exit.countDown();
                return "Hasta luego";
            }));
            default -> Log.agent("Orden desconocida: !" + cmd + "  (escribe !ayuda)");
        }
    }

    private static Path baseDir() {
        try {
            Path jar = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return (Files.isRegularFile(jar) ? jar.getParent() : jar).toAbsolutePath();
        } catch (Exception e) {
            return Path.of("").toAbsolutePath();
        }
    }
}
