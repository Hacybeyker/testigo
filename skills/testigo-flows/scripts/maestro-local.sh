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
  echo "maestro-local.sh no ejecuta «$1»: puede enviar datos fuera de esta máquina." >&2
  echo "Acepta hierarchy, check-syntax, test (sin --analyze) y --version." >&2
  exit 3
}

command=""
previous=""
review=(run --dry-run) # lo que `testigo` revisa antes de un `test`
flows=""
for arg in "$@"; do
  # Todos los argumentos, también el valor de una opción: Maestro abre un @archivo esté donde esté.
  case "$arg" in
    @*) blocked "$arg" ;;
    --analyze* | --api-key* | --apiKey* | --api-url* | --apiUrl*) blocked "$arg" ;;
  esac
  option="$previous"
  previous="$arg"
  if [ -n "$command" ]; then
    case "$option" in -e | --env) review+=(--env "$arg"); continue ;; esac
    case "$arg" in
      --env=*) review+=(--env "${arg#--env=}") ;;
      -e?*) review+=(--env "${arg#-e}") ;;
      -*) ;;
      *) if [ -e "$arg" ]; then review+=(--flows "$arg"); flows=1; fi ;;
    esac
    continue
  fi
  case "$option" in --device | --udid | --platform | -p) continue ;; esac
  case "$arg" in
    hierarchy | check-syntax | test | --version | -v | --help | -h) command="$arg" ;;
    --device | --udid | --platform | -p) ;;
    --device=* | --udid=* | --platform=* | --verbose | --no-ansi) ;;
    *) blocked "$arg" ;;
  esac
done
if [ -z "$command" ]; then
  echo "Falta el comando: hierarchy, check-syntax, test o --version." >&2
  exit 2
fi

# `test` ejecuta el flow, con su JavaScript: antes pasa por la misma política que `testigo run`.
if [ "$command" = test ]; then
  if [ -z "$flows" ]; then
    echo "No encuentro el flow que pide test." >&2
    exit 2
  fi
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

# El mismo orden de búsqueda que testigo: PATH, $MAESTRO_DIR/bin y ~/.maestro/bin.
bin=$(command -v maestro || true)
[ -z "$bin" ] && [ -n "${MAESTRO_DIR:-}" ] && [ -x "$MAESTRO_DIR/bin/maestro" ] && bin="$MAESTRO_DIR/bin/maestro"
[ -z "$bin" ] && [ -x "$HOME/.maestro/bin/maestro" ] && bin="$HOME/.maestro/bin/maestro"
if [ -z "$bin" ]; then
  echo "No encuentro maestro. Ejecuta testigo setup en la carpeta de la suite." >&2
  exit 2
fi

exec "$bin" "$@"
