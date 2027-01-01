# Task — FvckCodroid (fork of CodeAssist for Android)

Tujuan: clone/fork CodeAssist yang dikerjakan di dalam CodeAssist sendiri via MCP server,
dengan fitur tidak dikurangi, branding/tema/UI baru, welcome screen baru, dan library/modul
didistribusikan dari repo GitHub sendiri.

## Keputusan pengguna

- Nama aplikasi: **FvckCodroid**
- `applicationId`: `com.asalngieun.fvckcodroid`
- Distribusi modul/SPI: **GitHub** (repo `asalngieun/FvckCodroid`, branch `maven`)
- Repo lama `asalngieun/codeassist-android` **jangan disentuh** (nama sudah dikembalikan)
- Relay MCP: `https://codeassist-mcp-relay.lucena-tyronscott.workers.dev/v2`
  (link connector lengkap berisi secret, tidak disimpan di repo)
- Build otoritatif lewat GitHub Actions (`apk.yml`, `publish-spi.yml`)

## Status repo

| Repo | Fungsi |
|---|---|
| `asalngieun/codeassist-android` | Repo lama (upstream fork), tidak diubah |
| `asalngieun/FvckCodroid` | Repo baru untuk hasil rebranding & fitur baru |

## Daftar tugas

### Selesai
- [x] Ganti `applicationId`, nama app, versi 4.0.0 (versionCode 155)
- [x] Ikon launcher baru (background/foreground/monochrome semua densitas)
- [x] Update branding agen & MCP server ke FvckCodroid
- [x] Arahkan template plugin & publishing SPI ke `io.github.asalngieun` + repo GitHub sendiri
- [x] Workflow `publish-spi.yml` (publish SPI ke branch `maven` via GitHub Actions)
- [x] Workflow `apk.yml`: rename APK + zip untuk release
- [x] Restore nama repo lama ke `asalngieun/codeassist-android`
- [x] Buat repo baru `asalngieun/FvckCodroid`
- [x] Default relay MCP di app diarahkan ke `.../v2`
- [x] Hapus fitur bawaan Free AI & log relay (dari sesi sebelumnya)
- [x] Tambah Device tools Shizuku + tool agen `device_shell` / `device_ui` (sesi sebelumnya)

### Sedang berjalan
- [ ] Commit & push perubahan rebranding ke repo baru `FvckCodroid`
- [ ] Verifikasi build (`:ide-core:compileKotlin`, lalu `:ide-android:assembleDebug`)

### Belum dikerjakan
- [ ] Tema baru (design token, default baru, tema lama tetap ada)
- [ ] Welcome screen baru menggantikan tour screen bawaan (tour tetap bisa diakses dari Help)
- [ ] Fitur unggulan: checkpoint persisten, "Fix with AI", notifikasi approval, tema studio,
      plugin store dari GitHub sendiri, optimasi RAM
- [ ] Uji di perangkat + rilis APK zip di GitHub Releases repo baru
- [ ] Self-hosting build CodeAssist di dalam app (fase lanjutan)

## Catatan keamanan

- Token GitHub & link connector MCP tidak ditulis ke file repo (repo publik).
- Rotasi token yang pernah dibagikan di chat.
