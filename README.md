# ClientSync

ClientSync keeps your players' Minecraft clients in sync with your server — automatically.

It is a sync system in two parts: a server mod that publishes what the client should look like, and a standalone installer that runs **outside** the game and brings the player's files to exactly that state. Because the installer runs separately, it can safely add, update and remove files without fighting a running Minecraft process.

The server generates a manifest of the client pack. The installer compares it against the player's local files (SHA-256 hashes), shows what will change, and applies only the changes that are actually needed.

## Features

- **Full client sync** — mods, configs, resource packs, shader packs and other client files.
- **Smart updates** — detects new, changed and removed files. Only the difference is downloaded and applied.
- **File verification** — SHA-256 hashing detects modified, corrupted or outdated files.
- **Mod detection** — Fabric mods are identified from `fabric.mod.json` (mod id, version, file name, size, hash), so replaced or removed mods are tracked properly.
- **Always up to date** — when you change the pack on the server, players just run the installer again. No archives in Discord, no manual cleanup.
- **Light and dark themes**, multiple installer languages, address history.

## Installer workflow

1. Open ClientSync Installer
2. Enter your server address
3. Review detected changes
4. Start synchronization
5. Launch Minecraft

![Server connection screen](images/installer-connect.png)

The installer shows the server connection interface where players enter the address of the server they want to synchronize with.

## File management

The installer displays the complete file structure that will be synchronized, with every pending change marked:

- Files to install (`[new]`)
- Files to update (`[update]`)
- Files to remove (`[stale]`)

![Sync screen with file tree and changes](images/installer-sync.png)

Players can uncheck individual files before installing. The summary line shows how many files are new, updated or removed, plus the required disk space.

<details>
<summary>Server setup</summary>

Install ClientSync on your Fabric server.

After the first server startup, ClientSync creates its own directory:

```
clientsync/
├── config.json
└── client/
```

The `clientsync` folder is used only by ClientSync and contains:

- Server configuration
- Client files distributed to players
- Synchronization data

</details>

<details>
<summary>Configuration</summary>

The server configuration is stored here:

```
clientsync/config.json
```

Example:

```json
{
  "port": 26886,
  "host": "example.com",
  "mc_version": "1.21.11",
  "loader": "fabric",
  "loader_version": "0.19.3",
  "max_concurrent_tasks": 20,
  "chunk_size_mb": 10
}
```

Most values are generated automatically by ClientSync and do not need to be edited manually.

The only values that normally require administrator configuration are:

```json
"host": "your-server-address",
"port": 26886
```

- `host` — public server address or domain used by the installer to connect
- `port` — TCP port used by the ClientSync installer

The following values are managed automatically:

- `mc_version` — Minecraft version required by the client pack
- `loader` — mod loader type
- `loader_version` — required loader version
- `max_concurrent_tasks` — number of simultaneous download tasks
- `chunk_size_mb` — file transfer chunk size

### Server address resolution

ClientSync supports:

```
example.com
```

and:

```
example.com:26886
```

When only a domain is provided, ClientSync automatically checks DNS SRV records:

```
_clientsync._tcp.example.com
```

If no ClientSync SRV record is found, it checks:

```
_minecraft._tcp.example.com
```

If no SRV record is found, the configured default port is used.

After changing the configuration, reload ClientSync without restarting the server:

```
/clientsync reload
```

</details>

<details>
<summary>Client files</summary>

The files distributed to players are stored separately from normal server files:

```
clientsync/client/
```

Only files inside this folder are synchronized by the installer.

Example:

```
clientsync/
└── client/
    ├── mods/
    ├── config/
    ├── resourcepacks/
    ├── shaderpacks/
    ├── options.txt
    └── servers.dat
```

Supported files include:

- `mods/` — client-side mods
- `config/` — mod configuration files
- `resourcepacks/` — resource packs
- `shaderpacks/` — shader packs
- Additional client files

Server-only files are not synchronized.

Example:

```
server/
├── mods/          ❌ Not synchronized
├── config/        ❌ Not synchronized
├── world/         ❌ Not synchronized
└── clientsync/
    └── client/    ✅ Distributed to players
```

This allows administrators to keep server files separate from the client installation.

</details>

<details>
<summary>Building the manifest</summary>

After adding, removing, or updating files inside:

```
clientsync/client/
```

rebuild the synchronization data:

```
/clientsync rebuild
```

ClientSync will:

- Scan all client files
- Calculate SHA-256 hashes
- Detect Fabric mods
- Read mod metadata
- Detect removed files
- Update installer data

The manifest is also generated automatically when the server starts.

</details>

## Why ClientSync?

Traditional in-game download systems have several limitations:

- They usually work only as one-time downloaders
- They cannot safely modify files while Minecraft is running
- They often focus only on downloading mods
- They usually do not handle removed files or full client synchronization

ClientSync is designed as a complete client management solution for Minecraft servers.

## Requirements

- Fabric Loader
- Fabric API

---

ClientSync is the server-side synchronization mod combined with a standalone installer application.

Players only need to run the installer, connect to the server, and keep their client synchronized with the current modpack.
