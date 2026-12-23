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
with `./build.sh`; releases ship the APK, static `labrootd`/`rootdctl` for arm64-v8a and
armeabi-v7a and `simhelper.jar`. The agent also exposes a session-based card bridge
(`cardopen`/`cardapdu`/`cardclose`, with a single narrow `allow_pin` exception for offline
plaintext VERIFY) for apps the image does not admit to `posrelay`, SAM/PSAM socket access, and a
root SIM/USIM helper (`sim` → `labrootd` → `simhelper.jar`). License: GPL-3.0-or-later. For
owned/lab terminals only.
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
| **Agente POSIL** | Servicio TCP en `127.0.0.1:9091` (`adb forward tcp:9091 tcp:9091`) con JSON por línea: `status`, `sp`, `screen`, `icc`, `picc`, `msr`, `print`, `sams`, `sam`, `samopen` (`icc` acepta `slot`/`slot_params`), `probe` (solo laboratorio: lector FeliCa/VICC/MIFARE por lista blanca) y el puente con sesión `cardopen` / `cardapdu` / `cardclose` (ver abajo); `ped {what}` para el PED (requiere `labrootd`), ver "PED"; `sim {cmd}` para la SIM/USIM (requiere `labrootd`), ver "SIM / USIM" | `posrelay` en la terminal / `labrootd` |
| **SIM / USIM** | `sim {cmd: "dump"\|"info"\|"aids [aid…]"\|"read <fid>"\|"apdu <hex>"\|"raw <hex>"}` → el agente lo reenvía a `labrootd` (`127.0.0.1:9092`) que ejecuta `SimHelper` por `app_process` como root y responde con el JSON (info + ficheros USIM + AIDs). Necesita `labrootd` arrancado y `/data/local/tmp/lab/simhelper.jar` (lo genera `build.sh` en `dist/`). La app que lo usa es **EMVy Controller TPV** (pantalla SIM / USIM) | `labrootd` (root) + TelephonyManager |
| **Puente de tarjeta con sesión** | `cardopen {reader: "icc"\|"picc"\|"sam"\|"auto", wait_ms, allow_pin, slot, slot_params}` (`allow_pin` en icc/picc/auto habilita solo `00 20 00 80 08 <bloque>`) → `{ok, sid, reader, atr}` en chip/SAM, `{ok, sid, reader, type, uid, atqa, atqb, sak, ats}` en sin contacto (o `{ok, reader:"msr", tracks}` con `auto`); `cardapdu {sid, apdus:[hex]}` → `{lines:[{req, rsp\|silent\|error}]}`; `cardclose {sid}`. Deja que apps no admitidas en `posrelay` (p. ej. **EMVy Controller TPV**) hagan exploración EMV adaptativa a través de Lab Master; en las sesiones de tarjeta (`icc`, `picc`, `auto`) el filtro `Apdu.refusal` sigue aplicando en cada APDU, y la sesión `sam` va sin filtro igual que la op `sam` | `posrelay` en la terminal |
| **SAM / PSAM (slots 1..4)** | Bloque en el panel: **PROBAR SAM 1..4** (SELECT_SLOT + DETECT + OPEN → ATR) y consola de **APDUs crudas** al slot elegido; en el agente, las ops `sams`, `sam` y `samopen` (SELECT_SLOT + OPEN sin DETECT → ATR), ver abajo. Las APDUs van directas a la SAM (sin el filtro de tarjetas): una escritura puede cambiar sus claves/estado | `posrelay` en la terminal |
| **PED / llaves (procesador seguro)** | Op `ped` del agente (requiere `labrootd`): `version`, `selfcheck`, `inventory` (tipos de llave con KCV y grupos DUKPT con KSN), `random`, `kcv`, `ksn`, `mac` (PED_GET_MAC_DUKPT 133), `dukpt` (PED_DUKPT_DES 141: grupo, tipo, modo, IV, datos), `calcdes`, `pinblock`, `verifyplain` y `raw` (id POSIL + args hex). Salta la deny-list de PED de posrelay vía `labrootd` → `/dev/socket/posild`. Las ops con nombre usan las llaves cargadas y no escriben ni borran; `raw` puede mandar cualquier id (escritura/borrado/admin de llaves). Lo usa **EMVy AR** (pantalla PED · LLAVES) | `labrootd` (root) |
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
- Opcional: `simhelper.jar` en `/data/local/tmp/lab/simhelper.jar` para la op `sim` (SIM/USIM);
  lo genera `build.sh` y va incluido en cada release.
- Opcional: `posrelay` para las operaciones de lector/impresora del agente.
- Opcional: `/data/local/tmp/lab/frida-server` (ARM64) para el toggle de Frida.

## Instalación

Descarga la última release (APK + `labrootd` para tu ABI) y:

```bash
# 1. APK. El proxy necesita WRITE_SECURE_SETTINGS; el resto de toggles no piden permisos peligrosos.
adb install LabMaster-1.6.0.apk
adb shell pm grant cc.lab217.labmaster android.permission.WRITE_SECURE_SETTINGS

# 2. Daemon root (elige arm64-v8a o armeabi-v7a) + helper de SIM (opcional, para la op sim)
adb push labrootd-arm64-v8a /data/local/tmp/lab/labrootd
adb push rootdctl-arm64-v8a /data/local/tmp/lab/rootdctl
adb push simhelper.jar /data/local/tmp/lab/simhelper.jar
adb shell chmod 755 /data/local/tmp/lab/labrootd /data/local/tmp/lab/rootdctl
adb shell chmod 644 /data/local/tmp/lab/simhelper.jar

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

### Agente POSIL: puente de tarjeta y SIM/USIM

El agente habla JSON por línea en `127.0.0.1:9091` (`adb forward tcp:9091 tcp:9091`). Además de
las operaciones de una sola vez (`status`, `sp`, `screen`, `icc`, `picc`, `msr`, `print`,
`sams`, `sam`, `samopen`), mantiene sesiones de tarjeta y reenvía la SIM al daemon root:

```jsonc
// Puente de tarjeta: sirve a apps que la imagen no admite en posrelay
{"op":"cardopen","reader":"picc","wait_ms":20000,"allow_pin":false}
//   → {"ok":true,"sid":"…","reader":"picc","type":66,"uid":"…","atqb":"…"} | {"ok":false,"error":"no_card"}
{"op":"cardapdu","sid":"…","apdus":["00A404000E325041592E5359532E444446303100"]}
//   → {"ok":true,"sid":"…","lines":[{"req":"00A404…","rsp":"6F…9000"}]}
{"op":"cardclose","sid":"…"}
// SIM/USIM por root (requiere labrootd + simhelper.jar)
{"op":"sim","cmd":"dump"}            // info + ficheros USIM curados + AIDs
{"op":"sim","cmd":"info"} | {"op":"sim","cmd":"aids"} | {"op":"sim","cmd":"read 6F07"}
{"op":"sim","cmd":"apdu 00A4000C027FFF"}
```

- `reader` es `icc` (chip), `picc` (sin contacto), `sam` (`slot`, `slot_params`) o `auto`
  (sin contacto y banda en paralelo; una banda devuelve `{"reader":"msr","tracks":[…]}`).
- `samopen` (fuera de sesión) abre una SAM/PSAM: `{"op":"samopen","slot":1,"slot_params":"…"}`
  (`slot` 1..4 por omisión 1; `slot_params` hex opcional) hace `SELECT_SLOT` + `OPEN` **sin**
  `DETECT` (`Sam.openOnly`), cierra la tarjeta y vuelve a seleccionar el slot 0 al terminar.
  Responde `{"ok":true,"slot":…,"open":…,"atr":…,"note":…}`: `open:false` con el `note` explica
  por qué no abrió (slot no disponible, `ICC_OPEN` con error). Es el camino para los lectores
  PSAM que solo detectan después de `OPEN`; como `sam`, no pasa por `Apdu.refusal`.
- `allow_pin: true` (en `icc`, `picc` o `auto`) habilita en esa sesión el **único** comando de PIN
  que el filtro de tarjetas admite: `VERIFY` offline en claro (`00 20 00 80 08 <bloque>`).
  CHANGE/RESET de PIN, PIN cifrado, INTERNAL AUTHENTICATE y GENERATE AC siguen negados. En una
  sesión `sam` `allow_pin` no aplica: la SAM nunca admite el patrón de PIN.
- `sim` responde con el JSON del helper: estado de SIM, ICCID, IMSI, número, operador,
  tarjetas/suscripciones, ficheros USIM (FCP + datos/registros) y sondeo de AIDs. El agente
  reenvía el comando a `labrootd` (`127.0.0.1:9092`), que ejecuta `SimHelper` por `app_process`
  como root. Si `labrootd` no está arrancado la op responde `{"ok":false,"error":"labrootd no
  responde…"}`. `info`, `dump`, `aids` y `read` solo leen; `apdu` y `raw` mandan la APDU tal cual
  (ver "Seguridad y alcance").
- `probe` (solo laboratorio): `{"op":"probe","steps":[{"cmd":65,"ints":[0],"wait_ms":500},{"cmd":193,"timeout_ms":1000}]}`
  envía en una sola sesión POSIL los ids de lector indicados (PICC 64/65/67/68, M1/VICC/MIFARE
  69–75, FeliCa 192–195, VICC_FM 196–199 — lista blanca `PROBE_IDS`) para sondear tecnologías
  que la lista compartida del cliente POSIL no cubre. Cada paso lleva `cmd` (obligatorio) y,
  opcionalmente, los argumentos POSIL: con `preint` (entero suelto), `ints` (arreglo de enteros)
  y `bytes` (hex), empaquetados en ese orden; o con `seq`, una lista ordenada de
  `{"i": entero}` / `{"b": hex}` para comandos cuyo AIDL mezcla ints y bytes (p. ej. M1_KEY_AUTH;
  si viene junto a `preint`/`ints`/`bytes`, gana `seq`). Además `wait_ms` (pausa antes de enviar,
  0..5000 ms; omisión 0) y `timeout_ms` (espera de la respuesta, 100..10000 ms; omisión 5000).
  Cada paso solo admite esos siete campos: el agente rechaza campos desconocidos (con error
  `unknown step field: …`), los valores fuera de rango, los objetos inválidos dentro de `seq` y
  los `cmd` que no están en `PROBE_IDS`.
  Responde `{"ok":true,"steps":[{"cmd":…,"ok":…,"error":…,"code":…,"data":"…","ints":"…","ms":…}]}`
  (un elemento por paso, con `data` en hex si la respuesta trae bytes e `ints` como
  `"a,b,c"`). Los ids de PED/PIN/llaves se rechazan en el agente y en `PosilClient.labRequest`;
  ningún flujo de la app lo usa.
- `ped` (solo laboratorio, requiere `labrootd`): `{"op":"ped","what":…}`. posrelay niega los ids
  de PED/llaves (63, 86, 128-157, 241, 65528-65535) a las apps; el agente los manda por `labrootd`
  (`posil <hex>`, conexión directa a `/dev/socket/posild`). `what`: `version`, `selfcheck`,
  `inventory` (`maxIndex`/`maxGroup`), `random` (`len`), `kcv` (`type`/`index`), `ksn` (`group`),
  `mac` (`group`/`mode`/`data` hex), `dukpt` (`group`/`type`/`mode`/`iv`/`data` hex), `calcdes`
  (`type`/`index`/`mode`/`data`), `pinblock`, `verifyplain` y `raw` (`cmd` + `args` hex). Las ops
  con nombre usan las llaves cargadas y no escriben ni borran; **`raw` manda cualquier id POSIL**
  (incluidos escritura/borrado/administración de llaves y PIN): trátalo como escritura posible.
- La app de referencia de este protocolo es **EMVy Controller TPV** (`cc.lab217.emvy`).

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
- El agente POSIL expone lo que permite el cliente compartido (`posrelay`), más dos llaves de
  laboratorio explícitas: `probe` (ids de lector) y `ped` (ids de PED/llaves por `labrootd`, que
  saltan la deny-list de posrelay). Con `ped` las ops con nombre usan las llaves cargadas sin
  escribirlas; `ped raw` puede mandar cualquier id, incluidos los de escritura/borrado/admin de
  llaves. El PED, sus llaves y los PIN son material sensible: úsalo solo en terminales propias.
- **Puente de tarjeta**: en las sesiones de tarjeta (`icc`, `picc`, `auto`) aplica el mismo filtro
  `Apdu.refusal` (`posil/Cards.kt`) en cada APDU. `allow_pin` solo deja pasar el `VERIFY` offline
  en claro (`00 20 00 80 08 <bloque>`) en una sesión de tarjeta (chip o sin contacto); cada
  intento fallido lo consume la tarjeta (3 fallos bloquean el PIN). Una sesión `sam` no pasa por
  ese filtro (es administración de la SAM, igual que la op `sam`) y nunca admite `allow_pin`.
  Las respuestas y pistas nunca se registran.
- **`probe`**: es una llave de laboratorio explícita; solo acepta los ids de lector de su lista
  blanca (`PROBE_IDS`) y nunca ids de PED/PIN/llaves. No se usa desde las operaciones normales del
  agente. La lista incluye los ids 69–75 de MIFARE Classic (autenticación, lectura, **escritura**
  y operación), así que un paso `probe` puede **escribir o modificar** una tarjeta MIFARE: úsalo
  solo con tarjetas propias.
- **`sim`**: lo ejecuta `labrootd` como root lanzando `SimHelper` (`app_process`), que usa
  `TelephonyManager` y un canal lógico USIM (TS 102 221) con AID `A0000000871002`. Sus comandos
  propios (`info`, `dump`, `aids`, `read`) solo leen ficheros de la SIM; pero `apdu <hex>` y
  `raw <hex>` mandan la APDU tal cual la escribas, sin filtro de instrucciones (podría escribir
  un fichero, lanzar un `VERIFY` y gastar intentos de PIN, o un `STORE DATA`), y `raw` usa el
  canal básico compartido con el módem. Trátalo como escritura posible: úsalo solo con SIM
  propias. Como el resto de `labrootd`, no autentica: cualquier app local puede pedírselo
  mientras corra.
- **Sockets SAM/PSAM (slots 1..4)**: las APDUs de `sam`/`icc --slot` no pasan por el filtro de
  tarjetas de pago (la SAM es el módulo de seguridad del terminal y administrarla requiere
  comandos que ese filtro bloquearía). Envía solo comandos que conozcas: una escritura puede
  cambiar claves o estado de la SAM. En la unidad de lab, los slots 1 y 2 detectan tarjeta; ICC_OPEN devuelve 0xF7C4.
- La app no envía nada a internet por sí misma.

Detalles y reporte de vulnerabilidades: [SECURITY.md](SECURITY.md).

## Compilar y probar

Requisitos: JDK 17, Android SDK (platform 36, build-tools 36.0.0) y NDK r27.

```bash
./gradlew testDebugUnitTest   # pruebas de host: CaCertTest (3)
./build.sh                    # tests + APK debug/release + labrootd/rootdctl arm64/armv7 + simhelper.jar
```

Si tu shell trae otro `JAVA_HOME` (p. ej. JDK 21), fíjalo a JDK 17 y exporta tu SDK con las
licencias aceptadas antes de compilar (`JAVA_HOME=/usr/lib/jvm/java-17-openjdk
ANDROID_HOME=$HOME/Android/Sdk ./build.sh`); con otra versión Gradle puede resolver otro SDK
instalado en la máquina y fallar por licencias.

`./build.sh` deja en `dist/`:

```
LabMaster-1.6.0.apk                 APK release (firmada con la llave debug estándar)
LabMaster-1.6.0-debug.apk           APK debug
labrootd-arm64-v8a / rootdctl-arm64-v8a
labrootd-armeabi-v7a / rootdctl-armeabi-v7a
simhelper.jar                       helper root de SIM/USIM (java → dex con d8, para app_process)
```

- La release va firmada con la **llave debug** para que cualquiera pueda reconstruir e instalar su
  propia APK. Para tienda, genera tu `keystore` y configura `signingConfigs` en
  `app/build.gradle.kts`.
- **El APK no es bit-reproducible**: un rebuild desde un clon limpio (otra ruta, otro JDK/SDK o
  simplemente otra corrida) da un APK de otro tamaño y otro hash. La firma debug solo garantiza
  que cualquiera puede generar e instalar una APK equivalente, no idéntica.
- `dist/SHA256SUMS` aplica solo a los assets publicados en la release (APK release, `labrootd` y
  `rootdctl` de las dos ABI, y `simhelper.jar`); no incluye el APK debug y ni `build.sh` ni el CI
  lo generan, así que los hashes de una compilación local no tienen por qué coincidir.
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
  AgentService.kt     agente POSIL en 127.0.0.1:9091 (lectores ICC/PICC/MSR, impresora, pantalla,
                      SAM, op sim, impresión)
  CardBridge.kt       puente de tarjeta con sesión (cardopen/cardapdu/cardclose) y allow_pin
  Sam.kt              sockets SAM/PSAM: probe (SELECT_SLOT/DETECT/OPEN) y APDU crudo
  src/test/           CaCertTest (JVM)
  res/drawable/       iconos de mosaicos + icono de la app
posil/                cliente POSIL vendorizado (Kotlin puro, GPL-3.0, de psyrax/total3-apps;
                      labRequest de laboratorio y readIfPresent con slot/slot_params)
rootd/
  labrootd.c          daemon root: status, ca add/list/clear/on/off, frida on/off, sim (SimHelper)
  rootdctl.c          cliente de línea de comandos para depurar
  simhelper/SimHelper.java  helper root de SIM/USIM (TelephonyManager + canal lógico USIM,
                            lanzado por labrootd con app_process; build.sh lo compila a simhelper.jar)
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
posil <hexframe> [timeout_ms] → ok <hex> (trama POSIL directa a /dev/socket/posild, sin posrelay)
sim <args...>                → <json de SimHelper> (una línea; ver "SIM / USIM")
```

`labrootd` lleva incrustado el script de instalación de la CA (lo escribe en
`/data/local/tmp/lab/ca-run.sh`); no depende de un `ca.sh` externo. El nombre del archivo de CA
debe cumplir `^[0-9a-f]{8}\.[0-9]$` porque `TrustedCertificateStore` ignora cualquier otro.

## Limitaciones y estado

- Probado en **Clip Total 3 (AOSP 15)**; falta verificar en otra terminal y en Android <15 (el
  script de CA tiene fallback a `/system/etc/security/cacerts`).
- `ca on`/`ca off` requieren root y reinician zygote al apagar; las apps se cierran.
- El agente POSIL depende de que exista `posrelay` en la terminal.
- La carpeta de trabajo del daemon es fija: `/data/local/tmp/lab` (incluye `simhelper.jar`).
- El puente de tarjeta mantiene la conexión POSIL y la tarjeta abiertas entre peticiones; cerrar
  el agente (o `cardclose`) libera las sesiones. Un chip que no contesta devuelve `ICC_OPEN`
  (observado `0xF7C4` en la unidad de lab).
- La op `sim` necesita `labrootd` arrancado y `simhelper.jar`; con el PIN de la SIM activo o sin
  SIM el helper lo reporta en el JSON (no introduce PIN ni PUK).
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
