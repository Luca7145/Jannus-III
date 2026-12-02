package es.jannus.agent;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Arranca, para y habla con el proceso del servidor de Minecraft. */
public final class ServerManager {

    public enum State { STOPPED, STARTING, RUNNING, STOPPING }

    private static final int MAX_CRASHES = 3;
    private static final Duration CRASH_WINDOW = Duration.ofMinutes(10);

    private final Config config;
    /** Clave interna entre el agente y el mod. Cambia cada vez que se abre el agente. */
    private final String modToken = newToken();
    private final List<Consumer<String>> lineListeners = new CopyOnWriteArrayList<>();
    private final Deque<Instant> recentCrashes = new ArrayDeque<>();

    private Process process;
    private BufferedWriter stdin;
    private volatile State state = State.STOPPED;
    private volatile Instant startedAt;
    private volatile boolean stopRequested;
    /** Se llama cuando el servidor se cierra sin que nadie lo haya pedido. */
    private Runnable crashHandler = () -> { };
    private Runnable startListener = () -> { };

    public ServerManager(Config config) {
        this.config = config;
    }

    public void onCrash(Runnable handler) {
        this.crashHandler = handler;
    }

    public void onStart(Runnable listener) {
        this.startListener = listener;
    }

    public String modToken() {
        return modToken;
    }

    private static String newToken() {
        byte[] b = new byte[24];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.HexFormat.of().formatHex(b);
    }

    public State state() {
        return state;
    }

    public Instant startedAt() {
        return startedAt;
    }

    public boolean isRunning() {
        return state == State.RUNNING;
    }

    // ------------------------------------------------------------------ arrancar

    public synchronized void start() throws IOException {
        if (state != State.STOPPED) {
            throw new IllegalStateException("El servidor no está parado (estado: " + state + ")");
        }
        int port = serverPort();
        if (!portIsFree(port)) {
            throw new IllegalStateException("El puerto " + port
                    + " ya está en uso. ¿Hay otro servidor de Minecraft abierto?");
        }

        List<String> command = buildCommand();
        Log.agent("Arrancando el servidor...");
        ProcessBuilder pb = new ProcessBuilder(command)
                .directory(config.serverDir.toFile())
                .redirectErrorStream(true);
        Process p = pb.start();
        process = p;
        stdin = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
        stopRequested = false;
        startedAt = Instant.now();
        state = State.STARTING;
        startListener.run();

        Thread reader = new Thread(() -> readOutput(p), "Salida-servidor");
        reader.setDaemon(true);
        reader.start();
    }

    private void readOutput(Process p) {
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                Log.server(line);
                if (state == State.STARTING && line.contains("Done (") && line.contains("For help")) {
                    state = State.RUNNING;
                    Log.agent("Servidor listo.");
                }
                for (Consumer<String> l : lineListeners) {
                    l.accept(line);
                }
            }
        } catch (IOException ignored) {
            // El proceso se ha cerrado.
        }
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            code = -1;
        }
        onExit(p, code);
    }

    private void onExit(Process p, int code) {
        boolean crashed;
        boolean neverStarted;
        synchronized (this) {
            if (process != p) {
                return;
            }
            neverStarted = state == State.STARTING;
            process = null;
            stdin = null;
            state = State.STOPPED;
            startedAt = null;
            crashed = !stopRequested;
            notifyAll();
        }
        if (!crashed) {
            Log.agent("Servidor apagado.");
            return;
        }
        Log.agent("El servidor se ha cerrado inesperadamente (código " + code + ").");
        if (neverStarted) {
            Log.agent("No ha llegado a terminar de arrancar, así que no lo reintento: revisa el error de arriba"
                    + " (o logs/latest.log y crash-reports). Cuando lo arregles, usa !iniciar.");
            return;
        }
        if (!config.autoRestart) {
            return;
        }
        synchronized (recentCrashes) {
            Instant now = Instant.now();
            recentCrashes.addLast(now);
            while (!recentCrashes.isEmpty()
                    && recentCrashes.peekFirst().isBefore(now.minus(CRASH_WINDOW))) {
                recentCrashes.removeFirst();
            }
            if (recentCrashes.size() > MAX_CRASHES) {
                Log.agent("Se ha cerrado " + recentCrashes.size()
                        + " veces en 10 minutos. No lo vuelvo a arrancar: revisa logs/latest.log y crash-reports.");
                return;
            }
        }
        crashHandler.run();
    }

    // --------------------------------------------------------------------- parar

    /** Para el servidor y espera a que se cierre. */
    public void stop() throws InterruptedException {
        Process p;
        synchronized (this) {
            if (state == State.STOPPED) {
                throw new IllegalStateException("El servidor ya está parado");
            }
            p = process;
            if (state != State.STOPPING) {
                stopRequested = true;
                state = State.STOPPING;
                Log.agent("Apagando el servidor...");
                try {
                    writeLine("stop");
                } catch (IOException e) {
                    Log.agent("No se pudo enviar 'stop': " + e.getMessage());
                }
            }
        }
        if (!p.waitFor(config.stopTimeoutSeconds, TimeUnit.SECONDS)) {
            Log.agent("El servidor no se ha cerrado en " + config.stopTimeoutSeconds
                    + " s. Lo cierro a la fuerza.");
            p.destroyForcibly();
            p.waitFor(30, TimeUnit.SECONDS);
        }
        synchronized (this) {
            while (process == p) {
                wait(1000);
            }
        }
    }

    /**
     * Pide al servidor que se apague, sin esperar. Se usa al cerrar el agente:
     * el servidor termina de guardar por su cuenta aunque el agente ya no exista.
     */
    public synchronized void requestStopNoWait() {
        if (process != null && state != State.STOPPING) {
            stopRequested = true;
            state = State.STOPPING;
            try {
                writeLine("stop");
            } catch (IOException ignored) {
                // Nada más que hacer.
            }
        }
    }

    // ----------------------------------------------------------------- comandos

    public synchronized void sendCommand(String command) throws IOException {
        if (process == null || state == State.STOPPING) {
            throw new IllegalStateException("El servidor no está en marcha");
        }
        String clean = command.strip();
        if (clean.startsWith("/")) {
            clean = clean.substring(1);
        }
        if (clean.isEmpty()) {
            return;
        }
        writeLine(clean);
    }

    /**
     * Envía un comando y espera a que el servidor escriba una línea que cumpla
     * la condición.
     */
    public void commandAndWait(String command, Predicate<String> match, Duration timeout)
            throws IOException, TimeoutException, InterruptedException {
        CompletableFuture<String> found = new CompletableFuture<>();
        Consumer<String> listener = line -> {
            if (match.test(line)) {
                found.complete(line);
            }
        };
        lineListeners.add(listener);
        try {
            sendCommand(command);
            found.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException(e.getCause());
        } finally {
            lineListeners.remove(listener);
        }
    }

    private void writeLine(String line) throws IOException {
        stdin.write(line);
        stdin.newLine();
        stdin.flush();
    }

    // --------------------------------------------------------------- utilidades

    public Properties serverProperties() throws IOException {
        Properties props = new Properties();
        Path file = config.serverDir.resolve("server.properties");
        if (Files.exists(file)) {
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
                props.load(r);
            }
        }
        return props;
    }

    public String levelName() throws IOException {
        return serverProperties().getProperty("level-name", "world").strip();
    }

    private int serverPort() throws IOException {
        try {
            return Integer.parseInt(serverProperties().getProperty("server-port", "25565").strip());
        } catch (NumberFormatException e) {
            return 25565;
        }
    }

    private static boolean portIsFree(int port) {
        try (ServerSocket s = new ServerSocket()) {
            s.setReuseAddress(false);
            s.bind(new InetSocketAddress(port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Saca el comando de arranque de run.bat (así, si actualizas Forge, el agente
     * usa la versión nueva sin tocar nada). Si no lo encuentra, busca win_args.txt.
     */
    List<String> buildCommand() throws IOException {
        List<String> tokens = null;
        Path runBat = config.serverDir.resolve("run.bat");
        if (Files.exists(runBat)) {
            for (String raw : Files.readAllLines(runBat, StandardCharsets.ISO_8859_1)) {
                String line = raw.strip();
                String lower = line.toLowerCase(Locale.ROOT);
                if (lower.startsWith("java ") || lower.startsWith("\"java\" ")) {
                    tokens = new ArrayList<>(Arrays.asList(line.split("\\s+")));
                    break;
                }
            }
        }
        if (tokens == null) {
            Path argsFile = findWinArgs();
            if (argsFile == null) {
                throw new IOException("No encuentro cómo arrancar Forge: no hay línea 'java ...' en run.bat "
                        + "ni libraries/net/minecraftforge/forge/*/win_args.txt");
            }
            String rel = config.serverDir.relativize(argsFile).toString().replace('\\', '/');
            tokens = new ArrayList<>(List.of("java", "@user_jvm_args.txt", "@" + rel));
        }
        tokens.removeIf(t -> t.equals("%*") || t.equalsIgnoreCase("nogui") || t.equals("\"$@\""));
        tokens.set(0, config.java);
        // Forzamos UTF-8 en la salida del servidor para que tildes y ñ lleguen bien.
        tokens.addAll(1, List.of(
                "-Dfile.encoding=UTF-8",
                "-Dsun.stdout.encoding=UTF-8",
                "-Dsun.stderr.encoding=UTF-8",
                "-Dstdout.encoding=UTF-8",
                "-Dstderr.encoding=UTF-8",
                "-Djannus.api.port=" + config.modPort,
                "-Djannus.api.token=" + modToken));
        tokens.add("nogui");
        return tokens;
    }

    private Path findWinArgs() throws IOException {
        Path forgeDir = config.serverDir.resolve("libraries/net/minecraftforge/forge");
        if (!Files.isDirectory(forgeDir)) {
            return null;
        }
        Path best = null;
        try (DirectoryStream<Path> versions = Files.newDirectoryStream(forgeDir)) {
            for (Path v : versions) {
                Path args = v.resolve("win_args.txt");
                if (Files.exists(args) && (best == null || v.getFileName().toString()
                        .compareTo(best.getParent().getFileName().toString()) > 0)) {
                    best = args;
                }
            }
        }
        return best;
    }
}
