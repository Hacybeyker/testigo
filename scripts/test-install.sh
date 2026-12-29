#!/bin/sh
# Prueba install.sh con los archivos de un build (build/distributions) o de un release: los SHA-256, instalar el .tar.gz
# y el .zip, por un pipe como `curl … | bash`, y arrancar el resultado. Después, con releases mínimos y un curl falso, sin
# red: actualizar, volver atrás, cortes, errores de GitHub, lo ajeno, las señales y desinstalar. Todo va a una carpeta
# temporal, también HOME: no toca ~/.testigo ni ~/.local/bin. Necesita Java 17 o más.
# Uso: sh scripts/test-install.sh build/distributions
set -eu

ok() { printf 'ok   %s\n' "$*"; }
fail() { printf 'FAIL %s\n' "$*" >&2; exit 1; }

[ $# -eq 1 ] || fail "uso: sh scripts/test-install.sh <carpeta con testigo-<versión>.tar.gz, .zip y SHA256SUMS>"
dist=$(cd "$1" && pwd)
installer=$(cd "$(dirname "$0")/.." && pwd)/install.sh

set -- "$dist"/testigo-*.tar.gz
if [ $# -ne 1 ] || [ ! -f "$1" ]; then fail "esperaba un solo testigo-<versión>.tar.gz en $dist"; fi
tarball=$1
version=${tarball##*/testigo-}
version=${version%.tar.gz}
zip=$dist/testigo-$version.zip
[ -f "$zip" ] || fail "falta testigo-$version.zip en $dist"

base=$(mktemp -d)
trap 'chmod -R u+w "$base"; rm -rf "$base"' EXIT
# Con un acento y un espacio, como la carpeta de mucha gente.
work="$base/carpeta de José"
mkdir "$work"
unset TESTIGO_VERSION TESTIGO_ARCHIVE XDG_CONFIG_HOME
HOME=$work/home
mkdir "$HOME"
export HOME
TESTIGO_HOME=$work/state
TESTIGO_BIN_DIR=$work/bin
export TESTIGO_HOME TESTIGO_BIN_DIR

# Corre install.sh con [shell] y lo que siga; si falla, muestra lo que dijo.
run() {
    run_name=$1
    shift
    if ! "$@" >"$work/log" 2>&1; then
        cat "$work/log" >&2
        fail "$run_name: install.sh terminó con error"
    fi
}

installed() {
    got=$("$TESTIGO_BIN_DIR/testigo" --version) || fail "$1: testigo --version falló"
    [ "$got" = "testigo version $version" ] || fail "$1: testigo --version dice «${got}»"
    [ "$(readlink "$TESTIGO_HOME/cli/current")" = "$version" ] || fail "$1: cli/current no apunta a $version"
    ok "$1"
}

if command -v sha256sum >/dev/null 2>&1; then
    (cd "$dist" && sha256sum -c SHA256SUMS) >/dev/null || fail "SHA256SUMS no coincide con los archivos"
else
    (cd "$dist" && shasum -a 256 -c SHA256SUMS) >/dev/null || fail "SHA256SUMS no coincide con los archivos"
fi
ok "SHA256SUMS coincide ($version)"

run ".tar.gz" env TESTIGO_ARCHIVE="$tarball" sh "$installer"
installed ".tar.gz con sh ($(command -v sh))"

# shellcheck disable=SC2016 # lo expande el bash de adentro.
completed=$(bash -c '. "$1"; COMP_WORDS=(testigo setup --pr); COMP_CWORD=2; _testigo; echo "${COMPREPLY[*]}"' _ "$TESTIGO_HOME/cli/current/completions/testigo.bash")
[ "$completed" = --print-env ] || fail "el autocompletado de «testigo setup --pr» dice «${completed}»"
if grep -qx compinit "$TESTIGO_HOME/cli/current/completions/testigo.zsh"; then fail "el autocompletado de zsh llama a compinit: haría más lenta cada terminal"; fi
ok "trae el autocompletado de bash y zsh"

# Sin un locale UTF-8 (un cron, un contenedor), la JVM de Linux no vería esta suite. En Alpine no hace falta uno: siempre es UTF-8.
if command -v locale >/dev/null 2>&1; then no_locale=C; else no_locale=''; fi
suite="$work/Automatización"
mkdir -p "$suite/flows"
printf 'flows: flows\n' >"$suite/testigo.yaml"
printf 'appId: com.example.app\n---\n- launchApp\n' >"$suite/flows/sesión.yaml"
listed=$(cd "$suite" && LANG='' LC_ALL="$no_locale" "$TESTIGO_BIN_DIR/testigo" list 2>&1) || fail "sin locale, testigo list falló: ${listed}"
case "$listed" in *sesión.yaml*) ;; *) fail "sin locale, testigo list no ve un flow con acento: ${listed}" ;; esac
ok "sin locale, lee una suite con acentos en la ruta"

run ".zip" env TESTIGO_ARCHIVE="$zip" bash "$installer"
installed ".zip con bash $(bash -c 'echo "$BASH_VERSION"')"

# shellcheck disable=SC2016 # $1 y $2 son del sh -c, no de este script
run "pipe" sh -c 'cat "$1" | TESTIGO_ARCHIVE="$2" bash' sh "$installer" "$tarball"
installed "por un pipe, como curl … | bash"

# Un curl que sirve los archivos de $FAKE_DIST y corta las primeras $FAKE_CUTS descargas del .tar.gz. Con --retry sale con
# 0 aunque falle, como el curl 8.14.1 de macOS. Anota cada descarga en $FAKE_LOG y cada consulta en $FAKE_LOG.probe: las
# primeras $FAKE_DOWN consultas se quedan sin red, y las demás responden $FAKE_CODE si está definido. Con $FAKE_SIGNAL,
# manda esa señal al instalador ($FAKE_PID) a media descarga. Con $FAKE_EXIT, la consulta o la descarga ($FAKE_EXIT_IN) termina
# con ese código. Sin un tiempo máximo, una red que no responde lo dejaría colgado: aquí es un error. El sleep falso evita
# esperar los reintentos.
mkdir "$work/fake"
cat >"$work/fake/curl" <<'EOF'
#!/bin/sh
out='' retry=false probe=false
case " $* " in *" --connect-timeout "*" --speed-time "*) ;; *) echo "curl sin tiempo máximo" >&2; exit 97 ;; esac
while [ $# -gt 1 ]; do
    case "$1" in
        -o) out=$2; shift ;;
        -w) probe=true; shift ;;
        --retry) retry=true ;;
    esac
    shift
done
file=$FAKE_DIST/${1##*/}
if [ "$probe" = true ]; then
    echo "$1" >>"$FAKE_LOG.probe"
    if [ "${FAKE_EXIT_IN:-}" = probe ]; then exit "$FAKE_EXIT"; fi
    if [ "$(wc -l <"$FAKE_LOG.probe")" -le "${FAKE_DOWN:-0}" ]; then
        printf '000 %s' "$1"
        echo 'curl: (6) Could not resolve host' >&2
        exit 6
    fi
    case "$1" in
        */latest) printf '%s https://github.com/x/releases/tag/v%s' "${FAKE_CODE:-200}" "$FAKE_VERSION" ;;
        *) if [ -f "$file" ]; then printf '%s %s' "${FAKE_CODE:-200}" "$1"; else printf '404 %s' "$1"; fi ;;
    esac
    exit 0
fi
[ -f "$file" ] || exit 22
case "$file" in
    *.tar.gz)
        echo "$file" >>"$FAKE_LOG"
        if [ "${FAKE_EXIT_IN:-}" = download ]; then exit "$FAKE_EXIT"; fi
        if [ -n "${FAKE_SIGNAL:-}" ]; then
            kill -s "$FAKE_SIGNAL" "$(cat "$FAKE_PID")"
            exit 18
        fi
        if [ "$(wc -l <"$FAKE_LOG")" -le "$FAKE_CUTS" ]; then
            echo cortada >"$out"
            if [ "$retry" = true ]; then exit 0; fi
            exit 18
        fi ;;
esac
cat "$file" >"$out"
EOF
printf '#!/bin/sh\n' >"$work/fake/sleep"
chmod +x "$work/fake/curl" "$work/fake/sleep"

# Corre install.sh como si bajara el último release, con $1 descargas cortadas.
online() {
    : >"$work/curl.log"
    env PATH="$work/fake:$PATH" FAKE_DIST="$dist" FAKE_VERSION="$version" FAKE_LOG="$work/curl.log" FAKE_CUTS="$1" sh "$installer"
}
attempts() { wc -l <"$work/curl.log" | tr -d ' '; }

rm -rf "$TESTIGO_HOME"
run "descarga cortada" online 2
installed "reintenta una descarga que se corta"
[ "$(attempts)" = 3 ] || fail "esperaba 3 intentos y hubo $(attempts)"

rm -rf "$TESTIGO_HOME"
if online 99 >"$work/log" 2>&1; then fail "terminó bien con una descarga que siempre se corta"; fi
grep -q "no pude descargar testigo-$version.tar.gz" "$work/log" || { cat "$work/log" >&2; fail "no dice que falló la descarga"; }
[ "$(attempts)" = 4 ] || fail "esperaba 4 intentos y hubo $(attempts)"
[ ! -e "$TESTIGO_HOME/cli/$version" ] || fail "con la descarga cortada quedó algo en cli/$version"
ok "si la descarga siempre se corta, lo dice y no instala nada"

# El enlace de este instalador quedó roto (se borró ~/.testigo a mano): se rehace.
[ -L "$TESTIGO_BIN_DIR/testigo" ] || fail "la prueba esperaba el enlace de la instalación anterior"
run "enlace propio roto" env TESTIGO_ARCHIVE="$tarball" sh "$installer"
installed "rehace su propio enlace roto"

# Uno ajeno, también roto (a un disco sin montar): no se pisa, y lo que sugiere al final es un comando que existe.
ln -sfn "$work/sin-montar/testigo" "$TESTIGO_BIN_DIR/testigo"
run "enlace ajeno roto" env PATH="$TESTIGO_BIN_DIR:/usr/bin:/bin" TESTIGO_ARCHIVE="$tarball" sh "$installer"
[ "$(readlink "$TESTIGO_BIN_DIR/testigo")" = "$work/sin-montar/testigo" ] || fail "pisó un enlace ajeno roto"
grep -q "no lo toqué" "$work/log" || fail "no avisa que dejó el enlace ajeno"
grep -q "^Siguiente: .*/cli/current/bin/testigo setup" "$work/log" || { cat "$work/log" >&2; fail "sugiere un comando que no existe"; }
run "--uninstall con un enlace ajeno" sh "$installer" --uninstall
[ -L "$TESTIGO_BIN_DIR/testigo" ] || fail "--uninstall quitó un enlace ajeno"
ok "no pisa ni quita un enlace ajeno, aunque esté roto"

rm "$TESTIGO_BIN_DIR/testigo"
run "instalar de nuevo" env TESTIGO_ARCHIVE="$tarball" sh "$installer"
installed "instala donde estaba el enlace ajeno"

if command -v shellcheck >/dev/null 2>&1; then
    shellcheck -s sh "$TESTIGO_HOME/cli/current/bin/testigo" || fail "ShellCheck encontró problemas en bin/testigo"
    ok "bin/testigo pasa ShellCheck"
fi

mkdir "$work/bad"
cp "$tarball" "$work/bad/"
printf '%064d  %s\n' 0 "testigo-$version.tar.gz" >"$work/bad/testigo-$version.tar.gz.sha256"
if env TESTIGO_HOME="$work/bad-state" TESTIGO_ARCHIVE="$work/bad/testigo-$version.tar.gz" sh "$installer" >"$work/log" 2>&1; then
    fail "instaló un archivo cuyo SHA-256 no coincide"
fi
[ ! -e "$work/bad-state/cli/$version" ] || fail "con el SHA-256 malo quedó algo en cli/$version"
ok "rechaza un SHA-256 que no coincide, sin instalar nada"

run "--uninstall" sh "$installer" --uninstall
if [ -e "$TESTIGO_BIN_DIR/testigo" ] || [ -e "$TESTIGO_HOME/cli" ]; then fail "--uninstall dejó el enlace o cli/"; fi
ok "--uninstall quita el enlace y cli/"

# --- Con releases mínimos: un bin/testigo de dos líneas ----------------------------------------------------

# Un jar mínimo: lo que lo distingue de uno cortado es su cierre, los últimos 22 bytes de un zip.
jar() { printf 'jar PK\005\006\000\000\000\000\000\000\000\000\000\000\000\000\000\000\000\000\000\000' >"$1"; }

mkdir "$work/releases"
for fake_version in 1.0.0 1.1.0 1.2.0; do
    fake=$work/releases/testigo-$fake_version
    mkdir -p "$fake/bin" "$fake/lib" "$fake/tools"
    # Como el de verdad, no arranca sin su jar, y nombra otro que --version no carga.
    jar "$fake/lib/testigo-$fake_version.jar"
    jar "$fake/lib/otro.jar"
    jar "$fake/tools/bundletool-all-1.0.jar"
    cat >"$fake/bin/testigo" <<EOF
#!/bin/sh
CLASSPATH=\$APP_HOME/lib/testigo-$fake_version.jar:\$APP_HOME/lib/otro.jar
if [ -n "\$FAKE_NO_JAVA" ]; then echo "no encontré Java" >&2; exit 2; fi
self=\$(readlink "\$0") || self=\$0
if [ ! -f "\${self%/bin/testigo}/lib/testigo-$fake_version.jar" ]; then echo "Unable to access jarfile" >&2; exit 1; fi
echo "testigo version $fake_version"
EOF
    chmod +x "$fake/bin/testigo"
    (cd "$work/releases" && tar -czf "testigo-$fake_version.tar.gz" "testigo-$fake_version" && rm -rf "testigo-$fake_version")
    if command -v sha256sum >/dev/null 2>&1; then sha256sum "$fake.tar.gz"; else shasum -a 256 "$fake.tar.gz"; fi >"$fake.tar.gz.sha256"
done
cli=$TESTIGO_HOME/cli

# Corre install.sh con el curl falso y lo que siga (VARIABLE=valor …). Deja el código en $code y la salida en $work/log.
release() {
    rm -f "$work/curl.log.probe"
    : >"$work/curl.log"
    code=0
    env PATH="$work/fake:$PATH" FAKE_DIST="$work/releases" FAKE_VERSION=1.2.0 FAKE_LOG="$work/curl.log" FAKE_CUTS=0 "$@" sh "$installer" >"$work/log" 2>&1 || code=$?
}
# El último install.sh terminó con el código $2 y dijo $3.
expect() {
    if [ "$code" != "$2" ]; then cat "$work/log" >&2; fail "$1: terminó con $code y esperaba $2"; fi
    if [ -n "${3:-}" ] && ! grep -q -- "$3" "$work/log"; then cat "$work/log" >&2; fail "$1: no dice «${3}»"; fi
}
entries() { for entry in "$cli"/* "$cli"/.[!.]*; do if [ -e "$entry" ] || [ -L "$entry" ]; then printf '%s ' "${entry##*/}"; fi; done; }
# La versión activa es $2 y en cli/ no hay más que $3.
active() {
    [ "$(readlink "$cli/current")" = "$2" ] || fail "$1: la versión activa es $(readlink "$cli/current") y esperaba $2"
    [ "$(entries)" = "$3" ] || fail "$1: en cli/ quedó «$(entries)» y esperaba «${3}»"
}

release TESTIGO_VERSION=1.0.0; expect "1.0.0" 0
if grep -q "Para volver" "$work/log"; then fail "la primera instalación dice cómo volver a otra"; fi
release TESTIGO_VERSION=1.1.0; expect "1.1.0" 0 "Antes usabas la 1.0.0. Para volver: curl .* | TESTIGO_VERSION=1.0.0 bash"
active "actualizar" 1.1.0 "1.0.0 1.1.0 current "
release TESTIGO_VERSION=1.1.0; expect "repetir" 0 "ya está en esta máquina"
if grep -q "Para volver" "$work/log"; then fail "repetir la misma versión dice cómo volver"; fi
[ "$(attempts)" = 0 ] || fail "repetir la instalación volvió a descargar"
active "repetir" 1.1.0 "1.0.0 1.1.0 current "
release TESTIGO_VERSION=1.0.0 FAKE_DOWN=99; expect "volver atrás sin red" 0
active "volver atrás sin red" 1.0.0 "1.0.0 1.1.0 current "
release FAKE_DOWN=1; expect "la última" 0 "reintento en 2 segundos"
active "la última" 1.2.0 "1.0.0 1.2.0 current "
ok "actualiza, repite sin descargar, vuelve atrás sin red y conserva la activa y la anterior"

# Una instalación dañada se repara al repetir la línea, y la que un kill -9 dejó apartada vuelve sin red.
rm "$cli/1.2.0/lib/testigo-1.2.0.jar"
release; expect "sin un jar" 0 "testigo version 1.2.0"
rm -rf "$cli/1.2.0/bin"
release; expect "sin bin/" 0 "testigo version 1.2.0"
: >"$cli/1.2.0/lib/otro.jar"
release; expect "un jar vacío que --version no carga" 0
[ -s "$cli/1.2.0/lib/otro.jar" ] || fail "no reparó un jar vacío que --version no carga"
# Cortado a la mitad: no está vacío, pero le falta el cierre.
printf 'jar PK' >"$cli/1.2.0/lib/otro.jar"
release; expect "un jar cortado" 0 "Descargando"
printf 'jar PK' >"$cli/1.2.0/tools/bundletool-all-1.0.jar"
release; expect "un bundletool cortado" 0 "Descargando"
rm -rf "$cli/1.2.0/tools"
release; expect "sin tools/" 0 "Descargando"
[ -f "$cli/1.2.0/tools/bundletool-all-1.0.jar" ] || fail "no reparó una instalación sin tools/"
release; expect "ya reparada" 0 "ya está en esta máquina"
active "reparar" 1.2.0 "1.0.0 1.2.0 current "
mkdir "$cli/.install.cortada"
echo 999999 >"$cli/.install.cortada/pid"
mv "$cli/1.2.0" "$cli/.install.cortada/old"
# Con ese instalador todavía en marcha no se toca: está justo entre los dos mv.
mv "$cli/.install.cortada/pid" "$work/pid"
echo $$ >"$cli/.install.cortada/pid"
release TESTIGO_VERSION=1.2.0 FAKE_DOWN=99; expect "otro instalador en marcha" 1 "no pude consultar"
[ -d "$cli/.install.cortada/old" ] || fail "le quitó la versión a otro instalador en marcha"
mv "$work/pid" "$cli/.install.cortada/pid"
release TESTIGO_VERSION=1.2.0 FAKE_DOWN=99; expect "cortada entre los dos mv" 0 "ya está en esta máquina"
rm -rf "$cli/.install.cortada"
active "cortada entre los dos mv" 1.2.0 "1.0.0 1.2.0 current "
ok "repara una instalación dañada o cortada"

# Sin Java la versión está bien: volver atrás no descarga nada, y dice cómo conseguirlo.
release TESTIGO_VERSION=1.0.0 FAKE_DOWN=99 FAKE_NO_JAVA=1; expect "volver atrás sin Java ni red" 0 "necesita Java 17 o más"
release TESTIGO_VERSION=1.2.0 FAKE_DOWN=99 FAKE_NO_JAVA=1; expect "otra vez la 1.2.0" 0 "ya está en esta máquina"
active "sin Java" 1.2.0 "1.0.0 1.2.0 current "
ok "sin Java no da por dañado lo que ya está"

# Una versión que no se puede borrar. root borra cualquiera.
if [ "$(id -u)" != 0 ]; then
    chmod 555 "$cli/1.0.0/lib"
    release TESTIGO_VERSION=1.1.0; expect "no puede borrar la que sobra" 0 "no pude borrar"
    for entry in "$cli"/.install.*; do touch -t 202601010000 "$entry"; done
    release TESTIGO_VERSION=1.2.0 FAKE_DOWN=99; expect "con restos que no puede borrar" 0 "no pude borrar"
    code=0
    sh "$installer" --uninstall >"$work/log" 2>&1 || code=$?
    # El enlace ya no está para recordar la carpeta: el mensaje la da.
    expect "--uninstall sin permisos" 1 "revisa sus permisos y repite con TESTIGO_HOME=\"${cli%/cli}\""
    if grep -q "no son de testigo" "$work/log"; then fail "dice que no es de testigo lo que no pudo borrar"; fi
    chmod -R u+w "$cli"
    run "--uninstall con permisos" sh "$installer" --uninstall
    [ ! -e "$cli" ] || fail "--uninstall dejó restos: $(entries)"
    release TESTIGO_VERSION=1.0.0; expect "de nuevo la 1.0.0" 0
    release; expect "de nuevo la 1.2.0" 0
    ok "lo que no puede borrar se dice, y no impide la próxima instalación"
fi

release TESTIGO_VERSION=9.9.9; expect "versión que no existe" 1 "no existe la versión 9.9.9"
release TESTIGO_VERSION=1.1.0 FAKE_DOWN=99; expect "sin red" 1 "no pude consultar"
if grep -q "no existe" "$work/log"; then fail "sin red, dice que la versión no existe"; fi
release TESTIGO_VERSION=1.1.0 FAKE_CODE=403; expect "GitHub responde 403" 1 "respondió 403"
release FAKE_CODE=503; expect "GitHub caído" 1 "no pude consultar la última versión"
release TESTIGO_VERSION='1.0; rm -rf x'; expect "versión inválida" 2 "versión inválida"
cp "$work/releases/testigo-1.1.0.tar.gz" "$work/testigo-1.1.0 (1).tar.gz"
cp "$work/releases/testigo-1.1.0.tar.gz.sha256" "$work/testigo-1.1.0 (1).tar.gz.sha256"
release TESTIGO_ARCHIVE="$work/testigo-1.1.0 (1).tar.gz"; expect "archivo renombrado" 2 "no reconozco la versión en el nombre"
release TESTIGO_ARCHIVE="$work/no-existe.tar.gz"; expect "archivo que no existe" 2 "no existe TESTIGO_ARCHIVE"
code=0
sh "$installer" --otra >"$work/log" 2>&1 || code=$?
expect "opción desconocida" 2 "opción desconocida"
active "después de los errores" 1.2.0 "1.0.0 1.2.0 current "
ok "cada error dice su motivo, con su código, y no cambia lo instalado"

# Un corte se reintenta. Sin espacio o con un certificado que no se puede comprobar, reintentar no sirve: se dice el motivo.
for curl_case in "23 1 queda espacio" "60 1 CURL_CA_BUNDLE" "28 4 dejó de responder" "7 4 HTTPS_PROXY"; do
    curl_code=${curl_case%% *} curl_rest=${curl_case#* }
    release TESTIGO_VERSION=1.1.0 FAKE_EXIT_IN=download FAKE_EXIT="$curl_code"; expect "descarga con curl $curl_code" 1 "${curl_rest#* }"
    [ "$(attempts)" = "${curl_rest%% *}" ] || fail "con curl $curl_code esperaba ${curl_rest%% *} intentos y hubo $(attempts)"
done
release FAKE_EXIT_IN=probe FAKE_EXIT=60; expect "consulta con curl 60" 1 "CURL_CA_BUNDLE"
[ "$(wc -l <"$work/curl.log.probe" | tr -d ' ')" = 1 ] || fail "reintentó una consulta con un certificado desconocido"
active "después de las descargas que fallan" 1.2.0 "1.0.0 1.2.0 current "
ok "si no puede descargar, dice por qué, y solo reintenta un corte"

# El release llegó, pero no se puede descomprimir: el error es uno, no el de tar línea por línea.
mkdir "$work/sin-espacio"
printf '#!/bin/sh\necho "tar: lib/a.jar: No space left on device" >&2\necho "tar: lib/b.jar: No space left on device" >&2\nexit 1\n' >"$work/sin-espacio/tar"
chmod +x "$work/sin-espacio/tar"
code=0
env PATH="$work/sin-espacio:$PATH" TESTIGO_ARCHIVE="$work/releases/testigo-1.1.0.tar.gz" sh "$installer" >"$work/log" 2>&1 || code=$?
expect "sin espacio al descomprimir" 1 "revisa si queda espacio en el disco"
[ "$(grep -c "No space left" "$work/log")" = 1 ] || { cat "$work/log" >&2; fail "muestra cada línea del error de tar"; }
active "sin espacio al descomprimir" 1.2.0 "1.0.0 1.2.0 current "

# Con sudo, HOME sigue siendo el de la persona y todo quedaría de root. Un contenedor que corre como root sí puede.
mkdir "$work/root"
# shellcheck disable=SC2016 # lo expande ese id
printf '#!/bin/sh\ncase "$1" in -un) echo root ;; *) echo 0 ;; esac\n' >"$work/root/id"
chmod +x "$work/root/id"
if [ "$(id -u)" != 0 ]; then
    for home_dir in TESTIGO_HOME="$HOME/.testigo" TESTIGO_BIN_DIR="$HOME/bin"; do
        release "$home_dir" PATH="$work/root:$work/fake:$PATH" SUDO_UID="$(id -u)" TESTIGO_VERSION=1.0.0; expect "con sudo" 2 "no uses sudo"
        [ ! -e "${home_dir#*=}" ] || fail "con sudo creó ${home_dir#*=}"
    done
    # En una carpeta compartida, fuera de la personal, sí puede.
    release PATH="$work/root:$work/fake:$PATH" SUDO_UID="$(id -u)" TESTIGO_VERSION=1.2.0; expect "con sudo, en una carpeta compartida" 0
    active "con sudo" 1.2.0 "1.0.0 1.2.0 current "
fi
release PATH="$work/root:$work/fake:$PATH" SUDO_UID= TESTIGO_VERSION=1.2.0; expect "como root, sin sudo" 0
code=0
env -u HOME sh "$installer" >"$work/log" 2>&1 || code=$?
expect "sin HOME" 2 "HOME no está definida"
ok "no se deja correr con sudo sobre la carpeta de la persona, y explica lo que falta"

# Una carpeta en la que no puede escribir. root escribe en cualquiera.
if [ "$(id -u)" != 0 ]; then
    mkdir "$work/cerrada"
    chmod 555 "$work/cerrada"
    release TESTIGO_HOME="$work/cerrada/testigo"; expect "TESTIGO_HOME que no se puede crear" 2 "Usa otra carpeta en TESTIGO_HOME"
    chmod 755 "$work/cerrada"
fi

# Varias a la vez, como dos trabajos de un CI en la misma máquina: todas terminan bien, con una sola versión y nada temporal.
# En la segunda la versión ya está y un mv lento deja a todas entre apartarla y poner la suya.
mkdir "$work/slow"
# shellcheck disable=SC2016 # lo expande ese mv
printf '#!/bin/sh\ncase "$1" in */testigo-*) sleep 1 ;; esac\nexec /bin/mv "$@"\n' >"$work/slow/mv"
chmod +x "$work/slow/mv"
for round in 1 2 3; do
    round_path=$PATH
    if [ "$round" = 2 ]; then round_path="$work/slow:$PATH"; else rm -rf "$cli" "$TESTIGO_BIN_DIR/testigo"; fi
    pids=''
    for n in 1 2 3 4 5 6; do
        env PATH="$round_path" TESTIGO_ARCHIVE="$work/releases/testigo-1.2.0.tar.gz" sh "$installer" >"$work/log.$n" 2>&1 &
        pids="$pids $!"
    done
    n=0
    for pid in $pids; do
        n=$((n + 1))
        wait "$pid" || { cat "$work/log.$n" >&2; fail "seis instalaciones a la vez (vuelta $round): la $n falló"; }
    done
    active "seis a la vez" 1.2.0 "1.2.0 current "
    [ ! -e "$cli/1.2.0/testigo-1.2.0" ] || fail "seis a la vez: una quedó dentro de otra"
    [ "$("$TESTIGO_BIN_DIR/testigo" --version)" = "testigo version 1.2.0" ] || fail "seis a la vez: testigo no arranca"
done
release TESTIGO_VERSION=1.0.0; expect "de nuevo la 1.0.0" 0
release; expect "de nuevo la 1.2.0" 0
ok "varias instalaciones a la vez no se estorban"

# El candado de una que murió se quita; el de una en marcha se espera.
ln -s 999999 "$cli/.install.lock"
release; expect "el candado de una que murió" 0
active "el candado de una que murió" 1.2.0 "1.0.0 1.2.0 current "
ln -s $$ "$cli/.install.lock"
# Sin release: su sleep no espera.
env TESTIGO_ARCHIVE="$work/releases/testigo-1.2.0.tar.gz" sh "$installer" >"$work/log" 2>&1 &
waiting=$!
sleep 4
kill -0 "$waiting" 2>/dev/null || fail "no esperó a la instalación en marcha"
grep -q "Otro install.sh está terminando" "$work/log" || fail "espera a otra sin decirlo"
rm "$cli/.install.lock"
wait "$waiting" || fail "falló después de esperar"
active "después de esperar" 1.2.0 "1.0.0 1.2.0 current "
ok "espera a la instalación en marcha, y no a una que murió"

# Un mv que falla al poner la versión nueva: vuelve la que estaba.
mkdir "$work/broken"
cat >"$work/broken/mv" <<'EOF'
#!/bin/sh
case "$1" in */x/testigo-*) exit 1 ;; esac
exec /bin/mv "$@"
EOF
chmod +x "$work/broken/mv"
code=0
env PATH="$work/broken:$PATH" TESTIGO_ARCHIVE="$work/releases/testigo-1.2.0.tar.gz" sh "$installer" >"$work/log" 2>&1 || code=$?
expect "mv que falla" 1 "sigue igual"
active "mv que falla" 1.2.0 "1.0.0 1.2.0 current "
[ "$("$TESTIGO_BIN_DIR/testigo" --version)" = "testigo version 1.2.0" ] || fail "un mv que falla dejó sin testigo"

# Una señal a media descarga: su código y nada temporal.
for signal in HUP:129 TERM:143; do
    code=0
    : >"$work/curl.log"
    # shellcheck disable=SC2016 # las variables son del sh -c
    env PATH="$work/fake:$PATH" FAKE_DIST="$work/releases" FAKE_LOG="$work/curl.log" FAKE_CUTS=0 FAKE_SIGNAL="${signal%:*}" \
        FAKE_PID="$work/pid" TESTIGO_VERSION=1.1.0 sh -c 'echo $$ >"$FAKE_PID"; exec sh "$1"' sh "$installer" >"$work/log" 2>&1 || code=$?
    expect "señal ${signal%:*}" "${signal#*:}"
    active "señal ${signal%:*}" 1.2.0 "1.0.0 1.2.0 current "
done
ok "si algo falla a medias o se corta, queda lo que había y nada temporal"

# TESTIGO_HOME es una carpeta con otras cosas: ni instalar ni desinstalar las tocan.
mkdir -p "$TESTIGO_HOME/jdk" "$cli/mi-proyecto" "$cli/1.1.0/src"
echo x >"$TESTIGO_HOME/env.sh"
release TESTIGO_VERSION=1.1.0; expect "carpeta ajena con nombre de versión" 1 "no es de testigo"
rm "$TESTIGO_BIN_DIR/testigo"
echo ajeno >"$TESTIGO_BIN_DIR/testigo"
release; expect "archivo ajeno en el enlace" 0 "no lo toqué"
run "--uninstall con cosas ajenas" sh "$installer" --uninstall
if grep -qE '^    rm ' "$work/log"; then cat "$work/log" >&2; fail "--uninstall dice que borres un jdk o un env.sh que no son de testigo"; fi
[ "$(cat "$TESTIGO_BIN_DIR/testigo")" = ajeno ] || fail "tocó un archivo ajeno en el lugar del enlace"
[ "$(entries)" = "1.1.0 mi-proyecto " ] || fail "--uninstall no dejó solo lo ajeno: $(entries)"
if [ ! -d "$cli/1.1.0/src" ] || [ ! -d "$TESTIGO_HOME/jdk" ] || [ ! -f "$TESTIGO_HOME/env.sh" ]; then fail "--uninstall borró algo ajeno"; fi
rm -rf "$cli" "$TESTIGO_BIN_DIR/testigo"
# Otra herramienta que también guarda versiones en cli/, con su propio current.
mkdir -p "$cli/3.1.0/bin"
ln -s 3.1.0 "$cli/current"
release; expect "current ajeno" 1 "no es de testigo"
run "--uninstall con un current ajeno" sh "$installer" --uninstall
[ "$(readlink "$cli/current") $(entries)" = "3.1.0 3.1.0 current " ] || fail "tocó un current ajeno: $(entries)"
rm -rf "$cli"
ok "no toca archivos ni carpetas que no son suyos"

# Al desinstalar, solo nombra lo que de verdad queda, con el comando para quitarlo.
rm -rf "$TESTIGO_HOME"
release; expect "instalar para desinstalar" 0
run "--uninstall sin nada de setup" sh "$installer" --uninstall
if grep -qE 'env\.sh|/jdk|sed -i' "$work/log"; then cat "$work/log" >&2; fail "--uninstall nombra lo que no hay"; fi
release; expect "instalar para desinstalar" 0
mkdir -p "$TESTIGO_HOME/jdk/21"
ln -s 21 "$TESTIGO_HOME/jdk/current"
echo '# Lo genera testigo setup' >"$TESTIGO_HOME/env.sh"
mkdir "$work/dotfiles"
printf 'alias ll="ls -l"\n\n# >>> testigo >>>\n. env.sh\n# <<< testigo <<<\nalias la="ls -a"\n' >"$work/dotfiles/zshrc"
ln -s "$work/dotfiles/zshrc" "$HOME/.zshrc"
# Un bloque sin su final no se quita con ese comando: se llevaría lo que sigue.
printf '# >>> testigo >>>\nexport MIO=1\n' >"$HOME/.bashrc"
run "--uninstall después de setup" env ZDOTDIR= sh "$installer" --uninstall
grep -E '^    (rm|sed) ' "$work/log" >"$work/quitar.sh" || { cat "$work/log" >&2; fail "--uninstall no dice cómo quitar lo de setup"; }
[ "$(wc -l <"$work/quitar.sh" | tr -d ' ')" = 3 ] || { cat "$work/log" >&2; fail "esperaba tres comandos: el JDK, env.sh y .zshrc"; }
sh "$work/quitar.sh"
if [ -e "$TESTIGO_HOME/jdk" ] || [ -e "$TESTIGO_HOME/env.sh" ]; then fail "los comandos de --uninstall no quitan todo"; fi
[ -L "$HOME/.zshrc" ] || fail "el comando de --uninstall cambió el enlace de .zshrc por un archivo"
[ "$(cat "$work/dotfiles/zshrc")" = 'alias ll="ls -l"

alias la="ls -a"' ] || fail "el comando de --uninstall no quitó solo el bloque: $(cat "$work/dotfiles/zshrc")"
grep -q 'MIO=1' "$HOME/.bashrc" || fail "tocó un perfil con el bloque a medias"
rm "$HOME/.zshrc" "$HOME/.bashrc"
ok "--uninstall dice solo lo que queda, y sus comandos lo quitan"

# La misma carpeta escrita de otra forma: relativa y con / al final.
cd "$work"
release TESTIGO_HOME=state TESTIGO_VERSION=1.0.0; expect "TESTIGO_HOME relativa" 0
cd "$dist"
[ "$("$TESTIGO_BIN_DIR/testigo" --version)" = "testigo version 1.0.0" ] || fail "con TESTIGO_HOME relativa, el enlace no funciona"
release TESTIGO_HOME="$TESTIGO_HOME/" TESTIGO_VERSION=1.1.0; expect "TESTIGO_HOME con / al final" 0
[ "$("$TESTIGO_BIN_DIR/testigo" --version)" = "testigo version 1.1.0" ] || fail "con / al final no reconoce su enlace"
run "--uninstall con / al final" env TESTIGO_HOME="$TESTIGO_HOME/" sh "$installer" --uninstall
if [ -L "$TESTIGO_BIN_DIR/testigo" ] || [ -e "$cli" ]; then fail "--uninstall con / al final dejó algo"; fi
# shellcheck disable=SC2088 # la ~ sin cambiar, como llega entre comillas
release TESTIGO_HOME="~/estado" TESTIGO_VERSION=1.0.0; expect "TESTIGO_HOME con ~ entre comillas" 0
[ -d "$HOME/estado/cli/1.0.0" ] || fail "la ~ de TESTIGO_HOME no es la carpeta del usuario"
rm -rf "$HOME/estado" "$TESTIGO_BIN_DIR/testigo"
ok "reconoce TESTIGO_HOME relativa, con ~ y con / al final"

# Instalado en otra carpeta: la línea de siempre, sin la variable, sigue en ella, y --uninstall también.
other=$work/otra
release TESTIGO_HOME="$other" TESTIGO_VERSION=1.0.0; expect "otra TESTIGO_HOME" 0
release TESTIGO_HOME=; expect "actualizar sin TESTIGO_HOME" 0 "sigo ahí"
[ "$("$TESTIGO_BIN_DIR/testigo" --version)" = "testigo version 1.2.0" ] || fail "sin TESTIGO_HOME actualizó otra carpeta"
# También si un kill -9 dejó apartada la versión activa.
mkdir "$other/cli/.install.cortada"
mv "$other/cli/1.2.0" "$other/cli/.install.cortada/old"
release TESTIGO_HOME= TESTIGO_VERSION=1.2.0 FAKE_DOWN=99; expect "cortada, sin TESTIGO_HOME" 0 "sigo ahí"
[ "$("$TESTIGO_BIN_DIR/testigo" --version)" = "testigo version 1.2.0" ] || fail "sin TESTIGO_HOME no recuperó la versión apartada"
mkdir -p "$other/jdk/21"
ln -s 21 "$other/jdk/current"
run "--uninstall sin TESTIGO_HOME" env TESTIGO_HOME= sh "$installer" --uninstall
grep -q "$other/jdk" "$work/log" || { cat "$work/log" >&2; fail "--uninstall habla de otra carpeta"; }
if [ -L "$TESTIGO_BIN_DIR/testigo" ] || [ -e "$other/cli" ]; then fail "--uninstall sin TESTIGO_HOME dejó algo"; fi
# Un enlace con la misma forma, pero a una carpeta que no es de testigo: no se sigue ni se toca.
mkdir -p "$other/cli/1.0.0/bin"
ln -s 1.0.0 "$other/cli/current"
: >"$other/cli/1.0.0/bin/testigo"
ln -s "$other/cli/current/bin/testigo" "$TESTIGO_BIN_DIR/testigo"
release TESTIGO_HOME= TESTIGO_VERSION=1.0.0; expect "un enlace que solo se parece" 0 "no lo toqué"
[ -d "$HOME/.testigo/cli/1.0.0" ] || fail "siguió el enlace de otra cosa"
[ "$(ls "$other/cli")" = "1.0.0
current" ] || fail "tocó la carpeta de otra cosa"
rm -rf "$HOME/.testigo" "$TESTIGO_BIN_DIR/testigo"
ok "recuerda la carpeta en la que se instaló"

# El script cortado a media descarga no hace nada: todo está en funciones y la última línea llama a main.
script_lines=$(wc -l <"$installer")
for part in 4 3 2; do
    head -n $((script_lines / part)) "$installer" | env TESTIGO_ARCHIVE="$work/releases/testigo-1.0.0.tar.gz" sh >"$work/log" 2>&1 || true
done
sed '$d' "$installer" | env TESTIGO_ARCHIVE="$work/releases/testigo-1.0.0.tar.gz" sh >"$work/log" 2>&1 || fail "sin la última línea, falló"
[ ! -e "$cli" ] || fail "un script cortado instaló algo"
ok "un install.sh cortado no hace nada"
if [ -n "$(ls -A "$HOME")" ]; then fail "la prueba escribió en HOME: $(ls -A "$HOME")"; fi
