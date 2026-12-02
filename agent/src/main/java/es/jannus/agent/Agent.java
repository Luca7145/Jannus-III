package es.jannus.agent;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Junta todas las piezas. Las operaciones largas (arrancar, parar, copias,
 * restaurar) pasan por una cola de un solo hilo, así nunca se pisan entre sí.
 */
public final class Agent {

    public final Config config;
    public final ServerManager server;
    public final BackupManager backups;

    private final ExecutorService operations = Executors.newSingleThreadExecutor(r -> daemon(r, "Operaciones"));
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "Programador"));
    private final AtomicInteger queued = new AtomicInteger();

    private volatile Map<String, Object> lastOperation;
    private volatile LocalDateTime nextBackup;

    public Agent(Config config) {
        this.config = config;
        this.server = new ServerManager(config);
        this.backups = new BackupManager(config, server);
        server.onStart(backups::markWorldChanged);
        server.onCrash(() -> scheduler.schedule(() -> submit("Rearrancar tras cierre inesperado", () -> {
            if (server.state() == ServerManager.State.STOPPED) {
                server.start();
            }
            return "Servidor rearrancado";
        }), 10, TimeUnit.SECONDS));
    }

    public void startAutomation() {
        if (config.autoStart) {
            submit("Arranque automático", () -> {
                server.start();
                return "Servidor arrancando";
            });
        }
        scheduleNextBackup();
    }

    /** Pone una operación en la cola. Devuelve un mensaje para mostrar. */
    public String submit(String name, Callable<String> task) {
        int ahead = queued.getAndIncrement();
        operations.submit(() -> {
            setOperation(name, "running", null);
            try {
                String result = task.call();
                setOperation(name, "ok", result);
                Log.agent(name + ": " + result);
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                setOperation(name, "error", msg);
                Log.agent(name + " ha fallado: " + msg);
            } finally {
                queued.decrementAndGet();
            }
        });
        return ahead == 0 ? name + ": en marcha" : name + ": en cola (" + ahead + " antes)";
    }

    public void restart() throws Exception {
        if (server.state() != ServerManager.State.STOPPED) {
            server.stop();
        }
        server.start();
    }

    private void setOperation(String name, String state, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("state", state);
        m.put("message", message);
        m.put("time", LocalDateTime.now().withNano(0).toString());
        lastOperation = m;
    }

    public Map<String, Object> operationStatus() {
        return lastOperation;
    }

    public LocalDateTime nextBackup() {
        return nextBackup;
    }

    private void scheduleNextBackup() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime next = now.toLocalDate().atTime(config.backupTime);
        if (!next.isAfter(now)) {
            next = next.plusDays(1);
        }
        nextBackup = next;
        long delay = Duration.between(now, next).toMillis();
        scheduler.schedule(() -> {
            submit("Copia diaria", () -> {
                backups.scheduledBackup();
                return "terminada";
            });
            scheduleNextBackup();
        }, delay, TimeUnit.MILLISECONDS);
        Log.agent("Próxima copia automática: " + next.toLocalDate() + " a las " + config.backupTime);
    }

    /** Al cerrar el agente: pide al servidor que se apague (termina de guardar solo). */
    public void shutdownNow() {
        server.requestStopNoWait();
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }
}
