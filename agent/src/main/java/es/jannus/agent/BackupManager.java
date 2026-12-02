package es.jannus.agent;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Copias del mundo en .zip. Las automáticas rotan (se guardan las N últimas);
 * las manuales se quedan hasta que las borres tú.
 */
public final class BackupManager {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
    private static final String AUTO = "auto_";
    private static final String MANUAL = "manual_";

    private final Config config;
    private final ServerManager server;
    /** ¿Ha podido cambiar el mundo desde la última copia? */
    private volatile boolean worldChanged = true;

    public BackupManager(Config config, ServerManager server) {
        this.config = config;
        this.server = server;
    }

    public void markWorldChanged() {
        worldChanged = true;
    }

    /** Copia automática diaria. Se la salta si el servidor no ha estado encendido desde la última. */
    public void scheduledBackup() throws Exception {
        if (!worldChanged && server.state() == ServerManager.State.STOPPED) {
            Log.agent("Copia diaria: el mundo no ha cambiado desde la última copia, me la salto.");
            return;
        }
        backup(false);
    }

    public Path backup(boolean manual) throws Exception {
        ServerManager.State state = server.state();
        if (state == ServerManager.State.STARTING || state == ServerManager.State.STOPPING) {
            throw new IllegalStateException("El servidor está "
                    + (state == ServerManager.State.STARTING ? "arrancando" : "apagándose")
                    + ". Prueba de nuevo en un momento.");
        }
        String level = server.levelName();
        Path world = config.serverDir.resolve(level);
        if (!Files.isDirectory(world)) {
            throw new IllegalStateException("No existe la carpeta del mundo: " + world);
        }
        Files.createDirectories(config.backupDir);
        String name = (manual ? MANUAL : AUTO) + LocalDateTime.now().format(STAMP) + ".zip";
        Path target = config.backupDir.resolve(name);
        Path temp = config.backupDir.resolve(name + ".part");

        boolean running = state == ServerManager.State.RUNNING;
        Log.agent("Creando copia " + (manual ? "manual" : "automática") + " del mundo '" + level + "'...");
        long t0 = System.nanoTime();
        try {
            if (running) {
                server.sendCommand("say [Copia de seguridad] Guardando el mundo, puede haber un poco de lag...");
                server.commandAndWait("save-off",
                        l -> l.contains("Automatic saving is now disabled")
                                || l.contains("Saving is already turned off"),
                        Duration.ofSeconds(30));
                server.commandAndWait("save-all flush", l -> l.contains("Saved the game"), Duration.ofMinutes(5));
            }
            zipDirectory(world, temp, level);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            Files.deleteIfExists(temp);
            throw e;
        } finally {
            if (running && server.isRunning()) {
                try {
                    server.sendCommand("save-on");
                } catch (Exception e) {
                    Log.agent("¡Ojo! No se pudo reactivar el guardado automático (save-on): " + e.getMessage());
                }
            }
        }
        long seconds = Duration.ofNanos(System.nanoTime() - t0).toSeconds();
        Log.agent("Copia creada: " + name + " (" + humanSize(Files.size(target)) + ", " + seconds + " s)");
        if (running && server.isRunning()) {
            server.sendCommand("say [Copia de seguridad] Listo.");
        }
        if (!running) {
            worldChanged = false;
        }
        if (!manual) {
            rotate();
        }
        return target;
    }

    private void rotate() throws IOException {
        List<Path> autos = new ArrayList<>();
        for (Backup b : list()) {
            if (!b.manual()) {
                autos.add(config.backupDir.resolve(b.name()));
            }
        }
        // list() viene de más nueva a más antigua
        for (int i = config.backupsToKeep; i < autos.size(); i++) {
            Files.deleteIfExists(autos.get(i));
            Log.agent("Borrada la copia antigua " + autos.get(i).getFileName());
        }
    }

    public List<Backup> list() throws IOException {
        List<Backup> result = new ArrayList<>();
        if (!Files.isDirectory(config.backupDir)) {
            return result;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(config.backupDir, "*.zip")) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                boolean manual = n.startsWith(MANUAL);
                if (!manual && !n.startsWith(AUTO)) {
                    continue;
                }
                String stamp = n.substring(manual ? MANUAL.length() : AUTO.length(), n.length() - 4);
                LocalDateTime when;
                try {
                    when = LocalDateTime.parse(stamp, STAMP);
                } catch (Exception e) {
                    continue;
                }
                result.add(new Backup(n, manual, when, Files.size(p)));
            }
        }
        result.sort(Comparator.comparing(Backup::created).reversed());
        return result;
    }

    /**
     * Vuelve el mundo al estado de una copia. El mundo actual no se borra: se
     * guarda como "<mundo>_antes_de_restaurar" (sustituyendo al de la vez anterior).
     */
    public void restore(String name) throws Exception {
        if (name == null || !name.endsWith(".zip") || name.contains("/") || name.contains("\\")
                || name.contains("..")) {
            throw new IllegalArgumentException("Nombre de copia no válido");
        }
        Path zip = config.backupDir.resolve(name);
        if (!Files.isRegularFile(zip)) {
            throw new IllegalArgumentException("No existe la copia " + name);
        }
        boolean wasRunning = server.state() != ServerManager.State.STOPPED;
        if (wasRunning) {
            server.sendCommand("say El servidor se va a reiniciar para restaurar una copia del mundo.");
            Thread.sleep(3000);
            server.stop();
        }

        String level = server.levelName();
        Path world = config.serverDir.resolve(level);
        Path previous = config.serverDir.resolve(level + "_antes_de_restaurar");
        Log.agent("Restaurando " + name + "...");
        if (Files.exists(previous)) {
            deleteRecursively(previous);
        }
        if (Files.exists(world)) {
            Files.move(world, previous);
            Log.agent("El mundo actual se ha guardado en la carpeta " + previous.getFileName());
        }
        try {
            unzipInto(zip, world);
        } catch (Exception e) {
            Log.agent("Error al descomprimir; dejo el mundo como estaba.");
            if (Files.exists(world)) {
                deleteRecursively(world);
            }
            if (Files.exists(previous)) {
                Files.move(previous, world);
            }
            throw e;
        }
        worldChanged = true;
        Log.agent("Copia restaurada.");
        if (wasRunning) {
            server.start();
        }
    }

    // ------------------------------------------------------------ zip / unzip

    private static void zipDirectory(Path dir, Path zipFile, String rootName) throws IOException {
        try (OutputStream fos = Files.newOutputStream(zipFile);
             ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(fos, 1 << 20));
             Stream<Path> walk = Files.walk(dir)) {
            zos.setLevel(6);
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            for (Path file : files) {
                if (file.getFileName().toString().equals("session.lock")) {
                    continue; // Windows lo tiene bloqueado mientras el servidor está abierto
                }
                String entry = rootName + "/" + dir.relativize(file).toString().replace('\\', '/');
                zos.putNextEntry(new ZipEntry(entry));
                Files.copy(file, zos);
                zos.closeEntry();
            }
        }
    }

    /** Descomprime quitando la primera carpeta del zip (el nombre del mundo). */
    private static void unzipInto(Path zipFile, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        Path root = targetDir.toAbsolutePath().normalize();
        try (InputStream fis = Files.newInputStream(zipFile);
             ZipInputStream zis = new ZipInputStream(new BufferedInputStream(fis, 1 << 20))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String n = e.getName().replace('\\', '/');
                int slash = n.indexOf('/');
                if (slash < 0) {
                    continue;
                }
                String rel = n.substring(slash + 1);
                if (rel.isEmpty()) {
                    continue;
                }
                Path out = root.resolve(rel).normalize();
                if (!out.startsWith(root)) {
                    throw new IOException("Entrada sospechosa en el zip: " + n);
                }
                if (e.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zis, out, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static String humanSize(long bytes) {
        if (bytes < 1024 * 1024) {
            return (bytes / 1024) + " KB";
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024));
        }
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    public record Backup(String name, boolean manual, LocalDateTime created, long size) {
    }
}
