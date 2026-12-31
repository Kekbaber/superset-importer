# Superset Importer

**Languages:** English | [Русский](README.md)

A service for migrating and updating Apache Superset dashboards between environments via the REST API using exported ZIP archives.

**Why it exists.** In Superset before 7.0 (including 6.0.0 and 6.1.x), the built-in dashboard import overwrites only the dashboard itself; nested entities (charts, datasets, databases) are created but not updated — `overwrite=False` is hard-coded for them. This service uses `/api/v1/assets/import/` to overwrite selected entities in a controlled way: you can update everything or only the required level, after previewing the differences against the target server.

Superset 7.0+ has a built-in `overwrite_all` flag (the "Also overwrite all assets…" checkbox) — there the service is valuable primarily for selective import, comparison, and migration without overwriting databases.

## Stack

- Java 21, Spring Boot 3.4
- Spring Security (form login, single shared user)
- Embedded H2 database (file-based) — job history
- Web UI (static HTML + JS + REST)
- Docker deployment (nothing needs to be installed on the machine except Docker)

## Superset compatibility

- Verified on **Apache Superset 6.0.0**.
- Targets Superset 5.x–6.x: REST API v1 and export format v1 (`metadata.yaml`, `dashboards/`, `charts/`, `datasets/`, `databases/`).
- Superset 7.0+ exposes the same APIs, but has not been tested; keep the built-in `overwrite_all` in mind.
- Requires a Superset user with permissions to create and modify dashboards, charts, datasets, and databases.
- The archive must be a dashboard export in v1 format.

## Running

The prebuilt image is published to GHCR: `ghcr.io/kekbaber/superset-importer` (tags `latest`, `<version>`, and `sha-<short>`). `docker-compose.yml` uses it by default:

```bash
docker compose up -d
```

Open in browser: <http://localhost:8090>

To pin a specific image version, set `IMPORTER_VERSION` in `.env` (defaults to `latest`):

```bash
# .env
IMPORTER_VERSION=1.10.1
```

Building locally from source is still supported:

```bash
docker compose up -d --build
```

By default the port is bound to all interfaces (`0.0.0.0:8090:8090`), so the service is available on the local network at `http://<machine-IP>:8090`. To listen on localhost only, set `IMPORTER_BIND=127.0.0.1` (in `.env` or when starting).

**Sign in:** username/password from env `IMPORTER_USERNAME` / `IMPORTER_PASSWORD` (defaults to `admin` / `admin` — starting with password `admin` logs a warning). Set your own in `.env` or directly in `docker-compose.yml`:

```bash
# .env
IMPORTER_USERNAME=admin
IMPORTER_PASSWORD=your-strong-password
```

### Updating the container

Updates are performed **on the host** (in the directory containing `docker-compose.yml`), not inside the container. Manually:

```bash
docker compose pull
docker compose up -d
```

You can also use the host scripts in `scripts/` (`update-docker.sh` for Linux/macOS, `update-docker.ps1` for Windows PowerShell). The script detects the current version from the image label or `IMPORTER_VERSION`, checks the latest GitHub Release (`Kekbaber/superset-importer`), backs up `./data` to `backups/`, updates `.env`, runs `docker compose pull` and `up -d`, waits for the container to become `healthy`/respond over HTTP, and rolls back to the previous version on failure. Data in `./data` is never deleted.

```bash
./scripts/update-docker.sh --check            # only check the available version
./scripts/update-docker.sh                    # update to the latest release (with backup)
./scripts/update-docker.sh --version 1.10.1    # specific version
./scripts/update-docker.sh --no-backup        # skip the ./data backup
```

```powershell
.\scripts\update-docker.ps1 -Check
.\scripts\update-docker.ps1
.\scripts\update-docker.ps1 -Version 1.10.1
.\scripts\update-docker.ps1 -NoBackup
```

Before updating, **make sure there are no active imports** (the container is restarted and a running job may be interrupted). The `./data` backup is enabled by default; it can be skipped with `--no-backup` / `-NoBackup`, but keeping a copy of `profiles.json`, `secret.key`, and the history is recommended. You can optionally set `GITHUB_TOKEN` for GitHub API requests.

### Without docker-compose

Prebuilt image from GHCR:

```bash
docker run -d -p 8090:8090 -v "$PWD/data:/app/data" \
  -e IMPORTER_USERNAME=admin -e IMPORTER_PASSWORD=password \
  --add-host=host.docker.internal:host-gateway \
  ghcr.io/kekbaber/superset-importer:latest
```

Or build locally:

```bash
docker build -t superset-importer .
docker run -d -p 8090:8090 -v "$PWD/data:/app/data" \
  -e IMPORTER_USERNAME=admin -e IMPORTER_PASSWORD=password \
  --add-host=host.docker.internal:host-gateway superset-importer
```

## Usage

1. Sign in. In the header you can switch the interface language (RU/EN) and theme (light/dark/system).
2. Fill in / select a profile: base URL (e.g. `http://172.16.1.191:8089`), username, password.
   - Selecting a profile in the list fills the fields immediately; there is no separate "Load" button.
   - "Save profile" updates the selected profile; changing the name renames the profile.
   - "Clear" resets the form to create a new profile (a new profile requires a password).
3. Select dashboard export ZIP archives (multiple allowed; files can be dragged and dropped onto the "Archives" block) — the service **parses the archives and shows a preview**:
   - dashboards (title, uuid, chart count),
   - charts (title, type, uuid, dataset),
   - datasets (table, catalog/schema, uuid, database),
   - databases (name, uuid).
4. For **each archive**, choose:
   - **endpoint** (what to overwrite): `Assets` (everything), `Dashboards only`, `Dashboard only (layout)`, `Charts only`, `Datasets only`, `Database only`;
   - **entities** via checkboxes (dependencies are pulled in automatically: dashboard → its charts → datasets → database; unchecking an entity removes its dependents);
   - options: for `Assets` — "leave database untouched (sparse)", "bind datasets to target database", and the **"Dataset databases on target server"** block — choose an existing target database for each source database in the archive (plus optional `catalog`/`schema`); for `Datasets` — `sync_columns` / `sync_metrics`.
5. Click "Import" — archives are queued (**sequentially**, one after another).

### Profile-to-profile transfer

The **Transfer** tab lets you pull dashboards straight from a source Superset and send them to a target server without exporting ZIP files manually:

1. Choose saved **Source** and **Target** profiles.
2. The source dashboard list loads automatically when the tab opens (for the selected or last used source profile). Find the dashboards you need (title search, paging), select several and click "Add selected" — they go to the transfer queue.
3. Each dashboard archive is exported from the source in the background (the queue card appears immediately). Queue cards support all the same settings as an uploaded archive: endpoint, entity selection, "don't touch databases" / remap, `sync_columns`/`sync_metrics`, target database binding, and comparison with the target. The `↻` button re-downloads the archive from the source and resets the card settings.
4. Click **Transfer** — archives are queued for import into the target profile; logs and history are shared with the Import tab.

The source profile user needs read access to dashboards and their related entities (export uses `/api/v1/dashboard/export/`).

### Server comparison (color indication)

Immediately after archives are uploaded (as well as when selection/endpoint/login/password changes and after import) the service automatically requests the current state of the selected entities on the target Superset (by UUID) and highlights rows in the tree:

- 🟢 **new** — no object with this UUID exists on the server (will be created);
- ⚪ **same** — the object exists and does not differ in key fields;
- 🟠 **will change** — the object exists but differs (will be overwritten).

The status label is shown directly in the entity row; hovering shows which fields differ (the field list is also written to the browser console).

Key fields compared: for a dashboard — title/slug/published/css/certified_*, `json_metadata`, and layout geometry; for a chart — title/type/description/`params`/`query_context` (without technical ids); for a dataset — `table_name`/schema/catalog/sql/`main_dttm_col`/description, database binding, plus columns, metrics, `extra`, and basic settings; for a database — `database_name`, flags (`expose_in_sqllab`, `allow_*`, `impersonate_user`), and `cache_timeout` (the Superset API does not expose URI/extra).

What endpoint selection does (Superset API):
| Endpoint | What it overwrites | Nested entities |
|---|---|---|
| `assets` | everything (DB, datasets, charts, dashboards) | all `overwrite=true`, `sparse` optional |
| `dashboard` | dashboards only | charts/datasets/DB — `overwrite=false` |
| `dashboard_only` | **dashboard only (layout/metadata)**: via `assets` + `sparse=true`, only `dashboards/` in the ZIP; recreates `dashboard_slices` links (removed charts are unlinked); existing server charts/datasets are reused by UUID | charts/datasets/DB unchanged |
| `chart` | charts only | datasets/DB — `overwrite=false` |
| `dataset` | datasets only | DB — `overwrite=false`, `sync_columns`/`sync_metrics` available |
| `database` | database only | — |

### Differences from the built-in Superset 7.0+ import

- archive preview and comparison with the target server by UUID before import;
- selective import: dashboard only / charts / datasets / database only, or specific entities;
- "leave database untouched" (`sparse`) and binding datasets to the target database — unlike `overwrite_all`, which overwrites the database too and deletes columns, metrics, and annotations missing from the archive;
- queue of multiple archives, history with logs and retry, profiles with encrypted passwords.

A filtered ZIP is assembled from the archive (only selected entities + dependencies); for `assets`, `metadata.yaml` gets `type: assets`; for other endpoints the `type` line is removed.

Profiles and history are stored in the `./data` volume and survive container restarts.

## History and re-import

- The **History** tab lists jobs: statuses (`QUEUED / RUNNING / DONE / ERROR / INTERRUPTED`), object name (**Object** — dashboard/chart/dataset), archive, endpoint. Each row has a **`⋯`** menu: "Open log", "Retry" (exact repeat of the same archive and parameters), "Download sent ZIP" (the filtered archive sent to Superset), "Download original", and "Configure again" (returns the original archive to the form with a preview — change the endpoint, entities, and options and import again). The original archive is stored with the job in `uploads/{jobId}/source/`; after retention cleanup, and for old jobs without a saved original, the corresponding items are disabled.
- Before importing, the job log records the plan: mode, object, and for each included entity — `new` / `unchanged` / `will change (which fields)`, as well as which types are not affected in this mode (e.g. for `dashboard_only` — "Charts, datasets, and databases are not included — they will not change").
- In the archive card below the endpoint selector, a hint explains what the selected mode overwrites.
- Next to the version in the header there is a **"What's changed"** button — it opens the application changelog from `src/main/resources/changelog.json` (shows the current version and changes by release). Add a new entry there when preparing a release.
- Uploaded archives are stored in `./data/uploads/{jobId}/`, logs in `./data/logs/job-{id}.log`, history in `./data/importer.mv.db` (H2).
- The `data` folder can be moved to another path or computer as a whole: old job archives are resolved by `{jobId}` inside the current `uploads` folder, so downloading the sent ZIP/original and retrying keep working.
- Auto-cleanup of old archives/logs: `IMPORTER_RETENTION_JOBS` (how many latest jobs to keep, default 50) and `IMPORTER_RETENTION_DAYS` (30). Set via `-e` or `environment` in compose.

## Notes

- **Warning:** the import overwrites objects on the target server, and overwrite/sync modes (`assets`, `sync_columns`, `sync_metrics`) may delete columns, metrics, and links missing from the archive. The comparison shows what will change, but make backups and test in a staging environment before importing.
- The archive must be a dashboard export (`dashboards/`, `charts/`, `datasets/`, `databases/`, `metadata.yaml`).
- With "leave database untouched" enabled, the service removes `databases/` from the archive and sends `sparse=true`; datasets are bound to the existing server database **by UUID** — the database UUID on the target Superset must match the export.
- If a dataset with the same UUID already exists on the target server but is bound to a different database (archive exported from another environment), Superset cannot move it between databases during import (`IntegrityError` → 500). With "bind datasets to target database" enabled, the service takes `database_uuid`/`catalog`/`schema` from the existing dataset on the server, rewrites them in the dataset YAML, and imports via `assets` + `sparse` (the archive database is not imported). If the option is disabled, the import stops beforehand with a clear error.
- **Explicit database remap for datasets (including new ones).** In the "Dataset databases on target server" block you can choose an existing target database for each source database in the archive (and optionally set `catalog`/`schema`). The choice applies in `assets` mode to new and existing datasets: `database_uuid`/`catalog`/`schema` are rewritten in the YAML, the import automatically uses `sparse=true`, and `databases/` is excluded from the archive. For a new dataset, when the database changes, empty `catalog`/`schema` mean the target database defaults (archive values are not carried over because they belong to the source database); for an existing dataset they keep the current values on the server. An existing dataset cannot be moved to another database (the import fails fast — Superset does not support that). The chosen database is validated on the target server by UUID; the remap is written to the job log (`Подмена БД датасетов: ...`) and preserved for retry. The picker list exposes only `uuid`, name, and backend — never URIs or passwords.
- The base URL can be entered without a scheme (`host:8088` → `http://` is prepended).
- **About the container:** if Superset runs on the **same** machine as the importer container, `localhost` inside the container is the container itself. Use `host.docker.internal:8088` (added in `docker-compose.yml`). If Superset is on a **different** machine, just use its IP/domain.

## Security and limitations

- Profile and job passwords are **encrypted** (AES-GCM) in `profiles.json` and the history DB. The key is generated automatically in `./data/secret.key` (mode 600). **Do not lose this file** — without it saved passwords cannot be decrypted.
- The API does not return passwords (`GET /api/profiles` — no `password`). In the UI, when a profile is selected the password field stays empty (hint "saved"): an empty field on save keeps the existing password; import uses the selected profile's password.
- A saved profile's password is used only for the `baseUrl` and `username` it was saved with (URL comparison ignores the default scheme and trailing `/`). If a different address or username is entered, the request is rejected — enter the password explicitly. This prevents sending a saved password to an arbitrary server.
- Brute-force protection: after 10 failed logins within 5 minutes, the IP **and** username are blocked for 15 minutes (HTTP 429). `X-Forwarded-For` is honored only if the request comes from a trusted proxy listed in `IMPORTER_TRUSTED_PROXIES` (comma-separated IPs or CIDRs); otherwise the connection address is used.
- Pre-queue validation: non-empty base URL/username/password, `.zip` files, and a valid export (`metadata.yaml`). Errors are returned as `400 {"error": "..."}`.
- Zip-bomb protection: limits on the number of entries (`importer.max-zip-entries`, default 1000), total uncompressed size (`importer.max-uncompressed-mb`, default 500 MB), and number of files per request (`importer.max-files`, default 100).
- On container stop, unfinished jobs are marked `INTERRUPTED` (graceful shutdown, waits up to 30 s for the current job).
- **Session and re-authentication:** after login a remember-me cookie is set (HttpOnly, lifetime `IMPORTER_REMEMBER_DAYS`, default 30 days), so session expiry is handled transparently. If the cookie is missing/expired — `401` for `/api/**` and a redirect to `/login.html?expired=1`. Session timeout is 8 hours. Cookie signing key: `IMPORTER_REMEMBER_KEY`; if not set, a random key is generated and stored in `./data/remember.key` (mode 600). The BCrypt hash of the login password is stored in `./data/auth.hash` (recomputed when `IMPORTER_PASSWORD` changes) so remember-me works across container restarts.
- **Request logs:** every request is written to the container stdout (`docker logs superset-importer`) as `POST /api/import -> 202`.
- **HTTP timeouts:** connect — 20 s, request — 300 s (`IMPORTER_HTTP_CONNECT_TIMEOUT_SECONDS`, `IMPORTER_HTTP_TIMEOUT_SECONDS`). On network/VPN failure the job fails (`Superset request timed out...`) and the queue does not hang.
- **Comparison:** separate timeouts (`IMPORTER_COMPARE_CONNECT_TIMEOUT_SECONDS`, default 10 s; `IMPORTER_COMPARE_TIMEOUT_SECONDS`, default 60 s) and concurrency limit (`IMPORTER_COMPARE_MAX_CONCURRENT`, default 4; exceeding it returns HTTP 429). Identical concurrent comparison requests are coalesced, repeated id lookups are cached within a request, and the previous comparison is aborted in the browser (`AbortController`).
- **Memory:** archives are filtered as a stream straight into the job file, and the import is sent to Superset as a streaming multipart upload from disk — archive contents are not duplicated entirely in memory (size/entry limits remain the same).
- **Security:** the login username/password are stored in env. Do not use the default `admin/admin` (the service logs a warning at startup). By default port `8090` is exposed on all interfaces; you can restrict it via `IMPORTER_BIND` (e.g. `127.0.0.1`). Restrict access to the `./data` volume; for external access use a reverse proxy with HTTPS.

## Building without Docker (for development)

```bash
mvn -DskipTests package
java -jar target/superset-importer-1.10.1.jar
```

Default port is 8090 (change via `--server.port=`).

## Portable build for Windows (no JRE)

To run on another computer without Java installed, you can build a portable folder with a bundled runtime. The build runs on Windows x64; requires JDK 21 (with `jpackage` and `jlink` in `PATH`) and Maven.

```cmd
package-windows.cmd
```

The script builds the jar, runs `jpackage`, and creates:

- `target\dist\SupersetImporter\` — ready-to-use folder: `SupersetImporter.exe`,
  `app\` and `runtime\` (no JRE required on the user's computer);
- `target\dist\SupersetImporter-1.10.1-windows-x64.zip` — the same bundle as an archive
  (the folder root contains `VERSION` and the update scripts `update.cmd`/`update.ps1`).

Usage:

1. Copy the `SupersetImporter` folder (or unpack the zip) to a USB drive/disk.
2. Double-click `SupersetImporter.exe`.
3. A console window with logs and the browser open at
   `http://127.0.0.1:8090/` (default login: `admin` / `admin`).
   The server itself listens on all interfaces (`0.0.0.0`) by default, so the UI is
   reachable on the local network at `http://<machine-IP>:8090/`.
4. Closing the console window or pressing `Ctrl+C` stops the server.

Portable mode specifics:

- the server listens on all interfaces (`0.0.0.0`) by default and is accessible from
  the local network; Windows may ask for a firewall permission on first launch.
  Restrict access to this computer only: `IMPORTER_BIND=127.0.0.1` or
  `SupersetImporter.exe --server.address=127.0.0.1`;
- change the login password (do not leave `admin`/`admin`) before exposing it to the
  network, and use a reverse proxy with HTTPS if needed;
- all data (`profiles.json`, H2, `uploads`, `logs`, `secret.key`,
  `remember.key`, `auth.hash`) is stored in the `data` folder next to
  `SupersetImporter.exe`, regardless of the working directory;
- logs are written to `data\logs\app.log`;
- running `SupersetImporter.exe` again while the server is already running just
  opens the browser;
- the port can be changed: `SupersetImporter.exe --server.port=8091`;
- automatic browser launch is disabled by the
  `IMPORTER_OPEN_BROWSER=false` environment variable; other `IMPORTER_*`
  variables work as usual;
- the exe is unsigned, so Windows SmartScreen may show an "Unknown publisher"
  warning — choose "More info" → "Run anyway".

## Portable build for Linux (no JRE)

Similarly to Windows, you can build a portable folder with a bundled runtime
for Linux x64. Requires JDK 21 (with `jpackage`/`jlink` in `PATH`), Maven, and `tar`.
The build runs on Linux (in CI — on `ubuntu-latest`):

```bash
./package-linux.sh
```

The script creates:

- `target/dist/SupersetImporter/` — ready-to-use folder: `bin/SupersetImporter`,
  `lib/` and the bundled runtime;
- `target/dist/SupersetImporter-<version>-linux-x64.tar.gz` — the same bundle as an archive
  (the folder root contains `VERSION` and the `update.sh` script).

Usage:

1. Unpack the archive into any folder.
2. Run `./SupersetImporter/bin/SupersetImporter`.
3. Open <http://127.0.0.1:8090/> (default login `admin`/`admin`;
   the browser opens automatically if a graphical session is available).
   The server listens on all interfaces (`0.0.0.0`), so it is also available on the
   local network at `http://<machine-IP>:8090/`; restrict it to loopback with
   `IMPORTER_BIND=127.0.0.1`.

Portable Linux mode specifics are the same as Windows: the server
listens on all interfaces (`0.0.0.0`) by default, data (`profiles.json`, H2, `uploads`, `logs`,
keys, `auth.hash`) lives in `data/` next to the `SupersetImporter` folder, logs
are written to `data/logs/app.log`, the port changes via `--server.port=8091`,
and automatic browser launch is disabled by `IMPORTER_OPEN_BROWSER=false`. Running
the launcher again while the server is already running just opens the browser.
GitHub Actions automatically builds the Windows and Linux archives on push to `main`
and attaches them to the release on `v*` tags.

## Updating the portable build

The ready-to-use folder root contains `VERSION` and an update script: `update.cmd`
(which invokes `update.ps1`) on Windows and `update.sh` on Linux. The script checks
the latest `Kekbaber/superset-importer` release via the GitHub API, finds the
platform archive (`SupersetImporter-<version>-windows-x64.zip` or
`SupersetImporter-<version>-linux-x64.tar.gz`), downloads it together with the
`<asset>.sha256` file, verifies SHA-256 and updates the application files
**in place**, keeping the `data/` folder untouched. If the latest version is not
newer than the current one, the script reports that no update is required.

Close the application before updating: if `SupersetImporter` is running, the script
refuses to update and asks you to stop it. Before replacing the files
(`SupersetImporter.exe`, `bin`, `app`, `runtime`, `lib`, `VERSION`, update scripts —
everything except `data`) a backup is created as
`backup-<current_version>-<timestamp>` next to the `SupersetImporter` folder.
If any step fails, the files are automatically rolled back from that backup; after
a successful update only the latest backup is kept. `data/` (`profiles.json`, H2,
keys, `uploads`, `logs`, `app.lock`) is never modified or deleted.

Usage:

```cmd
update.cmd --check
update.cmd
update.cmd --no-restart
update.cmd --file C:\Updates\SupersetImporter-1.10.1-windows-x64.zip
```

```bash
./update.sh --check
./update.sh
./update.sh --no-restart
./update.sh --file ./SupersetImporter-1.10.1-linux-x64.tar.gz
```

The flags are the same (PowerShell names are capitalized): `--check`/`-Check` —
only check whether a newer release exists without downloading or changing
anything; `--no-restart`/`-NoRestart` — do not start the application after the
update; `--file <path>`/`-File <path>` — update from a local archive without
contacting GitHub (a `<archive>.sha256` sidecar must exist next to it; the format
is a `sha256sum` line or just 64 hex characters). The `--file` mode is handy for
offline/air-gapped networks: download the archive and its `.sha256` on a machine
with internet access and copy them on a USB drive. For a custom repository or
GitHub API rate limits the `UPDATE_REPO` (default `Kekbaber/superset-importer`)
and `GITHUB_TOKEN` (optional) environment variables are supported. After a
successful update the script starts the new version (`SupersetImporter.exe` or
`./bin/SupersetImporter`) unless `--no-restart` is given. `update.sh` targets
Linux x64 and requires `curl`, `tar` and `sha256sum`; `update.cmd`/`update.ps1`
target Windows x64 PowerShell.

## Releases and checksums

The `.github/workflows/release.yml` workflow reads the version from `pom.xml` on
push to `main`. If the `v<version>` tag does not exist yet, it builds
`SupersetImporter-<version>-windows-x64.zip` and
`SupersetImporter-<version>-linux-x64.tar.gz`, creates a `<archive>.sha256`
checksum file in `sha256sum` format for each, publishes the Docker image to GHCR,
then creates the tag and a GitHub Release with the archives and checksums. If the
tag already exists, the release is not recreated — only artifacts are built.

Verify a downloaded archive:

```bash
sha256sum -c SupersetImporter-<version>-linux-x64.tar.gz.sha256
```

## License

This project is distributed under the [MIT](LICENSE) license — you are free to use, modify, and redistribute it while keeping the copyright notice and license text.

This project is not affiliated with, endorsed by, or sponsored by the Apache Software Foundation; Apache Superset is a trademark of the Apache Software Foundation. No Superset/ASF logos or graphics are used in this project.
