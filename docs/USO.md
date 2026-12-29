# testigo · guía de uso

Referencia completa del CLI: cada comando y opción con su valor por defecto, el `testigo.yaml`, la evidencia, la sanitización y la política local-only. Para empezar desde cero, la [guía paso a paso](GUIA.md).

## Comandos

| Comando | Qué hace |
| --- | --- |
| [`testigo setup`](#testigo-setup) | Revisa la máquina e instala lo que falte (Java, Maestro, Android SDK, debug key, variables de la terminal), con tu confirmación y sin root. |
| [`testigo init`](#testigo-init) | Crea la suite en la carpeta actual: `testigo.yaml`, `flows/` con un flow de demo, `.env.testigo` y `.gitignore`. |
| [`testigo doctor`](#testigo-doctor) | Revisa que todo esté listo para `testigo run` y dice cómo arreglar lo que falta. No instala ni cambia nada. |
| `testigo run` | Ejecuta flows de Maestro y genera la evidencia de cada uno. |
| [`testigo list`](#testigo-list) | Lista los flows de la suite con su nombre y sus tags. |
| `testigo --version` | Versión del runner. |

Cada comando tiene su ayuda con todas las opciones y sus valores por defecto (`--help`, o `-h`): `testigo setup --help`, `testigo init --help`, `testigo run --help`, `testigo doctor --help`, `testigo list --help`.

## Cómo se usa

`testigo run` tiene dos modos sobre las mismas opciones:

- **Interactivo**, para el día a día: sin `--profile`, `--flows`, `--tags`, `--exclude-tags` ni `--app`, y en una terminal, pregunta lo que falta con listas de selección.
- **Con flags**, para CI, scripts o repetir una corrida exacta: con cualquiera de esos flags, con `--ci` o sin terminal (un pipe), no pregunta nada.

Los dos terminan igual: muestran el plan con el **comando equivalente**, el que repite esa misma corrida sin preguntas, y ejecutan. Sus rutas son relativas a la carpeta actual, también las de las carpetas de al lado (`../MiApp/…`), para que sirva en otra máquina.

**De dónde sale cada valor.** Flag explícito > perfil > `testigo.yaml` > valor por defecto. El plan muestra al lado de cada valor de dónde salió: `[flag]`, `[elegido]` (en el modo interactivo), `[perfil dev]`, `[testigo.yaml]`, `[ANDROID_SERIAL]` o `[por defecto]`. Las rutas de los flags son relativas a la carpeta actual; las de `testigo.yaml`, a la carpeta del `testigo.yaml`.

### Modo interactivo

Pregunta tres cosas, en este orden:

1. **Qué capturar en cada flow:** video, red y logs. Vienen marcados según `--record`, `--network` y `--logs`, si los pasaste, y si no, según el perfil de `defaults.profile` (si no hay, `dev`: red y logs). Si `network.capture` es `none`, la red no aparece.
2. **Flows a ejecutar:** los `.yaml` de la carpeta `flows` de `testigo.yaml`, todos marcados y agrupados por tag. Si los dejas todos, se usa la carpeta; si eliges algunos, van como `--flows`.
3. **App (APK o AAB):** primero la de `app.artifact` de `testigo.yaml`; después, los demás APK y AAB que encuentra solos en el mismo `build/outputs` de Gradle (otras variantes o un build más nuevo), con antigüedad y tamaño. No se cargan a mano. Sin `app.artifact`, pide la ruta.

| Tecla | Qué hace |
| --- | --- |
| ↑ ↓ | Moverse |
| Espacio | Marcar o desmarcar (listas de varias opciones) |
| `a` | Marcar todos o ninguno de los que se ven, en listas de más de 7 opciones |
| Enter | Elegir o confirmar |
| `/` | Buscar, en listas de más de 7 opciones; Esc limpia la búsqueda |
| Ctrl+C | Cancelar: termina con código 130 sin ejecutar nada |

Con una suite larga, la lista muestra los que entran en la pantalla y sigue al cursor. Para elegir solo un tag: `a` los desmarca todos, `/smoke` y Enter dejan a la vista los de ese tag, y `a` los marca.

Las teclas también aparecen bajo cada pregunta. Los colores son negrita y los colores básicos de tu terminal, así que se leen con fondo claro u oscuro.

Lo que tiene una sola opción no se pregunta. Si la terminal no permite listas de selección (por ejemplo, un contenedor de solo lectura), avisa y sigue con lo de `testigo.yaml`; `testigo init` sigue con lo que encontró.

**Guardar lo elegido.** Si elegiste una app distinta de `app.artifact`, o una captura que es exactamente la de otro perfil, al final pregunta si la guarda en `testigo.yaml`. Escribe `app.artifact` (relativa a `testigo.yaml`) y `defaults.profile`, y nada más: conserva los comentarios, el orden y el resto del archivo. Antes de escribir, vuelve a leer el resultado con el mismo parser de `testigo run`; si no queda como se pidió, no cambia nada y dice qué editar a mano. Los flows elegidos no se guardan: `flows` es una carpeta, no una lista. Con `--save`, guarda sin preguntar, junto con los demás flags que tienen lugar ahí. Con `--dry-run` no pregunta ni guarda.

## Opciones de `testigo run`

**Qué ejecutar**

| Opción | Valores | Por defecto | Qué hace |
| --- | --- | --- | --- |
| `--config` | ruta | el `testigo.yaml` más cercano, desde la carpeta actual hacia arriba | Usa otro `testigo.yaml`, por ejemplo una variante de la suite. |
| `--profile` | `smoke`, `dev`, `evidencia` | `defaults.profile` de `testigo.yaml`; si no, `dev` | Activa de una vez video, red y logs según el perfil (ver [Perfiles](#perfiles)). |
| `--app` | ruta a `.apk` o `.aab` | `app.artifact` de `testigo.yaml` | App a probar. Se instala solo si cambió. Un AAB se convierte localmente con `bundletool`. |
| `--flows` | archivo o carpeta, repetible | `flows` de `testigo.yaml`; si no, `flows/` | Flows a ejecutar. Una carpeta se recorre entera, salvo `subflows/`, `config.yaml` y lo oculto. Si una de las rutas no existe, no se ejecuta nada y termina con código 2. |
| `--tags` | lista separada por comas, repetible | todos los flows | Solo los flows con alguno de estos tags (los `tags` del header del flow). Si ninguno tiene uno de ellos, avisa y dice cuáles hay. |
| `--exclude-tags` | lista separada por comas, repetible | ninguno | Quita los flows con alguno de estos tags. |
| `--device` | serial de adb | `ANDROID_SERIAL`; si no, el único dispositivo conectado | Dispositivo o emulador. Con más de uno conectado hace falta el flag o la variable. |

**Qué capturar**

| Opción | Valores | Por defecto | Qué hace |
| --- | --- | --- | --- |
| `--record` / `--no-record` | — | según el perfil | Graba un video por flow con `screenrecord`, desde que empieza el flow hasta que termina, también si falla. |
| `--video-bitrate` | 4 a 8 (Mbps) | `video.bitrate_mbps`; si no, 4 | Calidad del video. A 4 se lee bien; 8 es más nítido y pesa el doble. |
| `--network` | `chucker`, `proxy`, `none` | según el perfil y `network.capture`; si no, `chucker` | De dónde salen las llamadas al backend. `chucker`: de la base de Chucker de la app. `proxy`: las lee `testigo`, sin ninguna librería en la app (ver [Red sin Chucker](#red-sin-chucker)). `none`: sin red. |
| `--network-format` | `txt`, `har`, `ambos` | `network.format`; si no, `txt` | `txt`: `network.txt`, legible con cualquier editor. `har`: `network.har` para Chrome DevTools, Charles o Proxyman. |
| `--logs` / `--no-logs` | — | según el perfil | Guarda el logcat de la app y detecta crashes y ANR (la app dejó de responder). Uno de los dos hace fallar el flow. |

**Datos de la evidencia**

| Opción | Valores | Por defecto | Qué hace |
| --- | --- | --- | --- |
| `--env` | `KEY=VALOR`, repetible | — | Variable para los flows (`${KEY}` en el YAML). Gana sobre el mismo nombre en `.env.testigo`. No aparece en el comando equivalente. |
| `--env-file` | ruta | `.env.testigo` junto a `testigo.yaml`, si existe | Archivo de variables `KEY=VALOR`, por ejemplo los usuarios de prueba. También un pipe, para no dejar las claves en un archivo: `--env-file <(comando)`. |
| `--out` | carpeta | `evidence.dir`; si no, `evidence/` junto a `testigo.yaml` | Dónde se escribe la evidencia. |
| `--redact` / `--no-redact` | — | `redact.enabled`; si no, apagado | Enmascara tokens, claves y datos personales, y corre el leak scan (ver [Sanitización](#sanitización-y-leak-scan-opcional)). Apagado, la evidencia trae los datos exactos para replicar los requests en el backend. |
| `--keep-raw` / `--no-keep-raw` | — | `evidence.keep_raw`; si no, apagado | Deja en `raw/` de cada flow la base de Chucker, el logcat y la salida de Maestro sin procesar. Solo para depurar el runner. |

**Ejecución**

| Opción | Valores | Por defecto | Qué hace |
| --- | --- | --- | --- |
| `--repeat` | 1 a 20 | 1 | Corre la lista de flows esas veces, en rondas (todos, y otra vez), y dice de cada flow si es estable, intermitente o falla siempre. Sirve para saber si un flow nuevo es confiable antes de sumarlo a la suite (ver [Repeticiones](#repeticiones)). |
| `--flow-timeout` | 30 a 3600 (segundos) | `defaults.flow_timeout_s`; si no, 600 | Tiempo máximo de cada flow. Pasado ese tiempo, `testigo` corta Maestro y el flow falla, con la evidencia que alcanzó a dejar. Sin esto, un Maestro colgado detiene la corrida para siempre. Tras un corte, el flow siguiente reinstala el driver de Maestro. |
| `--dry-run` | — | apagado | Muestra el plan y revisa la política local-only, sin tocar el dispositivo ni ejecutar nada. Si algo impide la corrida (ningún flow coincide, la app no existe, no se puede escribir en la carpeta de evidencia), termina con «Así no correría» y el motivo. El código sigue siendo 0; una corrida real termina con 2. |
| `--ci` | — | apagado | No pregunta nada (ni modo interactivo ni confirmaciones) y genera `junit.xml`. |
| `--save` | — | apagado | Guarda en `testigo.yaml` lo que pasaste con `--app`, `--profile`, `--flows` (uno solo), `--video-bitrate`, `--network-format`, `--redact` / `--no-redact` u `--out`, con las mismas reglas que el modo interactivo. `--network`, `--flow-timeout` y `--keep-raw` se escriben a mano en su clave: `--save` dice en cuál. Guarda antes de tocar el dispositivo, y solo si hay flows que ejecutar y pasan la revisión. Con `--dry-run` no guarda nada. |

`testigo --version` muestra la versión y `testigo run --help`, esta lista en la terminal.

### Perfiles

Un perfil es un atajo para `--record`, `--network` y `--logs`. Sirve en scripts y CI, para no repetir los tres flags: por ejemplo, `smoke` en un hook antes del commit y `evidencia` para el PR. En el modo interactivo no se pregunta: se elige directamente qué capturar. Un flag explícito siempre gana sobre el perfil.

| Perfil | Video | Red | Logs | Para qué |
| --- | --- | --- | --- | --- |
| `smoke` | no | no | no | Verificación rápida antes de un commit. |
| `dev` (por defecto) | no | sí | sí | Depurar un flow mientras se desarrolla. |
| `evidencia` | sí | sí | sí | Evidencia completa para el PR o el ticket. |

### Códigos de salida

| Código | Significado |
| --- | --- |
| 0 | Todos los flows pasaron. |
| 1 | Al menos un flow falló (también por un crash o un ANR de la app). Con `--repeat`, basta con una corrida que falle. |
| 2 | Error de entorno o configuración: sin dispositivo, artefacto inválido, falta una herramienta, un `testigo.yaml` con errores, un flow que Maestro no acepta o un flag mal escrito. También, a mitad de la corrida, un dispositivo que deja de estar listo o tiene un bloqueo con PIN: la corrida se detiene, dice cuántas corridas no se ejecutaron y lo deja en `summary.md` y `metadata.json` (`aborted`). Lo mismo si la evidencia no se puede guardar, por ejemplo con el disco lleno. Y antes de instalar nada: si Maestro no arranca, si quedan menos de 50 MB libres o si otra corrida de testigo ya usa ese dispositivo. |
| 3 | La política local-only bloqueó la corrida. Maestro no se ejecutó. |
| 4 | Con `--redact`, el leak scan encontró datos sin enmascarar: la evidencia no es apta para compartir. |
| 130 | Se canceló una pregunta del modo interactivo, o la corrida se cortó con Ctrl+C. |
| 143, 129 | Algo cerró `testigo` a la mitad: un `kill` o CI al cancelar (143), o la terminal que se cerró (129). |

Las alertas de red (status ≥ 400, sin respuesta, lentas, sin terminar) aparecen en la consola y en `summary.md`, pero no cambian el código.

## `testigo setup`

Prepara la máquina para `testigo`. Revisa cada cosa, muestra qué falta y, con tu confirmación, hace lo que marques. Nunca usa root ni `sudo`: todo queda en tu carpeta de usuario.

```bash
testigo setup           # revisa, te deja elegir qué hacer y pide confirmación
testigo setup --check   # solo revisa; código 2 si falta algo que testigo necesita
testigo setup --yes     # hace todo lo pendiente sin preguntar (la licencia del SDK la aceptas tú igual)
testigo setup --print-env  # muestra las variables, sin cambiar nada: eval "$(testigo setup --print-env)"
```

| Qué | ✔ | Si falta, `testigo setup`… | Dónde queda |
| --- | --- | --- | --- |
| Java | 17 o más | Usa el que encuentra `bin/testigo`. Si no hay ninguno, `bin/testigo setup` ofrece descargar Eclipse Temurin 21 antes de arrancar la JVM. | `~/.testigo/jdk/current` |
| Maestro | instalado; con `testigo.yaml`, en su versión | Descarga `maestro.zip` del release oficial y deja `bin/` y `lib/`, como su instalador, sin tocar otros archivos que haya en esa carpeta. De un Maestro anterior cambia `bin/maestro` y todos los `.jar` de `lib/`, porque los carga todos. Con `testigo.yaml`, cambia de versión el Maestro que está ahí, también si lo dejó su instalador oficial. Uno instalado con otra herramienta (Homebrew) no se toca. Si está pero no arranca, dice por qué y ofrece reinstalar la misma versión. | `~/.maestro` (o `MAESTRO_DIR`) |
| Android SDK | carpeta con sus herramientas | Si falta `sdkmanager`, descarga las command-line tools de Google. | `ANDROID_HOME` o `ANDROID_SDK_ROOT`; si no están definidas o esa carpeta no existe, `~/Library/Android/sdk` (macOS) y `~/Android/Sdk` (Linux) |
| adb, aapt2 | `platform-tools`, `build-tools` | `sdkmanager --sdk_root=<sdk> platform-tools "build-tools;36.0.0"`, solo lo que falta. Antes muestra la licencia del SDK: la aceptas tú. En las command-line tools más nuevas (la 24.0), `sdkmanager` ya no la muestra ni la pide: la pregunta la hace `testigo setup`, y usa el `android` que está al lado con `--no-metrics`, para no mandar datos de uso a Google. Con esas y `--yes`, no la da por aceptada: no instala el SDK y lo dice. También comprueba que los dos arranquen. En Linux ARM no los instala, porque Google solo los publica para x86-64: usa los del PATH (en Debian y Ubuntu, `sudo apt install adb aapt`). | dentro del SDK |
| Debug key | existe | La crea con `keytool`, igual que Android Studio. Solo hace falta para un AAB. | `~/.android/debug.keystore` |
| Terminal | las variables ya están | Escribe el entorno y una línea que lo carga en el perfil (ver abajo). | `~/.testigo/env.sh` y el perfil |
| En el PATH | el `testigo` de la terminal es este | Avisa si otro va antes, como un zip descomprimido a mano. La configuración de la terminal pone este primero. | — |
| Claude Code (opcional) | la skill `testigo-flows` al día | Solo si existe `~/.claude` (o `CLAUDE_CONFIG_DIR`): copia la skill de esta instalación de testigo. Instalarla es opcional y no viene marcada; `--yes` no la instala. Si ya hay una copia distinta, la actualiza y deja la anterior en `~/.testigo/backups/`. Un enlace no lo toca. Ver [Flows con IA](FLOWS-CON-IA.md). | `~/.claude/skills/testigo-flows` |

Termina con código 0 si `testigo` tiene lo que necesita y con 2 si algo falta o no se pudo instalar, no solo con `--check`; lo que lleva `!` no cuenta. Con *No, salir sin cambiar nada* termina con 0, y si cancelas una pregunta, con 130. Sin una terminal y sin `--yes` solo revisa, como `--check`.

**Java antes de la JVM.** `bin/testigo` busca un Java 17 o más antes de arrancar, en este orden: `JAVA_HOME`, el `java` del PATH, `~/.testigo/jdk/current`, `/usr/libexec/java_home -v 17+` en macOS, el `jbr` de Android Studio (en `/Applications` o `~/Applications`, también las versiones Preview; en Linux, `/opt/android-studio`, `~/android-studio`, `/usr/local/android-studio`, el snap o JetBrains Toolbox), los de Homebrew, `~/.sdkman/candidates/java/current`, `~/.jdks/*` y `/usr/lib/jvm/*`. Si `JAVA_HOME` apunta a uno más viejo, avisa y usa el que encontró. Sin ninguno, cualquier comando termina con código 2 y pide `testigo setup`; `testigo setup`, en una terminal, ofrece descargar Temurin 21.0.13.1 (SHA-256 fijado en el script, unos 200 MB) y solo con un sí. `testigo setup --yes` ya es ese sí, también sin una terminal.

**Descargas.** Siempre con `curl` por HTTPS (respeta `HTTPS_PROXY`), y con el SHA-256 verificado antes de usar el archivo:

| Archivo | Desde | SHA-256 |
| --- | --- | --- |
| JDK Temurin 21 | `github.com/adoptium/temurin21-binaries` | Fijado en `bin/testigo`, por sistema y arquitectura. |
| `maestro.zip` | `github.com/mobile-dev-inc/maestro/releases/download/cli-<versión>/` | Fijado para la 2.14.0 y la 2.11.0; otra versión, el `checksums_sha256.txt` del mismo release. Sin él, no instala. |
| Command-line tools | `dl.google.com/android/repository/` (build 15859902) | Fijado, el que publica developer.android.com. |
| Platform-Tools, Build-Tools | `dl.google.com`, con `sdkmanager` | Lo verifica `sdkmanager`. |

Lo que se descarga queda primero en una carpeta temporal junto a su destino; si la descarga falla, el SHA-256 no coincide o se corta con Ctrl+C, se borra. Antes de empezar mira si alcanza el espacio en el disco. Una descarga que se corta se reintenta dos veces, y una red que no responde durante 30 segundos cuenta como un corte; si no se puede, dice por qué (sin espacio, un certificado que `curl` no reconoce o la red).

**Terminal.** Para zsh, bash y sh, `testigo setup` escribe `~/.testigo/env.sh` y agrega al perfil un bloque entre `# >>> testigo >>>` y `# <<< testigo <<<` que lo carga:

| Terminal | Perfil |
| --- | --- |
| zsh | `${ZDOTDIR:-~}/.zshrc` |
| bash en macOS | `~/.bash_profile`, o el `~/.bash_login` o `~/.profile` que ya uses |
| bash en Linux | `~/.bashrc` |
| fish | ninguno: el entorno va en `~/.config/fish/conf.d/testigo.fish`, que fish carga solo |
| sh, dash, ksh | `~/.profile` |
| otra (tcsh, nu, PowerShell) | ninguno, porque no leen `~/.profile`: `testigo setup` escribe `~/.testigo/env.sh` y avisa que hay que copiar las variables a mano |

Sin la variable `SHELL` (un contenedor, `su`), usa la terminal de tu usuario en `/etc/passwd`.

`env.sh` define solo lo que falta en tu terminal: `JAVA_HOME` si `bin/testigo` tuvo que buscar Java, `ANDROID_HOME` si no estaba, las variables `MAESTRO_*` de la [política local-only](#política-local-only), y en el PATH las carpetas de `maestro`, `adb` y `testigo` que falten, sin repetirlas. La de `testigo` no hace falta si la terminal ya lo encuentra por su enlace de `~/.local/bin`. Si hace falta y es la versión activa de `install.sh`, la carpeta es `~/.testigo/cli/current/bin`, que sigue a cada actualización sin otro `testigo setup`; si no, la `bin/` de esa instalación. Al volver a ejecutarse, conserva lo que ya manejaba y actualiza las rutas. Antes de cambiar el perfil guarda una copia: la primera, en `<perfil>.testigo-backup`; las siguientes llevan la fecha. Para quitarlo todo, borra el bloque del perfil y `~/.testigo/env.sh`; `install.sh --uninstall` muestra los comandos.

**Autocompletado.** `env.sh` también carga el de `testigo` en una terminal interactiva de zsh o bash: con Tab completa comandos, opciones, sus valores y archivos. En zsh hace falta que tu `~/.zshrc` llame a `compinit` antes del bloque de testigo (Oh My Zsh ya lo hace); si no, agrega ahí `autoload -Uz compinit && compinit`. Los archivos viajan con cada versión, en `~/.testigo/cli/current/completions/`, y se generan al compilar: abrir una terminal no arranca Java. Sin `testigo setup`, carga el tuyo: `. ~/.testigo/cli/current/completions/testigo.zsh` (o `testigo.bash`). Para fish, `_TESTIGO_COMPLETE=fish testigo > ~/.config/fish/completions/testigo.fish`.

**Sin poder editar el perfil.** Si el perfil no se puede escribir, `testigo setup` lo dice y deja `~/.testigo/env.sh`: se carga con `. ~/.testigo/env.sh` en cada terminal o desde otro archivo de inicio. `testigo` también funciona sin nada de eso: encuentra Java, Maestro y el SDK en sus carpetas por defecto aunque no estén en el PATH.

En Windows, `testigo setup` solo revisa.

## `testigo init`

Crea la estructura de una suite en la carpeta actual (o en `--dir`) y nunca pisa un archivo que ya existe: se puede volver a ejecutar para completar lo que falte.

```bash
testigo init                                      # pregunta qué build vas a probar
testigo init --app ../MiApp/app/build/outputs/apk/debug/app-debug.apk --network chucker
```

| Opción | Valores | Por defecto | Qué hace |
| --- | --- | --- | --- |
| `--dir` | carpeta | la actual | Dónde crear la suite. Se crea si no existe. |
| `--app` | ruta a `.apk` o `.aab` | lo pregunta; sin terminal, queda pendiente | El build que va en `app.artifact`, relativo a `testigo.yaml`. Si está más de 3 carpetas hacia arriba, queda la ruta completa: cámbiala si compartes la suite. |
| `--network` | `chucker`, `proxy`, `none` | `chucker` si el build lo trae; si no, lo pregunta | `network.capture`. Sin terminal y sin Chucker en el build, `none`. |

| Archivo | Contenido |
| --- | --- |
| `testigo.yaml` | Las claves que más se cambian, con su valor por defecto y un comentario por línea; `app.artifact`, `network.capture` y `maestro.version` (la instalada o la 2.14.0) según lo que encontró. |
| `flows/demo/abrir_app.yaml` | `launchApp` y `waitForAnimationToEnd`, con el `appId` del build. Solo si no hay ningún flow que `testigo run` ejecute; con un `testigo.yaml` que ya existe, va en su carpeta de `flows`. |
| `.env.testigo` | Un ejemplo comentado, sin variables. |
| `.gitignore` | `.env.testigo` y `evidence/`, agregados al final si ya había uno. |

Con un `testigo.yaml` que ya existe, `--app` y `--network` no lo cambian: `testigo init` lo dice y muestra cómo guardar cada uno: `testigo run --app … --save` y la clave `network.capture`.

Termina con código 0 si la suite quedó creada, también con la app pendiente; con 2 si `--app` no existe o no se puede escribir en la carpeta, y con 130 si cancelas una pregunta.

**Qué builds ofrece.** Los APK y AAB de cada `build/outputs` de Gradle dentro de la carpeta y de sus carpetas hermanas (hasta 4 niveles dentro de cada una, como `android/app/build/outputs` en React Native), del más nuevo al más viejo, sin los de tests ni los sin firmar. El package sale de `aapt2` o `bundletool`, como en `testigo run`; si no se puede leer (por ejemplo, sin `aapt2` todavía), lo pregunta para el flow de demo. Que la app trae Chucker se sabe por sus clases internas en el dex: la variante `library-no-op` no cuenta.

## `testigo doctor`

Revisa lo que `testigo run` va a necesitar y, para cada problema, dice qué hacer. Solo lee: no instala, no desinstala ni cambia nada en la máquina ni en el dispositivo. Lo único que toca es adb (`devices`, `getprop`, `getconf PAGE_SIZE`, `dumpsys package`, `df`, `settings get`, `run-as`) y una copia temporal de la base de Chucker que se borra al terminar.

| Opción | Valores | Por defecto | Qué hace |
| --- | --- | --- | --- |
| `--config` | ruta | el `testigo.yaml` más cercano, desde la carpeta actual hacia arriba | Revisa el proyecto de otro `testigo.yaml`. Sin `testigo.yaml`, solo revisa las herramientas y el dispositivo. |
| `--device` | serial de adb | `ANDROID_SERIAL`; si no, el único dispositivo conectado | Dispositivo a revisar. Con más de uno conectado hace falta el flag o la variable. |

Qué revisa, y cuándo es un problema (✖) o un aviso (!):

| Sección | Revisión | Problema si… | Aviso si… |
| --- | --- | --- | --- |
| Herramientas | testigo | — | —: solo dice la versión y cómo se instaló (con `install.sh`, a mano o desde el código) |
| | Java | es menor a 17, `JAVA_HOME` no tiene `bin/java` o no hay Java | no se pudo leer la versión |
| | Maestro | no está instalado o no arranca | no se pudo leer la versión |
| | Fijada | — | `testigo.yaml` no fija `maestro.version`, o la instalada es otra |
| | adb | no está (ni en `ANDROID_HOME` ni en el PATH) o no arranca | — |
| | aapt2 | no hay Android SDK Build-Tools ni un `aapt2` en el PATH, o no arranca | — |
| | bundletool | falta en la instalación del runner | — |
| | Terminal (solo si `testigo setup` la configuró) | — | `~/.testigo/env.sh` está desactualizado, el perfil no lo carga o esta terminal se abrió antes |
| Dispositivo | Conectado | no hay, no autorizó la depuración, está offline o hay varios sin `--device` | — |
| | Xiaomi (solo MIUI o HyperOS) | — | «Instalar vía USB» está apagado o no se pudo leer: el teléfono pide confirmar cada instalación, también la del driver de Maestro en cada corrida, y sin confirmar falla con `INSTALL_FAILED_USER_RESTRICTED` |
| | Android, Espacio, Pantalla (solo si hay algo que decir) | — | el Android es menor a 7 (API 24), el mínimo del driver de Maestro 2.11; quedan menos de 500 MB libres, o la pantalla se apaga en menos de un minuto. `testigo run` avisa de lo mismo antes de empezar |
| Proyecto | Flows | no existe la carpeta de `flows`, un flow viola la política local-only o un archivo no tiene la forma que Maestro exige | no hay flows, un header no se puede leer, un flow usa un `appId` que no es el del build, o hay algún [aviso de los flows](#avisos-de-los-flows): muestra los tres primeros |
| | Build | `app.artifact` no existe o no se puede leer, o el package no coincide con `app.package` | `testigo.yaml` no define `app.artifact`, o el build no es debuggable y la red sale de Chucker |
| | Firma (solo AAB) | no hay `app.signing` ni `~/.android/debug.keystore`, o no existe el keystore de `app.signing` | la variable de `app.signing.password_env` no está en `.env.testigo` ni en el entorno |
| | Caché (solo si hay) | — | —: solo dice cuánto ocupan los APKs generados desde AAB |
| | 16 KB (solo si el dispositivo usa páginas de 16 KB) | — | alguna lib nativa (`.so`) de la ABI del dispositivo no está alineada a 16 KB: Android muestra «Android App Compatibility» sobre la app y `clearState` lo vuelve a mostrar en cada flow. Revisa los segmentos `LOAD` del ELF y, con la lib sin comprimir, dónde empieza dentro del APK; en un AAB, la alineación que pide su configuración |
| | Instalada | — | la app todavía no está en el dispositivo (`testigo run` la instala) |
| | run-as | falla, adbd no corre como root y la red usa Chucker | falla con `network.capture: none` o `proxy` |
| | Chucker | no se puede copiar, o la tabla `transactions` no tiene el esquema de Chucker 4.x | todavía no hay base: la app no hizo ninguna llamada, o no se abrió desde que se instaló |
| | Proxy (en lugar de Chucker, con `network.capture: proxy`) | — | el build no acepta certificados del usuario, el de `testigo` todavía no se usó en ese dispositivo, o falta `network.hosts` en un teléfono |
| | .env.testigo (solo si hay algo que decir) | una línea no es `CLAVE=valor`: `testigo run` termina con código 2 | un valor sin comillas tiene un `#` que parece un comentario, una comilla no cierra, una variable está repetida o un valor trae un `${…}`, que Maestro ejecuta |
| | .gitignore | — | la suite está en git y `.env.testigo` no está ignorado, o ya está versionado |

Lo que depende de algo que falló queda sin revisar (`–`): sin dispositivo no se revisa la app instalada, y sin `run-as` no se revisa Chucker.

```
testigo doctor · revisa la máquina, el dispositivo y la app sin instalar ni cambiar nada

Herramientas
  ✔ testigo     0.5.0 · instalado con install.sh · ~/.testigo/cli/0.5.0
  ✔ Java        21.0.8 · JAVA_HOME · /Applications/Android Studio.app/Contents/jbr/Contents/Home
  ✔ Maestro     2.14.0 · ~/.maestro/bin/maestro
  ! Fijada      testigo.yaml fija 2.11.0, pero tienes 2.14.0
                → Instala esa versión con testigo setup desde esta carpeta o, si el equipo ya cambió de versión, actualiza maestro.version.
  ✔ adb         36.0.0 · ~/Library/Android/sdk/platform-tools/adb
  ✔ aapt2       build-tools 36.1.0 · ~/Library/Android/sdk/build-tools/36.1.0/aapt2
  ✔ bundletool  1.18.3 · ~/.testigo/cli/0.5.0/tools/bundletool-all-1.18.3.jar

Dispositivo
  ✔ Conectado   8a7b6c5d · 2201117TG · Android 13 (API 33)
  ✔ Xiaomi      MIUI V140 · «Instalar vía USB» activado

Proyecto · testigo.yaml
  ✔ Flows       5 flows en flows/ · cumplen la política local-only
  ✔ Build       com.empresa.app.qa · 7.0.0-qa (70) · APK · debuggable
  ✔ Instalada   com.empresa.app.qa 7.0.0-qa (70)
  ✔ run-as      funciona con com.empresa.app.qa
  ✔ Chucker     chucker.db · 42 transacciones · esquema compatible

Listo para testigo run, con 1 aviso.
```

Termina con **0** si no hay problemas (los avisos no cuentan) y con **2** si hay alguno, así que sirve como paso previo en un script o en CI.

**Java antes de arrancar.** Con un Java menor a 17, la JVM ni siquiera puede cargar el runner. Por eso `bin/testigo` busca uno 17 o más antes de arrancar (ver [`testigo setup`](#testigo-setup)): si el de `JAVA_HOME` es más viejo, avisa y usa otro; si no hay ninguno, termina con código 2 y pide `testigo setup`. Doctor muestra `lo encontró testigo` cuando el Java no vino de la terminal. `bin/testigo.bat` solo revisa `JAVA_HOME` y termina con código 2 si es menor a 17. `bin/testigo` también fija la salida en UTF-8: sin un locale configurado (contenedores, SSH, CI), Java escribiría `?` en lugar de acentos y símbolos. En Linux, si no hay un locale UTF-8, corre con `LC_ALL=C.UTF-8`: sin eso, Java no encuentra una carpeta o un flow con acentos.

## `testigo list`

Lista los flows de la suite: el archivo, el nombre (el `name` del header o, si no hay, el nombre del archivo; con él se arma la carpeta del flow en la evidencia, sin espacios ni tildes (`Iniciar sesión` → `Iniciar_sesion`) y con un número si se repite) y los tags, más cuántos flows tiene cada tag. Con `--tags` y `--exclude-tags` muestra exactamente los que ejecutaría `testigo run` con esos filtros. Debajo van los [avisos de los flows](#avisos-de-los-flows). No toca el dispositivo.

| Opción | Valores | Por defecto | Qué hace |
| --- | --- | --- | --- |
| `--config` | ruta | el `testigo.yaml` más cercano | Lista la suite de otro `testigo.yaml`. |
| `--flows` | archivo o carpeta, repetible | `flows` de `testigo.yaml`; si no, `flows/` | Qué listar. Una carpeta se recorre entera, salvo `subflows/`, `config.yaml` y lo oculto, igual que en `testigo run`. |
| `--tags` | lista separada por comas, repetible | todos los flows | Solo los flows con alguno de estos tags. |
| `--exclude-tags` | lista separada por comas, repetible | ninguno | Quita los flows con alguno de estos tags. |

```
Flows · flows/ (flows en testigo.yaml) · 3

  home.yaml                      home               [smoke]
  perfil/actualizar_datos.yaml   Actualizar datos   [perfil, regresion]
  perfil/cerrar_sesion.yaml      cerrar_sesion      [perfil]

Tags  perfil 2 · regresion 1 · smoke 1
```

Con filtros, la primera línea dice cuántos quedan: `Flows · flows/ (flows en testigo.yaml) · 1 de 3 (tags: perfil · sin: regresion)`. Si ningún flow tiene un tag pedido, avisa y dice cuáles hay. Termina con código 2 si una ruta de `--flows` no existe o si no encuentra la suite.

## Configuración del proyecto (`testigo.yaml`)

Todo lo que cambia entre apps vive aquí; el runner no conoce ningún negocio. Una clave o un valor que no va es un error, no se ignora: el mensaje dice dónde, qué se acepta ahí y, si parece un error de tipeo, cuál querías escribir.

```yaml
version: 1                       # versión del formato; si falta, 1

app:
  artifact: ../app/build/outputs/apk/qa/app-qa.apk   # .apk o .aab, relativo a este archivo
  package: auto                  # auto: se lee del artefacto
  signing:                       # opcional, solo para AAB; sin esto se firma con la debug key
    keystore: path/al/keystore.jks
    alias: mi-alias
    password_env: TESTIGO_KS_PASS  # variable de entorno con la clave; nunca la clave en el YAML

flows: flows/                    # carpeta o archivo de flows

maestro:
  version: "2.14.0"              # versión fijada del equipo; el preflight avisa si la instalada difiere

defaults:
  profile: dev                   # perfil cuando no se pasa --profile
  flow_timeout_s: 600            # de 30 a 3600: tiempo máximo de cada flow (--flow-timeout)

video:
  bitrate_mbps: 4                # de 4 a 8

network:
  capture: chucker               # chucker | proxy (la lee testigo, sin librería en la app) | none
  format: txt                    # txt | har | ambos
  chucker_db: auto               # auto: se detecta; o el nombre del archivo, como chucker.db
  hosts:                         # dominios del backend que entran al resumen y a las alertas
    - api.qa.example.com

alerts:
  slow_ms: 3000                  # llamada lenta desde este tiempo (ms)

redact:
  enabled: false                 # true: como --redact en cada corrida
  presets: [base, pii, payments]
  headers: [X-Session-Token]     # se suman a los de los presets
  json_keys: [policyNumber]      # claves propias del dominio

evidence:
  dir: evidence/
  ticket_pattern: '[A-Z]+-\d+'   # el ticket se saca del nombre del branch
  keep_raw: false
```

| Clave | Por defecto | Para qué |
| --- | --- | --- |
| `version` | `1` | Versión del formato de `testigo.yaml`. |
| `app.artifact` | — | APK o AAB a probar. Sin esto, hay que pasar `--app` o el modo interactivo pide la ruta. |
| `app.package` | `auto` | Package esperado; si no coincide con el del artefacto, es un error. |
| `app.signing` | debug key | Keystore para firmar los APKs que `bundletool` genera desde un AAB. Con esta clave van las tres: `app.signing.keystore` (la ruta), `app.signing.alias` y `app.signing.password_env` (el nombre de la variable con la clave, en `.env.testigo` o en el entorno). |
| `flows` | `flows/` | Carpeta (o archivo) de flows. |
| `maestro.version` | — | Versión de Maestro del equipo. |
| `defaults.profile` | `dev` | Perfil por defecto. |
| `defaults.flow_timeout_s` | 600 | Tiempo máximo de cada flow, de 30 a 3600 segundos. |
| `video.bitrate_mbps` | 4 | Calidad del video, de 4 a 8 Mbps. |
| `network.capture` | `chucker` | De dónde sale la red cuando el perfil la pide: `chucker`, `proxy` o `none`, que la apaga. |
| `network.format` | `txt` | Formato de la red: `txt`, `har` o `ambos`. |
| `network.chucker_db` | `auto` | Nombre de la base de Chucker en `databases/` de la app. |
| `network.hosts` | todos | Dominios del backend que cuentan para el resumen y las alertas; incluye subdominios. De una URL se toma solo el dominio, sin puerto ni ruta. Con `proxy`, además, los únicos que se leen. |
| `alerts.slow_ms` | 3000 | Desde cuántos ms una llamada es lenta. |
| `redact.enabled` | `false` | Sanitización y leak scan en cada corrida. |
| `redact.presets` | los tres | Reglas genéricas: `base`, `pii`, `payments`. |
| `redact.headers`, `redact.json_keys` | — | Headers y claves propios del proyecto que se enmascaran. Una clave es solo su nombre (`document`), no una ruta (`user.document`). |
| `evidence.dir` | `evidence/` | Carpeta de la evidencia, relativa a `testigo.yaml`. Va en `.gitignore`. |
| `evidence.ticket_pattern` | `[A-Z]+-\d+` | Cómo encontrar el ticket en el nombre del branch. |
| `evidence.keep_raw` | `false` | Como `--keep-raw` en cada corrida. |

**Variables de los flows.** Los flows usan `${USER}`, `${PASSWORD}`, etc. Los valores salen de `.env.testigo` (formato `KEY=VALOR`, junto a `testigo.yaml`, en `.gitignore`) y de `--env`, que gana. Nunca van escritos en el YAML: el lint lo bloquea. En `.env.testigo`, un comentario va en su propia línea o después de un valor entre comillas (`PASSWORD="abc" # la de qa`): sin comillas, el `#` y lo que sigue son parte del valor, y el plan lo avisa. Maestro ejecuta como JavaScript un `${…}` que venga dentro de un valor: si es solo texto, escribe `\${`. El plan también lo avisa. Con `--redact`, sus valores aparecen como `****` en la evidencia. Maestro no falla si una variable no tiene valor: escribe `undefined`. Y el `env` de la configuración de un flow gana a `--env` y a `.env.testigo`: para un valor por defecto, escribe `MODO: ${MODO || 'normal'}`. De las dos cosas [avisa testigo](#avisos-de-los-flows).

## Evidencia de una corrida

```
evidence/20261016-143012_PROJ-123_a1b2c3d/   # fecha, ticket del branch y commit
├── summary.md                # para pegar en el PR o el ticket: flows, alertas de red, crashes y ANR
├── metadata.json             # git, app, dispositivo, versiones, opciones y cada flow con sus alertas
├── junit.xml                 # solo con --ci
└── abrir_app/                # name del flow o nombre del archivo, sin espacios ni tildes
    ├── report.html           # reporte de Maestro, también si el flow falla; autocontenido
    ├── video.mp4             # con video; video-1.mp4, video-2.mp4… si dura más de 170 s
    ├── logcat.txt            # con logs: solo los logs de la app
    ├── crash.txt             # solo si la app crasheó
    ├── anr.txt               # solo si la app dejó de responder (ANR)
    ├── timeout.png           # solo si se agotó el tiempo: lo que mostraba la pantalla
    ├── network.txt           # con red: cada llamada en texto, con el JSON formateado, y el curl de las que fallaron
    ├── network.har           # con --network-format har o ambos
    ├── network-summary.json  # una fila por endpoint y las alertas
    ├── network-steps.txt     # con red: las llamadas agrupadas por el paso del flow que corría
    ├── raw/                  # solo con --keep-raw
    └── maestro/              # logs, comandos y screenshots de Maestro; si un paso falla, los textos de la pantalla (screen-hierarchy/)
        └── console.txt       # salida de consola de Maestro
```

**Reporte.** Maestro arma `report.html` con Bootstrap desde un CDN, así que abrirlo saldría a internet. El runner le quita esos recursos, agrega los estilos en línea y una Content-Security-Policy que bloquea cualquier carga de red.

**Capturas.** `testigo` siempre le pasa a Maestro `--test-output-dir`, así que lo que escribe un flow con `takeScreenshot: nombre` queda en `<flow>/maestro/<flow>/takeScreenshot/nombre.png`, junto al resto de la evidencia; sin esa opción, Maestro las dejaría en `~/.maestro/tests/<fecha>/`. Lo mismo con su registro de la sesión, que lleva lo que el flow escribe en la app, también las contraseñas: `testigo` lo manda a una carpeta temporal y lo borra al terminar. Lo que dejó en `~/.maestro/tests` una versión anterior, o un `maestro test` a mano, sigue ahí: bórralo si no lo necesitas. `takeScreenshot` acepta un nombre o una subcarpeta (`antes/paso1`), pero no `..` ni una ruta absoluta: Maestro lo rechaza al correr. Cuando un flow supera su tiempo máximo, Maestro no deja ninguna: `testigo` guarda la pantalla en `timeout.png` antes de cerrarlo, en cualquier perfil. Una pantalla que la app protege (`FLAG_SECURE`) sale en negro. Las capturas son binarios: no se pueden enmascarar con `--redact`, y su nombre tampoco cambia: no pongas un dato en él.

**Video.** `adb shell screenrecord` en segmentos de 170 s (Android 13 corta a los 3 minutos). Un flow más largo deja varios (`video-2.mp4`…), y entre uno y otro falta alrededor de 1,5 s. Maestro corre una copia temporal del flow, junto a él (`.testigo-video-<pid>-<flow>.yaml`, se borra al terminar), con dos comandos más: el primero de `onFlowStart` y el último de `onFlowComplete` avisan al runner por HTTP en `127.0.0.1`, con un token por flow. Lo demás es igual, también `MAESTRO_FILENAME`. Así el video empieza con el flow, sin los ~10 s del driver. Si la configuración del flow está escrita de una forma en que no se pueden agregar, el flow corre sin video y `video_note` lo dice. Si la grabación se cortó antes que el flow o una parte no se pudo traer, el video queda anotado como incompleto (`video_note` en `metadata.json`), y lo que no se trajo no se borra del dispositivo. Si `screenrecord` falla, la nota trae lo último que dijo (por ejemplo, `No space left on device`). Al parar se cierra solo la grabación de testigo: si estás grabando la pantalla por tu cuenta, sigue.

**El final del video.** `screenrecord` solo recibe un cuadro cuando la pantalla cambia, y al pararlo cierra el encoder sin vaciarlo: los últimos cuadros que todavía tenía adentro se pierden. Si el flow termina en una pantalla quieta (el resultado de un login, un `assertVisible`), justo esos cuadros eran el final. Por eso, al terminar el flow, el runner graba 1 s más y prende y apaga 3 veces la barra de *Ubicación del puntero* (un ajuste de desarrollador que no toca la app; queda como estaba también si la corrida se corta, y si no se pudo comprobar lo dice): esos cambios de pantalla empujan el final al video. Al terminar el video puede verse un instante esa barra arriba. Cada flow con video tarda unos 2 s más.

**Logs y crashes.** Antes de cada flow, `logcat -c`; durante el flow, `logcat -v threadtime --uid=<uid de la app>`, así no entran logs de otras apps (Android 11 o anterior no tiene `--uid` y se guarda todo). Al final, `logcat -b crash -d`: si la app crasheó, también en un proceso propio (`android:process=":push"`), el crash va a `crash.txt` y el flow falla aunque Maestro haya pasado. Un proceso con un nombre que no empieza con el de la app (`android:process="com.otro"`) se reconoce desde Android 12. Un ANR, la app que deja de responder, hace lo mismo: el aviso del sistema va a `anr.txt`, con el motivo y lo cargado que estaba el dispositivo (un emulador sin CPU libre también los provoca). Si el flow falla y la app se cerró sin ninguno de los dos (`System.exit`, una señal o la falta de memoria), el motivo lo dice, desde Android 11. Si no se pudo revisar, si el dispositivo no dejó limpiar logcat o si la captura se cortó antes que el flow, queda anotado (`logs_note` en `metadata.json`).

**Red (Chucker).** Al empezar cada flow se guarda la hora del dispositivo y hasta dónde llegaba la base de Chucker. Al terminar, el runner espera a que la base deje de cambiar (y hasta 2 segundos más si hay llamadas en curso), la copia con `adb exec-out run-as <pkg> cat` y toma solo las llamadas del flow, aunque el flow no use `clearState`. Si la app escribió mientras se copiaba y la copia salió dañada, la repite. `run-as` necesita un build debuggable. Si no lo es, la base se puede leer igual cuando adbd ya corre como root: en un emulador con imagen Google APIs, ejecuta `adb root` antes de la corrida. El runner nunca lo ejecuta por su cuenta, porque reinicia adbd y cortaría la conexión.

**Lo que Chucker no cuenta.** `testigo` lo dice donde lo puede ver:

- Un body que Chucker cortó o no guardó lleva al lado lo que falta, por ejemplo `(Chucker guardó 250000 de 577791 bytes)`. El límite es el `maxContentLength` del interceptor.
- `(la app leyó 5 de 1000 bytes)`: la conexión se cortó o la app no leyó la respuesta entera. Si llegó una parte, además es una alerta, `respuesta incompleta`, aunque el status sea 200.
- Una respuesta de la caché de la app sale como `CACHÉ`, sin hora ni duración: Chucker anota las de la llamada original. No cuenta como lenta.
- La duración va desde que sale el request hasta que llegan los headers: no incluye la conexión ni la descarga del body. Una llamada sin respuesta no trae duración. Con `--network proxy`, la duración llega hasta el último byte.
- Una redirección que sigue OkHttp es una sola llamada, con la URL original y la respuesta final. Los mensajes de un WebSocket no se guardan.

**Red (proxy).** Con `--network proxy`, las llamadas las lee `testigo` mientras pasan. Ver [Red sin Chucker](#red-sin-chucker).

**Repetir una llamada.** En `network.txt`, cada llamada que falló (status ≥ 400, sin respuesta o con errores de GraphQL), que la app canceló o que seguía en curso al terminar el flow, termina con un `curl` para pegarlo en la terminal y verla fuera de la app. Lleva el método, la URL, los headers y el body que quedaron guardados, menos los headers que calcula `curl` (`Host`, `Content-Length`). Chucker guarda la URL decodificada (así se lee en `network.txt`) y `testigo` la vuelve a codificar en el `curl` y en `network.har`; si un valor traía un `&`, un `/` o un `?` codificado, revísalo: ahí ya no se distingue. Si la app oculta headers con `redactHeaders`, Chucker guarda `**` y el título del `curl` dice cuáles hay que completar. `testigo` solo lo escribe, nunca lo ejecuta: al pegarlo, el request sale otra vez, así que piénsalo antes de repetir un `POST` que crea o paga algo. Si el body es binario, multipart, muy largo o se guardó cortado, el título dice que falta. Con `--redact` sale enmascarado y hay que completar cada `***` y `****`; si el leak scan encontrara algo en el comando, no se escribe. `network.har` no lo lleva.

**Red por paso.** Para saber qué llamadas disparó cada paso (por ejemplo, cuántas veces salió un `POST` desde un toque) sin partir el flow, `network-steps.txt` cruza los dos relojes. Maestro deja en `commands.json` la hora (de esta máquina) y la duración de cada paso; Chucker, la hora (del dispositivo) de cada request. Al empezar el flow, `testigo` mide el desfase entre los dos relojes con la hora de la máquina antes y después de preguntarle la suya al dispositivo, y lo resta. Cada llamada queda bajo el paso más profundo que corría cuando salió (el del subflow, no su `runFlow`); una que sale entre dos pasos, o pegada al borde por el error de los relojes, va al más cercano, y las que no caben en ninguno quedan en *Fuera de los pasos*. Una respuesta de la caché no trae su hora y va aparte, en *Sin hora*. El archivo dice el desfase y su incertidumbre, no lleva headers, bodies ni query strings, y un `label` en el paso (`- tapOn: { text: "Confirmar", label: confirmar_pago }`) aparece entre corchetes para encontrarlo. Con `--network proxy` las dos horas son de esta máquina y no hay desfase. Necesita la red y Maestro 2.x; sin alguno de los dos, el flow queda sin este archivo.

**`metadata.json`.** La salida para scripts. Los campos que hay siempre, salvo donde dice otra cosa; en una versión nueva se pueden sumar otros, no cambian estos:

| Campo | Qué trae |
| --- | --- |
| `run_id`, `started_at`, `duration_s` | El nombre de la carpeta, el inicio (ISO 8601) y la duración de la corrida |
| `git` | `repo`, `branch`, `commit`, `dirty` (`null` si git no contestó) y `ticket`; `null` fuera de un repo |
| `app` | `package`, `version_name`, `version_code`, `format`, `sha256`, `debuggable` y `artifact` (la ruta) |
| `device` | `serial`, `model`, `android`, `sdk` y `user` (el usuario de Android en pantalla; el principal es `0`) |
| `tools` | Las versiones de `runner`, `maestro` y `java` |
| `options` | Lo que quedó después de juntar flags, perfil y `testigo.yaml`: `profile`, `record`, `video_bitrate_mbps`, `network`, `network_format`, `logs`, `redact`, `keep_raw`, `repeat`, `flow_timeout_s`, `ci`, `tags`, `exclude_tags`, `env_keys` (solo los nombres) y `command` (el comando equivalente) |
| `flows` | Una entrada por flow, abajo |
| `passed`, `failed`, `exit_code` | Cuántos pasaron, cuántos fallaron y el código de salida |
| `evidence_status` | `SIN_SANITIZAR`, `OK` (con `--redact`, sin hallazgos) o `NO_APTA` (quedaron datos sin enmascarar) |
| `repeat`, `flaky` | Solo con `--repeat`: las rondas y los flows intermitentes |
| `aborted`, `not_run`, `interrupted` | Solo si la corrida se detuvo: el motivo, cuántas corridas no se ejecutaron y, si se cortó con Ctrl+C o una señal, el flow que quedó a medias: lo mismo que una entrada de `flows`, con `status` en `interrupted` (`null` si no había ninguno). Con un corte así, `exit_code` dice 130 |

Cada entrada de `flows`: `name` (el de su carpeta), `file`, `status` (`passed` o `failed`), `duration_s`, `reason` (por qué falló), `timed_out`, `timeout_screenshot` (la captura, si se agotó el tiempo), `crash`, `anr` (por qué el sistema dijo que la app no respondía), `network` (`requests`, `failed`, `slow`, `pending`, `cancelled`, `cached` y `alerts`, cada una con `method`, `host`, `path`, `operation`, `status`, `duration_ms`, `error`, `slow`, `error_type`, `pending`, `cancelled` e `incomplete`), `videos`, `leaks` (`file`, `line` y `rule`, sin el valor), `possible_leaks` (lo mismo, de lo que parece un dato y no es seguro) y las notas de lo que no se pudo guardar: `evidence_note` (lo de Maestro), `network_note`, `logs_note`, `video_note` y `device_note`. Con `--repeat`, también `attempt` y `dir`.

**Dónde queda.** Con menos de 50 MB libres, en el disco de la evidencia o en el de la carpeta temporal, la corrida no empieza (o se detiene antes del flow siguiente); con menos de 500 avisa. También avisa si la carpeta se sincroniza con internet (iCloud, Google Drive, OneDrive, Dropbox), porque la evidencia trae datos de la app.

**Evidencia que falta.** Si algo que pediste no se pudo guardar entero (la red de un build que no es debuggable, un video cortado, un logcat que no se pudo leer), la consola y `summary.md` lo dicen, con el motivo y en qué flows (con `--repeat`, la consola dice en cuántas corridas): una carpeta sin `network.txt` no quiere decir que la app no llamó a nada. Si falla el disco de esta máquina (lleno, o sin permiso para escribir), el flow conserva su resultado y la corrida se detiene ahí con código 2.

**Resumen.** Cada flow va con su `name` tal como está escrito, igual que en la consola; en las rutas, en `metadata.json` y en `junit.xml`, con el de su carpeta. Las alertas son las llamadas a `network.hosts` con status ≥ 400, sin respuesta (error de red), con errores de GraphQL, más lentas que `alerts.slow_ms`, cortadas a la mitad, canceladas por la app o que seguían en curso cuando terminó el flow, más los crashes y los ANR. Una `respuesta incompleta`, una `cancelada por la app` (por ejemplo, al salir de una pantalla) y una `sin terminar` no cuentan como error. Si ninguna llamada fue a `network.hosts`, la consola lo dice, con los dominios a los que llamó la app.

**GraphQL.** Todas las llamadas son `POST /graphql → 200`, así que cada una lleva el nombre de su operación (`operationName`, o el de la `query`), y el resumen cuenta por operación. Una respuesta con `errors` es un error aunque el status sea 200.

**Alertas iguales.** Se agrupan, con su cantidad. `summary.md` no lleva bodies ni query strings. El branch y el commit salen del repo de git del artefacto (el de la app) o, si no está en uno, del de la suite; solo se lee git local (`rev-parse`, `symbolic-ref` y `status`). Un repo que ocupa toda tu carpeta personal (dotfiles) no cuenta.

Cada flow corre en su propio Maestro. El del primero instala el driver de Maestro (`dev.mobile.maestro`) y lo quita al terminar; el del segundo lo instala otra vez y lo deja, y desde el tercero se reutiliza. Al final de la corrida queda en el dispositivo. Tras un timeout o un reinicio del dispositivo, el flow siguiente lo reinstala. Si un flow falla, los demás igual se ejecutan.

En una Mac, una suite larga se detiene a la mitad si el equipo se duerme. Para que no pase mientras corre: `caffeinate -i testigo run …` (cerrar la tapa la duerme igual).

### Red sin Chucker

`--network proxy`, o `network.capture: proxy` en `testigo.yaml`, captura la red sin ninguna librería en la app. Durante cada flow, el tráfico HTTP del dispositivo pasa por un proxy que `testigo` abre en esta máquina y sigue hacia el mismo servidor. Deja los mismos archivos que con Chucker: `network.txt`, `network.har`, `network-summary.json` y `network-steps.txt`, con la hora de esta máquina.

**Para leer HTTPS, la app tiene que aceptar el certificado de `testigo`.** Hay dos formas:

| | Emulador sin Play Store | Teléfono, o emulador con Play Store |
| --- | --- | --- |
| Cambios en la app | ninguno: sirve cualquier build, también `release` | un XML en el build de debug |
| Qué se hace | `adb -s <serial> root`, después de cada arranque del emulador | instalar el certificado en el dispositivo, una sola vez |

En el segundo caso, el build de debug lleva este archivo, que no agrega dependencias ni afecta al `release`:

```xml
<!-- app/src/debug/res/xml/network_security_config.xml -->
<network-security-config>
    <debug-overrides>
        <trust-anchors>
            <certificates src="user" />
        </trust-anchors>
    </debug-overrides>
</network-security-config>
```

```xml
<!-- app/src/debug/AndroidManifest.xml -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application android:networkSecurityConfig="@xml/network_security_config" />
</manifest>
```

`debug-overrides` solo vale en un build debuggable. En Android 6 o anterior no hace falta. Después, instala el certificado:

1. `adb -s <serial> push ~/.testigo/proxy/testigo-ca.crt /sdcard/Download/`. El archivo se crea en la primera corrida con `--network proxy`.
2. En el dispositivo: Ajustes → Seguridad y privacidad → Más ajustes de seguridad y privacidad → Cifrado y credenciales → Instalar un certificado → Certificado CA → Instalar de todas formas, y elige `testigo-ca.crt` en Descargas. Los nombres cambian según la marca: busca «certificado CA» en Ajustes. Android puede pedir un bloqueo de pantalla.

`testigo doctor` dice cuál de los dos pasos falta. Para quitarlo: en ese mismo menú, Credenciales de confianza → Usuario.

**Qué se lee.** El proxy es de todo el dispositivo, no de una app:

- Con `network.hosts`, solo esos dominios y sus subdominios. El resto pasa sin abrirse.
- Sin `network.hosts`, en un emulador se lee todo menos los servicios de Google, que llaman todo el tiempo. En un teléfono no se lee nada, para no tocar tus otras apps: hay que escribir los dominios.

**Qué no se puede leer.** Queda como `Sin leer` en `network.txt`, con su motivo, y en `unread` de `network-summary.json`:

- Una app con certificate pinning, o a la que le falta uno de los pasos de arriba. La primera llamada a cada dominio falla (o las dos primeras, si la app corta sin decir por qué), `testigo` deja de intentarlo con ese dominio en toda la corrida y las siguientes pasan sin leerse. Un cliente que no reintenta puede mostrar ese primer error en pantalla: con pinning, usa un build sin él.
- Un build que no acepta certificados del usuario, sin root: no se intenta, para no romper ninguna llamada.
- Una conexión que solo habla HTTP/2, como gRPC, o que pide un certificado de cliente.
- Un servidor con un certificado que esta máquina no reconoce, como el de una CA interna. `testigo` siempre valida el del servidor.
- Un servidor con el que `testigo` no puede abrir una conexión segura, por ejemplo porque solo acepta TLS 1.1. La app se entiende con él directamente.

Y no pasa por el proxy, así que `testigo` no se entera: lo que ignora el proxy del sistema (Flutter por defecto, algunos SDK con sockets propios) y HTTP/3. Los mensajes de un WebSocket tampoco se guardan, solo su apertura.

La app habla HTTP/1.1 con el proxy aunque el servidor ofrezca HTTP/2: los tiempos pueden variar un poco. Si la app acepta respuestas en `br` o `zstd` además de `gzip`, al servidor le llega solo `gzip`, que es lo que `testigo` sabe leer. Un servidor que no existe o no contesta le llega a la app como un error del proxy (`502` al conectar, o la conexión cerrada si es `http://`), no como `UnknownHostException`. Y si la app deja de esperar una respuesta, sale como `cancelada por la app` tanto si la canceló como si se le acabó el tiempo: desde afuera se ven igual. Cada body se guarda hasta 250 000 bytes, y entre todos los de un flow, hasta 128 MB: si falta algo, lo dice.

**Qué cambia en el dispositivo y en la máquina.**

- El ajuste global `http_proxy` durante cada flow. Al terminar vuelve al valor que tenía. Lo devuelve el propio dispositivo cuando se cierra la conexión con `testigo`, así que también vuelve si la corrida se corta, con `kill -9` o si se desconecta el cable. Si el dispositivo se apaga a mitad de un flow, corre `adb shell settings put global http_proxy :0`. Si ya usa un proxy que puso un administrador (MDM) u otra app, `testigo` no lo toca y no captura la red.
- Con adbd como root, el certificado se suma a los del sistema solo durante el flow, en memoria.
- El certificado y su clave se crean en cada máquina, en `~/.testigo/proxy/`. La clave solo la puede leer tu usuario y nunca sale de ahí: no la compartas, porque con ella se puede leer el tráfico de un dispositivo que confíe en ese certificado. Para empezar de cero, borra la carpeta y vuelve a instalar el nuevo.
- El proxy solo escucha en `127.0.0.1` y el dispositivo llega por `adb`: no abre nada hacia tu red.
- Durante el flow, el tráfico del dispositivo sale por tu máquina, con su red y su VPN: la app llega a los backends a los que llegas tú. El `127.0.0.1` de la app sigue siendo el del dispositivo, y a lo que tu máquina escucha solo para sí misma no llega, salvo con `10.0.2.2` en un emulador, como siempre.

Si tu máquina sale a internet por un proxy, el de `HTTPS_PROXY`, `HTTP_PROXY` y `NO_PROXY` también se usa aquí. En ese caso, los nombres los resuelve ese proxy.

### Repeticiones

Con `--repeat N`, la lista de flows corre N veces, ronda tras ronda: todos los flows, y otra vez, como en el día a día y no un mismo flow seguido. Cada corrida deja su evidencia en una carpeta por ronda:

```
evidence/20261016-143012_PROJ-123_a1b2c3d/
├── summary.md        cada flow con sus corridas (✅ ❌ ✅), 2/3 y si es estable, intermitente o falla siempre
├── metadata.json     una entrada por corrida, con attempt y dir; además repeat y flaky
└── login/
    ├── 1/            lo mismo que la carpeta de un flow: report.html, video.mp4, network.txt…
    ├── 2/
    └── 3/
```

La consola resume cada flow en una línea y detalla solo las corridas que fallaron, con el motivo y su `report.html`. Un flow intermitente hace terminar la corrida con código 1, igual que uno que falla siempre: no es confiable. En `junit.xml` (con `--ci`), cada corrida es un testcase (`login #2`).

**`.gitignore`.** La carpeta de cada corrida trae un `.gitignore` que la ignora entera: la evidencia trae tokens y datos de la app y nunca debe terminar en un commit, aunque falte en el `.gitignore` de la suite. Si la carpeta de evidencia no existía, `testigo` la crea con otro igual; en una que ya existía, como con `--out .`, no toca nada más.

**Si la corrida se corta** (Ctrl+C, un `kill`, CI al cancelar), los resultados de los flows que ya corrieron no se pierden: la consola muestra la tabla y se escriben `summary.md`, `metadata.json` y, con `--ci`, `junit.xml`. Del flow que estaba en marcha se guarda lo que haya (consola, pasos, logcat, video, red), sanitizado si pediste `--redact`, y sale como «quedó a medias»: no cuenta como fallido. Si no se puede guardar en unos 20 segundos, el resumen se escribe sin eso; con `--redact`, lo que no se llegó a revisar se borra. Un segundo Ctrl+C no acelera nada, y puede dejar incompleta la evidencia de ese flow.

Antes de salir, el runner borra lo temporal: la copia del flow para grabar el video, los videos que quedaban en el dispositivo, logcat corriendo, los datos crudos en carpetas temporales y el archivo temporal con la clave del keystore. También cierra lo que estuviera corriendo, como un `adb install` o un `bundletool`. Termina con código 130 (143 o 129 si no fue Ctrl+C).

## Sanitización y leak scan (opcional)

Por defecto la evidencia queda tal cual: tokens, API keys, contraseñas de los usuarios de prueba y bodies exactos, para poder replicar los requests en el backend. No sale de tu máquina, pero si la adjuntas a un ticket o a un PR, viaja con ella. Para compartirla, corre con `--redact`.

Con `--redact`, Maestro, logcat y la base de Chucker escriben primero fuera de `evidence/` y a la carpeta del flow solo entra texto sanitizado:

| Regla | Qué cubre | Queda |
| --- | --- | --- |
| Variables de los flows | Los valores de `.env.testigo`, de `--env` y de las variables `MAESTRO_*` de tu terminal que Maestro pasa a los flows (3 caracteres o más), también escapados en JSON, en HTML o en una URL. Uno de menos de 6 caracteres, solo si va suelto: `per` no cambia `superior`. Uno más largo, también con otras mayúsculas y, si es un número, en grupos (`987 654 321`) | `****` |
| Preset `base` | Headers `Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie`, `X-Api-Key`, `X-Auth-Token`; claves `password`, `newPassword`, `passwordConfirmation`, `pwd`, `pin`, `otp`, `token`, `accessToken`, `refreshToken`, `idToken`, `secret`, `apiKey`, `jwt`, `sessionId`, `clave`, `contraseña`, `senha`, `codigoVerificacion`, `signature` y parecidas; patrones jwt, bearer, clave privada y credencial (la de un servicio conocido por cómo empieza, como `AIza…`, `AKIA…`, `ghp_…` o `sk_live_…`, y `usuario:clave@` en una URL) | `***` |
| Preset `pii` | Claves `email`, `phone`, `phoneNumber`, `document`, `documentNumber`, `dni`, `ssn`, `birthDate`, `firstName`, `lastName`, `correo`, `telefono`, `celular`, `documento`, `numeroDocumento`, `cedula`, `ruc`, `rut`, `cuit`, `cpf`, `curp`, `rfc`, `nif`, `pasaporte`, `fechaNacimiento`, `direccion`, `nombres`, `apellidos` y parecidas; patrones email y documento de identidad (RUT, CPF, CNPJ y CUIT, si su dígito verificador es correcto, y CURP, por su formato) | `***` |
| Preset `payments` | Claves `cardNumber`, `pan`, `cvv`, `cvc`, `securityCode`, `expirationDate`, `accountNumber`, `numeroTarjeta`, `codigoSeguridad`, `numeroCuenta`, `iban`, `cci`, `cbu`, `clabe` y parecidas; patrón card_luhn (prefijo y largo de una marca real, también las de la región, y Luhn) e iban | `***` y los últimos 4 dígitos de la tarjeta |
| `redact.headers` y `redact.json_keys` | Lo propio del dominio: número de póliza, ID de cliente | `***` |

Las claves se buscan a cualquier profundidad y sin distinguir mayúsculas, separadores ni tildes (`access_token` = `accessToken`, `contraseña` = `contrasena`): en JSON (un objeto o una lista se enmascara entero), en el nombre de un header, en `clave=valor` (query strings, formularios, `toString()` de Kotlin), en `clave: valor`, en multipart, en XML y en JSON escapado dentro de un log. Una clave de los presets vale también con algo delante (`userPassword`, `X-Access-Token`, `login_token`); una de `redact.json_keys`, solo tal cual. Un JSON queda igual byte a byte salvo los valores enmascarados. `true`, `false` y `null` no se enmascaran. Los números de los archivos que arman `testigo` y Maestro (duraciones, códigos de estado) tampoco, aunque una variable valga lo mismo.

Después, el **leak scan** vuelve a revisar cada archivo de texto del flow (salvo `raw/`): valores de variables, claves declaradas con su valor a la vista y los patrones activos. Jwt, bearer y clave privada se buscan siempre, aunque el preset `base` esté desactivado. Si encuentra algo, la consola dice archivo, línea y regla (nunca el valor), la evidencia queda **no apta** y la corrida termina con código 4, aunque los flows hayan pasado. También dice qué hacer: la línea de `redact` que falta (`presets: [base, pii]`), si con ella se enmascara, o que lo borres a mano, si `redact` ya lo cubre y no lo reconoció ahí.

Una segunda pasada busca lo que parece un dato pero no es seguro: una clave seguida de un valor con un número, sin `:` ni `=` (`password Secreta1`, `pin es 4321`), un base64 que decodificado trae un dato, y una tarjeta con otros separadores (`4111_1111_…`). La consola y `summary.md` lo listan como **dato posible**, con archivo y línea, para que lo mires antes de compartir. No se enmascara, no cambia el código de salida y no deja la evidencia no apta.

Lo que no puede reconocer, y por eso tampoco avisa:

- El video y las capturas, también `timeout.png`. La consola y `summary.md` dicen cuántos hay, para que los mires antes de compartir. Usa solo usuarios ficticios de QA.
- Un dato en la ruta de una URL (`/customers/45678912`): no tiene una clave que diga qué es. Llega también a `summary.md`, si la llamada falló.
- Un valor sin su clave: los de un `INSERT … VALUES` o los argumentos de una consulta de Room, o el nombre de una persona en la pantalla, si el campo no tiene un id o una etiqueta que diga qué es.
- Lo que sigue al primer espacio de un valor sin comillas: de `password: mi clave larga` se enmascara solo `mi`, salvo que después venga otro `campo=`.
- Una variable de menos de 6 caracteres pegada a otras letras o números (`abc123`), y una tarjeta pegada a una letra (`id4111…`).
- Un secreto codificado (base64, cifrado) sin una clave declarada delante, y una clave propia de tu app que no esté en `redact.json_keys`. Las tarjetas, los emails, los jwt, los bearer y las credenciales de servicios conocidos sí se buscan en cualquier parte.

`metadata.json` lleva el serial y el modelo del dispositivo también con `--redact`.

## Preflight: dispositivo y app

- **Dispositivo:** el de `--device`, el de `ANDROID_SERIAL` (la variable de adb) o el único conectado. Con más de uno, pide `--device` en vez de adivinar. A uno que se está conectando lo espera 5 segundos; si ninguno queda listo, dice qué le falta a cada uno (autorizar la depuración, salir del modo recovery o del bootloader).
- **Usuario de Android:** si en pantalla hay otro usuario que no es el principal, los flows corren ahí, y la instalación, los logs, `run-as` y la base de Chucker son los de ese usuario. La consola lo dice (`usuario 10`) y también `metadata.json`. El certificado de `--network proxy` se instala por usuario: hace falta en ese. Para volver al principal: `adb shell am switch-user 0`.
- **App:** lee package, versión y si es debuggable con `aapt2` (APK) o con el `bundletool` incluido (AAB). Avisa si no es debuggable: sin eso no se puede leer la base de Chucker.
- **Instalación:** solo si cambió. Compara el SHA-256 del archivo con el que instaló el runner y con el `lastUpdateTime` del dispositivo, así que detecta builds con el mismo `versionCode` y apps instaladas a mano. Un AAB pasa por `bundletool build-apks` una sola vez por dispositivo y firma; el set de APKs queda en caché, en `~/.testigo/cache/apks`, y al pasar de 2 GB se borran los que hace más que no se usan. Se instalan los módulos que Play entregaría al instalar; uno bajo demanda (`dist:on-demand`) no: para probarlo, usa un APK universal que lo incluya (`dist:fusing`). Si cambia la llave, o el idioma o la pantalla del dispositivo, el mismo AAB se vuelve a instalar. Si el dispositivo todavía está arrancando, espera hasta 3 minutos antes de instalar.
- **Firma de un AAB:** los APKs que genera `bundletool` se firman con `app.signing` o, sin eso, con la debug key de Android Studio (`~/.android/debug.keystore`). En una máquina que nunca compiló una app esa clave no existe: el runner lo dice antes de generar nada, y `testigo setup` la crea (o el comando `keytool` que muestra el mensaje).
- **Firma distinta:** desinstalar borra los datos de la app, así que pregunta antes. Con `--ci` no pregunta y termina con código 2.

### Antes y después de cada flow

Un emulador que se reinicia solo, una pantalla que se apaga o un Maestro que se cuelga hacen fallar un flow por culpa del entorno, y ese fallo se parece a un defecto de la app. Por eso, alrededor de cada flow `testigo` revisa el dispositivo:

- **Antes:** espera hasta 3 minutos a que Android termine de arrancar (`sys.boot_completed`) y a que resuelva la app (desde Android 7; en uno anterior basta con que el Package Manager la vea). Si en 15 segundos Android no encuentra qué pantalla de la app abrir, sigue y lo avisa. Enciende la pantalla si estaba apagada o con el salvapantallas puesto y descarta el bloqueo de deslizar. Un bloqueo con PIN, patrón o contraseña no se puede saltar: la corrida se detiene con código 2 y dice cómo quitarlo en el dispositivo de pruebas. Si el dispositivo no está listo a tiempo, la corrida también se detiene con código 2, y `summary.md` dice cuántas corridas no se ejecutaron.
- **Reinicio:** compara el `boot_id` del kernel entre flows. Si el dispositivo se reinició (o dejó de responder) durante un flow, o antes de empezarlo, el flow queda anotado (`device_note` en `metadata.json`, sección *Dispositivo* de `summary.md`), un fallo lleva «no lo tomes como un defecto de la app» al principio de su motivo, y el flow siguiente reinstala el driver de Maestro.
- **Pantalla apagada:** si un flow falla y al terminar la pantalla estaba apagada, queda anotado igual (`device_note`).
- **Desconexión:** si `adb` se corta a mitad de un flow y el flow falla, queda anotado como un reinicio (`device_note`). Si deja de contestar cuando el flow ya terminó, se pierde solo la evidencia que faltaba traer, y queda anotado (`video_note`, `logs_note` y `network_note` en `metadata.json`). Si no contesta antes de empezar un flow, la corrida se detiene con código 2. En los dos casos quedan los resultados de los flows que ya corrieron, con su `summary.md`.
- **Tiempo máximo:** cada flow tiene un tiempo máximo (`--flow-timeout`, 10 minutos por defecto). Pasado, el flow falla y el motivo dice en qué paso se quedó, con `${NOMBRE}` en lugar del valor de una variable, y `timeout.png` muestra la pantalla de ese momento. `testigo` le pide a Maestro que se cierre, para que suelte el dispositivo, y cierra también lo que haya lanzado. Si no se cierra en 10 segundos lo mata, y espera 22 antes del flow siguiente: Maestro da por ocupado el dispositivo durante 21 segundos, y en ese rato los flows fallan con `Device server died`. Lo mismo si la corrida anterior murió con su Maestro (`kill -9`, la terminal cerrada de golpe).
- **Maestro de una corrida anterior:** si `testigo` murió sin poder limpiar (`kill -9`), su Maestro sigue tocando el dispositivo. La corrida siguiente lo cierra antes de empezar, lo dice, y borra la carpeta temporal con lo que esa corrida no llegó a sanitizar y el video que dejó en el dispositivo. El de una corrida que sigue en marcha no se toca.
- **Logcat:** el buffer del dispositivo sube a 16 MiB mientras corre el flow y vuelve a su tamaño al terminar (cada buffer al suyo), para que una ráfaga de `adb shell input` no se coma líneas. Si la corrida se corta, los devuelve también: con Ctrl+C o si Maestro falla, al momento; si murió sin poder limpiar (`kill -9`), la corrida siguiente lo hace antes de empezar, junto con cerrar el `adb logcat` que quedó abierto. El de otra corrida en marcha sobre el mismo dispositivo no se toca, y los buffers los devuelve la última en salir. Solo se cierra el `adb -s <serial> logcat` que esa corrida lanzó, reconocido por cuándo arrancó y no solo por su pid, que el sistema reusa; y se borra el logcat crudo que esa corrida dejó en la carpeta temporal.

Fuera del proxy de [`--network proxy`](#red-sin-chucker), que vuelve a su valor, y de la barra «Ubicación del puntero», que se prende un momento al cerrar un video y queda como estaba, `testigo` no cambia ajustes del dispositivo (no activa «mantener pantalla encendida» ni toca el tiempo de apagado). Si un flow espera mucho sin tocar la pantalla, el equipo puede apagarla: súbele el tiempo con `adb shell settings put system screen_off_timeout 1800000` (30 minutos). `adb shell svc power stayon true` solo sirve mientras el equipo carga: conectado por wifi, o en un emulador que reporta que no está cargando, se apaga igual.

El runner guarda su estado en `~/.testigo/`: `installs.properties` (qué build instaló en cada dispositivo), `cache/` (los APKs que salen de un AAB) y `run/` (una anotación por cada captura de logcat y cada Maestro en curso, y un archivo `.lock` por dispositivo). Esos tres se pueden borrar sin problema cuando no hay una corrida: la siguiente reinstala. El resto de la carpeta no: ahí están también el propio CLI (`cli/`), el Java que descargó `testigo setup` (`jdk/`), el certificado de `--network proxy` (`proxy/`) y `env.sh`, que carga tu terminal.

`bundletool` no es una dependencia Maven: `./gradlew build` descarga una vez el jar oficial de GitHub, verifica su SHA-256 y lo deja en `.gradle/downloads/`. La distribución lo lleva en `tools/`, fuera del classpath, porque el jar trae su propia versión de Kotlin.

## Formato de los flows

Maestro exige la misma forma en cada archivo, también en los subflows que se llaman con `runFlow` o `retry`: la configuración con `appId`, una línea con `---` y debajo la lista de comandos, cada uno con su guion y sus opciones con más sangría. `tags` va con una lista (`tags: [smoke]`). Sin eso falla con `Config Section Required`, `Commands Section Required`, `Invalid Command Format` o `Incorrect Format` antes de ejecutar nada.

`testigo run` lo revisa antes de tocar el dispositivo o Maestro, en los mismos archivos que la política. Si un archivo no cumple, imprime cuál, la línea y qué corregir, con el `appId` del flow que lo llama, y termina con código 2, también con `--dry-run`. De los flows que `--tags` deja fuera revisa solo la configuración: si no se pueden leer sus tags, no se sabe si había que correrlos.

Por ejemplo:

```text
Formato de Maestro: 1 archivo que no acepta
  ✗ flows/subflows/login_flow.yaml  no empieza con la configuración (appId y ---), que Maestro exige en cada archivo, también en los subflows
    Agrega al inicio:
      appId: com.example.myapplication
      ---
```

`testigo doctor` lo marca con ✖ en Flows.

### Avisos de los flows

Maestro acepta sin decir nada algunas cosas que casi siempre son un error. No detienen la corrida: salen en «Avisos» del plan, en `testigo list` y en `testigo doctor`, con el archivo, la línea y qué hacer.

- Una variable sin valor (`${USER}` que no está en `.env.testigo`, en `--env` ni en un `env`): Maestro escribe `undefined`. `testigo` sigue las variables como Maestro, de cada flow a sus subflows. No avisa si la expresión ya cuenta con que falte (`${MODO || 'normal'}`) ni en una condición (`when: { true: ${MODO} }`).
- Un `env` en la configuración de un flow que gana al valor que le pasas.
- Un subflow con un `onFlowStart` que puede no cambiar nada en el dispositivo (un `assertVisible`, un comando `optional`, un `runFlow` con `when`): si pasa, Maestro se salta los demás comandos del subflow y sigue en verde. Ponlos debajo del `---`.
- Un `openLink` a una web con el valor de una variable: ese valor sale del dispositivo en el enlace.
- Dos flows con el mismo `name`: la carpeta del segundo en la evidencia lleva un número.
- Un `config.yaml` de Maestro con `flows`, `includeTags`, `excludeTags` o `executionOrder`: `testigo` no lo aplica.

## Política local-only

Antes de tocar el dispositivo o Maestro, `testigo run` revisa cada flow, sus subflows (`runFlow` y `retry` con `file`), sus scripts (`runScript`) y cada expresión `${…}`, también en los valores de `.env.testigo`, de `--env` y de las variables `MAESTRO_*` de tu terminal, porque Maestro los ejecuta. Si encuentra algo de esto, la corrida termina con código 3, también con `--dry-run`:

- comandos de IA (`assertWithAI`, `assertNoDefectsWithAI`, `extractTextWithAI`);
- `http` en JavaScript hacia un host que no sea localhost, o con una URL que no se puede verificar. El host va escrito en el script, en la llamada o en una `const`; lo que sigue a su primera `/` puede ser dinámico: `http.get('http://localhost:8080/pedidos/' + id)`;
- un flow web (`url` en la configuración): Maestro lo corre en un Chrome de tu máquina, no en el dispositivo;
- credenciales escritas en el YAML: valores fijos en `env` para claves como `PASSWORD` o `TOKEN`, también como respaldo (`${PASSWORD || '…'}`), texto fijo en un campo de contraseña, o tokens JWT;
- lo que no se puede revisar: una ruta dinámica, un archivo que no existe, un YAML inválido o con un salto de línea invisible (U+2028), o un script que no se entiende o que llega a `http` por otro camino (`globalThis[…]`, `constructor`, `eval`, `load`).

**Si algo se le escapa.** Maestro corre además con un proxy local en el que no escucha nadie (`127.0.0.1:9`): lo que un flow pida por HTTP o HTTPS a otra máquina falla ahí, sin salir. `localhost` sigue funcionando. No toca la red de la app ni la del dispositivo.

**Lo que no cubre.** La revisión evita descuidos; no es un aislamiento contra código escrito para esquivarla. Tampoco mira lo que hacen la app y el navegador: la red de la propia app sigue igual, y un `openLink` a una web abre esa web, con lo que lleve el enlace.

Solo usan internet `install.sh`, para bajar `testigo` de sus releases en GitHub, y [`testigo setup`](#testigo-setup), para descargar herramientas de sus sitios oficiales después de tu confirmación. Ninguno envía nada de tus apps, tus flows ni tu evidencia. `testigo init` y el resto no se conectan a nada.

Cada proceso de Maestro se lanza con `MAESTRO_CLI_NO_ANALYTICS=1`, `MAESTRO_DISABLE_UPDATE_CHECK=true`, `MAESTRO_API_URL` y `MAESTRO_CLOUD_API_URL` en `http://127.0.0.1:9`, y `MAESTRO_CLI_ANALYSIS_NOTIFICATION_DISABLED=true`, con el proxy cerrado al final de `MAESTRO_OPTS` y, si hace falta, de `_JAVA_OPTIONS` y `JAVA_TOOL_OPTIONS` (lo que ya tenías ahí se conserva), y sin `MAESTRO_CLI_AI_*` ni `MAESTRO_CLOUD_API_KEY`. Solo se ejecutan `maestro test` y `maestro --version`.

## Instalación

**Requisitos.** `bundletool` va incluido en el runner; lo demás lo instala [`testigo setup`](#testigo-setup), o tú a mano:

| Herramienta | Para qué | A mano |
| --- | --- | --- |
| Java 17 o más | El runner, Maestro y bundletool | Cualquier JDK 17+ (Temurin, Corretto o el `jbr` de Android Studio). `bin/testigo` lo encuentra aunque no haya `JAVA_HOME`. |
| Maestro | Ejecutar los flows | `export MAESTRO_VERSION=<la del equipo>; curl -Ls "https://get.maestro.mobile.dev" \| bash`, y `~/.maestro/bin` en el PATH. |
| Android SDK Platform-Tools | `adb`: instalar, logcat, `run-as` | SDK Manager de Android Studio. `ANDROID_HOME` apuntando al SDK si no está en la carpeta por defecto. |
| Android SDK Build-Tools | `aapt2`: leer el APK; generar APKs desde un AAB | SDK Manager de Android Studio. |
| Dispositivo o emulador | Donde corren los flows | Un teléfono con *Depuración USB* o un emulador con imagen Google APIs. |
| La app | Lo que se prueba | Un APK o AAB de cualquier build type, de preferencia debuggable; para la red, con Chucker. Ver [Requisitos de la app](../README.md#requisitos-de-la-app). |

**Variables de entorno.** Ninguna es obligatoria. Las que lee `testigo`:

| Variable | Para qué |
| --- | --- |
| `JAVA_HOME` | El Java con el que corre, si es 17 o más |
| `ANDROID_HOME`, `ANDROID_SDK_ROOT` | El Android SDK, en ese orden. Si no hay ninguna, la carpeta por defecto de Android Studio |
| `ANDROID_SDK_HOME` | La carpeta que contiene `.android/`, con la debug key, si no es la de tu usuario |
| `MAESTRO_DIR` | La carpeta de Maestro, si no es `~/.maestro` |
| `TESTIGO_HOME` | La carpeta de `testigo`, si no es `~/.testigo`. La que usaste al instalar se recuerda; `install.sh`, por el enlace de `~/.local/bin`: si también cambiaste `TESTIGO_BIN_DIR`, repítela |
| `CLAUDE_CONFIG_DIR` | La carpeta de Claude Code donde `setup` copia la skill, si no es `~/.claude` |
| `ZDOTDIR`, `XDG_CONFIG_HOME` | Dónde está la configuración de zsh y de fish, si no es tu carpeta de usuario y `~/.config` |
| `TESTIGO_BUNDLETOOL` | Otro jar de `bundletool`, en lugar del incluido |
| `JAVA_OPTS`, `TESTIGO_OPTS` | Opciones de la JVM para `testigo` |
| `NO_COLOR` | Sin colores |

**Con `install.sh`.** En macOS y Linux, una línea instala la última versión publicada:

```bash
curl -fsSL https://raw.githubusercontent.com/Hacybeyker/testigo/HEAD/install.sh | bash
curl -fsSL https://raw.githubusercontent.com/Hacybeyker/testigo/HEAD/install.sh | TESTIGO_VERSION=0.2.0 bash   # una versión en particular
~/.local/bin/testigo setup                                  # prepara la máquina y deja testigo en el PATH
```

Baja de los releases de GitHub el `.tar.gz` (o el `.zip`, si falta `tar`) y su `.sha256`, por HTTPS, y verifica el SHA-256 antes de instalar. Deja la versión en `~/.testigo/cli/<versión>`, apunta `~/.testigo/cli/current` a ella y crea el enlace `~/.local/bin/testigo`; si ya hay un `testigo` ahí que no es suyo, no lo pisa. No usa sudo ni edita el perfil de la terminal. Variables: `TESTIGO_VERSION`, `TESTIGO_ARCHIVE` (un archivo local con su `.sha256` al lado, sin descargar), `TESTIGO_HOME` (en lugar de `~/.testigo`) y `TESTIGO_BIN_DIR` (en lugar de `~/.local/bin`). `sh install.sh --help` las explica. Si la versión ya está instalada, no la descarga: solo la activa. Termina con código 1 si no puede descargar, si el SHA-256 no coincide, si la versión no existe o si en `~/.testigo/cli` hay una carpeta con ese nombre que no es de testigo, y con 2 si falta una herramienta (`curl`, `tar` o `unzip`), si una variable tiene un valor inválido o si el sistema no es macOS ni Linux.

Cada versión lleva `bin/`, `lib/`, `tools/` (bundletool), el README, el `CHANGELOG.md`, `LICENSE` y `NOTICE`, `docs/` con esta guía, la [guía paso a paso](GUIA.md) y la de [flows con IA](FLOWS-CON-IA.md), `skills/` con la skill de Claude Code para escribir flows (`testigo setup` ofrece copiarla), `THIRD_PARTY_NOTICES.md` y `licenses/`. Los releases traen el mismo contenido en `.zip` y en `.tar.gz`, el `.sha256` de cada uno y `SHA256SUMS`.

**A mano.** Se descomprime el archivo donde se quiera y se ejecuta su `bin/testigo setup`:

```bash
shasum -a 256 -c testigo-0.5.0.zip.sha256              # verifica que el zip llegó entero
unzip testigo-0.5.0.zip -d ~/herramientas
~/herramientas/testigo-0.5.0/bin/testigo setup         # prepara la máquina y deja testigo en el PATH
```

En Windows (todavía sin probar) se descomprime igual, se agrega `testigo-0.5.0\bin` al PATH y el comando es `testigo` (`bin\testigo.bat`).

**Actualizar.** Con `install.sh`, la misma línea: deja la versión nueva al lado de la anterior, mueve `cli/current` y borra las más viejas, así que quedan la activa y la anterior. La terminal ya apunta a `cli/current`, y si `testigo` es el de esta instalación y `~/.testigo/env.sh` ya usa `cli/current`, el instalador termina con «Listo: tu terminal ya usa esta versión». Si otro `testigo` va antes en el PATH (un zip a mano, o la carpeta de una versión que puso un setup anterior a la 0.3.0), lo avisa y pide `testigo setup` con la ruta completa. Para volver a la anterior, `TESTIGO_VERSION=<versión>`: no la descarga otra vez, porque sigue en la máquina (con una copia de `install.sh`, funciona sin red). Una instalación a mano se actualiza borrando su carpeta y descomprimiendo el archivo nuevo en el mismo lugar; con otra carpeta, su `bin/testigo setup` actualiza el PATH. El estado del runner, el Java descargado y la configuración de la terminal viven aparte, en `~/.testigo/`, y no cambian. Detalle en la [guía](GUIA.md#actualizar-el-cli).

**Desinstalar.** `curl -fsSL https://raw.githubusercontent.com/Hacybeyker/testigo/HEAD/install.sh | bash -s -- --uninstall` (o `sh install.sh --uninstall`) quita las versiones de `~/.testigo/cli` y el enlace, si es suyo; lo que no es de testigo queda, y lo dice. No toca Java, Maestro, el Android SDK, las suites ni `~/.testigo/env.sh`.

[`testigo doctor`](#testigo-doctor) revisa todo lo de la tabla, el dispositivo, `run-as` y la base de Chucker.

## Desarrollo

### Compilar y probar

```bash
./gradlew build          # compila, corre los tests y deja en build/distributions/ el .zip y el .tar.gz, sus .sha256 y SHA256SUMS
./gradlew installDist    # deja el CLI en build/install/testigo/bin/testigo, sin archivos
sh scripts/test-install.sh build/distributions   # prueba install.sh con ese build en una carpeta temporal

# Atajo contra la suite de ejemplo, sin instalar:
./gradlew run --args="run --dry-run --profile evidencia --tags smoke"
```

Antes de compilar, `./scripts/check-env.sh` revisa que la máquina tenga Java, Maestro y el Android SDK.

**CI.** En cada push a `master` y en cada pull request, [`.github/workflows/ci.yml`](https://github.com/Hacybeyker/testigo/blob/master/.github/workflows/ci.yml) compila y corre los tests, revisa los scripts con ShellCheck (también que ninguna `$VAR` quede pegada a una letra no ASCII, que el bash 3.2 de macOS lee mal) y corre `scripts/test-java-check.sh` y `scripts/test-install.sh` con el build en Linux x64 (con Java 17) y arm64, en Alpine y en macOS Apple Silicon e Intel. En un push a `master` también corre la línea de instalación del README, que desde ese momento usa ese `install.sh` con el último release publicado. Cada action está fijada por el SHA de su commit; Dependabot propone las actualizaciones una vez por semana. Lo que Dependabot no ve (el Java que descarga `testigo setup`, Maestro, las command-line tools y bundletool) lo compara cada lunes [`pins.yml`](https://github.com/Hacybeyker/testigo/blob/master/.github/workflows/pins.yml) con `scripts/check-pins.sh`: falla si Java quedó atrás y avisa de lo demás.

**Versión.** Está en un solo lugar: `version` de `build.gradle.kts`. La tarea `generateBuildInfo` la escribe en `build/generated/` como una constante que leen `testigo --version`, `metadata.json` y el HAR, y los archivos de la distribución toman su nombre. Entre un release y el siguiente lleva `-dev` (por ejemplo `0.5.0-dev`); para lanzar una versión se le quita el sufijo y su sección `Sin publicar` del `CHANGELOG.md` pasa a llevar el número y la fecha.

**Publicar.** Con esos dos cambios en un commit de `master`, se sube su tag: `git tag -a v<versión> -m "testigo <versión>" && git push origin v<versión>`. [`.github/workflows/release.yml`](https://github.com/Hacybeyker/testigo/blob/master/.github/workflows/release.yml) revisa que el tag coincida con `version`, que su commit esté en `master` y que el `CHANGELOG.md` tenga la sección `## <versión> - <fecha>`; compila sin caché, genera la attestation de los archivos y de `install.sh`, y prueba `install.sh` y el arranque en Linux x64 y arm64 y macOS Apple Silicon e Intel. Recién entonces publica el release con el `.zip`, el `.tar.gz`, sus `.sha256`, `SHA256SUMS`, `install.sh` y, como notas, esa sección del CHANGELOG. Si algo falla antes de publicar, no queda nada publicado:

- **Falló por algo pasajero** (la red, un macOS que no llegó): vuelve a correr solo los jobs que fallaron, con *Re-run failed jobs* o `gh run rerun <id> --failed`. Todavía no hay release, y el tag sirve.
- **Falló por el código:** el tag apunta a un commit que no sirve. Bórralo (`git push origin :v<versión>` y `git tag -d v<versión>`), corrige en `master` y créalo de nuevo en el commit nuevo.
- **Falló al final, en «Instalar lo publicado»:** el release ya está publicado y no se puede cambiar. Si el problema es del release, saca otra versión; no borres esta, porque alguien pudo instalarla. Si urge que la línea del README deje de darla, márcala como pre-release: `gh release edit v<versión> --prerelease --latest=false`.

Un tag con sufijo (`v0.5.0-rc.1`) sale como pre-release y no cambia la versión que instala `curl … | bash` por defecto. Al final, el workflow instala la versión publicada con `curl … | bash` en Linux y macOS y verifica su attestation, como lo haría alguien del equipo: `gh attestation verify testigo-<versión>.tar.gz -R Hacybeyker/testigo`.

En IntelliJ IDEA: **File > Open** sobre esta carpeta, un **Gradle JVM** 17 o superior en **Settings > Build Tools > Gradle**, y la configuración incluida **testigo run --dry-run (demo)**. Hasta el primer `./gradlew build`, el IDE marca `GENERATED_VERSION` como desconocida: la genera ese build.

### Estructura

```
src/main/kotlin/testigo/
├── Main.kt     la entrada; al lado, ExitCode.kt (códigos de salida) y BuildInfo.kt (la versión)
├── cli/        comandos (Clikt), modo interactivo (Mordant), render del plan y comando equivalente
├── config/     testigo.yaml, perfiles, precedencia, plan de la corrida y edición que conserva comentarios
├── maestro/    flows: descubrimiento, headers, un maestro test por flow y los pasos de `commands.json`
├── policy/     política local-only y forma de Maestro: lint de flows y entorno de Maestro
├── preflight/  dispositivo, app e instalación antes de los flows
├── doctor/     testigo doctor: Java, herramientas, dispositivo, run-as y la base de Chucker
├── setup/      testigo setup: revisión de la máquina, descargas verificadas, instaladores y entorno de la terminal
├── scaffold/   testigo init: los archivos de una suite nueva
├── video/      screenrecord por segmentos y la copia del flow que avisa cuándo grabar
├── logs/       logcat de la app (buffer grande, que se devuelve aunque la corrida se corte, y cierre de capturas viejas) y crashes
├── network/    Chucker o proxy/ → texto, HAR 1.2, resumen por endpoint, alertas y llamadas por paso
├── redact/     presets, sanitización y leak scan
├── report/     reporte de Maestro autocontenido, git, summary.md, metadata.json y junit.xml
├── android/    adb, SDK, elección de dispositivo, acceso a los archivos de la app (run-as o root) y el guardián del dispositivo (listo, pantalla, reinicios), y la captura
├── process/    ejecución de herramientas externas con timeout y limpieza si la corrida se corta
├── artifact/   APK o AAB: lectura del manifest, bundletool, caché e instalación
└── util/
gradle/start-scripts/  búsqueda de Java ≥ 17 (y descarga con testigo setup) que se agrega a bin/testigo; revisión en bin/testigo.bat
docs/GUIA.md           la guía paso a paso; va en cada versión
docs/USO.md            esta guía; va en cada versión
docs/FLOWS-CON-IA.md   cómo usar la skill de Claude Code; va en cada versión
skills/testigo-flows/  la skill de Claude Code para escribir flows; va en cada versión
CHANGELOG.md           qué trae cada versión; va en cada versión
LICENSE y NOTICE       la licencia del proyecto (Apache 2.0); van en cada versión
THIRD_PARTY_NOTICES.md licencias de las dependencias; va en cada versión con licenses/
scripts/check-env.sh   verifica que la máquina tenga todo lo necesario
scripts/test-install.sh prueba install.sh con un build o un release (lo usa la CI)
scripts/test-java-check.sh prueba cómo bin/testigo busca Java (lo usa la CI)
install.sh             el instalador de una línea: curl … | bash
scripts/check-pins.sh  compara lo que testigo descarga con lo último publicado (lo usa pins.yml, cada lunes)
.github/               la CI (build, ShellCheck e install.sh en Linux y macOS), los releases, las versiones fijadas y Dependabot
examples/demo-suite/   suite de ejemplo para probar el CLI
```

### Versiones

| Dependencia | Versión |
| --- | --- |
| Kotlin | 2.5.0 |
| Gradle (wrapper) | 9.9.4, por seguridad: Kotlin 2.5.0 soporta oficialmente hasta 9.8.1, que tiene fallos críticos ya corregidos en 9.9.4 |
| Clikt | 5.2.1 |
| Mordant | 3.1.1, la misma que trae Clikt |
| kaml | 0.104.0 |
| kotlinx.serialization | 1.13.0 |
| JUnit | 6.1.3 |
| bundletool | 1.18.3, jar oficial de GitHub verificado por SHA-256 |
| sqlite-jdbc | 3.55.0.0 |

Están en `gradle/libs.versions.toml`.
