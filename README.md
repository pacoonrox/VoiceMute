# VoiceMute

LabyMod voice chat muting plugin.

## Requirements
- Java 21
- Spigot/FlamePaper 1.8.8
- [LabyMod Server API 1.0.14](https://github.com/LabyMod/labymod4-server-api/releases/tag/1.0.14)
- MySQL 5.7+ / 8.0+ or MariaDB 10.3+

## Setup
1. Place `LabyMutePlugin-1.0.jar` and `labymod-server-api-bukkit-1.0.14.jar` in `plugins/`.
2. Start the server to generate `plugins/LabyMutePlugin/config.yml` and an HMAC `ip-hash-secret`.
3. Fill in MySQL credentials (use `ssl: true` if MySQL is not local/LAN). Tables are created automatically.
4. Copy the same `ip-hash-secret` to each backend and run `/labyreload`.

## Commands

| Command | Permission |
|---------|------------|
| `/labymute <player> <duration\|perm> <reason>` | `labymute.use` |
| `/labyunmute <player> [reason]` | `labymute.use` |
| `/labyhist <player> [page]` | `labymute.use` |
| `/labyprune <player> <id>` | `labymute.admin` |
| `/labyreload` | `labymute.admin` |

Durations: `s`, `m`, `h`, `d`, `w`, `mo`, `y` (e.g. `30m`, `1h30m`, `7d`, `perm`). `1y`+ caps to permanent.

## Build
```bash
mvn clean package
```
Output: `target/LabyMutePlugin-1.0.jar`
