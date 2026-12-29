# Changelog

Los cambios importantes de `testigo`, de la versión más nueva a la más vieja. El formato sigue [Keep a Changelog](https://keepachangelog.com/es-ES/1.1.0/) y las versiones, [Semantic Versioning](https://semver.org/lang/es/).

## 0.6.0 - 2026-12-29

Para actualizar desde 0.5.0: la misma línea de `install.sh` y, para el autocompletado, `testigo setup` una vez. Los comandos, los flags, las claves de `testigo.yaml` y los códigos de salida que ya existían no cambian, y `metadata.json` solo suma campos. Si usas `testigo` en un script, mira estos casos:

- Un flow falla (código 1) si la app deja de responder, aunque Maestro haya pasado.
- `testigo run` termina con código 2 si Maestro no va a aceptar un flow, si otra corrida usa ese dispositivo o si falta espacio, y con 3 si un flow tiene `url`.
- La carpeta de un flow con tildes cambia de nombre (`Iniciar_sesion/`), y con ella su `name` en `metadata.json`.
- `testigo setup` instala Maestro 2.14.0 si tu suite no fija otra versión, y con `--yes` descarga Java sin preguntar.

### Agregado

- La red sin Chucker: con `--network proxy`, o `network.capture: proxy` en `testigo.yaml`, `testigo` lee las llamadas él mismo, con un proxy local, y la app no necesita ninguna librería. En un emulador con `adb root` sirve cualquier build; en un teléfono, el build de debug tiene que aceptar certificados del usuario. Lo que no se pudo leer, por ejemplo por certificate pinning, queda dicho con su motivo. `testigo init` lo ofrece si el build no trae Chucker, y `testigo doctor` dice qué falta.
- Si un flow supera el tiempo máximo, `timeout.png` muestra la pantalla de ese momento, en cualquier perfil. Antes, sin video, no quedaba ninguna imagen. En `metadata.json` es `timeout_screenshot`.
- En `network.txt`, cada llamada que falló termina con un `curl` listo para pegar en la terminal, con su método, headers y body. Con `--redact` sale enmascarado.
- Las llamadas de GraphQL llevan el nombre de su operación en `network.txt`, las alertas y el resumen, y una respuesta con `errors` cuenta como error aunque su status sea 200.
- `network.har` trae las cookies, la IP del servidor, el tamaño descomprimido de cada respuesta y las que salieron de la caché.
- Cuando el leak scan encuentra algo (código 4), la consola y `summary.md` dicen la línea exacta de `redact` que falta en `testigo.yaml`. Si `redact` ya lo cubría y no lo reconoció ahí, la consola lo dice en vez de mandarte a cambiar la configuración.
- Modo interactivo: con una suite larga, la lista de flows muestra los que entran en la pantalla y sigue al cursor. La tecla `a` marca todos o ninguno, también los que deja una búsqueda: así se elige un tag en cuatro teclas.
- `--env-file` acepta un pipe: `--env-file <(comando)` pasa las claves de un gestor sin dejarlas en un archivo.
- El plan y `testigo doctor` avisan si en `.env.testigo` una comilla no cierra (queda en el valor) o una variable está repetida.
- `testigo run` y `testigo doctor` usan el dispositivo de `ANDROID_SERIAL` si no pasas `--device`. El plan dice de dónde salió y el comando equivalente lo incluye.
- `--dry-run` termina con «Así no correría» y el motivo si algo impide la corrida: ningún flow coincide, la app no existe o no se puede escribir en la carpeta de evidencia. El código de salida no cambia.
- Si ningún flow tiene un tag de `--tags`, `run` y `list` lo avisan y dicen qué tags hay en la suite.
- `--no-keep-raw`, para una corrida que no conserve los datos crudos aunque `evidence.keep_raw` diga que sí.
- El plan avisa de un flag sin efecto: `--video-bitrate` en una corrida sin video o `--network-format` en una sin red.
- Autocompletado con Tab en zsh y bash: comandos, opciones, valores y archivos. Lo carga el `env.sh` de `testigo setup`. Si ya usabas `testigo`, ejecuta `testigo setup` una vez para activarlo: hasta entonces, `testigo doctor` avisa que tu terminal está desactualizada.
- `testigo setup` encuentra también el Java de Homebrew, SDKMAN, IntelliJ y JetBrains Toolbox.
- `testigo doctor` avisa si el entorno que dejó `testigo setup` quedó viejo o si tu perfil no lo carga.
- `install.sh` dice de qué versión a cuál pasaste y la línea para volver.
- La guía explica cómo correr `testigo` desde un `cron`, por `ssh` o en un servidor de CI.
- **ANR:** si la app deja de responder, el flow falla aunque Maestro haya pasado. El motivo dice por qué lo decidió Android, `anr.txt` trae su mensaje y `metadata.json` suma `anr`. Antes no se veía en ninguna parte.
- Si un flow falla y la app se cerró sin un crash (`System.exit`, una señal del sistema o la falta de memoria), el motivo lo dice, desde Android 11.
- `testigo run` y `testigo doctor` avisan si al dispositivo le quedan menos de 500 MB, si apaga la pantalla en menos de un minuto o si su Android es menor a 7, el mínimo de Maestro.
- Si un flow falla y la pantalla estaba apagada al terminar, `device_note` y el motivo lo dicen: antes parecía un defecto de la app.
- **Otro usuario de Android:** si en pantalla está un usuario que no es el principal, `testigo` instala, filtra los logs y lee la base de Chucker en ese usuario, que es donde Maestro abre la app. Antes el flow fallaba, o pasaba con `logcat.txt` vacío. `metadata.json` suma `device.user`.
- Si Android no encuentra qué pantalla de la app abrir, `testigo` lo avisa tras la espera de 15 segundos, que antes era callada.
- Avisos de lo que Maestro acepta sin decir nada, con archivo, línea y qué hacer: una variable sin valor (Maestro escribe `undefined`), un `env` del flow que gana a `--env`, un subflow que se puede saltar sus comandos, un `openLink` a una web con el valor de una variable, dos flows con el mismo `name` y un `config.yaml` de Maestro que `testigo` no aplica. Salen en el plan, en `testigo list` y en `testigo doctor`, y no detienen la corrida.
- `testigo doctor` avisa si el `appId` de un flow no es el del build.
- Si no existe `flows/` pero sí `.maestro/`, el mensaje dice cómo usar esa carpeta.
- Con `--redact`, el leak scan avisa también de lo que parece un dato y no es seguro (`password Secreta1`, un base64 con una contraseña, una tarjeta escrita `4111_1111_…`). La consola y `summary.md` lo listan como «dato posible», con archivo y línea, para que lo mires antes de compartir. En `metadata.json` es `possible_leaks`. No cambia el código de salida ni el estado de la evidencia.
- Los presets de `--redact` traen claves en español y portugués: `clave`, `contraseña`, `senha`, `correo`, `telefono`, `celular`, `documento`, `cedula`, `ruc`, `rut`, `cuit`, `cpf`, `curp`, `direccion`, `nombres`, `numeroTarjeta`, `codigoSeguridad`, `cci`, `cbu`, `clabe` y parecidas. También valen con algo delante: `userPassword`, `X-Access-Token`, `login_token`.
- `--redact` reconoce por su forma las credenciales de servicios conocidos (Google, AWS, GitHub, Stripe, Slack y otros), el `usuario:clave@` de una URL, un bearer corto, un JWT cortado o cifrado, la CURP y, si su dígito verificador es correcto, el RUT, el CPF, el CNPJ, el CUIT y el IBAN. También las tarjetas de marcas de la región.
- `testigo run` revisa antes de instalar la app que Maestro arranque y que haya espacio, en el disco de la evidencia y en el de la carpeta temporal: con menos de 50 MB no corre (código 2) y con menos de 500 avisa. También se revisa antes de cada flow.
- Aviso cuando la evidencia va a una carpeta que se sincroniza con internet (iCloud, Google Drive, OneDrive, Dropbox).
- Al cortar la corrida (Ctrl+C, un `kill`, CI al cancelar) quedan la tabla, `summary.md`, `metadata.json` y `junit.xml` de lo que ya corrió. Del flow que estaba en marcha se guarda lo que haya, sanitizado con `--redact`, y sale como «quedó a medias» (`interrupted` en `metadata.json`). Los códigos de salida son los de antes.

### Cambiado

- Los errores de uso y `--help` salen enteros en español: `Error: no existe la opción --recrod. ¿Querías escribir --record?`. El encabezado de la ayuda ahora es `Uso:`; `Error:` y los códigos de salida son los mismos.
- El plan y el comando equivalente muestran las rutas de las carpetas de al lado como `../MiApp/app.apk`, no completas: el comando sirve en otra máquina.
- Lo que respondes en el modo interactivo sale en el plan como `[elegido]`, no como `[flag]`.
- Fuera de una suite, `testigo list` y `testigo run` dicen que no encontraron `testigo.yaml` y cómo seguir, antes de preguntar nada. `testigo doctor` ya no dice «Listo para testigo run».
- La consola y `summary.md` muestran el `name` del flow como está escrito (`Iniciar sesión`). El de la carpeta queda para las rutas, `metadata.json` y `junit.xml`.
- La carpeta de un flow pierde las tildes, no las letras: `Iniciar sesión` deja la evidencia en `Iniciar_sesion/`, no en `Iniciar_sesi_n/`. Ese nombre también es el `name` de `metadata.json`.
- `testigo setup --yes` descarga Java sin preguntar, también sin una terminal: es lo que decía su ayuda. Antes, en un script, terminaba con código 2.
- El Java que descarga `testigo setup` es Eclipse Temurin 21.0.13.1.
- `install.sh` se niega a correr con `sudo` sobre tu carpeta personal, porque quedaría de root. Si ya te pasó, muestra el comando que lo arregla.
- `install.sh --uninstall` nombra solo lo que de verdad queda de `testigo setup`, con el comando exacto para quitar cada cosa.
- La caché de APKs generados desde AAB tiene un límite de 2 GB: al pasarlo se borran los que hace más que no se usan. `testigo doctor` dice cuánto ocupa.
- Un dispositivo que se está conectando ya no corta la corrida: `testigo` lo espera 5 segundos. Si ninguno está listo, los nombra a todos con lo que le falta a cada uno, también en modo recovery, sideload o bootloader.
- Si `adb` se cuelga, el mensaje dice cómo reiniciar su servidor.
- `testigo setup` instala Maestro 2.14.0, e `init` la escribe si no encuentra otra instalada. Las suites que ya fijan su versión siguen con ella. Al cambiar a 2.14.0, revisa los `scrollUntilVisible` con un `speed` mayor que 100: ahora el paso falla.
- `testigo run` termina con código 2, y dice la línea y cómo corregirla, si Maestro no va a aceptar un flow: un comando sin su guion, una opción con la misma sangría que su comando (`- tapOn:` y debajo `id:`), un comando con `:` y nada después, o `name` y `tags` mal escritos. Antes pasaba la revisión y, con `tags: smoke` en vez de `tags: [smoke]`, `--tags smoke` dejaba ese flow fuera y la corrida quedaba en verde.
- Cada violación de la política dice cómo seguir: con qué reemplazar un comando de IA o un `fetch`, desde dónde se busca la ruta de un `runFlow` que no existe, o qué escribir en lugar de una ruta dinámica.
- `network-steps.txt` nombra cada paso como en el YAML (`doubleTapOn`, `copyTextFrom`, `inputRandomEmail`) y distingue el paso opcional que falló y el que se saltó.
- «YAML inválido» dice qué está mal y cómo se corrige: un `${…}` sin comillas, una clave repetida, un tabulador, algo sin cerrar.
- La revisión de los scripts acepta más código correcto: `http.get('http://localhost:8080/pedidos/' + id)`, la misma URL en una plantilla o armada con una `const BASE`, un método propio llamado `load`, los campos privados (`#total`) y `n --> 0`. El host tiene que seguir escrito en el script y ser `localhost`.
- En `summary.md`, con `--repeat`, una corrida se escribe `login (ronda 2)` y no `login #2`: en GitHub, `#2` enlazaba el issue o el PR 2 del repo donde se pegaba. `junit.xml` y la consola siguen igual.
- Con `--redact`, una variable de menos de 6 caracteres se enmascara solo si va suelta. Antes, `CVV=123` cambiaba la hora y cualquier número que lo tuviera dentro, y `PAIS=per` borraba parte de `superior`. Una más larga se encuentra también con otras mayúsculas y, si es un número, escrita en grupos (`987 654 321`).
- Mientras espera a que el dispositivo esté listo antes de un flow, `testigo run` lo dice, con el motivo. Podían pasar 3 minutos sin una línea.
- El `.gitignore` de la evidencia va ahora también dentro de la carpeta de cada corrida. El de la carpeta de evidencia solo se escribe si la crea `testigo`.

### Corregido

- `network.har` lleva la URL codificada, como la mandó la app. Chucker la guarda decodificada y así pasaba al HAR: con un espacio, una tilde, un `+` o un `%`, al repetir la llamada desde Charles o Proxyman salía otra. Los parámetros de `queryString` tampoco cambian ya un `+` por un espacio.
- Una llamada que seguía en curso cuando terminó el flow sale como `sin terminar` y ya no cuenta como error. Antes se confundía con una que falló sin respuesta. En `metadata.json` y `network-summary.json` es `pending`.
- No se pierden llamadas de Chucker: las que respondió la caché de OkHttp, o un interceptor de mocks, se guardan con otra hora y quedaban fuera del flow sin aviso. Las de la caché salen marcadas y no cuentan como otra llamada lenta.
- Un body que Chucker cortó o no guardó ya no parece completo ni «(vacío)»: `network.txt`, el `curl` y `network.har` dicen cuánto falta. Y una respuesta que se cortó a la mitad es una alerta, aunque su status sea 200.
- Una llamada que la app canceló, por ejemplo al salir de una pantalla, sale como `cancelada por la app` y ya no cuenta como error.
- Si la app escribe en la base de Chucker mientras se copia, la copia dañada se descarta y se hace otra. Antes el flow podía quedar sin red o con llamadas repetidas. Y si al terminar hay una llamada en curso, se espera hasta 2 segundos.
- `network.hosts` acepta una URL, un puerto o `*.dominio.com`, y si ninguna llamada fue a esos dominios lo dice, con los que usó la app. Antes el resumen decía «0 con error» sin haber mirado ninguna.
- Las horas de `network.txt` van en la zona del dispositivo, como las de `logcat.txt`.
- Un body con una foto o un PDF ya no convierte `network.txt` en un archivo binario: del formulario quedan los campos de texto.
- Con Chucker 3.x, los bodies binarios salían como «(vacío)».
- El `curl` avisa qué headers ocultó la app con `redactHeaders`.
- La guía recomienda Chucker 4.4.0: la 4.3.1 no compila con JDK 17.
- Con `--redact`, la consola y `summary.md` dicen cuántas imágenes y videos quedaron sin enmascarar. Antes la evidencia salía como sanitizada sin mencionarlos.
- Modo interactivo: en una terminal angosta, cada tecla ya no deja una copia del título en la pantalla.
- En una terminal que no deja leer tecla por tecla (un contenedor de solo lectura), `testigo run`, `init` y `setup` lo dicen y siguen sin preguntar. Antes `init` terminaba con un stacktrace.
- Una carpeta de evidencia donde no se puede escribir se avisa antes de instalar la app, con código 2, no después.
- El plan ya no muestra dos veces una variable de `.env.testigo` que `--env` reemplaza, y dice cuál gana.
- `testigo list --tags ""` avisa que no filtra, igual que `testigo run`.
- Si el propio `testigo` falla por la JVM (sin memoria, una librería que no carga), termina con código 2. Antes salía con 1, que significa «un flow falló».
- `--save` conserva el comentario de un valor sin comillas que tiene una coma y un apóstrofo, y el final de cada línea en un `testigo.yaml` que mezcla los de Windows y Unix.
- En un Linux sin locale (un `cron`, un contenedor, un servidor de CI), `testigo` ya funciona si tu carpeta personal o la suite tienen un acento en la ruta, y Maestro recibe bien los valores con acentos de `.env.testigo`.
- La licencia del Android SDK la sigues aceptando tú con las command-line tools más nuevas de Google, que la dan por aceptada sin mostrarla. `testigo setup` pregunta antes; con `--yes`, no instala el SDK y dice qué hacer. Tampoco manda datos de uso a Google.
- Una red que deja de responder ya no deja esperando para siempre a `install.sh` ni a `testigo setup`. `testigo setup` reintenta además un corte, como ya hacía `install.sh`.
- Si una descarga falla, el error dice el motivo: no queda espacio, `curl` no reconoce el certificado (el proxy de una empresa) o la red. Antes siempre culpaba a la conexión.
- `testigo setup` y `testigo doctor` comprueban que Maestro, `adb` y `aapt2` arranquen, y dicen por qué no. Antes bastaba con que el archivo estuviera, y el error salía en `testigo run`. Si el Maestro dañado es el de `testigo setup`, ofrece reinstalarlo.
- En Linux ARM, `testigo setup` ya no descarga el `adb` y el `aapt2` de Google, que ahí no arrancan: usa los de tu distribución y dice cómo instalarlos.
- `testigo setup` configura la terminal que usas aunque falte la variable `SHELL`, no toca `~/.profile` si tu terminal no lo lee (tcsh, nu, PowerShell) y no pide agregar `testigo` al PATH si ya está por `~/.local/bin`.
- Si `HOME` no es la carpeta personal del sistema (pasa en contenedores), `testigo` usa siempre `HOME`: antes no veía el Maestro ni el SDK instalados ahí.
- `sdkmanager` usa tu proxy también si lo defines en minúsculas (`https_proxy`).
- `install.sh` repara una versión con un archivo cortado o que falta. Antes la daba por buena y fallaba después, en `testigo run`.
- Varios `install.sh` a la vez en la misma máquina ya no se estorban, y un disco que no deja ejecutar programas o una carpeta de otro usuario tienen un mensaje claro.
- Si no se puede crear la debug key, `testigo setup` muestra el error completo de `keytool`.
- El comando de las notas del release para verificar los archivos ya no da error si no los bajaste todos.
- Los comandos que `testigo` muestra para copiar llevan comillas cuando el serial las necesita, como el de la depuración inalámbrica con espacios y paréntesis.
- En Android 10 y 11, `logcat.txt` quedaba solo con un error (`Unknown option '--uid=…'`) y nadie avisaba. El filtro por app se usa desde Android 12, que es donde existe; antes se guarda el logcat completo.
- Si `adb` o `logcat` se cortan a mitad de un flow, `logs_note` lo dice: antes `logcat.txt` quedaba cortado sin aviso. Si el flow falló porque `adb` perdió el dispositivo, `device_note` y el motivo lo aclaran.
- Un crash en un proceso de la app con otro nombre (`android:process="com.otro"`) ahora hace fallar el flow, desde Android 12.
- El resumen de un crash dice su causa: la excepción de un build ofuscado, el último `Caused by` cuando Android no lo repite (Android 17) y el `Abort message` de uno nativo. Antes podía quedar en «la app se cerró inesperadamente».
- Con un `app.apk.idsig` viejo al lado del APK, `testigo` decía que la instalación había fallado cuando la app sí quedaba instalada.
- Sin espacio en el dispositivo, Android 15 a veces responde solo con su error interno: ahora también sale qué hacer.
- Dos corridas que instalan a la vez, en dispositivos distintos, ya no se borran lo anotado: una de las dos reinstalaba la app sin necesidad.
- Si el dispositivo no contesta qué tiene instalado, el error dice eso y no «no aparece».
- En Android 7.0, los buffers de logcat vuelven a su tamaño al terminar, y si `adb` no contesta al agrandarlos, queda anotado.
- `report.html` muestra con bordes la tabla de `properties` de un flow y marca en rojo el recuadro de los que fallaron, como el reporte de Maestro.
- La skill `testigo-flows`: `css` no sirve en Android, tampoco en un WebView, y ya no lo da por bueno. El ejemplo de `runFlow` con `env` no era YAML válido, y el de `env` en la configuración ganaba a `--env` en vez de ser un valor por defecto. La receta que cuenta los ids por módulo encuentra también los `include(` de varias líneas. `mapa.py` lee un mapa con BOM o que no es UTF-8, `pantalla.py` dice que falta `adb`, y `validar.py`, que falta `maestro`, sin culpar al flow; además muestra los avisos de `testigo` sobre el flow y sus subflows.
- Un flow con `url` termina con código 3. Es un flow web: Maestro lo corría en un Chrome de tu máquina, fuera del dispositivo y del proxy cerrado.
- Con video, un flow ya no queda en verde sin haber corrido. Pasaba si su `onFlowStart` no cambiaba nada en el dispositivo (por ejemplo, un `runFlow` con un `when` que no se cumple): Maestro se saltaba los comandos sin avisar. Ahora Maestro corre una copia del flow y no otro flow que lo llama. Y si Maestro termina bien sin haber ejecutado los comandos, el flow falla y dice por qué.
- Con video, `androidWebViewHierarchy`, `MAESTRO_FILENAME` y el resto de la configuración del flow valen igual que sin video. `network-steps.txt` ya no lista los dos avisos de la grabación.
- Lo que un flow escribe en la app, también las contraseñas, ya no queda en `~/.maestro/tests`, fuera de la evidencia y sin enmascarar aunque pidas `--redact`. Lo que dejaron ahí las versiones anteriores sigue: borra la carpeta si no la necesitas.
- `--redact` ya no deja a la vista, en silencio: un body de varias líneas en logcat, la segunda parte de uno que logcat cortó, los textos de la pantalla que Maestro guarda cuando un paso falla (`screen-hierarchy/`), los pares nombre-valor (`{"key":"password","value":…}`, el `FormData` de React Native), los números en grupos, una clave con tilde o ñ, los datos escapados o codificados dentro de un log, y un valor con forma de etiqueta o dentro de una (`password: <b>abc</b>`).
- `--redact` ya no enmascara de más: `report.html` conserva sus etiquetas, el `Request{…}` de OkHttp conserva los headers que siguen a `Authorization`, y no toma por secreto lo que Android llama token (`Token{…}`, `BinderProxy@…`) ni por email un archivo como `icono@2x.png`.
- `--redact` ya no tarda minutos con un body raro, como uno cortado con miles de `{` sin cerrar.
- `summary.md` pegado en GitHub ya no menciona a una persona por una ruta `/users/@me`, ni pierde un `<id>`, ni cambia de formato por lo que diga la app.
- Con `--redact`, una variable igual a un código de estado (`COD=404`) ya no borra ese número de `summary.md` ni de `network-steps.txt`.
- El plan avisa si una clave de `redact.json_keys` es una ruta (`user.document`): se busca solo por su nombre y antes no enmascaraba nada, sin decirlo.
- Las esperas por el dispositivo ya no dependen de la hora de la máquina: un ajuste del reloj podía alargarlas una hora o cortarlas a los 2 s. Y `started_at` ya no sale una hora corrido en la hora que se repite al cambiar el horario.
- Si algo cierra a Maestro a la mitad de un flow (con código 137, casi siempre la falta de memoria), el motivo lo dice, con el paso en que iba. Antes mostraba las últimas líneas de la consola, o un paso que comprobaba un texto con la palabra «Error».
- La barra «Ubicación del puntero» podía quedar encendida en el dispositivo si adb se cortaba, o con un Ctrl+C, mientras se terminaba un video. Ahora se comprueba que quede como estaba; si no se puede, se avisa, y tras un `kill -9` la devuelve la corrida siguiente.
- Al terminar un flow se cortaba cualquier `screenrecord` del dispositivo, también uno abierto a mano. Ahora solo el de testigo.
- Si `screenrecord` no graba, la nota dice por qué (`No space left on device`). Con el dispositivo lento, el flow ya no se queda sin video porque una comprobación tardó más de 5 s; y si no llegó a empezar, no se deja corriendo.
- Dos corridas a la vez en el mismo dispositivo se dañaban la evidencia sin avisar. Ahora la segunda no empieza: termina con código 2 y dice el pid de la primera. En dispositivos distintos se puede.
- Los datos de git ya no engañan: si `git status` no contesta, `dirty` es `null` y no `false`; un repo sin commits dice su rama y no «HEAD suelto»; una rama que se llama igual que un tag sale con su nombre; un repo que git no deja leer dice por qué, y no «no es un repo de git»; y si toda tu carpeta personal es un repo (dotfiles), no se toma como el de la app.
- Un error de archivos a mitad de la corrida (disco lleno, una carpeta de solo lectura) ya no termina con un stacktrace ni borra lo que ya corrió: la corrida se detiene con código 2, cada flow conserva su resultado y quedan la tabla, `summary.md`, `metadata.json` (`evidence_note`) y `junit.xml`. Un crash cuenta como fallo aunque no quede espacio para su logcat.
- Con `--out .` o `evidence.dir: .`, git ya no ignora la suite entera. Y si la carpeta de evidencia ya tenía un `.gitignore` propio, la evidencia ya no aparece como un cambio por subir.
- Un flow con un `name` de más de 255 caracteres ya no corta la corrida: el nombre de su carpeta se recorta a 80.
- Con video, una carpeta de flows de solo lectura ya no corta la corrida: el flow corre sin video y dice por qué.
- Un `testigo run` que recibe un SIGTERM (un `kill`, CI) ya no deja `adb install` o `bundletool` trabajando solos en el dispositivo.
- Un Ctrl+C antes del primer flow ya no muestra a veces un error interno.

## 0.5.0 - 2026-12-29

Para actualizar desde 0.4.0: la misma línea de `install.sh`. Los comandos, los flags, las claves de `testigo.yaml` y los códigos de salida son los de 0.4.0, y `metadata.json` solo suma campos. Si usas `testigo` en un script, mira dos casos: `testigo run` termina con código 2 si una ruta de `--flows` no existe, e `install.sh --uninstall`, con 1 si algo no se pudo borrar. La primera corrida con cada AAB lo vuelve a instalar.

### Agregado

- Si un flow supera el tiempo máximo, el motivo dice en qué paso se quedó (`Assert that "Mi cuenta" is visible`), o que Maestro no llegó a ejecutar ninguno.
- Los errores de `testigo.yaml` salen en español, con lo que se acepta en ese lugar y, si parece un error de tipeo, la sugerencia: «no existe la clave «netwrok». ¿Querías escribir network?».
- `summary.md` dice qué evidencia falta, por qué y en qué flows (la red de un build que no es debuggable, un video cortado, un logcat que no se pudo leer). Antes solo lo decían la consola y `metadata.json`, y con `--repeat` la consola tampoco.
- Si Android rechaza la app al instalar, el error explica el código y cómo seguir: otra arquitectura, `minSdk` o `targetSdk`, sin espacio, versión más vieja, un provider repetido, un APK sin firma o incompleto.
- Maestro corre con un proxy local cerrado: lo que un flow pida por HTTP o HTTPS a otra máquina no sale, aunque la revisión de los flows no lo haya visto. `localhost` sigue funcionando. También en `maestro-local.sh`.

### Cambiado

- Dependencias al día: Kotlin 2.5.0, Clikt 5.2.1, kotlinx.serialization 1.13.0 y sqlite-jdbc 3.55.0.0.
- El preset `base` de `--redact` suma `newPassword`, `oldPassword`, `currentPassword`, `confirmPassword` y `passwordConfirmation`.
- Volver a una versión que ya está en la máquina, o repetir la línea de `install.sh`, ya no la descarga otra vez. Con una copia de `install.sh` y `TESTIGO_VERSION`, funciona también sin red.
- El plan de `run` y `testigo doctor` avisan si el valor de una variable trae un `${…}`: Maestro lo ejecuta y al flow no llega ese texto.

### Corregido

- `install.sh` reintenta una descarga que se corta. Con el `curl` 8.14.1 de macOS no lo hacía: tomaba el archivo a medias por bueno y terminaba diciendo que el SHA-256 no coincidía, aunque lo que falló fue la conexión. Nunca llegó a instalarse un archivo incompleto.
- `install.sh` ya no reemplaza un enlace `~/.local/bin/testigo` que no creó, tampoco si está roto (por ejemplo, si apunta a un disco sin montar): lo avisa, dice a dónde apunta y sugiere un comando que sí existe.
- Una ruta con `~` funciona también donde la terminal no lo cambia por tu carpeta: en `testigo.yaml` (`app.artifact`, `flows`, `evidence.dir`), pegada al signo igual (`--app=~/app.apk`, también en `testigo init`) y al escribirla cuando `testigo run` la pide. Ahí también acepta la ruta tal como queda al arrastrar el archivo a la terminal, con comillas o con `\` delante de espacios y paréntesis.
- Un `testigo.yaml`, un `.env.testigo` o una carpeta sin permiso, o un `testigo.yaml` que no es texto en UTF-8, termina con un mensaje claro, no con «Error inesperado del runner» y un stacktrace.
- `testigo run` termina con código 2 si una ruta de `--flows` no existe, aunque las demás existan. Antes solo avisaba, seguía con el resto y podía terminar con 0 sin ejecutar lo que se pidió. Si la ruta que falta es la de `testigo.yaml`, sigue siendo un aviso en `--dry-run`.
- `--tags` y `--exclude-tags` se pueden repetir: antes solo contaba el último. Un `--tags` vacío avisa que no filtra. Y `--env CLAVE`, sin `=`, es un error: antes dejaba la variable vacía, por encima de la de `.env.testigo`.
- En `.env.testigo`, un comentario después de un valor entre comillas (`PASSWORD="abc" # la de qa`) ya no es parte del valor. Sin comillas, el valor sigue quedando entero, porque el `#` puede ser de la contraseña, pero ahora hay un aviso con el número de línea.
- Modo interactivo de `testigo run`: `--record`, `--network` y `--logs` vienen marcados como los pasaste (antes ganaba el perfil), `--dry-run` ya no pregunta si guarda ni cambia `testigo.yaml`, y `--save` guarda también los demás flags.
- `--save` guarda solo si la corrida puede empezar (hay flows y pasan la política y la forma), dice qué no guardó y por qué en vez de «ya tiene esos valores» (`--network`, `--flow-timeout` y `--keep-raw` se escriben a mano en su clave), y conserva los permisos de `testigo.yaml` y el enlace, si es uno.
- Sin una terminal, `testigo run` nunca pregunta si desinstala la app. Con Java 22 a 24 sí preguntaba, y un `s` que llegara por un pipe borraba sus datos.
- Cortar una corrida con video ya no deja a `testigo` esperando para siempre, y si lo cierra otro programa (`kill`), Maestro se cierra con él en lugar de seguir tocando el dispositivo.
- Si el dispositivo se desconecta o `adb` deja de contestar al terminar un flow, la corrida ya no pierde el resumen ni los resultados de los flows anteriores: anota qué evidencia faltó (`logs_note` y `video_note`, nuevos en `metadata.json`) y sigue, o se detiene con código 2 si ya no puede empezar el siguiente. El mensaje nombra el comando de `adb` que no contestó, no el dispositivo.
- Dos flows ya no comparten carpeta de evidencia: pasaba con nombres que solo cambian en las mayúsculas (`Login` y `login`, que en macOS son la misma carpeta) o cuando uno ya se llama como el sufijo del otro (`a`, `a`, `a-2`), y el segundo borraba la evidencia del primero.
- Con `--keep-raw`, la evidencia vuelve a traer `network-steps.txt`.
- Después de un flow cortado por el tiempo máximo, los siguientes ya no fallan con `Device server died`, tampoco los de otra corrida: `testigo` le pide a Maestro que se cierre en vez de matarlo, así que suelta el dispositivo.
- Un crash en un proceso propio de la app (`android:process=":push"`) también hace fallar el flow. Y si el dispositivo no deja limpiar logcat, el crash de un flow ya no se le carga al siguiente.
- Un video incompleto lo dice (la grabación se cortó o una parte no se pudo traer), y lo que no se copió ya no se borra del dispositivo. Dos corridas con video de la misma suite, una por dispositivo, ya no se mezclan.
- Si una corrida anterior murió sin poder limpiar (`kill -9`), la siguiente cierra también el Maestro que quedó tocando el dispositivo y borra sus archivos temporales. Si ese Maestro murió con ella, espera a que se libere el dispositivo: antes, el primer flow fallaba.
- `--redact` enmascara, y su leak scan encuentra, formas que se escapaban en silencio: un header llamado como una clave (`apikey`, `token`), `Authorization=Bearer …`, valores entre comillas o con espacios en un `toString()`, objetos y listas dentro de una línea de log, JSON cortado o con varios niveles de escape, formularios, XML y valores codificados en HTML, JSON o una URL.
- Con `--redact`, una variable numérica (`PIN=1234`) ya no rompe el JSON de la evidencia ni destapa otros datos, y una que coincide con el host o con un código de estado no deja la evidencia como no apta.
- La nota de por qué no hay red distingue una app que aún no guardó nada de un error de `adb`, y si `network.chucker_db` no existe, nombra la base que sí hay.
- El `#n` de una llamada en `network-steps.txt` es el mismo que en `network.txt`, y el HAR trae el destino de una redirección.
- `junit.xml` es XML válido aunque el motivo de un fallo traiga caracteres que XML no admite, y la rama y el commit son los de la app también cuando `testigo` corre desde un hook de git.
- Sin `--redact`, los logs y los archivos de Maestro se copian byte a byte: los que no eran UTF-8 cambiaban.
- La política local-only revisa también el subflow que llama `retry` con `file`: antes podía usar comandos de IA o la red sin que nadie lo viera. Maestro corre además con `MAESTRO_CLOUD_API_URL` en la máquina.
- La política local-only ya no confunde una expresión regular ni un comentario de JavaScript: antes podían esconder un `http` externo, y un `replace(/\D/g, "")` normal terminaba con código 3. También revisa las claves de un mapa y otros caminos hacia `http`.
- Un flow que empieza con `---`, con un comentario después del `---`, con anclas de YAML o con `tags:` vacío conserva su nombre y sus tags: antes `--tags` lo dejaba fuera sin avisar. Y los flows de una carpeta enlazada se encuentran, una sola vez cada uno, salvo si el enlace lleva a `subflows/`.
- `install.sh --uninstall` quita solo las versiones de testigo. Antes borraba la carpeta `cli/` entera, también si `TESTIGO_HOME` apuntaba a una carpeta tuya que ya tenía una.
- Repetir `install.sh` ya no borra la versión anterior, y si algo falla al poner la nueva o se corta a medias, vuelve la que estaba.
- Sin red, o si GitHub no responde, `install.sh` lo dice y reintenta: antes decía que la versión no existía. También acepta `TESTIGO_HOME` y `TESTIGO_BIN_DIR` relativas o con `/` al final.
- Con un `JAVA_HOME` viejo o roto, `testigo` usa el Java 17 o más del PATH, si lo hay, y lo avisa. Antes terminaba con código 2 sin mirarlo.
- Instalado con otra `TESTIGO_HOME`, `testigo` la recuerda. Antes, el JDK y la configuración iban a `~/.testigo` y la terminal quedaba fija en la versión con la que se hizo el setup: después de actualizar dos veces, dejaba de existir.
- `testigo setup --check`, `--print-env` y `--help` ya no ofrecen descargar un JDK cuando falta Java, y el JDK que se descarga se prueba: si no arranca en este sistema, se borra y lo dice. En Alpine sugiere el paquete que sí funciona.
- `testigo setup` instala Maestro sin borrar lo demás que haya en `MAESTRO_DIR`: con una carpeta compartida, como `~/.local`, se llevaba `bin/` y `lib/` enteros. Si un archivo con el mismo nombre no es de Maestro, no instala nada y lo dice. De un Maestro anterior sí cambia todos los `.jar` de `lib/`.
- `testigo setup` conserva el perfil de la terminal byte por byte fuera de su bloque: dañaba los caracteres que no eran UTF-8 (un `bindkey`, un acento en Latin-1) y, si a su bloque le faltaba la marca final, borraba las líneas que seguían. También rehace un bloque comentado o que carga otra carpeta, y guarda una copia antes de cada cambio.
- En `testigo setup`, una carpeta sin permiso ya no termina en un stacktrace: dice cuál es, sigue con lo demás y termina con código 2.
- `testigo setup`, `doctor` y `run` usan el mismo Android SDK. Con `ANDROID_HOME` vacía o a una carpeta que ya no existe, usan el de la ruta por defecto y `setup` lo avisa: antes ofrecía instalar otro, o `run` no encontraba ninguno.
- Si `testigo.yaml` tiene un error, `testigo setup` lo dice en vez de ofrecer otra versión de Maestro. Y si `sdkmanager` termina sin instalar lo pedido, es un error.
- `testigo doctor` ya no da un problema con una app instalada que todavía no se abrió: es el aviso de que aún no hay base de Chucker. Y si `testigo.yaml` tiene varios errores, los muestra.
- `testigo doctor` revisa `.env.testigo` y la variable de `app.signing.password_env`: decía «Todo listo» y `testigo run` terminaba con código 2. Si `.env.testigo` ya está versionado en git, dice cómo sacarlo en vez de culpar al `.gitignore`.
- `testigo init` usa la carpeta de `flows` del `testigo.yaml` que ya existe, reconoce los `.yml` y dice que no aplicó `--app` o `--network`. Encuentra también los builds de React Native (`android/app/build/outputs`), y conserva byte por byte un `.gitignore` que no es UTF-8.
- Si `bundletool` falla, el mensaje dice la causa (clave incorrecta, alias que no existe…) y no la última línea de un stack trace.
- Con el mismo AAB, `testigo run` vuelve a instalar si cambió la llave de `app.signing` o el idioma del dispositivo: antes decía «sin cambios» y seguía con la firma o los textos anteriores. Un AAB con `android:testOnly` se instala igual que el APK.
- Una app quitada solo del usuario principal (sigue en un perfil de trabajo, o se guardaron sus datos) se vuelve a instalar, en vez de decir «sin cambios» y esperar 3 minutos.
- Con el emulador recién abierto, `testigo run` espera a que Android arranque antes de instalar.
- Un bloqueo de deslizar lento ya no se reporta como un PIN ni corta la corrida.
- Se entiende el serial de la depuración inalámbrica con espacios, y con un teléfono sin permisos en Linux el mensaje dice cómo arreglarlo.
- `testigo doctor` avisa de un AAB cuyas libs nativas quedarían sin alinear a 16 KB en los APKs que saca `bundletool`.
- Tras un `kill -9`, la corrida siguiente borra también el video que quedó en el dispositivo (si `adb` no contesta, lo dice y lo intenta la próxima), y Ctrl+C durante la instalación ya no deja archivos temporales.
- La skill `testigo-flows`: `validar.py` ya no da por bueno un flow que no existe y revisa también los subflows llamados con `{ file: … }` o con `retry`.
- La skill `testigo-flows`: `maestro-local.sh` solo ejecuta los comandos de Maestro que no envían datos (`hierarchy`, `check-syntax`, `test` y `--version`); con `cloud`, `record`, `login` o `test --analyze` termina con código 3. `test` acepta solo archivos y antes los pasa por la misma política que `testigo run`.
- La skill `testigo-flows`: `pantalla.py` rechaza una opción mal escrita en vez de mostrar los textos que se querían ocultar, y `mapa.py` entiende claves con comentarios o entre comillas.
- La política revisa también las expresiones `${…}` en los valores de `.env.testigo` y `--env`, porque Maestro las ejecuta.
- La política detecta una credencial escrita como respaldo de una variable (`PASSWORD: ${PASSWORD || '…'}`).
- `summary.md` nombra el archivo de red que de verdad se escribió (`network.har` con `--network-format har`), y el plan dice de dónde salen la calidad del video y el formato de red si no es de donde sale su fila.
- `--save` avisa si la captura elegida en las preguntas no es la de ningún perfil y por eso no se guarda.
- Repetir la línea de `install.sh` repara una instalación a la que le falta un archivo de `bin/` o de `lib/`, o que se cortó a la mitad, y sigue en la carpeta donde se instaló aunque no repitas `TESTIGO_HOME`; `--uninstall` también.
- `TESTIGO_HOME` relativa o con `~` entre comillas es la misma carpeta para `install.sh` y para `testigo`, y una instalación de otra persona ya no se usa para guardar lo tuyo. Vacía es como no definirla: `testigo run` dejaba su caché en la carpeta donde estuvieras.
- `testigo init` no crea una carpeta con nombre de archivo cuando `flows` apunta a un flow que falta, y el comando que sugiere para guardar la app se puede copiar tal cual.
- Si `testigo setup` no puede terminar de cambiar la versión de Maestro, deja la que había; y en una terminal que no lee el perfil (tcsh) ya no pide abrir otra.
- Dos corridas a la vez con el mismo AAB, en dos dispositivos iguales, ya no se pisan: podían dejar dañados los APKs en caché, y todas las siguientes fallaban al instalar.
- Cortar la corrida justo cuando empieza un flow ya no deja un `adb logcat` abierto para siempre. Y lo que dejó una corrida muerta (logcat, el tamaño de los buffers, el flow temporal del video) se limpia al empezar la siguiente, aunque esa no guarde logs ni video. Dos corridas en el mismo dispositivo que terminan a la vez ya no dejan los buffers agrandados.
- `junit.xml` sigue siendo XML válido con `--redact`: enmascarar el archivo ya armado podía llevarse una etiqueta. Y si la corrida se interrumpió, trae un `<error>` con el motivo.
- Con `--redact`, un formulario multipart bien enmascarado, o una variable que vale lo mismo que una palabra que escribe `testigo` (`GET`, `headers`, `test`), ya no dejan la evidencia como no apta.
- `--redact` enmascara también `<string name="token">…`, un JSON entero codificado en una URL, una clave privada o un XML cortados, una variable de varias líneas con sangría y un valor entre paréntesis (`password=(…)`).
- La revisión local-only mira también las variables `MAESTRO_*` de tu terminal, que Maestro le pasa a cada flow, y no deja pasar un comando escondido tras un salto de línea invisible. `--redact` enmascara el valor de esas variables: podía quedar en la evidencia sin aviso.
- La política local-only ya no bloquea flows válidos: tocar «Secretaría» o «Buscar por palabra clave» antes de un texto fijo, `i++ / 2`, `['http', 'https'].includes(x)`, o un archivo guardado con BOM.
- Scripts de la skill: `validar.py` revisa también los subflows con espacios en la ruta o escritos en un bloque, y no los comentados; sin `testigo` en el PATH, `validar.py` y `maestro-local.sh` lo dicen y terminan con 2; `mapa.py` avisa si no reconoce una pantalla.

## 0.4.0 - 2026-11-09

Para actualizar desde 0.3.0: la misma línea de `install.sh`. Los comandos, `metadata.json` (solo suma campos) y los códigos de salida son los de 0.3.0; la novedad es que un dispositivo que no responde ahora termina la corrida con código 2.

### Agregado

- Antes de cada flow, `testigo` espera a que el dispositivo esté listo (`sys.boot_completed` y la app resuelta por Android), enciende la pantalla si estaba apagada (o con el salvapantallas puesto) y descarta el bloqueo de deslizar. En Android 6 o anterior, que no tiene `cmd package resolve-activity`, basta con que Android vea la app: no espera 15 s en cada flow. Si no está listo a los 3 minutos, o tiene un bloqueo con PIN, patrón o contraseña, la corrida se detiene con código 2, dice cuántas corridas no se ejecutaron y lo deja en `summary.md` y `metadata.json` (`aborted`, `not_run`). El encabezado de `summary.md` dice «interrumpida · X de Y pasaron · Z sin correr», no «todos pasaron».
- Detecta si el dispositivo se reinició, o dejó de responder, antes o durante un flow (con el `boot_id` del kernel). El flow queda anotado (`device_note` en `metadata.json`, sección *Dispositivo* de `summary.md`), un fallo lo dice primero y no se toma como un defecto de la app.
- `--flow-timeout` y `defaults.flow_timeout_s`: tiempo máximo de cada flow, de 30 a 3600 segundos. `metadata.json` agrega `timed_out` por flow y `flow_timeout_s` en las opciones.
- La skill `testigo-flows` enseña cómo usar `takeScreenshot` (solo un nombre o una subcarpeta, no `..` ni una ruta absoluta) y dónde quedan las capturas en la evidencia; `validar.py` avisa antes de correr si un flow usa una ruta que Maestro rechaza, en cualquiera de las formas de escribirlo (`takeScreenshot: ruta`, `{label: a, path: ruta}` o con `path:` en la línea siguiente), y no cuenta lo comentado. `testigo` ya pasaba siempre `--test-output-dir`: ahora un test lo asegura.
- La skill `testigo-flows` documenta lo que sí funciona para Compose y las pantallas sin ids: `testTagsAsResourceId` en la raíz de la app y otra vez en cada diálogo, bottom sheet y popup (cada uno con su propia raíz, con el código y cómo buscar los que faltan), y los nodos virtuales de accesibilidad, que se seleccionan por texto aunque no tengan `id`.
- `pantalla.py` de la skill `testigo-flows` borra el volcado anterior antes de cada `uiautomator dump` y comprueba su salida: si el dump falla, lo dice en vez de leer un volcado viejo como si fuera de ahora. Y la skill avisa de que un dump solo lista lo que está en pantalla.
- La skill `testigo-flows` trae la receta de las capas opcionales (coach marks, ofertas, permisos): el toque opcional, y la bifurcación con `extendedWaitUntil` sobre una alternancia en el id y `runFlow` con `when: visible`.
- La skill `testigo-flows` trae la receta de los toques frágiles: un toque pegado al borde inferior justo después de un scroll (`centerElement: true` y `waitForAnimationToEnd`), `scrollUntilVisible` con `speed` alto y el `input swipe` corto de adb, que se toman como un toque. `validar.py` avisa de las dos primeras antes de correr.
- La skill `testigo-flows` explica cómo esperar en Maestro (no hay espera fija; el truco de `extendedWaitUntil` con un texto inexistente y `optional` no espera el `timeout`, medido en 2.11.0) y por qué un spinner o una cuenta regresiva no se alcanzan a ver, con qué verificar en su lugar.
- `network-steps.txt` en la evidencia de cada flow con red: cada paso de Maestro (de `commands.json`) con las llamadas de Chucker que salieron mientras corría, para contar las llamadas desde un toque concreto sin partir el flow. `testigo` mide el desfase entre el reloj del dispositivo y el de la máquina al empezar el flow y lo dice en el archivo. Sin bodies ni query strings; un `label` en el paso lo hace fácil de encontrar.

### Cambiado

- El tiempo máximo de cada flow por defecto baja de 15 a 10 minutos: un Maestro colgado detenía la corrida el doble de lo necesario. Pasado el tiempo, también se cierran los procesos que lanzó, y el flow siguiente reinstala el driver de Maestro (lo mismo tras un reinicio del dispositivo).
- Dependencias al día: Mordant 3.1.1, kotlinx.serialization 1.12.0 y sqlite-jdbc 3.54.1.0. Clikt, kaml, JUnit y Kotlin ya estaban en lo último estable; el Gradle wrapper sigue en 9.7.1, la más nueva que soporta Kotlin 2.4.21.
- `logcat.txt` ya no pierde líneas en ráfagas: mientras corre el flow, los buffers de logcat del dispositivo suben a 16 MiB (`logcat -G`) y al terminar cada uno vuelve a su propio tamaño, después de leer el de crashes (achicar un buffer poda lo más viejo). Si el dispositivo no deja cambiarlos, o `logcat -g` no dice cómo estaban (`logcat -G` persiste y no habría cómo devolverlos), lo avisa y sigue sin tocarlos. Si la corrida se corta, los buffers también vuelven: con Ctrl+C, si Maestro falla, o, si la corrida muere sin poder limpiar (`kill -9`), la siguiente lo hace antes de empezar; así no toma los 16 MiB por el tamaño original. Con dos corridas sobre el mismo dispositivo, los devuelve la última en salir.
- Si una corrida anterior murió sin limpiar y dejó su `adb logcat` abierto, la siguiente lo cierra antes de empezar, para que no escriba líneas repetidas. Cada corrida anota la suya en `~/.testigo/run/` y solo borra esa anotación: dos corridas sobre el mismo dispositivo no se pisan. Solo cierra el de una corrida que ya no existe: nunca el de otra en marcha ni un proceso que no sea el `adb -s <serial> logcat` que esa corrida lanzó. Lo reconoce por cuándo arrancó, no solo por el pid (el sistema lo reusa): un `adb logcat` de otro dispositivo, `pidcat`, un `tail -f logcat.txt` o el servidor de adb con ese pid se quedan como están. También borra el logcat crudo (sin sanitizar) que esa corrida dejó en la carpeta temporal.

### Corregido

- `validar.py` de la skill `testigo-flows` terminaba con `AttributeError` en Python 3.8 después de validar el flow, porque usaba `Path.is_relative_to`, que es de 3.9. Ahora funciona con 3.8.

## 0.3.0 - 2026-10-20

Para pasar de un zip instalado a mano (como `~/herramientas/testigo-0.2.0`): ejecuta la línea de `install.sh`, luego `~/.local/bin/testigo setup` y borra la carpeta vieja. El instalador y `testigo setup` avisan mientras la otra siga primero en el PATH. Los comandos, la evidencia, `metadata.json` y los códigos de salida son los de 0.2.0.

### Agregado

- `install.sh`, para instalar y actualizar con una línea en macOS y Linux: `curl -fsSL https://raw.githubusercontent.com/Hacybeyker/testigo/HEAD/install.sh | bash`. Baja el release de GitHub, verifica su SHA-256 y lo deja en `~/.testigo/cli/<versión>`, con `cli/current` apuntando a la activa y el comando en `~/.local/bin/testigo`. Conserva la versión anterior para volver con `TESTIGO_VERSION`, instala un archivo local con `TESTIGO_ARCHIVE` y se quita con `--uninstall`. No usa sudo ni edita el perfil de la terminal.
- Cada versión se publica también en `.tar.gz`, porque `tar` viene en todo macOS y Linux y `unzip` no siempre, con el `.sha256` de cada archivo y `SHA256SUMS`.
- `testigo doctor` empieza por la versión de testigo y cómo está instalado: con `install.sh`, a mano o desde el código.
- `testigo setup` avisa si otro `testigo` va antes en el PATH, como un zip instalado a mano, y dice cómo corregirlo.

### Cambiado

- Con testigo instalado por `install.sh`, `testigo setup` pone `~/.testigo/cli/current/bin` en el PATH, no la carpeta de la versión: después de actualizar, una terminal nueva ya usa la versión nueva sin otro `testigo setup`.
- Si falta Java, el mensaje pide `testigo setup` con el comando que funciona en esa terminal: `testigo` si está en el PATH y, si no, la ruta de `cli/current` o la de esa instalación.

## 0.2.0 - 2026-10-19

Para actualizar desde 0.1.0: descomprime el zip nuevo al lado del anterior, ejecuta una vez `~/herramientas/testigo-0.2.0/bin/testigo setup` y borra la carpeta de 0.1.0. Sin `--repeat`, la evidencia, `metadata.json`, los flags y los códigos de salida son los de 0.1.0.

### Agregado

- Skill de Claude Code `testigo-flows` en `skills/`, también en el zip: arma el mapa de la app, escribe flows para Views XML o Compose (con o sin ids) y los valida con `testigo` hasta que pasan tres veces seguidas. Guía en `docs/FLOWS-CON-IA.md`.
- `testigo run --repeat N`: corre los flows N veces, en rondas, con la evidencia de cada corrida en `<flow>/<ronda>/`. La consola y `summary.md` dicen de cada flow si es estable, intermitente o falla siempre; `metadata.json` agrega `repeat`, `flaky` y, por corrida, `attempt` y `dir`.
- `testigo doctor` avisa en un Xiaomi (MIUI o HyperOS) si «Instalar vía USB» está apagado, y en un dispositivo con páginas de 16 KB si el build trae libs nativas sin alinear, que hacen aparecer «Android App Compatibility» sobre la app.
- `testigo setup` ofrece copiar la skill a `~/.claude/skills` si Claude Code está instalado, y la actualiza cuando cambia, con un respaldo de la anterior en `~/.testigo/backups/`. Es opcional y `--yes` no la instala.

### Cambiado

- Si la instalación falla con `INSTALL_FAILED_USER_RESTRICTED`, el error dice qué activar en el teléfono.
- `testigo --version` sale de la versión del build (`version` en `build.gradle.kts`): ya no se cambia en dos lugares.

## 0.1.0 - 2026-10-17

Primera versión.

### Comandos

- `testigo setup`: revisa la máquina e instala, con tu confirmación y sin root, lo que falte: Java 17 o más (si no hay ninguno, descarga Eclipse Temurin 21), Maestro en la versión de la suite, `adb` y `aapt2` del Android SDK, la debug key y el entorno de la terminal. Cada descarga se verifica con su SHA-256. Opciones `--check`, `--yes` y `--print-env`.
- `testigo init`: crea una suite en la carpeta actual (`testigo.yaml`, un flow de demo, `.env.testigo` y `.gitignore`), con el build que encuentra, su package y si trae Chucker.
- `testigo doctor`: revisa herramientas, versión de Maestro, dispositivo, build, instalación, `run-as`, la base de Chucker y los flows, y dice cómo arreglar cada problema.
- `testigo list`: lista los flows con su nombre y sus tags.
- `testigo run`: ejecuta los flows y genera la evidencia. Sin flags, pregunta qué capturar, qué flows y con qué app, y ofrece guardarlo en `testigo.yaml` (`--save`).

### Ejecución

- Un `maestro test` por flow, con filtros por tags y perfiles `smoke`, `dev` y `evidencia`. Precedencia: flag, perfil, `testigo.yaml` y valor por defecto.
- `--dry-run` muestra el plan completo y el comando equivalente sin tocar el dispositivo.
- APK o AAB de cualquier build type. Un AAB se convierte en tu máquina con el `bundletool` incluido. La app se instala solo si cambió.
- Revisa antes de Maestro que cada flow y subflow tenga la forma que Maestro exige (`appId` y `---`) y dice qué agregar.
- Si cortas con Ctrl+C, borra lo temporal del dispositivo y de tu máquina.

### Evidencia por flow

- Video de la pantalla, también si el flow falla, hasta el último paso.
- Requests y responses leídos de Chucker, en texto, en HAR o en ambos, con resumen por endpoint y alertas (errores, sin respuesta, lentos).
- Logcat de la app y detección de crashes, también nativos.
- Reporte paso a paso de Maestro, que se abre sin internet.
- Por corrida: `summary.md` para el PR, `metadata.json` y, con `--ci`, `junit.xml`.

### Local-only y seguridad

- Maestro corre sin analytics ni servicios en la nube.
- La corrida se bloquea (código 3) si un flow usa comandos de IA, `http` hacia afuera o credenciales escritas en el YAML.
- `--redact` enmascara tokens, claves y datos personales (presets `base`, `pii` y `payments`, más claves propias) y un leak scan revisa que no quede ninguno (código 4).

### Distribución

- Zip con su `.sha256`, para macOS y Linux. En Windows está sin probar y `testigo setup` solo revisa.
- `bin/testigo` encuentra Java 17 o más por su cuenta, también el que trae Android Studio.
- Colores legibles con fondo claro u oscuro.
- Licencia Apache 2.0.
