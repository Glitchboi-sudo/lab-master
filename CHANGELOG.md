# Changelog

Todos los cambios notables de Lab Master se documentan en este archivo. El formato sigue
[Keep a Changelog](https://keepachangelog.com/es-ES/1.1.0/) y el versionado es
[SemVer](https://semver.org/lang/es/).

## [1.6.0] - 2026-12-22

### Añadido
- **PED por posild directo**: `labrootd` gana el comando `posil <hexframe> [timeout_ms]`, que
  abre `/dev/socket/posild` como root y devuelve las tramas recibidas. Salta la deny-list de
  PED de posrelay (ids 63, 86, 128-157, 241, 65528-65535).
- **`ped` del agente ampliado** (`PedOps.kt`): `version` (SP + `PEDSTA`), `selfcheck`,
  `inventory` (tipos de llave reales del SDK: TLK 1…TRK 17, índices y grupos DUKPT), `random`,
  `kcv`, `ksn`, `mac` (PED_GET_MAC_DUKPT 133), `dukpt` (PED_DUKPT_DES 141), `calcdes`,
  `pinblock` (131), `verifyplain` (134) y `raw` (id POSIL + args hex).

## [1.5.0] - 2026-12-21

### Añadido
- **`probe` (solo laboratorio)**: op del agente para sondear tecnologías del lector de tarjetas
  que la lista compartida no cubre: modos alternativos de `PICC_DETECT`, MIFARE Classic, VICC /
  ISO 15693 y FeliCa. Recibe `{"steps":[{"cmd":<id POSIL>,"preint":…,"ints":[…],"bytes":"<hex>",
  "wait_ms":…,"timeout_ms":…}, …]}` (`preint` entero suelto, `ints` arreglo de enteros y `bytes`
  hex se empaquetan en ese orden como argumentos del comando; alternativa `seq`, lista ordenada
  de `{"i": entero}` y `{"b": hex}` para comandos que mezclan ints y bytes, p. ej. M1_KEY_AUTH;
  `wait_ms` es la pausa previa y `timeout_ms` la espera de la respuesta). El paso solo admite
  esos siete campos: se rechazan los campos desconocidos, los objetos inválidos dentro de `seq`,
  `wait_ms` fuera de 0..5000 ms y `timeout_ms` fuera de 100..10000 ms. Los
  pasos se envían en una sola sesión POSIL con `PosilClient.labRequest`
  (`posil/PosilClient.kt`), que solo admite una lista blanca de ids de lector (`PROBE_IDS` en
  `AgentService`: PICC 64/65/67/68, M1/VICC/MIFARE 69–75, FeliCa 192–195, VICC_FM 196–199); los
  ids de PED/PIN/llaves se rechazan aquí y en `labRequest`. Ningún flujo de la app lo usa.
- `Icc.readIfPresent` acepta `slot`/`slot_params` (op `icc` con `slot`/`slot_params`) y vuelve a
  seleccionar el slot 0 al terminar una sesión sobre un socket SAM.

## [1.4.0] - 2026-12-21

### Añadido
- **`allow_pin` en sesiones sin contacto y `auto`**: `cardopen {reader: "picc"|"auto", allow_pin: true}`
  habilita en la sesión el único patrón de PIN que el gate permite: `VERIFY` offline en claro
  (`00 20 00 80 08 <bloque>`). Antes solo lo admitía el chip (`icc`). Para el flujo «autorizar con
  NIP» de EMVy Controller TPV (VERIFY + relectura profunda de la app en la misma sesión, solo
  lectura). CHANGE/RESET de PIN, PIN cifrado, INTERNAL AUTHENTICATE y GENERATE AC siguen negados.

## [1.3.0] - 2026-12-21

### Añadido
- **SIM / USIM por root** (`sim` en el agente + comando `sim <cmd>` en `labrootd` +
  `rootd/simhelper/SimHelper.java` → `dist/simhelper.jar`): el agente reenvía a `labrootd`
  (`127.0.0.1:9092`), que ejecuta SimHelper por `app_process` como root y devuelve una línea JSON:
  estado de SIM, ICCID, IMSI, número, operador, tarjetas/suscripciones y los ficheros USIM curados
  (6F07, 6F40, 6F7E, 6F61/62/63, 2FE2, 2F00…) leídos sobre un canal lógico USIM (TS 102 221; los
  comandos propios no tocan el canal básico del módem), además de la prueba de AIDs
  (USIM/ISIM/CSIM/ISD). El helper
  fija el singleton `TelephonyFrameworkInitializer`/`TelephonyServiceManager` (app_process no corre
  el bootstrap del SystemServer) y usa `ActivityThread.systemMain()`; `labrootd` lo lanza con
  `execv` sin shell, con `CLASSPATH=/data/local/tmp/lab/simhelper.jar`, y escribe la salida sin el
  buffer de 4 KB de `send_line`. `info`/`dump`/`aids`/`read` solo leen; los comandos crudos
  `apdu <hex>` (canal lógico USIM) y `raw <hex>` (canal básico, compartido con el módem) reenvían
  la APDU sin filtro de instrucciones, así que pueden escribir en la SIM si se les pide.
- `build.sh` compila `dist/simhelper.jar` (javac + d8 contra `android.jar`).

## [1.2.0] - 2026-12-21

### Añadido
- **Puente de tarjeta con sesión en el agente** (`CardBridge.kt`): `cardopen` (icc/picc/sam/auto),
  `cardapdu` y `cardclose`. Mantiene abierta la conexión POSIL y la tarjeta entre peticiones para
  que una app en `untrusted_app` (sin acceso a `posrelay`) haga exploración EMV adaptativa a
  través de Lab Master; el filtro `Apdu.refusal` de tarjetas sigue vigente (PIN y GENERATE AC
  negados; VERIFY offline en claro en el chip con `allow_pin`). `auto` abre sin contacto y banda
  en paralelo, igual que el escaneo de Sigint.
- **SAM / PSAM (slots 1..4)**: bloque "SAM / PSAM" en el panel (PROBAR SAM 1..4 + consola de
  APDUs crudas al slot elegido) y `Sam.kt` (probe con SELECT_SLOT+DETECT+OPEN para ATR, sesión de
  APDUs con cierre y re-selección de slot 0).
- **Agente**: ops `sams` (lista de slots con available/present/open/atr/note), `sam`
  (`slot`, `slot_params`, `apdus` → atr, lines, error) y `samopen` (`slot` 1..4 por omisión 1,
  `slot_params` hex opcional; SELECT_SLOT + OPEN sin DETECT con `Sam.openOnly`, cierra y vuelve
  al slot 0 → ok, slot, open, atr, note); `icc` acepta `slot` y `slot_params`.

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
