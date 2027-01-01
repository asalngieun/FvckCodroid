# Progress — FvckCodroid

## 2027-01-01

### Selesai

- **Repo GitHub**
  - Repo lama `asalngieun/codeassist-android` dikembalikan namanya (sebelumnya sempat di-rename ke FvckCodroid).
  - Repo baru `asalngieun/FvckCodroid` dibuat (public).
  - `origin` lokal diarahkan ke repo baru; repo lama tidak di-push lagi.
- **Rebranding**
  - `app/ide-android/build.gradle.kts`: `applicationId = com.asalngieun.fvckcodroid`, `versionCode = 155`, `versionName = 4.0.0`.
  - `app/ide-android/src/main/res/values/strings.xml`: `app_name = FvckCodroid`.
  - Ikon launcher baru untuk semua densitas (mdpi..xxxhdpi) + monochrome.
  - `SystemPrompt.kt` dan `CodeAssistMcpServer.kt`: identitas produk jadi FvckCodroid.
  - `README.md`: judul, deskripsi, catatan lisensi/identitas diperbarui.
- **Distribusi modul/SPI via GitHub**
  - `buildSrc/.../dev.ide.spi-pom.gradle.kts`: group `io.github.asalngieun`, URL proyek & SCM ke repo baru,
    tambah repository `github` -> `build/spi-repo`.
  - `PluginTemplate.kt`: `SPI_GROUP = io.github.asalngieun`, repo template ke
    `https://raw.githubusercontent.com/asalngieun/FvckCodroid/maven`, `spiRef()` pakai `PLUGIN_SPI_VERSION`.
  - `.github/workflows/publish-spi.yml`: publish SPI ke branch `maven` saat tag `v*` / manual.
- **CI / rilis**
  - `.github/workflows/apk.yml`: output `fvckcodroid-<versi>-debug.apk` + zip, nama release FvckCodroid.
- **Relay MCP**
  - `AgentBackend.builtInRelayBaseUrl()`: default base ke
    `https://codeassist-mcp-relay.lucena-tyronscott.workers.dev/v2`.
  - Link connector MCP (dengan secret) diberikan pengguna lewat chat, tidak ditulis ke repo.

### Verifikasi

- `:ide-core:compileKotlin` **BUILD SUCCESSFUL** (2m 25s) setelah edit relay & rebranding.
- Build penuh `:ide-android:assembleDebug` belum dijalankan ulang setelah rebranding (akan dikerjakan CI / berikutnya).

### Langkah berikutnya

1. Commit semua perubahan rebranding + `task.md` + `progress.md`, push ke `origin main` (repo baru).
2. Tunggu / cek workflow APK di repo baru, pastikan APK zip muncul di Releases.
3. Lanjut tema baru, welcome screen, dan fitur unggulan sesuai `task.md`.
