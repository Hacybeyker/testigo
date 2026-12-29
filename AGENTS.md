# testigo

CLI que corre flows de [Maestro](https://maestro.mobile.dev) contra una app Android en un dispositivo local y deja la evidencia de cada uno (video, logcat, red y reportes) en la máquina de quien lo ejecuta. Es para devs y QA que prueban una app suya, desde macOS o Linux.

## Stack

Lo que el proyecto tiene hoy. Los agentes trabajan con este stack; ver `## Modernización`. Las versiones exactas están en `gradle/libs.versions.toml` y en `docs/USO.md`, «Versiones».

- Perfil: ninguno
- Instalador: `install.sh` sigue `hb-stack-cli-bash`, variante `instalador`
- Lenguaje y runtime: Kotlin 2.5 para la JVM, con bytecode de Java 17 (el mínimo que ya exigen Maestro y bundletool)
- CLI y terminal: Clikt 5.2 y Mordant 3.1; la persona siempre lee español
- Asincronía: hilos y procesos externos (`process/`); sin corrutinas
- DI: manual, por constructor; los tests pasan versiones falsas
- Red: `testigo setup` descarga con el `curl` del sistema; `--network proxy` (`network/proxy/`) reenvía el tráfico del dispositivo con los sockets y el TLS del JDK. El runner no llama a nadie por su cuenta
- Persistencia y serialización: sqlite-jdbc (solo lee una copia de la base de Chucker), kaml y kotlinx.serialization para `testigo.yaml`; el JSON de salida, con `util/Json.kt`
- Shell: `install.sh`, `gradle/start-scripts/java-check.sh` y sus tests (`scripts/test-*.sh`) en POSIX sh; `scripts/check-env.sh` y `skills/testigo-flows/scripts/maestro-local.sh` en Bash 3.2
- Python: los scripts de `skills/testigo-flows/scripts/`, con 3.8 y sin dependencias
- Tests: JUnit 6, sin librería de mocks
- Build: Gradle con catálogo de versiones, configuration cache y build cache; bundletool se descarga con su SHA-256
- Sistemas y distribución: macOS (Apple Silicon e Intel) y Linux (x64 y arm64); release de GitHub con SHA-256 y attestation. Se instala en `~/.testigo/cli/<versión>`, con el comando en `~/.local/bin/testigo`

## Comandos

Desde la raíz del repo:

| Para | Comando |
| --- | --- |
| Compilar y dejar los archivos | `./gradlew clean build` |
| Solo los tests | `./gradlew test` |
| Un test | `./gradlew test --tests 'testigo.config.RunPlannerTest'` |
| Ejecutar contra la suite de ejemplo | `./gradlew run --args="run --dry-run"` |
| Probar `install.sh` con el build | `sh scripts/test-install.sh build/distributions` |
| Probar cómo `bin/testigo` busca Java | `sh scripts/test-java-check.sh` |
| Ver si Java, Maestro o las command-line tools quedaron atrás | `sh scripts/check-pins.sh` |

`scripts/test-install.sh` exige un solo `testigo-*.tar.gz` en la carpeta: por eso el build va con `clean`.

## DoD

Antes de dar una tarea por terminada, desde la raíz del repo y en este orden:

1. Tests y build: `./gradlew clean build`
2. ShellCheck: `shellcheck -s sh install.sh scripts/test-*.sh scripts/check-pins.sh && shellcheck -s bash install.sh scripts/test-*.sh && shellcheck -s sh -e SC2154 gradle/start-scripts/java-check.sh && shellcheck -S warning scripts/check-env.sh skills/testigo-flows/scripts/maestro-local.sh`
3. Variables pegadas a caracteres no ASCII (el bash 3.2 de macOS los toma como parte del nombre; van con `${VAR}`): `perl -ne 'if (/\$[A-Za-z_][A-Za-z0-9_]*[^\x00-\x7F]/) { print "$ARGV: $_"; $bad = 1 } END { exit $bad }' install.sh gradle/start-scripts/java-check.sh scripts/*.sh skills/testigo-flows/scripts/*.sh`
4. El arranque y el instalador, con ese build: `sh scripts/test-java-check.sh && sh scripts/test-install.sh build/distributions`

El CI repite el paso 4 en Linux x64 y arm64, en Alpine y en macOS Apple Silicon e Intel. Los unit tests no cubren un dispositivo real: si el cambio toca `run`, pruébalo también en un emulador o di que quedó sin comprobar.
Origen: los pasos de verificación del CI (`.github/workflows/ci.yml`).

## Arquitectura

Un solo módulo, organizado por área en `src/main/kotlin/testigo/` (el árbol, con lo que hace cada carpeta, en `docs/USO.md`, «Estructura»).

- `cli/` lee las opciones, muestra el plan y reparte. `config/` junta flag, perfil, `testigo.yaml` y valor por defecto en un `RunPlan`, y las demás áreas trabajan con ese plan.
- Una corrida pasa por `policy/` (nada sale de la máquina), `preflight/` y `artifact/` (dispositivo, app e instalación), `maestro/` (un `maestro test` por flow, con `video/`, `logs/` y `network/` alrededor), `redact/` y `report/`.
- Todo proceso externo (`adb`, `maestro`, `aapt2`, `bundletool`) pasa por `process/`, con su tiempo máximo. Lo que se cambia en el dispositivo se registra en `process/Cleanup.kt`, para devolverlo aunque la corrida se corte.
- `version` de `build.gradle.kts` es la única fuente de la versión: `generateBuildInfo` la escribe como constante.
- `bin/testigo` es la plantilla de Gradle más los fragmentos de `gradle/start-scripts/`: al subir Gradle, revisa que sigan entrando bien.

## Estructura

### Unidades

| Unidad | Fuente | Cómo se consume | Pasar a fuente y volver | DoD de la unidad | Repo y rama principal | Publica y versiona |
| --- | --- | --- | --- | --- | --- | --- |
| `testigo` | `.` | Es la app | — | el `## DoD` del proyecto | este repo, `master` | el workflow `Release` al subir el tag `vX.Y.Z` |
| `skills/testigo-flows` | `skills/testigo-flows` | En fuente (carpeta de `testigo`); viaja en cada versión y `testigo setup` la copia | — | `./gradlew test --tests 'testigo.skill.*'` | este repo, `master` | con la app |

- Repos vecinos: no clonar ni crear ramas.

### Variantes y entornos

Ninguna: el build deja un solo artefacto, en `.zip` y `.tar.gz`. `examples/demo-suite/` es una suite de ejemplo para probar el CLI sin dispositivo, con `--dry-run`.

### Cliente HTTP

- Ninguno: el proxy de `network/proxy/` solo repite lo que manda la app; `src/main/kotlin/testigo/setup/Downloads.kt` (unidad `testigo`) llama a `curl`, solo por HTTPS y con el SHA-256 verificado.

### Documentos

| Documento | Léelo cuando… |
| --- | --- |
| `docs/USO.md` | Cambies un comando, un flag, una clave de `testigo.yaml`, un archivo de la evidencia o un código de salida: es la referencia |
| `docs/GUIA.md` | Cambies la instalación, `setup`, `init` o los pasos que sigue una persona nueva |
| `docs/FLOWS-CON-IA.md` | La tarea toque la skill `testigo-flows` o cómo se instala |
| `THIRD_PARTY_NOTICES.md` | Agregues o actualices una dependencia |

### Mapas del módulo

- En `docs/modules/<identificador>.md`, fuera de git (en `.git/info/exclude`). Antes de tocar una unidad, lee su mapa; si no existe, créalo; si su `Commit analizado` quedó atrás, actualízalo solo con el diff desde ese commit.

## Modernización

- Ninguna decidida.
- Los agentes no migran ni proponen migrar fuera de lo decidido aquí. Cuando una tarea toque una oportunidad clara, una línea al final del entregable, sin plan.

## Reglas del proyecto

- Contexto de IA: versionado con el código (AGENTS.md, CLAUDE.md y `docs/`).
- Carpeta de reportes: `reports`
- **Compatibilidad:** no cambian los comandos, los flags, los códigos de salida ni las claves de `testigo.yaml` que ya existen. `metadata.json` solo suma campos.
- **Local-only:** no se debilita la política. Nada de la app sale de la máquina.
- **Sin dependencias nuevas.**
- El shell corre con el bash 3.2 de macOS y con `dash`; los scripts de Python, con 3.8.
- `install.sh` hace sus propios reintentos: no uses `curl --retry`. El `curl` 8.14.1 de macOS sale con 0 aunque la descarga falle.
- Gradle (wrapper) va con la versión más nueva que Kotlin soporta oficialmente, salvo por seguridad; la excepción vigente y su motivo están en `gradle/libs.versions.toml`.
- **Pruebas en la máquina de quien desarrolla:** `testigo` sigue a `HOME`, pero Maestro, `sdkmanager` y `bundletool` usan la carpeta que Java saca del sistema. Para probar `testigo setup`, define `HOME`, `TESTIGO_HOME` y `JAVA_TOOL_OPTIONS=-Duser.home=<carpeta temporal>`, y quita `ANDROID_HOME`, `ANDROID_SDK_ROOT`, `MAESTRO_DIR` y `ZDOTDIR`.

## Git

- Commits: Conventional Commits, en español, sin emoji y sin atribución de IA.
- Rama principal: `master`. Se trabaja en ramas cortas y se integra por PR.
- La IA commitea solo cuando se le pide.
- Pide aprobación antes de `git push`, de integrar un PR, de crear un tag o un release y de publicar. La línea de instalación del README toma `install.sh` directo de `master`: integrar es publicar.
- Nunca `--force`, `reset --hard`, `--no-verify` ni cambios en `git config`.

## Versionado y release

- SemVer. La versión vive en `version` de `build.gradle.kts`; entre un release y el siguiente lleva `-dev`. `README.md` y `docs/GUIA.md` la nombran en el comando que instala el archivo recién compilado, y un test lo exige.
- Tags `vX.Y.Z`, creados por la persona; el workflow `Release` compila, prueba y publica.
- `CHANGELOG.md` en español, con las secciones de Keep a Changelog (Agregado, Cambiado, Corregido): cada cambio que note el usuario entra en «Sin publicar».

## Seguridad

- El repo es público: nada de datos personales, nombres de apps o de clientes, rutas de una máquina, seriales ni secretos en el código, los tests, la documentación, los commits o los PR.
- La evidencia puede traer datos de la app: `evidence/` y `.env.testigo` están en `.gitignore`. `--redact` enmascara y después busca fugas.
- Toda descarga se verifica con su SHA-256 antes de usarse, y cada action del CI va fijada por el SHA de su commit.
