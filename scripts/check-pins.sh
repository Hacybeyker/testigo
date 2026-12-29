#!/bin/sh
# Compara lo que testigo descarga con una versión fijada a mano contra lo último publicado. Dependabot no lo ve, porque no
# son dependencias de Gradle ni actions. Solo lee: no cambia nada.
# Termina con 1 si Java está atrasado, porque sus versiones traen arreglos de seguridad. Lo demás lo avisa y nada más:
# subir Maestro o las command-line tools cambia lo que ve la gente, y se decide aparte.
# Uso: sh scripts/check-pins.sh
set -eu

root=$(cd "$(dirname "$0")/.." && pwd)
releases=$root/src/main/kotlin/testigo/setup/Releases.kt
status=0

fail() { printf 'Error: %s\n' "$*" >&2; exit 2; }
# En GitHub Actions, además sale como aviso del workflow.
notice() {
    printf '%s\n' "$2"
    if [ -n "${GITHUB_ACTIONS:-}" ]; then printf '::%s::%s\n' "$1" "$2"; fi
}

get() { curl --proto '=https' --tlsv1.2 --connect-timeout 15 --max-time 60 -fsSL "$@"; }
# El tag del último release de $1, desde la redirección de releases/latest: sin la API de GitHub ni su límite.
latest_tag() {
    get -I -o /dev/null -w '%{url_effective}' "https://github.com/$1/releases/latest" | sed -n 's#.*/releases/tag/##p' | sed 's/%2B/+/'
}

# Compara $2 (la fijada de $1) con $3 (la última). Con `error` en $4, una diferencia es un fallo.
compare() {
    [ -n "$2" ] || fail "no encontré qué versión de $1 fija testigo: cambió el archivo que la define."
    [ -n "$3" ] || fail "no pude saber la última versión de $1."
    if [ "$2" = "$3" ]; then
        printf 'ok   %s %s\n' "$1" "$2"
    elif [ "${4:-}" = error ]; then
        notice error "$1: testigo descarga la $2 y ya salió la $3. Cambia la versión y sus SHA-256."
        status=1
    else
        notice warning "$1: testigo usa la $2 y la última es la $3."
    fi
}

compare "Java (gradle/start-scripts/java-check.sh)" \
    "$(sed -n 's/^ *testigo_jdk=\(jdk-[^ ]*\)$/\1/p' "$root/gradle/start-scripts/java-check.sh")" \
    "$(latest_tag adoptium/temurin21-binaries)" error
compare "Maestro (Releases.kt)" \
    "$(sed -n 's/.*const val DEFAULT_VERSION = "\(.*\)"$/\1/p' "$releases")" \
    "$(latest_tag mobile-dev-inc/maestro | sed 's/^cli-//')"
compare "Command-line tools (Releases.kt)" \
    "$(sed -n 's/.*const val BUILD = "\(.*\)"$/\1/p' "$releases")" \
    "$(get https://dl.google.com/android/repository/repository2-3.xml | grep -o 'commandlinetools-linux-[0-9]*_latest.zip' | sed 's/[^0-9]//g' | sort -n | tail -n 1)"
compare "bundletool (gradle/libs.versions.toml)" \
    "$(sed -n 's/^bundletool = "\(.*\)"$/\1/p' "$root/gradle/libs.versions.toml")" \
    "$(latest_tag google/bundletool)"
exit "$status"
