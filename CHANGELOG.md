# Changelog

Todos los cambios notables de Lab Master se documentan en este archivo. El formato sigue
[Keep a Changelog](https://keepachangelog.com/es-ES/1.1.0/) y el versionado es
[SemVer](https://semver.org/lang/es/).

## [1.1.1] - 2026-12-20

### Corregido
- **Márgenes edge-to-edge (Android 15)**: el panel reserva la barra de estado, la barra de
  navegación y el recorte de pantalla. Antes la primera tarjeta quedaba pegada a la barra de
  estado y el registro se dibujaba debajo de los botones de navegación.

### Documentación
- README con banner, capturas reales de la app, los mosaicos de ajustes rápidos y el selector de
  CA, tabla de contenidos y resumen en inglés.
- `CHANGELOG.md`, `SECURITY.md`, `CONTRIBUTING.md`, plantillas de issue/PR, `CODEOWNERS`,
  Dependabot y CI de GitHub Actions (tests de host + APK + binarios `labrootd`/`rootdctl`).

## [1.1.0] - 2026-12-20

### Añadido
- **CA del sistema elegible**: la app acepta un certificado PEM o DER (selector de archivos),
  calcula el nombre `<subject_hash_old>.0` y lo envía a `labrootd` (`ca clear`, `ca add`, `ca on`).
  Al activar la CA se enciende el proxy `127.0.0.1:8080`; al desactivarla se apaga el proxy y se
  reinicia zygote.
- **5 widgets de ajustes rápidos** (`TileService`): Lab Master, Proxy, Agente, Frida y CA sistema.
  La app explica cómo añadirlos desde el panel de ajustes rápidos.
- **`labrootd` 1.1**: órdenes `ca add <8hex.d> <base64>`, `ca list`, `ca clear`; instalación de CA
  con script incrustado (ya no depende de `ca.sh`); `status` con `certs=` y `root=1`.
- Binarios estáticos de `labrootd`/`rootdctl` para `arm64-v8a` y `armeabi-v7a`.
- `README.md` con requisitos, instalación en cualquier terminal root, protocolo de `labrootd`,
  seguridad y compilación.

### Cambiado
- La app deja de estar atada a Clip Total 3: la APK es general para terminales de pago Android
  15+ con root. El agente POSIL sigue siendo opcional y solo requiere `posrelay`.
- `build.sh` compila APK debug + release y el daemon para las dos ABI; usa el wrapper de API más
  alto del NDK (con API 21 el linker de Android 15 rechaza el ELF arm64 por alineación TLS).
- El cliente POSIL se incluye en el repo (`posil/`, GPL-3.0, copiado de `psyrax/total3-apps`).

### Corregido
- Buffer de línea de `labrootd` ampliado a 64 KB para recibir certificados en base64.

## [1.0.0] - 2026-12-20

### Añadido
- Panel maestro inicial: modos TODO LAB / TODO NORMAL, toggles de proxy HTTP
  (`Settings.Global.http_proxy`), agente POSIL en `127.0.0.1:9091` (lectores ICC/PICC/MSR,
  impresora, pantalla, estado), frida-server y CA del sistema de mitmproxy vía `labrootd`.
- `rootd/labrootd.c` (daemon root en `127.0.0.1:9092`) y `rootd/rootdctl.c` (cliente de consola).
