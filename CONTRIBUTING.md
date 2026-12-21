# Contribuir a Lab Master

Gracias por el interés. El proyecto es pequeño; estas reglas mantienen el laboratorio seguro y
el historial limpio.

## Antes de abrir un issue

- Lee el README, sobre todo **Requisitos**, **Seguridad y alcance** y **Limitaciones**.
- Indica modelo de terminal, versión de Android, método de root (`adb root`, `su`, Magisk), ABI
  (`arm64-v8a` / `armeabi-v7a`), versión de la app y salida de
  `/data/local/tmp/lab/rootdctl status`.
- **Nunca** pegues números de tarjeta, pistas, PIN, claves privadas, certificados privados ni
  identificadores de terminales que no sean tuyas.

## Desarrollo

Requisitos: JDK 17, Android SDK (platform 36, build-tools 36.0.0) y NDK r27 para el daemon.

```bash
./gradlew testDebugUnitTest        # pruebas de host (CaCert)
./build.sh                         # tests + APK debug/release + labrootd/rootdctl
```

- `app/`: APK en Kotlin sin AndroidX (`MainActivity`, `Lab`, `CaCert`, `Tiles`, `AgentService`).
- `posil/`: cliente POSIL vendorizado; no lo modifiques aquí, los cambios van a
  `psyrax/total3-apps` y se vuelven a copiar.
- `rootd/`: daemon root en C estático. Protocolo documentado en el README.

Pautas:
- Un tema por PR. Títulos de commit en inglés e imperativo (`Fix …`, `Add …`, `Docs: …`).
- Añade o ajusta pruebas de host para cambios en `CaCert`, formato de nombres de CA, o parseo.
- Nada de binarios, APK, keystores, certificados, capturas de dispositivos reales ni datos de
  terminales en el repo.
- Prueba en una terminal **propia**; no se aceptan cambios que requieran equipos de terceros.

## Pull requests

- Explica qué problema resuelve y cómo lo verificaste (comandos y resultado real).
- El CI debe quedar verde (`Android CI`: tests de host, APK y daemon estático).
- Rellena la plantilla de PR; marca lo que no aplique.
- Licencia: al contribuir aceptas que tu aportación se publique bajo GPL-3.0-or-later.

## Seguridad

Reporta vulnerabilidades en privado según [SECURITY.md](SECURITY.md), no en un issue público.
