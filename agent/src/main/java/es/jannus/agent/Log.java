package es.jannus.agent;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Registro central: muestra todo por la consola del agente, guarda las últimas
 * líneas en memoria (para que la app pueda leer la consola) y escribe los
 * mensajes propios del agente en agent.log.
 */
public final class Log {

    private static final int MAX_LINES = 2000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final ArrayDeque<String> buffer = new ArrayDeque<>();
    /** Índice que tendrá la próxima línea añadida (crece siempre, nunca se reinicia). */
    private static long nextIndex = 0;
    private static PrintWriter file;

    /*
     * La consola de Windows se congela si haces clic dentro de la ventana (modo
     * selección). Para que eso no congele también al servidor, se escribe en la
     * consola desde un hilo aparte; si la cola se llena, se descartan líneas solo
     * en pantalla (siguen en memoria y en los logs del servidor).
     */
    private static final BlockingQueue<String> consoleQueue = new LinkedBlockingQueue<>(20_000);

    static {
        Thread printer = new Thread(() -> {
            while (true) {
                try {
                    System.out.println(consoleQueue.take());
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "Consola-salida");
        printer.setDaemon(true);
        printer.start();
    }

    private Log() {
    }

    public static synchronized void init(Path logFile) {
        try {
            file = new PrintWriter(Files.newBufferedWriter(logFile, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND), true);
        } catch (IOException e) {
            System.err.println("No se pudo abrir " + logFile + ": " + e.getMessage());
        }
    }

    /** Mensaje del propio agente. */
    public static void agent(String message) {
        String line = "[" + LocalDateTime.now().format(TIME) + "] [Agente] " + message;
        add(line);
        synchronized (Log.class) {
            if (file != null) {
                file.println(LocalDateTime.now().format(DATE_TIME) + " " + message);
            }
        }
    }

    /** Línea que ha escrito el servidor de Minecraft. */
    public static void server(String line) {
        add(line);
    }

    private static synchronized void add(String line) {
        buffer.addLast(line);
        if (buffer.size() > MAX_LINES) {
            buffer.removeFirst();
        }
        nextIndex++;
        consoleQueue.offer(line);
    }

    /** Devuelve las líneas a partir del índice indicado (las que sigan en memoria). */
    public static synchronized Slice since(long from) {
        long first = nextIndex - buffer.size();
        long start = Math.max(from, first);
        List<String> lines = new ArrayList<>();
        long i = first;
        for (String line : buffer) {
            if (i >= start) {
                lines.add(line);
            }
            i++;
        }
        return new Slice(lines, nextIndex);
    }

    /** Espera un poco a que se escriba en pantalla lo pendiente (al cerrar). */
    public static void flushConsole() {
        for (int i = 0; i < 20 && !consoleQueue.isEmpty(); i++) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    public record Slice(List<String> lines, long next) {
    }
}
