# Security Policy

## Versiones soportadas

Solo la última minor recibe arreglos de seguridad.

| Versión | Soportada |
|---|---|
| 1.1.x | ✅ |
| 1.0.x | ❌ |

## Qué es Lab Master (y qué no)

Lab Master es una herramienta de **laboratorio** para terminales de pago Android **propias o con
autorización explícita**. Instala una CA de confianza del sistema y levanta un proxy de
intercepción, arranca frida-server y expone un agente local para los lectores/impresora de la
terminal. No es una app para consumidores finales ni para terminales en producción.

## Riesgos conocidos de diseño

- **`labrootd` no autentica**: escucha en `127.0.0.1:9092` y atiende `ca add/clear/on`,
  `frida on` y `status` a cualquier proceso local mientras esté corriendo. Es una decisión de
  laboratorio (root sin SELinux ni sockets de sistema); en una terminal productiva déjalo
  apagado.
- **CA de sistema**: quien tenga la llave privada de la CA instalada puede descifrar TLS del
  dispositivo mientras el montaje esté activo. Usa una CA de laboratorio dedicada.
- **No persiste tras reinicio**: el montaje de CA es tmpfs y `labrootd` debe arrancarse de nuevo.

Estos puntos están documentados en el README; no son vulnerabilidades nuevas.

## Cómo reportar

- Usa **GitHub Security Advisories** (pestaña *Security* → *Report a vulnerability*) o el enlace
  <https://github.com/Glitchboi-sudo/lab-master/security/advisories/new>.
- No abras un issue público para vulnerabilidades explotables.
- Incluye versión de la app, versión de Android/terminal, pasos para reproducir e impacto.
- No incluyas PAN, pistas, PIN, claves, certificados privados ni identificadores de una terminal
  de terceros.
- Respuesta best-effort en días hábiles; este es un proyecto de laboratorio sin SLA.

## Fuera de alcance

- Uso en terminales de clientes, comercios o bancos sin permiso.
- Ataques físicos o de firmware a la terminal (BROM, preloader, etc.).
- Falta de autenticación de `labrootd` (riesgo de diseño documentado).
