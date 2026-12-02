# Agente de Jannus III

Programa que se queda abierto en el PC y controla el servidor de Minecraft:

- Arranca el servidor al abrirse y lo vuelve a arrancar si se cae (máximo 3 veces en 10 minutos).
- Hace una copia del mundo cada día a la hora configurada y guarda las 3 últimas.
- Permite hacer copias manuales (estas no se borran solas) y volver a cualquier copia.
- Ofrece una API para la futura app de Android.

## Instalación

1. Pon esta carpeta como `Jannus III\agent\` (al lado de `ForgeServer`).
2. Haz doble clic en `start-agent.bat`. La primera vez crea `agent.properties` y arranca el servidor.
3. Revisa `agent.properties` (hora de la copia, carpeta de copias...). Si cambias algo, cierra el agente con `!salir` y vuelve a abrirlo.

> `agent.properties` contiene la clave de la API y **no se sube a GitHub** (está en `.gitignore`).

## Uso

En la ventana del agente, lo que escribas va directamente al servidor (`say hola`, `op Fulano`...).
Las órdenes que empiezan por `!` son para el agente:

| Orden | Qué hace |
|---|---|
| `!estado` | Estado del servidor y próxima copia |
| `!iniciar` / `!parar` / `!reiniciar` | Controlar el servidor |
| `!backup` | Copia manual ahora |
| `!backups` | Lista de copias |
| `!restaurar <nombre>` | Volver a una copia (reinicia el servidor) |
| `!token` | Ver la clave de la API |
| `!salir` | Apagar el servidor y cerrar el agente |

**Cierra siempre con `!salir`.** Si cierras la ventana con la X, el servidor recibe la orden de
apagarse y guarda por su cuenta, pero es mejor no arriesgar.

## Copias de seguridad

- Se guardan en `backupDir` (por defecto `E:\JannusBackups`) como `auto_FECHA.zip` o `manual_FECHA.zip`.
- Mientras se copia, el guardado automático se pausa (`save-off`) y se vuelve a activar después
  (`save-on`); los jugadores pueden seguir jugando.
- Si el servidor ha estado apagado desde la última copia, la copia diaria se salta (el mundo no ha cambiado).
- Al restaurar, el mundo actual **no se borra**: se mueve a `ForgeServer\world_antes_de_restaurar`
  (se sustituye la siguiente vez que restaures).

## Arrancar con Windows

Pulsa `Win + R`, escribe `shell:startup` y pega ahí un **acceso directo** a `start-agent.bat`.

## Compilar (solo si cambias el código)

En IntelliJ: abre la carpeta `agent` como proyecto Maven y ejecuta `mvn package`.
El resultado queda en `target\jannus-agent.jar`; cópialo al lado de `start-agent.bat`.

## API

Todas las peticiones llevan la cabecera `Authorization: Bearer <apiToken>`.

| Método y ruta | Qué hace |
|---|---|
| `GET /api/status` | Estado, tiempo encendido, última operación, próxima copia y copias |
| `GET /api/console?since=N` | Líneas de consola a partir de la N (devuelve `next` para la siguiente consulta) |
| `POST /api/command` | Cuerpo en texto plano = comando |
| `POST /api/server/start` · `stop` · `restart` | Controlar el servidor |
| `GET /api/backups` | Lista de copias |
| `POST /api/backups` | Copia manual |
| `POST /api/backups/restore?name=X` | Restaurar una copia |

Las operaciones largas se ponen en cola y responden enseguida (`202`); el resultado aparece en
`/api/status` → `operation` y en la consola.
