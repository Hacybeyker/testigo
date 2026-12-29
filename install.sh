#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# Instalador de testigo (https://github.com/Hacybeyker/testigo) para macOS y Linux.
#
#   curl -fsSL https://raw.githubusercontent.com/Hacybeyker/testigo/HEAD/install.sh | bash
#   curl -fsSL https://raw.githubusercontent.com/Hacybeyker/testigo/HEAD/install.sh | TESTIGO_VERSION=0.2.0 bash
#
# Baja el release de GitHub, verifica su SHA-256 y lo deja en ~/.testigo/cli/<versión>, con ~/.testigo/cli/current
# apuntando a la versión activa y ~/.local/bin/testigo apuntando a current. No usa sudo, no edita el perfil de la
# terminal y no envía nada: Java, Maestro, el Android SDK y el PATH los configura después `testigo setup`.
#
# Está escrito en POSIX sh (corre igual con el bash 3.2 de macOS y con dash) y todo vive en funciones: la última
# línea llama a main, así que si la descarga de este script se corta no se ejecuta nada a medias.

set -eu

TESTIGO_REPO="Hacybeyker/testigo"
TESTIGO_RELEASES="https://github.com/$TESTIGO_REPO/releases"
TESTIGO_SCRIPT="https://raw.githubusercontent.com/$TESTIGO_REPO/HEAD/install.sh"
VERSION_PATTERN='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'
# Sin esto, curl espera para siempre a una red que deja de responder. Una descarga lenta no se corta.
CURL_LIMITS="--connect-timeout 15 --speed-limit 1000 --speed-time 30"

# Lo que se va resolviendo. Variables globales con prefijo: POSIX sh no tiene `local`.
work=""
version=""
cli_dir=""
sha_cmd=""
platform_os=""
platform_arch=""

# --- Mensajes ---------------------------------------------------------------------------------------------

say() { printf '%s\n' "$*"; }
warn() { printf '! %s\n' "$*" >&2; }
fail() { printf 'Error: %s\n' "$*" >&2; exit 1; }
# Entorno o uso: código 2, como testigo.
fail_env() { printf 'Error: %s\n' "$*" >&2; exit 2; }

# /Users/ana/.testigo/cli → ~/.testigo/cli
# shellcheck disable=SC2088 # la ~ es para mostrar, no para expandir
tilde() {
    case "$1" in
        "$HOME"/*) printf '~/%s' "${1#"$HOME"/}" ;;
        *) printf '%s' "$1" ;;
    esac
}

usage() {
    cat <<EOF
Instalador de testigo para macOS y Linux.

Uso:
  curl -fsSL https://raw.githubusercontent.com/$TESTIGO_REPO/HEAD/install.sh | bash
  curl -fsSL https://raw.githubusercontent.com/$TESTIGO_REPO/HEAD/install.sh | bash -s -- --uninstall
  sh install.sh [--uninstall | --help]

Variables:
  TESTIGO_VERSION   versión a instalar, por ejemplo 0.2.0 (por defecto, la última publicada)
  TESTIGO_HOME      carpeta de testigo (por defecto, ~/.testigo); las versiones van en cli/
  TESTIGO_BIN_DIR   dónde va el enlace testigo (por defecto, ~/.local/bin)
  TESTIGO_ARCHIVE   instala un .zip o .tar.gz local, con su .sha256 al lado, sin descargar nada

Qué hace:
  - Descarga de $TESTIGO_RELEASES el archivo de la versión y su .sha256,
    por HTTPS, y verifica el SHA-256 antes de instalar.
  - Instala en \$TESTIGO_HOME/cli/<versión>, apunta cli/current a ella y crea el enlace en \$TESTIGO_BIN_DIR.
  - No usa sudo, no edita el perfil de la terminal y no envía datos a ningún lado.
  - Después, \`testigo setup\` revisa Java, Maestro, el Android SDK y el PATH, con tu confirmación.

--uninstall quita las versiones de \$TESTIGO_HOME/cli y el enlace. No toca nada que no haya puesto este instalador.
EOF
}

# --- Plataforma y herramientas ------------------------------------------------------------------------

has() { command -v "$1" >/dev/null 2>&1; }

# Cómo instalar un comando que falta, según el gestor de paquetes que haya. Como root, sin sudo.
install_hint() {
    if [ "$(id -u 2>/dev/null || echo 1)" = 0 ]; then hint_sudo=""; else hint_sudo="sudo "; fi
    if [ "$platform_os" = macos ]; then
        if has brew; then printf 'brew install %s' "$1"; else printf 'Homebrew (https://brew.sh) y luego brew install %s' "$1"; fi
    elif has apt-get; then printf '%sapt-get install -y %s' "$hint_sudo" "$1"
    elif has dnf; then printf '%sdnf install -y %s' "$hint_sudo" "$1"
    elif has yum; then printf '%syum install -y %s' "$hint_sudo" "$1"
    elif has apk; then printf '%sapk add %s' "$hint_sudo" "$1"
    elif has pacman; then printf '%spacman -S %s' "$hint_sudo" "$1"
    else printf 'el gestor de paquetes de tu sistema (%s)' "$1"
    fi
}

detect_platform() {
    case "$(uname -s)" in
        Darwin) platform_os=macos ;;
        Linux) platform_os=linux ;;
        MINGW* | MSYS* | CYGWIN*)
            fail_env "este instalador es para macOS y Linux. En Windows, usa WSL, o el zip del release con bin\\testigo.bat (sin probar todavía)." ;;
        *) fail_env "sistema no soportado: $(uname -s). testigo funciona en macOS y Linux." ;;
    esac
    case "$(uname -m)" in
        arm64 | aarch64) platform_arch=arm64 ;;
        x86_64 | amd64) platform_arch=x86_64 ;;
        *)
            platform_arch=$(uname -m)
            warn "arquitectura sin probar: $platform_arch. testigo funciona con un Java 17 o más que instales tú; testigo setup no puede descargarlo para esta arquitectura." ;;
    esac
    if [ -f /etc/alpine-release ]; then
        warn "Alpine usa musl: testigo setup no puede descargar Java aquí. Instálalo con: apk add openjdk17"
    fi
}

# El SHA-256: sha256sum en Linux, shasum en macOS.
detect_sha() {
    if has sha256sum; then sha_cmd="sha256sum"
    elif has shasum; then sha_cmd="shasum -a 256"
    else fail_env "falta sha256sum o shasum para verificar la descarga. Instala uno con: $(install_hint coreutils)"
    fi
}

sha256_of() {
    # shellcheck disable=SC2086 # sha_cmd lleva el comando y su opción
    $sha_cmd "$1" | awk '{print tolower($1)}'
}

# --- Versión y descarga ------------------------------------------------------------------------------

valid_version() { printf '%s' "$1" | grep -Eq "$VERSION_PATTERN"; }

# $1 es una versión que puso este instalador, y no una carpeta de otra cosa que se llama igual.
is_ours() {
    [ -d "$1" ] && [ ! -L "$1" ] && valid_version "$(basename "$1")" || return 1
    # Con su jar también es de testigo, aunque le falte bin/: así una instalación dañada se puede reparar.
    { [ -f "$1/bin/testigo" ] && [ -d "$1/lib" ]; } || [ -f "$1/lib/testigo-$(basename "$1").jar" ]
}

# $1 es un .jar entero: termina con el cierre de un zip. Uno cortado a la mitad no lo tiene.
whole_jar() {
    [ -f "$1" ] || return 1
    case "$(tail -c 22 "$1" | od -An -tx1 | tr -d ' \n')" in 504b0506*) return 0 ;; *) return 1 ;; esac
}

# $1 está completa y arranca. Con código 2 también está bien: solo le falta Java, que lo descarga testigo setup.
works() {
    # --version no carga todos los jars: se mira que estén los que nombra su arranque, y bundletool.
    for works_jar in $(sed -n 's/^CLASSPATH=//p' "$1/bin/testigo" 2>/dev/null | tr ':' ' '); do
        whole_jar "$1/lib/${works_jar##*/}" || return 1
    done
    for works_jar in "$1"/tools/*.jar; do
        whole_jar "$works_jar" || return 1
    done
    works_code=0
    "$1/bin/testigo" --version >/dev/null 2>&1 || works_code=$?
    [ "$works_code" -eq 0 ] || [ "$works_code" -eq 2 ]
}

# La versión activa de $1 (una carpeta cli/), si un instalador murió con ella apartada: escribe dónde quedó.
set_aside() {
    [ -L "$1/current" ] || return 1
    aside_name=$(readlink "$1/current")
    if ! valid_version "$aside_name" || [ -e "$1/$aside_name" ]; then return 1; fi
    for aside_old in "$1"/.install.*/old; do
        if [ -f "$aside_old/lib/testigo-$aside_name.jar" ]; then printf '%s' "$aside_old"; return 0; fi
    done
    return 1
}

need_curl() { has curl || fail_env "falta curl. Instálalo con: $(install_hint curl)"; }

# Por qué falló curl, según su código ($1), y qué hacer.
curl_reason() {
    case "$1" in
        22) printf 'GitHub respondió con un error. Vuelve a intentar en unos minutos.' ;;
        23)
            printf 'No pude guardar el archivo: revisa si queda espacio en el disco y si puedes escribir en %s.' "$(tilde "$cli_dir")"
            case "$(command -v curl)" in
                /snap/*) printf ' El curl de snap no puede escribir en carpetas ocultas: usa el de tu sistema, con %s' "$(install_hint curl)" ;;
            esac ;;
        28) printf 'La red dejó de responder. Revisa la conexión o el proxy (HTTPS_PROXY).' ;;
        60 | 77) printf 'No reconozco el certificado del servidor, y suele ser por el proxy de una empresa. Pide el certificado a tu equipo de TI y apunta CURL_CA_BUNDLE a ese archivo.' ;;
        *) printf 'Revisa la conexión o el proxy (HTTPS_PROXY).' ;;
    esac
}

# Un código de curl ($1) que va a ser el mismo por más que se reintente: sin espacio, o un certificado desconocido.
curl_final() { case "$1" in 23 | 60 | 77) return 0 ;; *) return 1 ;; esac; }

# Pregunta por $1 y escribe el código HTTP y la URL final: `200 https://…`. Con `head` en $2, sin bajar el contenido.
# Sin respuesta, o si GitHub está ocupado, reintenta dos veces: un corte no es lo mismo que «no existe». Si no puede,
# termina con el código de curl.
probe() {
    for probe_left in 2 1 0; do
        probe_code=0
        # shellcheck disable=SC2086 # CURL_LIMITS lleva varias opciones
        probe_out=$(curl --proto '=https' --tlsv1.2 $CURL_LIMITS -sSL ${2:+-I} -o /dev/null -w '%{http_code} %{url_effective}' "$1") || probe_code=$?
        if [ "$probe_code" = 0 ]; then
            case "$probe_out" in
                429* | 5*) probe_code=22 ;;
                *) printf '%s' "$probe_out"; return 0 ;;
            esac
        fi
        if curl_final "$probe_code"; then break; fi
        if [ "$probe_left" -gt 0 ]; then
            warn "GitHub no respondió: reintento en 2 segundos (quedan $probe_left)."
            sleep 2
        fi
    done
    return "$probe_code"
}

# La última versión, desde la redirección de releases/latest: sin la API de GitHub ni su límite de consultas.
latest_version() {
    need_curl
    latest_out=$(probe "$TESTIGO_RELEASES/latest" head) ||
        fail "no pude consultar la última versión en $TESTIGO_RELEASES. $(curl_reason $?)"
    case "$latest_out" in
        "200 "*/releases/tag/v*) printf '%s' "${latest_out##*/releases/tag/v}" ;;
        "200 "* | "404 "*) fail "no encontré un release publicado en $TESTIGO_RELEASES." ;;
        *) fail "GitHub respondió ${latest_out%% *} al consultar la última versión. Vuelve a intentar en unos minutos, o indica TESTIGO_VERSION." ;;
    esac
}

# Descarga $1 en $2, con hasta tres reintentos. Con terminal y sin un tercer argumento `quiet`, con barra de progreso.
# Si no puede, termina con el código de curl. No usa --retry: con él, el curl 8.14.1 de macOS sale con 0 aunque la descarga
# se corte (corregido en la 8.15.0).
download() {
    if [ -t 2 ] && [ "${3:-}" != quiet ]; then download_progress="--progress-bar"; else download_progress="-sS"; fi
    for download_left in 3 2 1 0; do
        download_code=0
        # shellcheck disable=SC2086 # CURL_LIMITS lleva varias opciones
        curl --proto '=https' --tlsv1.2 $CURL_LIMITS -fL "$download_progress" -o "$2" "$1" || download_code=$?
        if [ "$download_code" = 0 ] || curl_final "$download_code"; then break; fi
        if [ "$download_left" -gt 0 ]; then
            warn "la descarga falló: reintento en 2 segundos (quedan $download_left)."
            sleep 2
        fi
    done
    return "$download_code"
}

# true si existe $1 (un archivo pequeño del release): para saber qué formatos publicó esa versión.
remote_exists() {
    remote_out=$(probe "$1") || fail "no pude consultar $TESTIGO_RELEASES. $(curl_reason $?)"
    case "$remote_out" in
        "200 "*) return 0 ;;
        "404 "*) return 1 ;;
        *) fail "GitHub respondió ${remote_out%% *} al buscar la versión en $TESTIGO_RELEASES. Vuelve a intentar en unos minutos." ;;
    esac
}

# Compara el SHA-256 de $1 con el de su archivo .sha256 ($2), con el formato `hash  nombre`.
verify() {
    verify_expected=$(awk 'NR == 1 {print tolower($1)}' "$2")
    verify_actual=$(sha256_of "$1")
    if [ -z "$verify_expected" ] || [ "$verify_expected" != "$verify_actual" ]; then
        fail "el SHA-256 de $(basename "$1") no coincide con el publicado. No instalé nada.
  esperado: ${verify_expected:-(vacío)}
  obtenido: $verify_actual"
    fi
}

extract() {
    case "$1" in
        *.tar.gz) tar -xzf "$1" -C "$2" ;;
        *.zip) unzip -q "$1" -d "$2" ;;
    esac
}

# --- Instalación -------------------------------------------------------------------------------------

cleanup() {
    clean_work
    unlock
}

clean_work() {
    if [ -z "$work" ] || [ ! -d "$work" ]; then return 0; fi
    # Se cortó al cambiar una versión por la nueva: vuelve la que estaba.
    if [ -d "$work/old" ] && [ ! -e "$cli_dir/$version" ]; then mv "$work/old" "$cli_dir/$version" || return 0; fi
    rm -rf "$work"
}

# Un solo instalador a la vez cambia cli/: dos se cruzarían entre apartar una versión y poner la otra. No cubre la descarga, así
# que dura un instante. Es un enlace con el pid de su dueño, que se crea en un solo paso; el de uno que murió se quita.
lock() {
    lock_tries=0
    until ln -s "$$" "$cli_dir/.install.lock" 2>/dev/null; do
        # Sin permisos no hay candado que valga: el paso siguiente dice el motivo.
        [ -w "$cli_dir" ] || return 0
        lock_tries=$((lock_tries + 1))
        lock_pid=$(readlink "$cli_dir/.install.lock" 2>/dev/null) || lock_pid=
        if [ -n "$lock_pid" ] && ! kill -0 "$lock_pid" 2>/dev/null || [ "$lock_tries" -gt 300 ]; then
            if [ "$(readlink "$cli_dir/.install.lock" 2>/dev/null)" = "$lock_pid" ]; then rm -f "$cli_dir/.install.lock"; fi
            [ "$lock_tries" -le 310 ] || return 0
            continue
        fi
        if [ "$lock_tries" -eq 10 ]; then say "Otro install.sh está terminando en $(tilde "$cli_dir"): lo espero."; fi
        sleep 0.2 2>/dev/null || sleep 1
    done
}

unlock() {
    if [ "$(readlink "$cli_dir/.install.lock" 2>/dev/null)" = "$$" ]; then rm -f "$cli_dir/.install.lock"; fi
}

# Elige el archivo de $1 (versión) y lo deja en $work, verificado. Imprime su ruta.
fetch_release() {
    need_curl
    fetch_base="$TESTIGO_RELEASES/download/v$1"
    fetch_name=""
    # .tar.gz si la versión lo publica y hay tar; si no, el zip (0.2.0 y anteriores solo tienen zip).
    if remote_exists "$fetch_base/testigo-$1.tar.gz.sha256"; then
        if has tar; then
            fetch_name="testigo-$1.tar.gz"
        elif has unzip && remote_exists "$fetch_base/testigo-$1.zip.sha256"; then
            fetch_name="testigo-$1.zip"
        else
            fail_env "falta tar para descomprimir testigo $1. Instálalo con: $(install_hint tar)"
        fi
    elif remote_exists "$fetch_base/testigo-$1.zip.sha256"; then
        has unzip || fail_env "testigo $1 se publica solo en .zip y falta unzip. Instálalo con: $(install_hint unzip)"
        fetch_name="testigo-$1.zip"
    else
        fail "no existe la versión $1 en $TESTIGO_RELEASES (o no trae su .sha256)."
    fi
    say "Descargando ${fetch_name} de github.com/${TESTIGO_REPO}…" >&2
    download "$fetch_base/$fetch_name.sha256" "$work/$fetch_name.sha256" quiet >&2 ||
        fail "no pude descargar $fetch_name.sha256. $(curl_reason $?)"
    download "$fetch_base/$fetch_name" "$work/$fetch_name" >&2 ||
        fail "no pude descargar $fetch_name. $(curl_reason $?)"
    verify "$work/$fetch_name" "$work/$fetch_name.sha256"
    printf '%s' "$work/$fetch_name"
}

# Un archivo local (TESTIGO_ARCHIVE), con su .sha256 al lado.
check_archive() {
    case "$1" in
        *.tar.gz) has tar || fail_env "falta tar. Instálalo con: $(install_hint tar)" ;;
        *.zip) has unzip || fail_env "falta unzip. Instálalo con: $(install_hint unzip)" ;;
        *) fail_env "TESTIGO_ARCHIVE debe ser un .zip o un .tar.gz: $1" ;;
    esac
    [ -f "$1" ] || fail_env "no existe TESTIGO_ARCHIVE: $1"
    [ -f "$1.sha256" ] || fail_env "falta $(basename "$1").sha256 junto a TESTIGO_ARCHIVE: sin él no puedo verificarlo."
    if [ -z "${TESTIGO_VERSION:-}" ] && ! valid_version "$(version_from_archive "$1")"; then
        fail_env "no reconozco la versión en el nombre de $(basename "$1"): devuélvele su nombre (testigo-<versión>.tar.gz) o indícala con TESTIGO_VERSION."
    fi
}

# La versión desde el nombre del archivo: testigo-0.2.0.zip → 0.2.0.
version_from_archive() {
    archive_base=$(basename "$1")
    archive_base=${archive_base%.zip}
    archive_base=${archive_base%.tar.gz}
    printf '%s' "${archive_base#testigo-}"
}

# El archivo $1 de verdad, siguiendo sus enlaces: POSIX no tiene readlink -f.
real_file() {
    real_f=$1
    real_n=0
    while [ -L "$real_f" ] && [ "$real_n" -lt 20 ]; do
        real_l=$(readlink "$real_f")
        case "$real_l" in
            /*) real_f=$real_l ;;
            *) real_f=$(dirname "$real_f")/$real_l ;;
        esac
        real_n=$((real_n + 1))
    done
    (cd -P "$(dirname "$real_f")" 2>/dev/null && printf '%s/%s' "$(pwd)" "$(basename "$real_f")")
}

# La carpeta física del archivo $1.
real_dir() { real_out=$(real_file "$1") && dirname "$real_out"; }

# El uid del dueño de $1.
owner_of() {
    # shellcheck disable=SC2012 # stat no tiene las mismas opciones en macOS y Linux
    ls -dn "$1" | awk '{print $3}'
}

# Con sudo, HOME suele seguir siendo el de la persona: lo instalado quedaría de root, y ni testigo setup ni la próxima
# actualización podrían escribir ahí. root en un contenedor, sin sudo, sí puede instalar, y también en una carpeta compartida.
refuse_sudo() {
    if [ "$(id -u 2>/dev/null)" != 0 ] || [ -z "${SUDO_UID:-}" ] || [ "$SUDO_UID" = 0 ]; then return 0; fi
    if [ "$(owner_of "$HOME")" != "$SUDO_UID" ]; then return 0; fi
    case "$cli_dir:$bin_dir/" in "${HOME%/}"/*|*:"${HOME%/}"/*) ;; *) return 0 ;; esac
    fail_env "no uses sudo: testigo se instala en tu carpeta personal, y quedaría de root. Vuelve a ejecutar la misma línea sin sudo."
}

# Si lo que hay de $1 dentro de la carpeta personal es de otro usuario, cómo recuperarlo. Pasa si antes se instaló con sudo.
owner_hint() {
    owner_dir=$1
    while [ ! -e "$owner_dir" ]; do owner_dir=$(dirname "$owner_dir"); done
    case "$owner_dir" in "$HOME"/*) ;; *) return 0 ;; esac
    if [ "$(owner_of "$owner_dir")" = "$(id -u)" ]; then return 0; fi
    # shellcheck disable=SC2016 # el $(id -un) lo ejecuta la persona
    printf ' Es de otro usuario, quizá por un sudo anterior. Recupérala con: sudo chown -R "$(id -un)" "%s"' "$owner_dir"
}

# El enlace en $1 apunta a algo dentro de $2.
link_points_into() {
    [ -L "$1" ] || return 1
    case "$(readlink "$1")" in
        "$2"/*) return 0 ;;
        *) return 1 ;;
    esac
}

# Una carpeta que indicó el usuario, absoluta y sin la / final: los enlaces que se crean con ella se reconocen después.
absolute() {
    # shellcheck disable=SC2088 # la ~ llega escrita cuando la variable va entre comillas
    case "$1" in
        /*) absolute_path=$1 ;;
        "~") absolute_path=$HOME ;;
        "~/"*) absolute_path=$HOME/${1#??} ;;
        *) absolute_path=$PWD/${1#./} ;;
    esac
    while [ "${absolute_path%/}" != "$absolute_path" ]; do absolute_path=${absolute_path%/}; done
    printf '%s' "$absolute_path"
}

resolve_paths() {
    bin_dir=$(absolute "${TESTIGO_BIN_DIR:-$HOME/.local/bin}")
    link="$bin_dir/testigo"
    cli_dir="$(absolute "${TESTIGO_HOME:-$HOME/.testigo}")/cli"
    # Sin TESTIGO_HOME, se sigue en la carpeta que se usó al instalar: el enlace apunta a ella.
    if [ -z "${TESTIGO_HOME:-}" ] && [ -L "$link" ]; then
        linked=$(readlink "$link")
        linked_cli=${linked%/current/bin/testigo}
        if [ "$linked_cli" != "$linked" ] && [ "$linked_cli" != "$cli_dir" ] && [ "${linked_cli##*/}" = cli ] &&
            [ -L "$linked_cli/current" ] && { is_ours "$linked_cli/$(readlink "$linked_cli/current")" || set_aside "$linked_cli" >/dev/null; }; then
            cli_dir=$linked_cli
            say "testigo está instalado en $(tilde "${cli_dir%/cli}"): sigo ahí."
        fi
    fi
    link_target="$cli_dir/current/bin/testigo"
}

# Lo que este instalador va a cambiar en cli/ tiene que ser suyo: TESTIGO_HOME puede ser una carpeta con otras cosas.
check_cli_dir() {
    if [ -e "$cli_dir/current" ] && [ ! -L "$cli_dir/current" ]; then
        fail "$(tilde "$cli_dir/current") no es un enlace: no la toco. Muévela y vuelve a intentar."
    fi
    # Uno roto con nombre de versión es de testigo: se borró esa carpeta a mano.
    if [ -L "$cli_dir/current" ] && ! valid_version "$(readlink "$cli_dir/current")" ||
        { [ -e "$cli_dir/current" ] && ! is_ours "$cli_dir/$(readlink "$cli_dir/current")"; }; then
        fail "$(tilde "$cli_dir/current") apunta a $(readlink "$cli_dir/current") y no es de testigo: no lo toco. Usa otra carpeta en TESTIGO_HOME."
    fi
    if { [ -e "$cli_dir/$version" ] || [ -L "$cli_dir/$version" ]; } && ! is_ours "$cli_dir/$version"; then
        fail "ya existe $(tilde "$cli_dir/$version") y no es de testigo: no la toco. Muévela, o usa otra carpeta en TESTIGO_HOME."
    fi
}

# Deja $version en cli/. Si algo falla, la que estaba sigue ahí.
place_version() {
    # Todo lo temporal dentro de cli/: mismo disco que el destino y solo para este usuario.
    work=$(mktemp -d "$cli_dir/.install.XXXXXX") || fail "no pude crear una carpeta temporal en $(tilde "$cli_dir").$(owner_hint "$cli_dir")"
    printf '%s\n' "$$" >"$work/pid"
    if [ -d "$cli_dir/$version" ]; then place_new=false; else place_new=true; fi
    # Antes de descargar nada: en un disco noexec, `test -x` no siempre lo ve.
    printf '#!/bin/sh\n' >"$work/exec"
    chmod +x "$work/exec"
    "$work/exec" 2>/dev/null ||
        fail_env "el disco de $(tilde "$cli_dir") no deja ejecutar programas (noexec). Usa una carpeta de otro disco en TESTIGO_HOME."

    if [ -n "${TESTIGO_ARCHIVE:-}" ]; then
        verify "$TESTIGO_ARCHIVE" "$TESTIGO_ARCHIVE.sha256"
        archive=$TESTIGO_ARCHIVE
    else
        archive=$(fetch_release "$version")
    fi

    mkdir "$work/x"
    extract "$archive" "$work/x" 2>"$work/extract.log" ||
        fail "no pude descomprimir $(basename "$archive"): revisa si queda espacio en el disco ($(head -n 1 "$work/extract.log"))."
    unpacked="$work/x/testigo-$version"
    [ -x "$unpacked/bin/testigo" ] || fail "$(basename "$archive") no trae testigo-$version/bin/testigo."

    lock
    # Otra instalación dejó esta versión mientras tanto: sirve la suya.
    if [ "$place_new" = true ] && is_ours "$cli_dir/$version" && works "$cli_dir/$version"; then return 0; fi
    place_ok=true
    if [ -d "$cli_dir/$version" ]; then mv "$cli_dir/$version" "$work/old" 2>/dev/null || place_ok=false; fi
    # Con la vieja todavía ahí, la nueva quedaría dentro de ella.
    if [ "$place_ok" = false ] || ! mv "$unpacked" "$cli_dir/$version" 2>/dev/null; then
        fail "no pude dejar testigo en $(tilde "$cli_dir/$version"). Lo que estaba sigue igual."
    fi
}

# Un enlace en $2 a $1. ln -sf borra el que está y crea otro: con otra instalación a la vez puede fallar entre los dos pasos.
relink() {
    for _ in 1 2 3 4 5 6; do
        if ln -sfn "$1" "$2" 2>/dev/null || [ "$(readlink "$2")" = "$1" ]; then return 0; fi
    done
    return 1
}

# Un kill -9 entre los dos mv de place_version deja la versión activa solo en su carpeta temporal: se devuelve.
recover() {
    recover_old=$(set_aside "$cli_dir") || return 0
    # Si ese instalador sigue corriendo, está justo entre los dos mv: termina él. En Alpine, kill -0 "" responde que sí.
    recover_pid=$(cat "${recover_old%/old}/pid" 2>/dev/null) || recover_pid=
    if [ -n "$recover_pid" ] && kill -0 "$recover_pid" 2>/dev/null; then return 0; fi
    mv "$recover_old" "$cli_dir/$(readlink "$cli_dir/current")"
}

# Borra $1, una versión. Primero le quita el nombre: si se corta a la mitad, no queda una versión incompleta.
remove_version() {
    trash=$(mktemp -d "$cli_dir/.install.XXXXXX") || return 1
    mv "$1" "$trash/" || { rmdir "$trash"; return 1; }
    rm -rf "$trash"
}

install_testigo() {
    resolve_paths
    refuse_sudo
    detect_sha
    if [ -n "${TESTIGO_ARCHIVE:-}" ]; then
        check_archive "$TESTIGO_ARCHIVE"
        version="${TESTIGO_VERSION:-$(version_from_archive "$TESTIGO_ARCHIVE")}"
    else
        version="${TESTIGO_VERSION:-$(latest_version)}"
    fi
    version="${version#v}"
    valid_version "$version" || fail_env "versión inválida: $version (se espera algo como 0.2.0)."

    if ! mkdir -p "$cli_dir" 2>/dev/null; then
        dir_hint=$(owner_hint "$cli_dir")
        fail_env "no puedo crear $(tilde "$cli_dir").${dir_hint:- Usa otra carpeta en TESTIGO_HOME, y en TESTIGO_BIN_DIR para el enlace.}"
    fi
    trap cleanup EXIT
    trap 'cleanup; exit 129' HUP
    trap 'cleanup; exit 130' INT
    trap 'cleanup; exit 143' TERM
    lock
    recover
    check_cli_dir
    # Lo que dejó una instalación que murió sin poder limpiar (kill -9): de hace más de un día, por si hay otra en marcha.
    find "$cli_dir/." ! -name . -prune -name '.install.*' -mtime +0 -exec rm -rf {} + ||
        warn "no pude borrar lo que dejó otra instalación en $(tilde "$cli_dir")/.install.*"

    previous=""
    if [ -L "$cli_dir/current" ]; then previous=$(readlink "$cli_dir/current"); fi
    unlock

    # Volver a la versión anterior, o repetir la línea de instalación, no necesita bajar nada.
    if [ -z "${TESTIGO_ARCHIVE:-}" ] && is_ours "$cli_dir/$version" && works "$cli_dir/$version"; then
        say "testigo $version ya está en esta máquina: no hace falta descargarlo."
        lock
    else
        place_version
    fi
    # Enlace relativo: sigue funcionando si se mueve TESTIGO_HOME.
    relink "$version" "$cli_dir/current" || fail "no pude activar la $version en $(tilde "$cli_dir/current").$(owner_hint "$cli_dir")"
    say "✔ testigo $version en $(tilde "$cli_dir/$version")"
    if [ -n "$previous" ] && [ "$previous" != "$version" ] && is_ours "$cli_dir/$previous"; then
        say "  Antes usabas la $previous. Para volver: curl -fsSL $TESTIGO_SCRIPT | TESTIGO_VERSION=$previous bash"
    fi

    # El enlace en el PATH: si ya hay un `testigo` que no es de este instalador, no se pisa.
    link_ok=true
    if ! mkdir -p "$bin_dir" 2>/dev/null || [ ! -w "$bin_dir" ]; then
        link_ok=false
        warn "no puedo escribir en $(tilde "$bin_dir"): no creé el enlace. Usa TESTIGO_BIN_DIR con una carpeta tuya; este instalador no usa sudo.$(owner_hint "$bin_dir")"
    elif [ -e "$link" ] && ! link_points_into "$link" "$cli_dir"; then
        link_ok=false
        warn "ya existe $(tilde "$link") y no es de este instalador: no lo toqué."
    elif [ -L "$link" ] && ! link_points_into "$link" "$cli_dir"; then
        # -e no ve un enlace roto: puede apuntar a un disco sin montar.
        link_ok=false
        warn "$(tilde "$link") es un enlace roto que no es de este instalador (apunta a $(readlink "$link")): no lo toqué. Si no lo usas, bórralo y vuelve a instalar."
    else
        relink "$link_target" "$link" || fail "no pude crear $(tilde "$link")."
        say "✔ $(tilde "$link") → $(tilde "$link_target")"
    fi

    # Se conservan la versión nueva y la anterior, para volver atrás con TESTIGO_VERSION. Si no cambió, no hay nada que quitar.
    if [ -n "$previous" ] && [ "$previous" != "$version" ]; then
        for old in "$cli_dir"/*; do
            old_name=$(basename "$old")
            if [ "$old_name" = "$version" ] || [ "$old_name" = "$previous" ] || ! is_ours "$old"; then continue; fi
            remove_version "$old" || warn "no pude borrar $(tilde "$old"), una versión vieja."
        done
    fi

    report "$cli_dir" "$bin_dir" "$link" "$link_ok"
}

# testigo setup ya configuró la terminal, y lo que puso sigue a la versión activa: cli/current en el PATH, o nada si ya
# estaba el enlace. Uno de antes de la 0.3.0 puso la carpeta de esa versión.
terminal_ready() {
    for ready_file in "$1/env.sh" "${XDG_CONFIG_HOME:-$HOME/.config}/fish/conf.d/testigo.fish"; do
        grep -qs 'testigo setup' "$ready_file" || continue
        ready_path=$(grep '# testigo$' "$ready_file" || true)
        case "$ready_path" in "" | */cli/current/bin*) return 0 ;; esac
    done
    return 1
}

# Qué quedó y qué sigue.
report() {
    report_cli=$1 report_bin=$2 report_link=$3 report_link_ok=$4
    report_exe="$report_cli/current/bin/testigo"

    report_code=0
    report_out=$("$report_exe" --version 2>/dev/null) || report_code=$?
    case "$report_code" in
        0) say "✔ $report_out" ;;
        2)
            if [ -f /etc/alpine-release ]; then report_java="Instálalo con: apk add openjdk17"; else report_java="testigo setup, en una terminal, ofrece descargarlo (sin root)."; fi
            warn "testigo necesita Java 17 o más y no encontré uno. $report_java" ;;
        *) warn "testigo no arranca (código $report_code): $("$report_exe" --version 2>&1 | tail -n 1)" ;;
    esac

    # El que la terminal va a ejecutar es el primero del PATH: esta versión (por cli/current o por el enlace) u otro, como
    # una instalación a mano o la versión anterior, si un setup de antes de la 0.3.0 dejó en el PATH su carpeta.
    report_first=$(command -v testigo 2>/dev/null || true)
    shadowed=false
    mine=false
    if [ -n "$report_first" ]; then
        report_first_dir=$(real_dir "$report_first")
        if [ "$report_first_dir" = "$(real_dir "$report_exe")" ]; then
            mine=true
        else
            shadowed=true
            case "$report_first_dir" in
                "$(cd -P "$report_cli" && pwd)"/*)
                    warn "tu terminal todavía usa otra versión, $(tilde "$report_first"): la dejó en el PATH un testigo setup anterior. El setup de esta versión (abajo) pone cli/current, que sigue sola a cada actualización." ;;
                *)
                    warn "tu terminal todavía usa otro testigo, que va antes en el PATH: $(tilde "$report_first"). El setup de esta instalación (abajo) deja la terminal en ella; después puedes borrar la otra." ;;
            esac
        fi
    fi

    # Una actualización con la terminal ya configurada por testigo setup: no hace falta otro.
    if [ "$mine" = true ] && terminal_ready "${report_cli%/*}"; then
        say ""
        say "Listo: tu terminal ya usa esta versión. No hace falta otro testigo setup;"
        say "  ejecútalo si quieres revisar Java, Maestro y el Android SDK de nuevo."
        return 0
    fi

    if [ "$report_link_ok" = true ]; then report_cmd="$(tilde "$report_link")"; else report_cmd="$(tilde "$report_exe")"; fi
    case ":$PATH:" in
        *":$report_bin:"*)
            # Sin el enlace, `testigo` a secas solo existe si cli/current ya está en el PATH.
            if [ "$shadowed" = false ] && { [ "$report_link_ok" = true ] || [ "$mine" = true ]; }; then report_cmd="testigo"; fi ;;
        *) say "  $(tilde "$report_bin") no está en tu PATH: testigo setup lo resuelve." ;;
    esac
    say ""
    say "Siguiente: $report_cmd setup"
    say "  Revisa Java, Maestro, el Android SDK y el PATH, y te pregunta antes de cambiar algo."
}

# Lo que dejó testigo setup en $1 y en el perfil, con el comando exacto para quitarlo. Este instalador no lo toca.
report_leftovers() {
    say "No toqué Maestro, el Android SDK ni tus suites."
    left_all=""
    # Con TESTIGO_HOME, la carpeta puede tener un jdk o un env.sh de otra herramienta. El JDK de testigo se usa por jdk/current.
    if [ -L "${1:?}/jdk/current" ]; then
        left_all="$left_all
    rm -rf \"${1:?}/jdk\""
    fi
    for left_file in "${1:?}/env.sh" "${XDG_CONFIG_HOME:-$HOME/.config}/fish/conf.d/testigo.fish"; do
        if grep -qs 'testigo setup' "$left_file"; then
            left_all="$left_all
    rm \"$left_file\""
        fi
    done
    for left_file in "${ZDOTDIR:-$HOME}/.zshrc" "$HOME/.bashrc" "$HOME/.bash_profile" "$HOME/.bash_login" "$HOME/.profile"; do
        # Sin la marca del final, el comando borraría también lo que sigue. Por un enlace, sed -i lo cambiaría por un archivo.
        if grep -qsx '# >>> testigo >>>' "$left_file" && grep -qsx '# <<< testigo <<<' "$left_file"; then
            left_all="$left_all
    sed -i.bak '/^# >>> testigo >>>\$/,/^# <<< testigo <<<\$/d' \"$(real_file "$left_file")\""
        fi
    done
    if [ -n "$left_all" ]; then
        say "Queda lo que puso testigo setup. Para quitarlo:$left_all"
    fi
}

uninstall_testigo() {
    resolve_paths
    if link_points_into "$link" "$cli_dir"; then
        rm -f "$link" 2>/dev/null || fail "no pude quitar $(tilde "$link").$(owner_hint "$bin_dir")"
        say "✔ quité $(tilde "$link")"
    elif [ -e "$link" ] || [ -L "$link" ]; then
        warn "dejé $(tilde "$link"): no es de este instalador."
    fi

    removed=false
    stuck=false
    for old in "$cli_dir"/*; do
        if ! is_ours "$old"; then continue; fi
        if remove_version "$old"; then removed=true; else stuck=true; warn "no pude borrar $(tilde "$old")."; fi
    done
    # Sin sus versiones, el de testigo ya está roto. Si aún lleva a otra carpeta, es de otra herramienta.
    if [ -L "$cli_dir/current" ] && valid_version "$(readlink "$cli_dir/current")" &&
        { [ ! -e "$cli_dir/current" ] || is_ours "$cli_dir/$(readlink "$cli_dir/current")"; }; then
        rm -f "$cli_dir/current"
        removed=true
    fi
    rm -rf "$cli_dir"/.install.* || stuck=true
    # Sin el enlace, la próxima vez no hay de dónde saber que la carpeta es otra.
    if [ "$stuck" = true ]; then
        if [ "$cli_dir" = "$HOME/.testigo/cli" ]; then again="vuelve a intentar"; else again="repite con TESTIGO_HOME=\"${cli_dir%/cli}\""; fi
        fail "quedó una parte de testigo en $(tilde "$cli_dir"): revisa sus permisos y ${again}.$(owner_hint "$cli_dir")"
    fi
    rmdir "$cli_dir" 2>/dev/null || true
    if [ "$removed" = false ]; then
        say "No hay nada instalado en $(tilde "$cli_dir")."
    elif [ -d "$cli_dir" ]; then
        say "✔ quité testigo de $(tilde "$cli_dir")"
        warn "dejé $(tilde "$cli_dir"): tiene otras cosas que no son de testigo."
    else
        say "✔ quité $(tilde "$cli_dir")"
    fi
    report_leftovers "${cli_dir%/cli}"
}

main() {
    [ -n "${HOME:-}" ] || fail_env "la variable HOME no está definida: apúntala a tu carpeta personal y vuelve a intentar."
    case "${1:-}" in
        "") detect_platform; install_testigo ;;
        --uninstall) uninstall_testigo ;;
        -h | --help) usage ;;
        *) usage >&2; fail_env "opción desconocida: $1" ;;
    esac
}

main "$@"
