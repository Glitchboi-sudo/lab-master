name: Bug report
about: Reporta un fallo reproducible en una terminal propia o de laboratorio
title: "[bug] "
labels: [bug]
assignees: []
---

## Entorno

- Terminal / modelo: <!-- p. ej. Clip Total 3 (Kozen K1352) -->
- Android: <!-- p. ej. 15 / BP1A.250405.005 -->
- Root: <!-- adb root | su | Magisk (versión) -->
- ABI de labrootd: <!-- arm64-v8a | armeabi-v7a -->
- Versión de Lab Master: <!-- 1.1.1 -->
- Salida de `/data/local/tmp/lab/rootdctl status`:
  ```
  ok ca=1 frida=0 count=147 certs=1 root=1
  ```

## Qué pasó

<!-- Describe el fallo y lo que esperabas. -->

## Pasos para reproducir

1.
2.
3.

## Evidencia

<!-- Capturas, logcat (`adb logcat -d | grep -i labmaster`), mensajes de la app -->
<!-- NO pegues PAN, pistas, PIN, claves privadas ni certificados privados. -->

## Checklist

- [ ] Probado en una terminal propia o con autorización explícita
- [ ] Sin datos de tarjetas, llaves ni identificadores de terceros
