# testigo: el runner, Maestro y bundletool necesitan Java 17 o más. Se busca antes de arrancar la JVM, porque con un
# Java más viejo la JVM ni siquiera carga el runner. Orden: JAVA_HOME, el java del PATH, el que instala `testigo setup`
# (~/.testigo/jdk), el que registra macOS (java_home), el de Android Studio (jbr), los de Homebrew, SDKMAN e IntelliJ, y los
# de /usr/lib/jvm. Si no hay ninguno, `testigo setup` ofrece descargar Eclipse Temurin 21 en ~/.testigo/jdk: sin root y con su SHA-256 verificado.
TESTIGO_APP_HOME=$APP_HOME
export TESTIGO_APP_HOME
# Instalado por install.sh con otra TESTIGO_HOME: esa variable solo valió durante la instalación. Sin recordarla, el JDK y
# la configuración irían a ~/.testigo, y el PATH quedaría fijo en esta versión en vez de en cli/current.
testigo_cli=${APP_HOME%/*}
testigo_shared=
# Si es de otra persona y no se puede escribir ahí, lo de este usuario va a su ~/.testigo.
if [ -z "$TESTIGO_HOME" ] && [ "${testigo_cli##*/}" = cli ] && [ -h "$testigo_cli/current" ] &&
    [ "$testigo_cli" != "$( cd -P -- "$HOME/.testigo/cli" 2>/dev/null && pwd )" ]
then
    if [ -w "${testigo_cli%/cli}" ] ; then
        TESTIGO_HOME=${testigo_cli%/cli}
        export TESTIGO_HOME
    else
        testigo_shared=${testigo_cli%/cli}    # su JDK sí se puede leer
    fi
fi
# Igual que install.sh: absoluta, y con la ~ que llega escrita cuando la variable va entre comillas.
# shellcheck disable=SC2088 # la ~ se compara tal cual: aquí nadie la expandió
case $TESTIGO_HOME in
    "" | /*) ;;
    "~")     TESTIGO_HOME=$HOME ;;
    "~/"*)   TESTIGO_HOME=$HOME/${TESTIGO_HOME#??} ;;
    *)       TESTIGO_HOME=$PWD/${TESTIGO_HOME#./} ;;
esac
testigo_state=${TESTIGO_HOME:-$HOME/.testigo}
case $testigo_state in
    "$HOME"/*) testigo_show="~${testigo_state#"$HOME"}" ;;
    *)         testigo_show=$testigo_state ;;
esac

# Versión mayor de un JDK: de su archivo release o, si no lo tiene, preguntándole a su java.
testigo_major () {
    testigo_v=
    if [ -r "$1/release" ] ; then
        testigo_v=$( sed -n 's/^JAVA_VERSION="\(.*\)"$/\1/p' "$1/release" )
    fi
    if [ -z "$testigo_v" ] ; then
        testigo_v=$( "$1/bin/java" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.specification\.version = //p' )
    fi
    case $testigo_v in 1.*) testigo_v=${testigo_v#1.} ;; esac
    printf '%s\n' "${testigo_v%%[!0-9]*}"
}

# Si $1 es un JDK 17 o más.
testigo_usable () {
    [ -n "$1" ] && [ -x "$1/bin/java" ] || return 1
    testigo_m=$( testigo_major "$1" )
    [ -n "$testigo_m" ] && [ "$testigo_m" -ge 17 ]
}

# Si el java del PATH es 17 o más. El /usr/bin/java de macOS sin ningún JDK no es un Java: ni se ejecuta.
testigo_path_usable () {
    command -v java >/dev/null 2>&1 || return 1
    if "$darwin" && [ "$( command -v java )" = /usr/bin/java ] && ! /usr/libexec/java_home >/dev/null 2>&1 ; then
        return 1
    fi
    testigo_v=$( java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.specification\.version = //p' )
    case $testigo_v in 1.*) testigo_v=${testigo_v#1.} ;; esac
    testigo_m=${testigo_v%%[!0-9]*}
    [ -n "$testigo_m" ] && [ "$testigo_m" -ge 17 ]
}

# El JDK del java del PATH, si sirve.
testigo_path_home () {
    testigo_path_usable && java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p'
}

# Si la terminal pidió `testigo setup` para instalar: `--check`, `--print-env` y `--help` solo miran.
testigo_may_install () {
    [ "$1" = setup ] || return 1
    for testigo_arg do
        case $testigo_arg in --check|--print-env|--help|-h) return 1 ;; esac
    done
}

# Si ya dijo que sí a todo con --yes: no hace falta una terminal para preguntar.
testigo_said_yes () {
    for testigo_arg do
        [ "$testigo_arg" = --yes ] && return 0
    done
    return 1
}

# Cómo escribir este mismo testigo en un mensaje: `testigo` si es el que encuentra la terminal (también por un enlace, como
# ~/.local/bin/testigo); si no, la ruta que deja install.sh (cli/current), que no cambia con cada versión, o la de esta copia.
testigo_command () {
    testigo_f=$( command -v testigo 2>/dev/null ) || testigo_f=
    while [ -n "$testigo_f" ] && [ -h "$testigo_f" ] ; do
        testigo_l=$( ls -ld -- "$testigo_f" )
        testigo_l=${testigo_l#*' -> '}
        case $testigo_l in
            /*) testigo_f=$testigo_l ;;
            *)  testigo_f=${testigo_f%/*}/$testigo_l ;;
        esac
    done
    if [ -n "$testigo_f" ] && [ "$( cd -P -- "${testigo_f%/*}" 2>/dev/null && pwd )" = "$APP_HOME/bin" ] ; then
        echo testigo
    elif [ -h "$testigo_state/cli/current" ] && [ "$( cd -P -- "$testigo_state/cli/current" 2>/dev/null && pwd )" = "$APP_HOME" ] ; then
        echo "$testigo_show/cli/current/bin/testigo"
    else
        echo "$APP_HOME/bin/testigo"
    fi
}

# Descarga $testigo_url en $1, con dos reintentos. Los tiempos máximos evitan esperar para siempre a una red que no responde.
testigo_fetch () {
    testigo_bar=-sS
    if [ -t 2 ] ; then testigo_bar=--progress-bar ; fi
    for testigo_left in 2 1 0 ; do
        curl -fL "$testigo_bar" --proto '=https' --tlsv1.2 --connect-timeout 15 --speed-limit 1000 --speed-time 30 \
            -o "$1" "$testigo_url" && return 0
        testigo_code=$?
        case $testigo_code in
            23)
                echo "No pude guardar el JDK en $testigo_show/jdk: revisa si queda espacio en el disco y si puedes escribir ahí." >&2
                return 1 ;;
            60 | 77)
                echo "No pude descargar el JDK: no reconozco el certificado del servidor, y suele ser por el proxy de una empresa. Pide el certificado a tu equipo de TI y apunta CURL_CA_BUNDLE a ese archivo." >&2
                return 1 ;;
        esac
        if [ "$testigo_left" -gt 0 ] ; then
            echo "La descarga se cortó: reintento en 2 segundos (quedan $testigo_left)." >&2
            sleep 2
        fi
    done
    if [ "$testigo_code" = 28 ] ; then
        echo "No pude descargar el JDK: la red dejó de responder. Revisa la conexión o el proxy (curl usa HTTPS_PROXY) y vuelve a intentarlo." >&2
    else
        echo "No pude descargar el JDK. Revisa la conexión o el proxy (curl usa HTTPS_PROXY) y vuelve a intentarlo." >&2
    fi
    return 1
}

# Solo con `testigo setup`: descarga Temurin 21 en ~/.testigo/jdk/current, si el usuario dice que sí o ya lo dijo con --yes.
testigo_offer_jdk () {
    if [ -f /etc/alpine-release ] ; then
        echo "Alpine usa musl y el JDK que puedo descargar no funciona aquí. Instálalo con: apk add openjdk17" >&2
        return 1
    fi
    testigo_machine=$( uname -m )
    if "$darwin" && [ "$( sysctl -n sysctl.proc_translated 2>/dev/null )" = 1 ] ; then
        testigo_machine=arm64    # una terminal con Rosetta en un Mac con Apple Silicon
    fi
    case "$( uname -s )/$testigo_machine" in
        Darwin/arm64)              testigo_pkg=aarch64_mac   testigo_sha=48067f2b7c958ed104a9d8a5749be7d25220b0a356b4d2d1bcfaab3e16ad0b14 ;;
        Darwin/x86_64)             testigo_pkg=x64_mac       testigo_sha=1b5eff1741bb83d32e2e19aade71452bb42e40f047c01d3e178d438304c9a26d ;;
        Linux/aarch64|Linux/arm64) testigo_pkg=aarch64_linux testigo_sha=8c72816a6b308842d5ed1f13e5826b69c567da4784f7238d7e800efa71fe54b1 ;;
        Linux/x86_64|Linux/amd64)  testigo_pkg=x64_linux     testigo_sha=bb8a93f9ae6e7a693b2b721e85dbeff26ae1a77447985a8d7afcdd9c7cf6222e ;;
        *)
            echo "No tengo un JDK para descargar en $( uname -s ) $testigo_machine: instala Java 17 o más a mano." >&2
            return 1 ;;
    esac
    testigo_jdk=jdk-21.0.13.1+2
    testigo_url=https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_${testigo_pkg}_hotspot_21.0.13.1_2.tar.gz

    echo
    echo "testigo necesita Java 17 o más y no encontré ninguno en esta máquina."
    if testigo_said_yes "$@" ; then testigo_plan="Descargo" ; else testigo_plan="Puedo descargar" ; fi
    echo "$testigo_plan Java 21 (Eclipse Temurin 21.0.13.1, unos 200 MB) en $testigo_show/jdk:"
    echo "  · desde $testigo_url"
    echo "  · verificando su SHA-256 antes de usarlo"
    echo "  · sin root ni sudo; no cambia nada fuera de $testigo_show"
    if ! testigo_said_yes "$@" ; then
        printf '¿Descargarlo ahora? [s/N] '
        read -r testigo_answer || testigo_answer=
        case $testigo_answer in
            s|S|si|Si|SI|sí|Sí|SÍ|y|Y|yes|Yes) ;;
            *) echo "No descargué nada." ; return 1 ;;
        esac
    fi
    if ! command -v curl >/dev/null 2>&1 ; then
        echo "Falta curl para descargar el JDK: instala Java 17 o más a mano." >&2
        return 1
    fi
    mkdir -p "$testigo_state/jdk" || return 1
    # Lo que dejó una descarga que murió sin poder limpiar, de hace más de un día.
    find "$testigo_state/jdk/." ! -name . -prune -name '.download-*' -mtime +0 -exec rm -rf {} +
    # El .tar.gz y lo que trae dentro, a la vez.
    testigo_free=$( df -Pk "$testigo_state/jdk" 2>/dev/null | awk 'NR == 2 { print $4 }' )
    if [ "${testigo_free:-0}" -gt 0 ] 2>/dev/null && [ "$testigo_free" -lt 600000 ] ; then
        echo "Quedan $(( testigo_free / 1000 )) MB en el disco de $testigo_show/jdk y hacen falta unos 600 MB: libera espacio y vuelve a intentarlo." >&2
        return 1
    fi
    testigo_tmp=$( mktemp -d "$testigo_state/jdk/.download-XXXXXX" ) || return 1
    trap 'rm -rf "$testigo_tmp" ; echo ; echo "Cancelado: borré la descarga a medias." ; exit 130' HUP INT TERM
    if ! testigo_fetch "$testigo_tmp/jdk.tar.gz" ; then
        rm -rf "$testigo_tmp" ; trap - HUP INT TERM
        return 1
    fi
    if command -v shasum >/dev/null 2>&1 ; then
        testigo_got=$( shasum -a 256 "$testigo_tmp/jdk.tar.gz" )
    else
        testigo_got=$( sha256sum "$testigo_tmp/jdk.tar.gz" )
    fi
    testigo_got=${testigo_got%% *}
    if [ "$testigo_got" != "$testigo_sha" ] ; then
        rm -rf "$testigo_tmp" ; trap - HUP INT TERM
        echo "El SHA-256 del JDK descargado no coincide ($testigo_got): lo borré sin usarlo." >&2
        return 1
    fi
    if ! tar -xzf "$testigo_tmp/jdk.tar.gz" -C "$testigo_tmp" || [ ! -d "$testigo_tmp/$testigo_jdk" ] ; then
        rm -rf "$testigo_tmp" ; trap - HUP INT TERM
        echo "No pude descomprimir el JDK." >&2
        return 1
    fi
    rm -rf "${testigo_state:?}/jdk/$testigo_jdk"
    mv "$testigo_tmp/$testigo_jdk" "$testigo_state/jdk/" || { rm -rf "$testigo_tmp" ; trap - HUP INT TERM ; return 1 ; }
    rm -rf "$testigo_tmp" ; trap - HUP INT TERM
    testigo_rel=$testigo_jdk
    [ -d "$testigo_state/jdk/$testigo_jdk/Contents/Home" ] && testigo_rel=$testigo_jdk/Contents/Home
    rm -f "$testigo_state/jdk/current"
    ln -s "$testigo_rel" "$testigo_state/jdk/current" || return 1
    # Se ejecuta de verdad: su archivo release dice 21 aunque no pueda correr en este sistema.
    if ! "$testigo_state/jdk/current/bin/java" -version >/dev/null 2>&1 ; then
        rm -rf "${testigo_state:?}/jdk/$testigo_jdk" "$testigo_state/jdk/current"
        echo "El JDK descargado no arranca en este sistema: lo borré. Instala Java 17 o más a mano." >&2
        return 1
    fi
    echo "✔ Java 21 listo en $testigo_show/jdk/current"
    echo
}

testigo_need=false
testigo_bad_home=
testigo_bad_major=
if [ -n "$JAVA_HOME" ] ; then
    if ! testigo_usable "$JAVA_HOME" ; then
        testigo_need=true
        testigo_bad_home=$JAVA_HOME
        [ -x "$JAVA_HOME/bin/java" ] && testigo_bad_major=$( testigo_major "$JAVA_HOME" )
    fi
elif ! testigo_path_usable ; then
    testigo_need=true
fi

if "$testigo_need" ; then
    testigo_found=
    for testigo_dir in \
        "$( testigo_path_home )" \
        "$testigo_state/jdk/current" \
        "${testigo_shared:+$testigo_shared/jdk/current}" \
        "$( "$darwin" && /usr/libexec/java_home -v 17+ 2>/dev/null )" \
        "/Applications/Android Studio"*.app/Contents/jbr/Contents/Home \
        "$HOME/Applications/Android Studio"*.app/Contents/jbr/Contents/Home \
        /opt/android-studio/jbr \
        "$HOME/android-studio/jbr" \
        /usr/local/android-studio/jbr \
        /snap/android-studio/current/jbr \
        "$HOME/.local/share/JetBrains/Toolbox/apps/android-studio/jbr" \
        /opt/homebrew/opt/openjdk*/libexec/openjdk.jdk/Contents/Home \
        /usr/local/opt/openjdk*/libexec/openjdk.jdk/Contents/Home \
        "$HOME/.sdkman/candidates/java/current" \
        "$HOME/.jdks"/* \
        /usr/lib/jvm/*
    do
        if testigo_usable "$testigo_dir" ; then
            testigo_found=$testigo_dir
            break
        fi
    done
    if [ -z "$testigo_found" ] && testigo_may_install "$@" && { testigo_said_yes "$@" || { [ -t 0 ] && [ -t 1 ] ; } ; } &&
        testigo_offer_jdk "$@"
    then
        testigo_found=$testigo_state/jdk/current
    fi
    if [ -n "$testigo_found" ] ; then
        if [ -n "$testigo_bad_home" ] ; then
            echo "Aviso: JAVA_HOME apunta a ${testigo_bad_major:+Java $testigo_bad_major en }$testigo_bad_home; testigo usa el Java de $testigo_found. \`$( testigo_command ) setup\` lo deja configurado." >&2
            TESTIGO_JAVA_IGNORED=$testigo_bad_home
            export TESTIGO_JAVA_IGNORED
        fi
        JAVA_HOME=$testigo_found
        TESTIGO_JAVA_FOUND=$testigo_found
        export JAVA_HOME TESTIGO_JAVA_FOUND
    else
        echo >&2
        if [ -n "$testigo_bad_major" ] ; then
            echo "Error: testigo necesita Java 17 o más, y JAVA_HOME es Java $testigo_bad_major: $testigo_bad_home" >&2
        elif [ -n "$testigo_bad_home" ] ; then
            echo "Error: JAVA_HOME no apunta a un JDK: $testigo_bad_home" >&2
        else
            echo "Error: testigo necesita Java 17 o más y no encontré ninguno (ni en el PATH, ni el de Android Studio)." >&2
        fi
        if [ -f /etc/alpine-release ] ; then
            echo "Alpine usa musl y el Java que descarga testigo setup no funciona aquí. Instálalo con: apk add openjdk17" >&2
        else
            echo "Ejecuta \`$( testigo_command ) setup\` en una terminal, o con --yes en un script: descarga Java 21 en $testigo_show/jdk, sin root." >&2
        fi
        echo "O apunta JAVA_HOME a un JDK 17 o más nuevo, por ejemplo el que trae Android Studio (jbr)." >&2
        echo >&2
        exit 2
    fi
fi

# En Linux, la JVM lee rutas y argumentos con el locale, y -Dfile.encoding no lo cambia. Sin uno (cron, contenedores, un LANG
# que no está instalado) es ASCII: con un acento en la ruta no encuentra la suite, o ni arranca. LC_ALL llega también a Maestro.
if ! "$darwin" && command -v locale >/dev/null 2>&1 && [ "$( locale charmap 2>/dev/null )" = ANSI_X3.4-1968 ] ; then
    LC_ALL=C.UTF-8
    export LC_ALL
fi

# testigo: la salida va siempre en UTF-8. Sin locale (contenedores, SSH, CI), Java escribiría "?" en vez de acentos y ✔.
TESTIGO_OPTS="-Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 $TESTIGO_OPTS"
# Un usuario sin nombre en el sistema (docker run -u 12345): user.home sería «?», y Java crearía esa carpeta en la actual.
if [ -n "$HOME" ] && ! id -un >/dev/null 2>&1 ; then
    TESTIGO_OPTS="\"-Duser.home=$HOME\" $TESTIGO_OPTS"
fi

