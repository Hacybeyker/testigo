# testigo: lo que revisa y cómo leer lo que deja

Según el código de testigo 0.6.0.

## Qué flows ejecuta

- `flows:` de `testigo.yaml` (por defecto `flows/`), recorrido completo, **excepto** las carpetas `subflows/`, los archivos `config.yaml` y lo oculto.
- Un `maestro test` por flow. Los flows se filtran por `tags`: basta con un tag en común.
- La carpeta de evidencia de cada flow se llama como su `name` (o el archivo, si no tiene), sin tildes y con todo lo que no sea letra, número, punto o guion cambiado por `_`. La consola y `summary.md` lo muestran como está escrito. En minúsculas, sin tildes ni espacios, es el mismo en los dos lados.

## Comandos que usa la skill

Siempre desde la carpeta de la suite:

```sh
testigo list                                   # flows con nombre y tags
testigo run --dry-run --flows flows/x/caso.yaml  # forma y política, sin dispositivo
testigo run --flows flows/x/caso.yaml          # corrida real con evidencia
testigo run --flows flows/x/caso.yaml --repeat 3  # estabilidad: estable, intermitente o falla siempre
testigo run --tags smoke                        # todos los de un tag
testigo doctor                                  # si algo del entorno falla
```

Otras opciones útiles: `--flows` se repite, una vez por ruta (`--flows flows/a --flows flows/b`; `--flows a b` falla); `--env CLAVE=valor` gana sobre `.env.testigo`; `--device <serial>` si hay más de un dispositivo; `--profile smoke|dev|evidencia` cambia qué se captura; `--flow-timeout <segundos>` cambia el tiempo máximo de cada flow (600 por defecto).

## Códigos de salida

| Código | Significa | Qué hace la skill |
|---|---|---|
| 0 | Todo pasó | Sigue al siguiente nivel |
| 1 | Algún flow falló | Fase 5: leer el fallo y corregir |
| 2 | Entorno, configuración o forma de un flow; también «Corrida interrumpida» si el dispositivo dejó de estar listo a mitad de la corrida | Si es forma, el mensaje dice qué agregar; si es entorno, `testigo doctor`; si es una corrida interrumpida, ver «Problemas del dispositivo» |
| 3 | Política local-only | Quitar lo prohibido; nunca esquivar la regla |
| 4 | Quedó un dato sin sanitizar en la evidencia | Avisar al dev; no es un problema del flow |
| 130, 143 | Cancelado: con Ctrl+C, o algo cerró testigo | `summary.md` tiene lo que alcanzó a correr; el flow «a medias» no es un fallo: repítelo |

## Forma (código 2)

Cada archivo YAML, también los subflows, necesita la configuración con `appId`, la línea `---` y al menos un comando. Los problemas que reporta, con su línea: archivo vacío, sin configuración, sin `appId`, sin `---`, sin comandos, `name` o `tags` mal escritos (`tags: smoke` en vez de `tags: [smoke]`), comandos sin guion, y una opción con la misma sangría que su comando.

## Política local-only (código 3)

testigo revisa cada flow, sus subflows, sus scripts y cada `${...}`, y bloquea:

- **Comandos de IA:** cualquier comando que termine en `WithAI`.
- **Flows web:** `url` en la configuración. Maestro abriría un Chrome en la máquina.
- **Red en JavaScript:** `fetch`, `XMLHttpRequest`, `WebSocket`, y `http` hacia un host que no sea localhost.
- **Lo que no puede verificar:** `eval`, `Function`, `Java`, `Packages`, `load`, `import`, `constructor`, accesos indirectos (`globalThis[…]`), un script que no entiende, un YAML inválido (dice la causa) y `runFlow`, `retry` o `runScript` con una ruta dinámica o hacia un archivo que no existe.
- **Credenciales escritas:**
  - un `inputText` con texto fijo justo después de tocar un campo cuyo selector sugiere secreto (password, pass, pwd, pin, otp, cvv, cvc, clave, contraseña, secret, token);
  - una clave de `env` con nombre de secreto y valor fijo;
  - un token JWT, un `Bearer …` o una clave privada, en cualquier texto. Otros formatos (`AIza…`, `ghp_…`) no los reconoce: no los escribas en el flow.

La salida es siempre la misma: el valor va en `.env.testigo` y el flow usa `${VARIABLE}`.

## Variables

- `.env.testigo`, junto a `testigo.yaml`, con `CLAVE=valor`. testigo pasa cada una a Maestro como `-e`.
- En el flow: `${CLAVE}`. En un subflow, pásalas por `env` del `runFlow` o úsalas directo: Maestro las comparte. Si una no tiene valor, Maestro no falla: escribe `undefined`. `testigo run --dry-run` y `testigo list` lo avisan.
- La skill nunca abre `.env.testigo`. Los nombres de las variables que existen van en `env:` de `app-map.yaml`.

## Qué deja cada corrida

```
evidence/<fecha>_<ticket>_<commit>/
├── summary.md      resultados, por qué falló cada flow y alertas de red; sin bodies ni query strings
├── metadata.json   app, dispositivo, versiones, opciones y cada flow
└── <flow>/
    ├── report.html  reporte de Maestro paso a paso
    ├── video.mp4
    ├── network.txt  cada request y response (o network.har)
    ├── network-steps.txt  las llamadas de red agrupadas por el paso del flow
    ├── logcat.txt
    ├── crash.txt    solo si la app se cerró
    ├── anr.txt      solo si la app dejó de responder (ANR)
    ├── timeout.png  solo si se agotó el tiempo: la pantalla de ese momento
    └── maestro/<flow>/takeScreenshot/<nombre>.png   las capturas del flow, y logs y comandos de Maestro
```

Con `--repeat`, cada corrida queda en `<flow>/<ronda>/` (`login/2/report.html`) y `summary.md` dice de cada flow cuántas veces pasó y si es estable, intermitente o falla siempre.

## Leer un fallo sin exponer datos

En este orden, y solo lo necesario:

1. `summary.md`: completo. Dice qué flow falló, la primera línea del motivo y las alertas de red por endpoint.
2. La salida de Maestro en la consola: el paso y el selector que fallaron.
3. `crash.txt`, si existe: la traza del crash. `anr.txt`, si existe: por qué Android dijo que la app no respondía.
4. Errores del logcat, no el archivo entero:

   ```sh
   grep -E ' E |FATAL|AndroidRuntime' logcat.txt | tail -n 40
   ```

5. Red, solo método, status y ruta, sin query ni bodies:

   ```sh
   grep -A1 -E '^#[0-9]+ ' network.txt | grep -v '^--$' | sed 's/?.*//'
   ```

Para saber qué llamó cada paso, no leas `network.txt` entero: ver «Contar las llamadas desde un paso».

No abras `video.mp4` ni `report.html` para elegir selectores: para eso está la jerarquía.

## Contar las llamadas desde un paso

Maestro no corre un comando de shell a mitad de un flow, así que «cuántas veces llamó la app a X desde este toque» no se mide dentro del flow, y tampoco hace falta partirlo en dos. `network-steps.txt` cruza la hora de cada paso con la de cada request y lista, bajo cada paso, las llamadas que salieron mientras corría.

1. Ponle `label` al paso que importa; sale entre corchetes en el archivo:

   ```yaml
   - tapOn:
       text: "Confirmar"
       label: confirmar_pago
   ```

2. Corre el flow con red (perfil `dev` o `evidencia`; la app debe traer Chucker, o la suite usar `network.capture: proxy`).
3. Lee solo ese tramo, con método, status y ruta (sin bodies ni query):

   ```sh
   grep -n -A4 '\[confirmar_pago\]' evidence/<corrida>/<flow>/network-steps.txt
   # cuántos POST /pagos desde ese paso hasta el final del flow (sin contar «Fuera de los pasos», que va al final del archivo)
   awk '/\[confirmar_pago\]/{on=1} /^Fuera de los pasos/{on=0} on && /#[0-9]+ POST \/pagos/{n++} END{print n+0}' evidence/<corrida>/<flow>/network-steps.txt
   ```

Cómo leerlo:

- La llamada cae en el paso que corría cuando **salió**. Un toque que dispara un request lo hace durante el propio paso, porque Maestro espera a que la pantalla se asiente. Un request diferido (un polling, un reintento) cae en el paso que corra entonces.
- Con Chucker, la tercera línea del archivo dice el desfase entre el reloj del dispositivo y el de la máquina, con su incertidumbre. Una llamada pegada al borde de un paso puede caer en el vecino: si el conteo importa, deja un `waitForAnimationToEnd` o un `assertVisible` entre el paso y lo siguiente.
- *Fuera de los pasos* son las llamadas que no caben en ninguno (antes de empezar o mucho después de terminar).
- Sin Chucker ni proxy, o con `--network none`, no hay archivo. Si la app escribe cada llamada en logcat, `logcat.txt` sirve, con la hora del dispositivo; la hora de cada paso está en `maestro/<flow>/commands.json` (`timestamp`, en milisegundos y hora de la máquina).

## Problemas del dispositivo

No son fallos del flow: avísale al dev qué hacer y no cambies el YAML por ellos.

| Síntoma | Causa | Qué hacer |
|---|---|---|
| `INSTALL_FAILED_USER_RESTRICTED: Install canceled by user` | El teléfono (MIUI en Xiaomi, y otras capas) pide confirmar cada instalación por USB, y Maestro reinstala su driver en cada corrida | El dev activa «Instalar vía USB» en las opciones de desarrollador, o toca Instalar en el aviso de cada corrida; `testigo doctor` dice si está activado. Para leer la pantalla mientras tanto, `pantalla.py` no instala nada |
| «Android App Compatibility» sobre la app al arrancar, a veces con demora | Emulador o teléfono con páginas de 16 KB y un APK con librerías nativas sin alinear. `clearState` borra «Don't Show Again», así que vuelve en cada flow | Correr en una imagen de 4 KB o en un teléfono sin 16 KB, o alinear el APK (cambio de build: va a `huecos.md`). En el flow, ciérralo con el tap opcional de patrones. `testigo doctor` lo confirma y dice qué libs están sin alinear |
| `adb devices` vacío o `unauthorized` | Cable, depuración USB o la huella del equipo sin aceptar | El dev reconecta y acepta el aviso en el teléfono |
| `Shell does not have permission to access user 10` | Perfil de trabajo o segundo espacio | Agrega `--user 0` a los comandos de `pm` |
| La corrida tarda en arrancar o se corta sin paso fallido | Dispositivo bloqueado o con la pantalla apagada. testigo enciende la pantalla y quita el bloqueo de deslizar antes de cada flow; con PIN, patrón o contraseña no puede | Con PIN, la corrida se detiene con código 2 y lo dice: el dev quita el bloqueo del dispositivo de pruebas (`adb shell locksettings clear --old <PIN>` en un emulador) |
| «Corrida interrumpida: … no estuvo listo» (código 2) | El dispositivo no terminó de arrancar, o se reinició, y no volvió en 3 minutos | No es del flow ni de la app. El dev espera a que el dispositivo termine de arrancar y repite; `summary.md` dice cuántas corridas no se ejecutaron |
| Un flow dice «el dispositivo se reinició … no lo tomes como un defecto de la app» | El emulador o el teléfono se reinició antes o durante ese flow (`boot_id` distinto) | Repite el flow. Si pasa seguido, es del dispositivo: poca memoria, un build que lo tumba, un emulador sin recursos |
| Un flow dice «la pantalla estaba apagada al terminar este flow» | El teléfono la apagó mientras el flow esperaba sin tocarla | El dev sube el tiempo: `adb shell settings put system screen_off_timeout 1800000` |
| Un flow dice «adb perdió la conexión con el dispositivo durante este flow» | Cable, wifi o el servidor de adb | Repite el flow; si pasa seguido, el dev revisa el cable o la red |
| «superó el tiempo máximo» (la pantalla de ese momento está en `timeout.png`) | Maestro se colgó (por ejemplo, tras cerrar la app con Atrás) o el flow es más largo que `--flow-timeout` | Repite el flow; si es largo de verdad, sube `--flow-timeout`. testigo ya corta Maestro y reinstala su driver en el flow siguiente |
| «algo cerró a Maestro antes de que terminara el flow (código 137…)» | Casi siempre, a la máquina se le acabó la memoria y el sistema cerró Maestro | No es del flow. El dev cierra lo que no use (otro emulador, un Gradle en marcha) y repite |
