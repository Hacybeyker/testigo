#!/bin/sh
# Prueba install.sh con los archivos de un build (build/distributions) o de un release: los SHA-256, instalar el .tar.gz
# y el .zip, instalar por un pipe como `curl … | bash`, bajar un release con una descarga que se corta (con un curl falso,
# sin red), no pisar un enlace ajeno, rechazar un SHA-256 que no coincide y desinstalar. Todo va a una carpeta temporal
# (TESTIGO_HOME y TESTIGO_BIN_DIR): no toca ~/.testigo ni ~/.local/bin. Necesita Java 17 o más.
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

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
unset TESTIGO_VERSION TESTIGO_ARCHIVE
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

run ".zip" env TESTIGO_ARCHIVE="$zip" bash "$installer"
installed ".zip con bash $(bash -c 'echo "$BASH_VERSION"')"

# shellcheck disable=SC2016 # $1 y $2 son del sh -c, no de este script
run "pipe" sh -c 'cat "$1" | TESTIGO_ARCHIVE="$2" bash' sh "$installer" "$tarball"
installed "por un pipe, como curl … | bash"

# Un curl que sirve los archivos de $dist y corta las primeras $FAKE_CUTS descargas del .tar.gz. Con --retry sale con 0
# aunque falle, como el curl 8.14.1 de macOS. Anota cada intento en $FAKE_LOG. El sleep falso evita esperar los reintentos.
mkdir "$work/fake"
cat >"$work/fake/curl" <<'EOF'
#!/bin/sh
out='' retry=false head=false
while [ $# -gt 1 ]; do
    case "$1" in
        -o) out=$2; shift ;;
        --retry) retry=true ;;
        -*I) head=true ;;
    esac
    shift
done
if [ "$head" = true ]; then printf 'https://github.com/x/releases/tag/v%s' "$FAKE_VERSION"; exit 0; fi
file=$FAKE_DIST/${1##*/}
[ -f "$file" ] || exit 22
case "$file" in
    *.tar.gz)
        echo "$file" >>"$FAKE_LOG"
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
