<p align="center">
  <img src="docs/banner.svg" alt="Lab Master — panel de laboratorio para terminales de pago con root" width="100%">
</p>

<p align="center">
  <a href="https://github.com/Glitchboi-sudo/lab-master/releases/latest"><img src="https://img.shields.io/github/v/release/Glitchboi-sudo/lab-master?style=flat-square&color=FF8A3C&label=release" alt="Último release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Glitchboi-sudo/lab-master?style=flat-square&label=license" alt="Licencia"></a>
  <a href="https://github.com/Glitchboi-sudo/lab-master/actions/workflows/android.yml"><img src="https://img.shields.io/github/actions/workflow/status/Glitchboi-sudo/lab-master/android.yml?branch=main&style=flat-square&label=CI" alt="CI"></a>
  <img src="https://img.shields.io/badge/Android-15%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 15+">
  <img src="https://img.shields.io/badge/language-Kotlin%20%2B%20C-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin + C">
  <img src="https://img.shields.io/badge/root-requerido-FF8A3C?style=flat-square" alt="Requiere root">
</p>

**Lab Master** convierte una terminal de pago (Smart POS / TPV) Android **rooteada** en un banco
de pruebas controlable desde una sola app: proxy HTTP de intercepción (MITM), agente local para
los lectores de tarjeta y la impresora (POSIL), frida-server, **CA de confianza del sistema
elegida por ti** y **5 widgets de un toque en los ajustes rápidos** de Android.

> [!WARNING]
> Herramienta de **laboratorio** para terminales **propias o con autorización explícita**. Instala
> una CA de sistema y permite interceptar TLS: úsala solo en equipos de prueba. No es una
> herramienta para cobrar, defraudar ni atacar equipos de terceros.

### Por qué existe

Poner a punto una terminal de pago para investigar su app (TLS con pinning, flujos de tarjeta con
APDU, instrumentación con Frida, lectores e impresora vía POSIL) normalmente requiere media docena
de trucos de root repartidos entre scripts, `adb` y archivos en `/data/local/tmp`, y repetirlos
cada vez que la terminal reinicia. Lab Master junta esos interruptores en una app con estado en
vivo y los expone como mosaicos de ajustes rápidos, con una CA de sistema que puedes elegir desde
un archivo en lugar de estar fija a una herramienta.

<details>
<summary><b>English summary</b></summary>

Lab Master is a root lab control panel for Android 15+ payment terminals (Smart POS). One app to
toggle an HTTP MITM proxy, a local POSIL agent for the card readers/printer, frida-server and a
system-wide CA that you pick from a PEM/DER file (installed through a small root daemon, `labrootd`,
using tmpfs mounts + zygote mount namespaces). Five toggleable Quick Settings tiles mirror the
panel. The APK is device-agnostic; the POSIL agent needs the terminal's `posrelay` service. Build
with `./build.sh`; releases ship the APK plus static `labrootd`/`rootdctl` for arm64-v8a and
armeabi-v7a. License: GPL-3.0-or-later. For owned/lab terminals only.
</details>

---

## Capturas

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/panel.png" width="270" alt="Panel principal de Lab Master"><br><sub>Panel principal: modos y estado en vivo</sub></td>
    <td align="center"><img src="docs/screenshots/ca-widgets.png" width="270" alt="CA del sistema y widgets del menú rápido"><br><sub>CA elegible + widgets del menú rápido</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/quick-settings-tiles.png" width="270" alt="Los cinco mosaicos de Lab Master en los ajustes rápidos"><br><sub>Los 5 mosaicos en los ajustes rápidos</sub></td>
    <td align="center"><img src="docs/screenshots/ca-picker.png" width="270" alt="Selector de archivos para elegir el certificado de CA"><br><sub>Elegir certificado PEM/DER</sub></td>
  </tr>
</table>

<sub>Capturas reales en una Clip Total 3 (Kozen K1352, Android 15, root) con una CA de mitmproxy.</sub>

---

## Contenido

- [Qué hace](#qué-hace)
- [Requisitos](#requisitos)
- [Instalación](#instalación)
- [Uso](#uso)
- [La CA elegida y el proxy](#la-ca-elegida-y-el-proxy)
- [Seguridad y alcance](#seguridad-y-alcance)
- [Compilar y probar](#compilar-y-probar)
- [Estructura del proyecto](#estructura-del-proyecto)
- [Protocolo de `labrootd`](#protocolo-de-labrootd)
- [Limitaciones y estado](#limitaciones-y-estado)
- [Contribuir](#contribuir)
- [Licencia y créditos](#licencia-y-créditos)

## Qué hace

| Pieza | Qué hace | Requiere |
|---|---|---|
| **MODO LAB / NORMAL** | Un toque enciende o apaga todo el laboratorio | rootd para CA/frida |
| **Proxy HTTP (MITM)** | `settings global http_proxy` → `127.0.0.1:8080` (`:0` para apagarlo); el proxy escucha en la PC (p. ej. `mitmproxy --listen-port 8080` + `adb reverse tcp:8080 tcp:8080`) | permiso `WRITE_SECURE_SETTINGS` |
| **CA del sistema** | Tomas un certificado **PEM o DER**, lo instala como CA de confianza del sistema en `/system/etc/security/cacerts` y `/apex/com.android.conscrypt/cacerts` (tmpfs + namespaces de zygote, sin tocar `/system`) **y enciende el proxy con esa CA** | rootd |
| **Agente POSIL** | Servicio TCP en `127.0.0.1:9091` (`adb forward tcp:9091 tcp:9091`) con JSON por línea: `status`, `sp`, `screen`, `icc`, `picc`, `msr`, `print` | `posrelay` en la terminal |
| **Frida server** | Arranca o detiene `/data/local/tmp/lab/frida-server -D` | rootd |
| **Widgets del menú rápido** | 5 mosaicos (`TileService`) con estado en vivo: **Lab Master**, **Proxy**, **Agente**, **Frida** y **CA sistema** | — |

La APK es **general**: no depende del modelo ni del firmware. Se probó en una Clip Total 3, pero
está pensada para cualquier terminal de pago Android 15+ con root; lo único específico de la
terminal son los servicios POSIL que exponga su firmware (`posrelay`), y solo el agente los usa.

## Requisitos

- Terminal de pago Android **15 o superior** (`minSdk 35`; el montaje de CA por tmpfs/zygote está
  probado en 15, se espera que funcione en 10–15).
- **Root** por `adb root` o por `su` (Magisk, `su` de fábrica, etc.).
- `adb` desde tu PC para el primer arranque del daemon y para el `pm grant` (o `su` en el
  dispositivo para hacerlo todo localmente).
- `labrootd` estático corriendo como root en `/data/local/tmp/lab/labrootd` (ARM64 y ARMv7 en
  Releases).
- Opcional: `posrelay` para las operaciones de lector/impresora del agente.
- Opcional: `/data/local/tmp/lab/frida-server` (ARM64) para el toggle de Frida.

## Instalación

Descarga la última release (APK + `labrootd` para tu ABI) y:

```bash
# 1. APK. El proxy necesita WRITE_SECURE_SETTINGS; el resto de toggles no piden permisos peligrosos.
adb install LabMaster-1.1.1.apk
adb shell pm grant cc.lab217.labmaster android.permission.WRITE_SECURE_SETTINGS

# 2. Daemon root (elige arm64-v8a o armeabi-v7a)
adb push labrootd-arm64-v8a /data/local/tmp/lab/labrootd
adb push rootdctl-arm64-v8a /data/local/tmp/lab/rootdctl
adb shell chmod 755 /data/local/tmp/lab/labrootd /data/local/tmp/lab/rootdctl

# 3. Arrancarlo como root
#    a) si hay adb root:
adb root
adb shell 'cd /data/local/tmp/lab && (nohup ./labrootd >/dev/null 2>&1 &)'
#    b) o con su (Magisk / terminal en el dispositivo):
adb shell 'su -c "cd /data/local/tmp/lab && (nohup ./labrootd >/dev/null 2>&1 &)"'

# 4. Comprobar
adb shell /data/local/tmp/lab/rootdctl status
# ok ca=0 frida=0 count=145 certs=0 root=1
```

Abre **Lab Master**, concede notificaciones (para el agente en primer plano) y verifica que
ESTADO diga `Daemon root (labrootd) … ok (rootd :9092)`.

Sin `adb root` pero con `su`, copia los binarios a `/data/local/tmp/lab/` por cualquier vía (SD,
app de archivos con root, etc.) y ejecuta desde una terminal en la terminal de pago:

```sh
su -c 'cd /data/local/tmp/lab && ./labrootd &'
```

El daemon **no persiste tras un reinicio**: vuélvelo a arrancar después de bootear. El montaje de
la CA también es en memoria.

## Uso

- **TODO ON · LAB** enciende proxy, agente, CA (si hay una elegida o ya hay certificados en el
  daemon) y frida. **TODO OFF · NORMAL** lo apaga todo; apagar la CA desmonta el almacén y
  reinicia zygote (las apps se cierran y vuelven con las CAs de fábrica).
- Los toggles individuales (proxy, agente, frida, CA) funcionan igual desde el panel o desde los
  widgets.

### Widgets de ajustes rápidos

Los 5 mosaicos son `TileService` con estado en vivo (`ACTIVO` en color, subtítulo con
`127.0.0.1:8080`, `:9091`, `pid …`, nombre de la CA o `LAB`/`NORMAL`).

- **Añadir a mano**: desliza dos dedos desde arriba → lápiz (Editar) → arrastra el widget desde
  «Widgets de la aplicación». La app explica los pasos para cada uno con los botones
  **AÑADIR · …**.
- **Por adb**:

  ```bash
  cmd statusbar add-tile cc.lab217.labmaster/.MasterTile
  cmd statusbar add-tile cc.lab217.labmaster/.ProxyTile
  cmd statusbar add-tile cc.lab217.labmaster/.AgentTile
  cmd statusbar add-tile cc.lab217.labmaster/.FridaTile
  cmd statusbar add-tile cc.lab217.labmaster/.CaTile
  ```

El mosaico **Lab Master** considera activo el lab si cualquiera de las piezas está encendida y
alterna entre LAB y NORMAL. El mosaico **CA sistema** instala la CA elegida en la app (si la hay)
y enciende el proxy; al apagarlo desmonta la CA, apaga el proxy y reinicia zygote.

## La CA elegida y el proxy

1. **ELEGIR CERTIFICADO…** abre el selector de Android y acepta `.pem`, `.crt`, `.cer` o DER. La
   app valida que sea un X.509, calcula el nombre que Android exige (`<subject_hash_old>.0`, el
   mismo que imprime `openssl x509 -subject_hash_old`) y guarda el PEM dentro de la app
   (`filesDir/ca.pem`, sin permisos de mundo).
2. **ACTIVAR CA + PROXY** envía el certificado a `labrootd` (`ca clear`, `ca add <hash>.0`,
   `ca on`) y pone `http_proxy=127.0.0.1:8080`. El daemon monta un tmpfs con las CAs de fábrica
   más la tuya y repite el montaje dentro de los namespaces de montaje de `zygote64`/`zygote`; los
   procesos nuevos heredan la confianza.
3. **DESACTIVAR CA (Y PROXY)** desmonta los tmpfs, apaga el proxy y reinicia zygote.
4. Si eliges otra CA, la anterior se reemplaza en `/data/local/tmp/lab/cacerts/`.

Notas: es un montaje en memoria (no sobrevive reinicio), el repo no incluye CAs ni llaves, y la
CA de laboratorio solo debe usarse en equipos de prueba.

## Seguridad y alcance

- **Solo terminales propias o autorizadas.** No la uses en terminales de comercios, clientes o
  bancos sin permiso por escrito.
- **`labrootd` no autentica**: escucha en `127.0.0.1:9092` y cualquier app del dispositivo puede
  pedirle `ca add/on`, `frida on` o `status` mientras esté corriendo. Es una decisión de
  laboratorio; mantenlo apagado en terminales que no sean de pruebas.
- **La CA instala confianza TLS**: quien tenga su llave privada puede descifrar tráfico del
  dispositivo mientras esté activa. Usa una CA dedicada de laboratorio.
- El agente POSIL solo expone lo que permite el cliente compartido: PIN, PED y llaves quedan
  fuera. Aun así trátalo como material sensible.
- La app no envía nada a internet por sí misma.

Detalles y reporte de vulnerabilidades: [SECURITY.md](SECURITY.md).

## Compilar y probar

Requisitos: JDK 17, Android SDK (platform 36, build-tools 36.0.0) y NDK r27.

```bash
./gradlew testDebugUnitTest   # pruebas de host: CaCertTest (3)
./build.sh                    # tests + APK debug/release + labrootd/rootdctl arm64 y armv7
```

`./build.sh` deja en `dist/`:

```
LabMaster-1.1.1.apk                 APK release (firmada con la llave debug estándar)
LabMaster-1.1.1-debug.apk           APK debug
labrootd-arm64-v8a / rootdctl-arm64-v8a
labrootd-armeabi-v7a / rootdctl-armeabi-v7a
```

- La release va firmada con la **llave debug** para que cualquiera pueda reconstruir la misma
  APK. Para tienda, genera tu `keystore` y configura `signingConfigs` en `app/build.gradle.kts`.
- Los binarios del daemon usan el wrapper `*-clang` de API más alto del NDK (API 35): con API 21
  el linker de Android 15 rechaza el ejecutable ARM64 por alineación del segmento TLS (8 en vez
  de 64).
- CI: [`.github/workflows/android.yml`](.github/workflows/android.yml) corre `bash build.sh` en
  cada push/PR y sube los artefactos.

## Estructura del proyecto

```
app/                  APK (Kotlin, sin AndroidX; minSdk 35)
  MainActivity.kt     panel: estado, modos, toggles, selector de CA, ayuda de widgets
  Lab.kt              lógica compartida por el panel y los widgets (rootd, proxy, agente, CA)
  CaCert.kt           PEM/DER → <subject_hash_old>.0 (MD5 del subject DER, primeros 4 bytes LE)
  Tiles.kt            5 TileService: Lab Master, Proxy, Agente, Frida, CA sistema
  AgentService.kt     agente POSIL en 127.0.0.1:9091 (lectores ICC/PICC/MSR, impresora, pantalla)
  src/test/           CaCertTest (JVM)
  res/drawable/       iconos de mosaicos + icono de la app
posil/                cliente POSIL vendorizado (Kotlin puro, GPL-3.0, de psyrax/total3-apps)
rootd/
  labrootd.c          daemon root: status, ca add/list/clear/on/off, frida on/off
  rootdctl.c          cliente de línea de comandos para depurar
docs/                 banner.svg, screenshots/
build.sh              APK + daemon estático para arm64-v8a y armeabi-v7a
```

## Protocolo de `labrootd`

TCP `127.0.0.1:9092`, una línea por orden y una línea de respuesta:

```
ping                         → pong
status                       → ok ca=<0|1> frida=<pid> count=<certs> certs=<extras> root=1
ca add <8hex.d> <base64>     → ok file=<name> bytes=<n> | err ...
ca list                      → ok list=<a.0,b.0>
ca clear                     → ok cleared=<n>
ca on                        → ok ca=1 count=<n>   (monta fábrica + /data/local/tmp/lab/cacerts)
ca off                       → ok ca=0 ... restarting-zygote
frida on | frida off         → ok frida=<pid>
```

`labrootd` lleva incrustado el script de instalación de la CA (lo escribe en
`/data/local/tmp/lab/ca-run.sh`); no depende de un `ca.sh` externo. El nombre del archivo de CA
debe cumplir `^[0-9a-f]{8}\.[0-9]$` porque `TrustedCertificateStore` ignora cualquier otro.

## Limitaciones y estado

- Probado en **Clip Total 3 (AOSP 15)**; falta verificar en otra terminal y en Android <15 (el
  script de CA tiene fallback a `/system/etc/security/cacerts`).
- `ca on`/`ca off` requieren root y reinician zygote al apagar; las apps se cierran.
- El agente POSIL depende de que exista `posrelay` en la terminal.
- La carpeta de trabajo del daemon es fija: `/data/local/tmp/lab`.
- `cmd statusbar click-tile` puede ser intermitente en algunas imágenes; el toque real en el
  mosaico es el camino soportado.

Historial de cambios: [CHANGELOG.md](CHANGELOG.md).

## Contribuir

Issues y PRs con la plantilla; lee [CONTRIBUTING.md](CONTRIBUTING.md) y [SECURITY.md](SECURITY.md).
Un tema por PR, commits en inglés e imperativo, sin binarios, llaves, certificados ni datos de
terminales ajenas.

## Licencia y créditos

[GPL-3.0-or-later](LICENSE). El cliente POSIL bajo `posil/` viene de
[`psyrax/total3-apps`](https://github.com/psyrax/total3-apps) y conserva su licencia GPL-3.0.
Lab Master no está afiliado a Clip, Mercado Pago, Kozen ni a ningún adquirente.
