#!/usr/bin/env bash
# Ejecuta Maestro con el mismo entorno local-only que usa testigo:
# sin analytics, sin consulta de versión y sin las claves de IA ni de Maestro Cloud.
# Solo deja pasar lo que se queda en la máquina: cloud, record, login o test --analyze usan direcciones fijas de Maestro.
# Uso: maestro-local.sh hierarchy --compact
#      maestro-local.sh check-syntax flows/x/caso.yaml
#      maestro-local.sh test flows/x/exploracion.yaml
# Códigos de salida: el de Maestro; 2 si no está instalado, falta el comando o testigo no pudo revisar el flow; 3 si el
# comando no es local o el flow no cumple la política.
set -euo pipefail

blocked() {
  echo "maestro-local.sh no ejecuta «${1}»: puede enviar datos fuera de esta máquina, o no lo conozco." >&2
  echo "Acepta hierarchy, check-syntax, test <flow.yaml> [-e CLAVE=valor] y --version." >&2
  exit 3
}

incomplete() {
  echo "$1" >&2
  exit 2
}

# Lo que Maestro abre o envía esté donde esté: un @archivo de argumentos puede traer cualquier comando.
for arg in "$@"; do
  case "$arg" in
    @* | --analyze* | --api-key* | --apiKey* | --api-url* | --apiUrl*) blocked "$arg" ;;
  esac
done

# Las opciones globales, hasta el comando.
position=1
command=""
while [ "$position" -le "$#" ] && [ -z "$command" ]; do
  arg="${!position}"
  case "$arg" in
    --device | --udid | --platform | -p) position=$((position + 2)) ;;
    --device=* | --udid=* | --platform=* | --verbose | --no-ansi) position=$((position + 1)) ;;
    hierarchy | check-syntax | test) command="$arg" ;;
    --version | -v | --help | -h)
      [ "$#" -eq "$position" ] || blocked "$*"
      command="$arg"
      ;;
    *) blocked "$arg" ;;
  esac
done
[ -n "$command" ] || incomplete "Falta el comando: hierarchy, check-syntax, test o --version."

# `test` ejecuta el flow, con su JavaScript: antes pasa por la misma política que `testigo run`. Solo archivos y las opciones de
# esta lista: con una carpeta, o con --continuous, Maestro podría ejecutar algo distinto de lo revisado.
if [ "$command" = test ]; then
  review=(run --dry-run)
  flows=0
  value_of=""
  for arg in "${@:position+1}"; do
    case "$value_of" in
      "") ;;
      env) review+=(--env "$arg"); value_of=""; continue ;;
      *) value_of=""; continue ;;
    esac
    case "$arg" in
      -e | --env) value_of="env" ;;
      --env=*) review+=(--env "${arg#--env=}") ;;
      --device | --udid | --format | --output | --test-output-dir | --debug-output) value_of=other ;;
      --device=* | --udid=* | --format=* | --output=* | --test-output-dir=* | --debug-output=*) ;;
      --reinstall-driver | --no-reinstall-driver | --no-ansi) ;;
      -*) blocked "test $arg" ;;
      *.yaml | *.yml)
        [ -f "$arg" ] || incomplete "No existe el flow $arg."
        review+=(--flows "$arg")
        flows=$((flows + 1))
        ;;
      *) incomplete "test necesita la ruta de un flow (.yaml), no «${arg}»." ;;
    esac
  done
  [ "$flows" -gt 0 ] || incomplete "test necesita la ruta de un flow (.yaml)."
  command -v testigo >/dev/null || incomplete "No encuentro testigo, que revisa el flow antes de ejecutarlo. Abre otra terminal o agrega ~/.local/bin al PATH."
  code=0
  output=$(testigo "${review[@]}" 2>&1) || code=$?
  if [ "$code" -ne 0 ]; then
    printf '%s\n' "$output" | tail -n 20 >&2
    echo "maestro-local.sh no ejecuta el flow: testigo run --dry-run terminó con código $code. Córrelo desde la suite." >&2
    exit "$code"
  fi
fi

for var in $(env | sed -n 's/^\(MAESTRO_CLI_AI_[A-Za-z0-9_]*\)=.*/\1/p'); do
  unset "$var"
done
unset MAESTRO_CLOUD_API_KEY

export MAESTRO_CLI_NO_ANALYTICS=1
export MAESTRO_DISABLE_UPDATE_CHECK=true
export MAESTRO_API_URL=http://127.0.0.1:9
export MAESTRO_CLOUD_API_URL=http://127.0.0.1:9
export MAESTRO_CLI_ANALYSIS_NOTIFICATION_DISABLED=true
# Un proxy local donde no escucha nadie, como en testigo run: por HTTP, Maestro solo llega a esta máquina.
no_network="-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9 -Dhttp.nonProxyHosts=localhost"
# Con una comilla sin cerrar, el script de arranque de Maestro pierde todas las opciones; esta variable no pasa por él.
case "${JAVA_OPTS:-}${MAESTRO_OPTS:-}" in
  *[\'\"\\]*) export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} $no_network" ;;
esac
export MAESTRO_OPTS="${MAESTRO_OPTS:-} $no_network"
# La JVM la aplica después de la línea de comandos: un proxy que venga aquí ganaría.
if [ -n "${_JAVA_OPTIONS:-}" ]; then
  export _JAVA_OPTIONS="$_JAVA_OPTIONS $no_network"
fi

# El mismo orden de búsqueda que testigo: PATH, $MAESTRO_DIR/bin y ~/.maestro/bin.
bin=$(command -v maestro || true)
[ -z "$bin" ] && [ -n "${MAESTRO_DIR:-}" ] && [ -x "$MAESTRO_DIR/bin/maestro" ] && bin="$MAESTRO_DIR/bin/maestro"
[ -z "$bin" ] && [ -x "$HOME/.maestro/bin/maestro" ] && bin="$HOME/.maestro/bin/maestro"
if [ -z "$bin" ]; then
  echo "No encuentro maestro. Ejecuta testigo setup en la carpeta de la suite." >&2
  exit 2
fi

exec "$bin" "$@"
