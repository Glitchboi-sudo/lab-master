# Lab Master

Panel de laboratorio para **terminales de pago (Smart POS / TPV) con Android 15+ y root**.
Convierte una terminal rooteada en un banco de pruebas controlable desde una sola app: proxy
HTTP para interceptar (MITM), agente local para los lectores de tarjeta y la impresora (POSIL),
frida-server, **CA de confianza del sistema elegida por ti** e interruptores rápidos en el
**menú de ajustes rápidos** de Android.

La APK es **general**: no depende del modelo ni del firmware de una terminal concreta. Se probó en
una Clip Total 3 (Kozen K1352, MT6768, AOSP 15 con root), pero está pensada para cualquier
terminal de pago rooteada que cumpla los requisitos de abajo. Lo único específico de la terminal
son los binarios `posil` del agente (los lectores/impresora que exponga el firmware); los toggles
de proxy, CA, frida y los widgets funcionan en cualquier Android rooteado.

> Solo para terminales **de tu propiedad o con autorización explícita** para pruebas de seguridad.
> No es una herramienta para cobrar, defraudar ni atacar equipos de terceros.

---

## Qué hace

| Pieza | Qué hace | Requiere |
|---|---|---|
| **MODO LAB / NORMAL** | Un toque enciende o apaga todo el laboratorio | rootd para CA/frida |
| **Proxy HTTP (MITM)** | `settings global http_proxy` → `127.0.0.1:8080` (`:0` para apagarlo); el proxy escucha en la PC (p. ej. `mitmproxy --listen-port 8080` + `adb reverse tcp:8080 tcp:8080`) | permiso `WRITE_SECURE_SETTINGS` |
| **CA del sistema** | Tomas un certificado **PEM o DER**, lo instala como CA de confianza del sistema en `/system/etc/security/cacerts` y `/apex/com.android.conscrypt/cacerts` (tmpfs + namespaces de zygote; sin tocar `/system`), **y enciende el proxy encima** | rootd |
| **Agente POSIL** | Servicio TCP en `127.0.0.1:9091` (`adb forward tcp:9091 tcp:9091`) con JSON por línea: `status`, `sp`, `screen`, `icc`, `picc`, `msr`, `print` | `posrelay` en la terminal |
| **Frida server** | Arranca/detiene `/data/local/tmp/lab/frida-server -D` | rootd |
| **Widgets del menú rápido** | 5 mosaicos (`TileService`): **Lab Master**, **Proxy**, **Agente**, **Frida** y **CA sistema**. Un toque desde los ajustes rápidos, sin abrir la app | — |

Los widgets se añaden una vez desde el panel de ajustes rápidos (**desliza dos dedos → lápiz
Editar → arrastra el widget**) o por adb:

```bash
cmd statusbar add-tile cc.lab217.labmaster/.ProxyTile
cmd statusbar add-tile cc.lab217.labmaster/.AgentTile
cmd statusbar add-tile cc.lab217.labmaster/.FridaTile
cmd statusbar add-tile cc.lab217.labmaster/.CaTile
cmd statusbar add-tile cc.lab217.labmaster/.MasterTile
```

Cada widget muestra su estado en vivo (`ACTIVO`/`APAGADO` y un subtítulo: `127.0.0.1:8080`,
`pid …`, nombre de la CA, `LAB`/`NORMAL`).

## La CA elegida y el proxy

Antes la CA de mitmproxy estaba fija en el daemon. Ahora, desde **CA DEL SISTEMA + PROXY**:

1. **ELEGIR CERTIFICADO…** abre el selector de archivos de Android y acepta un `.pem`, `.crt`,
   `.cer` o DER. La app valida que sea un X.509, calcula el nombre que Android exige
   (`<subject_hash_old>.0`, el mismo que `openssl x509 -subject_hash_old`) y guarda el PEM en la
   app.
2. **ACTIVAR CA + PROXY** manda el certificado a `labrootd` (`ca clear`, `ca add <hash>.0`, `ca on`)
   y pone `http_proxy=127.0.0.1:8080`. El daemon monta un tmpfs con las CAs de fábrica + la tuya y
   replica el montaje dentro de los namespaces de montaje de `zygote64`/`zygote`; las apps nuevas
   heredan confianza en esa CA.
3. **DESACTIVAR CA (Y PROXY)** desmonta los tmpfs, apaga el proxy y reinicia zygote (las apps se
   cierran y vuelven con el almacén de fábrica).
4. El widget **CA sistema** hace lo mismo en un toque con la CA que hayas elegido.

Notas:
- Es un montaje en memoria: **no sobrevive un reinicio**. Vuelve a pulsar ACTIVAR (o el widget)
  después de arrancar, y arranca `labrootd` de nuevo si la terminal se reinició.
- La CA que elijas es la que queda en `/data/local/tmp/lab/cacerts/`; si eliges otra, la anterior
  se reemplaza.
- El certificado se guarda solo dentro de la app (`filesDir/ca.pem`); el repo no incluye CAs ni
  llaves.

## Requisitos

- Terminal de pago Android **15 o superior** (la app usa `minSdk 35`; el almacén de CAs por
  tmpfs/zygote está probado en Android 15, se espera que funcione en 10–15).
- **Root** en la terminal, por `adb root` o por `su` (Magisk, `su` de fábrica, etc.).
- `adb` desde tu PC para el primer arranque del daemon y para `pm grant` (o `su` en el dispositivo
  para ejecutar todo localmente).
- `labrootd` corriendo como root en `/data/local/tmp/lab/labrootd`. El daemon es estático
  (ARM64 y ARMv7 incluidos en Releases, o compílalo tú).
- Opcional: `posrelay` (servicio POSIL de la terminal) para las operaciones de lector/impresora
  del agente; sin él, el agente arranca pero `icc`/`picc`/`msr`/`print` responden error.
- Opcional: `/data/local/tmp/lab/frida-server` (ARM64) para el toggle de Frida.

Permisos:

```bash
adb install LabMaster-1.1.0.apk
adb shell pm grant cc.lab217.labmaster android.permission.WRITE_SECURE_SETTINGS
```

`WRITE_SECURE_SETTINGS` solo lo necesita el proxy (`Settings.Global`). El resto de los toggles no
pide permisos peligrosos.

## Instalación en una terminal cualquiera (rooted payment terminal)

```bash
# 1. APK
adb install LabMaster-1.1.0.apk
adb shell pm grant cc.lab217.labmaster android.permission.WRITE_SECURE_SETTINGS

# 2. Daemon root (elige la ABI: arm64-v8a o armeabi-v7a)
adb push labrootd-arm64-v8a /data/local/tmp/lab/labrootd
adb push rootdctl-arm64-v8a /data/local/tmp/lab/rootdctl
adb shell chmod 755 /data/local/tmp/lab/labrootd /data/local/tmp/lab/rootdctl

# 3. Arrancarlo como root
#    a) si hay adb root:
adb root
adb shell 'cd /data/local/tmp/lab && (nohup ./labrootd >/dev/null 2>&1 &)'
#    b) o con su (Magisk / terminal):
adb shell 'su -c "cd /data/local/tmp/lab && (nohup ./labrootd >/dev/null 2>&1 &)"'

# 4. Comprobar
adb shell /data/local/tmp/lab/rootdctl status
# ok ca=0 frida=0 count=145 certs=0 root=1
```

Abre **Lab Master**, concede notificaciones (para el agente en primer plano) y verifica que el
bloque ESTADO diga `Daemon root … ok (rootd :9092)`.

Si tu terminal no tiene `adb` accesible o `adb root` está bloqueado pero tienes una app de `su`,
puedes copiar los binarios a `/data/local/tmp/lab/` por otra vía (SD, `su` app, etc.) y ejecutar
desde una terminal en el dispositivo:

```sh
su -c 'cd /data/local/tmp/lab && ./labrootd &'
```

El daemon escucha en `127.0.0.1:9092` (solo loopback) con un protocolo de texto por línea. No hay
autenticación: **cualquier app del dispositivo puede hablarle** mientras esté corriendo; úsalo
solo en terminales de laboratorio y no lo dejes encendido en terminales productivas.

## Compilar

Requisitos: JDK 17, Android SDK (platform 36, build-tools 36.0.0), NDK r27 (para los binarios
estáticos `labrootd`/`rootdctl`, ARM64 y ARMv7).

```bash
./build.sh
```

Deja en `dist/`:

```
LabMaster-1.1.0.apk                 APK release (firmada con la llave debug estándar)
LabMaster-1.1.0-debug.apk           APK debug
labrootd-arm64-v8a / rootdctl-arm64-v8a
labrootd-armeabi-v7a / rootdctl-armeabi-v7a
```

La build release va firmada con la **llave debug** para que cualquiera pueda reconstruir la misma
APK; para publicar en una tienda genera tu `keystore` y configura `signingConfigs` en
`app/build.gradle.kts`. Los binarios del daemon se compilan con el wrapper `*-clang` de API más
alto del NDK (API 35): con API 21 el linker de Android 15 rechaza el ejecutable ARM64 por
alineación del segmento TLS (8 en vez de 64).

Tests de host: `./gradlew testDebugUnitTest` (pruebas de `CaCert`: el hash `subject_hash_old` y la
pérdida de PEM/DER).

## Estructura

```
app/        APK (Kotlin, sin AndroidX)
  MainActivity.kt   panel: estado, modos, toggles, selector de CA, ayuda de widgets
  Lab.kt            lógica compartida por el panel y los widgets (rootd, proxy, agente, CA)
  CaCert.kt         certificado PEM/DER → <subject_hash_old>.0 (MD5 del subject DER canónico)
  Tiles.kt          5 TileService (Lab Master, Proxy, Agente, Frida, CA sistema)
  AgentService.kt   agente POSIL TCP 127.0.0.1:9091 (lectores/impresora)
  res/drawable/     iconos de los mosaicos + icono de la app
posil/      cliente POSIL de la terminal (Kotlin puro; copiado de total3-apps, GPL-3.0)
rootd/
  labrootd.c        daemon root: status, ca add/list/clear/on/off, frida on/off
  rootdctl.c        cliente de línea de comandos para depurar
build.sh    compila APK + daemon para arm64/armv7
```

### Protocolo de `labrootd` (puerto 9092, loopback, una línea por orden)

```
ping                         → pong
status                       → ok ca=<0|1> frida=<pid> count=<certs> certs=<extras> root=1
ca add <8hex.d> <base64>     → ok file=<name> bytes=<n> | err ...
ca list                      → ok list=<a.0,b.0>
ca clear                     → ok cleared=<n>
ca on                        → ok ca=1 count=<n>   (monta CA de fábrica + /data/local/tmp/lab/cacerts)
ca off                       → ok ca=0 ... restarting-zygote   (desmonta y reinicia zygote)
frida on | frida off         → ok frida=<pid>
```

`labrootd` lleva el script de instalación de la CA incrustado (lo escribe en
`/data/local/tmp/lab/ca-run.sh`); no depende del viejo `ca.sh`.

## Seguridad y alcance

- Herramienta de laboratorio para **terminales propias o autorizadas**. No la uses en
  terminales de clientes, comercios o bancos sin permiso por escrito.
- La CA que instales permite a quien controle la llave privada de esa CA descifrar TLS de las
  apps del dispositivo mientras esté activa. Guarda tu CA de laboratorio como tal.
- El agente POSIL solo expone las operaciones que permite el cliente compartido; PIN, claves y
  PED quedan fuera. Aun así, trátalo como material sensible.
- `labrootd` no tiene autenticación y da operaciones de root a cualquier proceso local
  (ver arriba). Mantenlo apagado cuando no lo necesites.
- La app no envía nada a internet por sí misma.

## Licencia y créditos

GPL-3.0-or-later (ver `LICENSE`). El cliente POSIL bajo `posil/` viene de
[`total3-apps`](https://github.com/psyrax/total3-apps) (mismo autor del laboratorio) y conserva su
licencia GPL-3.0. `Lab Master` no está afiliado a Clip, Mercado Pago, Kozen ni a ningún
adquirente.
