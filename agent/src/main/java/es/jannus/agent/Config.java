package es.jannus.agent;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Lee agent.properties. El formato es simplemente clave=valor por línea, sin
 * secuencias de escape, para poder escribir rutas de Windows tal cual
 * (C:\Users\...).
 */
public final class Config {

    public final Path baseDir;
    public final Path serverDir;
    public final String java;
    public final Path backupDir;
    public final LocalTime backupTime;
    public final int backupsToKeep;
    public final boolean autoStart;
    public final boolean autoRestart;
    public final int stopTimeoutSeconds;
    public final String apiBind;
    public final int apiPort;
    public final int modPort;
    public final String apiToken;

    private Config(Path baseDir, Map<String, String> v) {
        this.baseDir = baseDir;
        this.serverDir = resolve(baseDir, get(v, "serverDir"));
        this.java = get(v, "java");
        this.backupDir = resolve(baseDir, get(v, "backupDir"));
        this.backupTime = LocalTime.parse(get(v, "backupTime"));
        this.backupsToKeep = Math.max(1, Integer.parseInt(get(v, "backupsToKeep")));
        this.autoStart = Boolean.parseBoolean(get(v, "autoStart"));
        this.autoRestart = Boolean.parseBoolean(get(v, "autoRestart"));
        this.stopTimeoutSeconds = Integer.parseInt(get(v, "stopTimeoutSeconds"));
        this.apiBind = get(v, "apiBind");
        this.apiPort = Integer.parseInt(get(v, "apiPort"));
        this.modPort = Integer.parseInt(get(v, "modPort"));
        this.apiToken = get(v, "apiToken");
        if (apiToken.length() < 16) {
            throw new IllegalArgumentException("apiToken es demasiado corto (mínimo 16 caracteres)");
        }
    }

    public static Config load(Path baseDir) throws IOException {
        Path file = baseDir.resolve("agent.properties");
        if (!Files.exists(file)) {
            writeDefault(file);
            Log.agent("He creado " + file.getFileName() + " con la configuración por defecto. Revísala.");
        }
        Map<String, String> values = new HashMap<>(defaults());
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (String raw : lines) {
            String line = raw.strip();
            if (line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            values.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip());
        }
        String token = values.get("apiToken");
        if (token == null || token.isBlank()) {
            token = newToken();
            Files.writeString(file, System.lineSeparator() + "# Clave generada automáticamente" + System.lineSeparator()
                    + "apiToken=" + token + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            values.put("apiToken", token);
            Log.agent("He generado una clave de API nueva. Escribe !token para verla.");
        }
        return new Config(baseDir, values);
    }

    private static Map<String, String> defaults() {
        Map<String, String> m = new HashMap<>();
        m.put("serverDir", "..\\ForgeServer");
        m.put("java", "java");
        m.put("backupDir", "E:\\JannusBackups");
        m.put("backupTime", "05:00");
        m.put("backupsToKeep", "3");
        m.put("autoStart", "true");
        m.put("autoRestart", "true");
        m.put("stopTimeoutSeconds", "120");
        m.put("apiBind", "127.0.0.1");
        m.put("apiPort", "8765");
        m.put("modPort", "8766");
        return m;
    }

    private static void writeDefault(Path file) throws IOException {
        String token = newToken();
        String content = """
                # Configuración del agente de Jannus III
                # Las rutas relativas se resuelven desde la carpeta del agente.

                # Carpeta del servidor Forge (donde están run.bat y server.properties)
                serverDir=..\\ForgeServer

                # Ejecutable de Java para el servidor (Java 17). "java" usa el del PATH.
                java=java

                # Copias de seguridad automáticas: hora diaria y cuántas se guardan.
                # Al crear una más, se borra la más antigua. Las copias manuales no cuentan.
                backupDir=E:\\JannusBackups
                backupTime=05:00
                backupsToKeep=3

                # Arrancar el servidor al abrir el agente
                autoStart=true
                # Volver a arrancarlo si se cierra solo (crash). Máximo 3 veces en 10 minutos.
                autoRestart=true
                # Segundos que se espera a que el servidor se apague antes de forzarlo
                stopTimeoutSeconds=120

                # API para la app. Direcciones separadas por comas: 127.0.0.1 = este PC;
                # añade la IP de Tailscale (100.x.x.x) para usarla desde el móvil.
                # Si Tailscale aún no está conectado, el agente lo reintenta cada 30 s.
                apiBind=127.0.0.1
                apiPort=8765
                # Puerto interno del mod jannus-api (solo dentro de este PC)
                modPort=8766
                # Clave secreta de la app. No la compartas. Si borras esta línea se genera una nueva.
                apiToken=%s
                """.formatted(token);
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static String newToken() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String get(Map<String, String> v, String key) {
        String value = v.get(key);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Falta el valor '" + key + "' en agent.properties");
        }
        return value;
    }

    private static Path resolve(Path base, String value) {
        // Acepta tanto \ como / para que funcione igual en Windows y en pruebas.
        Path p = Path.of(value.replace('\\', File.separatorChar));
        return (p.isAbsolute() ? p : base.resolve(p)).normalize();
    }
}
