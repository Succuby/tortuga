# ⚓ Tortuga — your home backup vault

Turn a **spare Android phone** or an **old Windows laptop** into a silent 24/7 vault. Family phones back up
their photos, videos, messages and files to it over home Wi-Fi, automatically. Browse everything like a
normal gallery, per device, and still see it when you're away — from the cached catalog, or live over Tailscale.

No cloud, no account, no subscription. Your files stay on your own drives.

| App | For | Download |
|---|---|---|
| **Tortuga for Windows** | the laptop/PC that stores the backups | `Tortuga-Setup.exe` |
| **Tortuga Server** (Android) | a spare phone that stores the backups | `Tortuga-Server.apk` |
| **Tortuga Remote** (Android) | every family phone/tablet that gets backed up | `Tortuga-Remote.apk` |

Downloads: [Releases](https://github.com/Succuby/tortuga/releases/latest) · [bootybay.quest](https://bootybay.quest)

## Two taps for everything
| Goal | Tap 1 | Tap 2 |
|---|---|---|
| Pair a phone | **+ Add Device** on Tortuga | Scan the QR with the phone (camera or Tortuga Remote) |
| Browse a device | Device card | Photos / Videos / Favorites |
| See every file | In a gallery, **More Details** | Messages, Documents & Downloads, Voice Notes, Recently Deleted |
| Back up now | Automatic on home Wi-Fi | (Tap the ring → Sync Now) |
| Free phone space | **Free Space** | **Delete Verified Copies** |
| Unplug a drive | Drive card | **Safe Eject** |
| Laptop/TV access | **Share on Wi-Fi** | Copy the address |

## What's inside
- **Never-rewrite dedup:** fast (size, mtime, path) check, then SHA-256; a file already in the vault is linked, never re-sent or re-written. Uploads go to `.tmp`, are verified, then atomically renamed. Interrupted videos resume from the last chunk.
- **Courteous speed:** 256 KB–1 MB chunks with an RTT-aware token bucket — it yields when someone else is streaming or gaming (`Yielding`) and ramps back up (`Turbo`).
- **Security:** QR pairing, pinned TLS certificate, a token per device, each phone sees only its own backups, signed catalog snapshots.
- **Away from home:** the partner app keeps a signed catalog + thumbnails, so galleries work offline (`Offline Catalog`). On Tailscale/WireGuard it streams photos and videos with seeking (`Remote Vault`), and asks before using mobile data.
- **Storage:** internal storage, USB sticks, external HDDs and hubs; Windows drives tracked by Volume GUID (E:\ → F:\ is fine); pin a device to a drive; overflow to the next drive at 90 %; optional 1+1 mirror of photos and messages; nightly bitrot scrub with repair from the mirror; Recently Deleted for 30 days; Guest Drop QR (24 h upload link into `incoming/`); dark web gallery + read-only WebDAV on the LAN (and a Windows share on the laptop).
- **Survives restarts:** Android server restarts on boot and after updates (sticky foreground service, USB re-mount with back-off, Keep Alive card for battery optimisation, heat alert + optional Shelly/Tasmota smart-plug cut-off, burn-in safe night screen). Windows starts silently in the tray at sign-in, a watchdog restarts it after a crash, keeps the laptop awake on mains power, and offers lid-closed operation and a firewall rule.

Storage layout on each drive:
```
Tortuga/devices/<Manufacturer>_<Model>_<id>/media/photos/YYYY/MM/ …  media/videos/…  messages/sms_mms/YYYY/MM/…
                                            files/{downloads,documents,voice_notes}/  .trash/  manifest.sqlite
Tortuga/incoming/            (Guest Drop)
```

## Build
Windows, with Android Studio installed: `powershell -File installer\build.ps1` → `Tortuga-Setup.exe`, `Tortuga-Server.apk`, `Tortuga-Remote.apk` at the top of the folder.
Modules: `core-common` (models), `core-sync` (server, sync engine, catalog — plain JVM, shared by Android and Windows), `core-ui` (Compose Multiplatform screens), `tortuga-server-windows`, `tortuga-server-android`, `tortuga-client`.

Notes: Android 11+ (API 30). The APKs ask for "All files access" (USB drives, documents) and SMS read access, so they are sideload-only (not for Google Play). SMB sharing is Windows-only. Real-device testing of USB hubs on Android is still needed.

## License
AGPL-3.0
