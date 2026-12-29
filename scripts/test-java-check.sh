#!/bin/sh
# Prueba gradle/start-scripts/java-check.sh, la búsqueda de Java que bin/testigo hace antes de arrancar la JVM: el orden, los
# avisos, los errores, TESTIGO_HOME y la oferta de descargar un JDK. Usa JDK falsos y un curl falso, sin red, y todo va a una
# carpeta temporal. Las rutas fijas del sistema (/usr/lib/jvm, Android Studio…) se cambian por otras de esa carpeta: el
# resultado no depende de los Java de esta máquina.
# Uso: sh scripts/test-java-check.sh
set -eu

ok() { printf 'ok   %s\n' "$*"; }
fail() { printf 'FAIL %s\n' "$*" >&2; exit 1; }

source_file=$(cd "$(dirname "$0")/.." && pwd)/gradle/start-scripts/java-check.sh
# En dos pasos: con `cd "$(mktemp -d)"`, si mktemp falla, la carpeta temporal sería la actual, y al salir se borra.
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
work=$(cd "$work" && pwd -P)
root=$work/root
home=$work/home
mkdir -p "$root" "$home" "$work/app/bin" "$work/fake"

# Un JDK falso en $1 con la versión $2. Con `roto` en $3, su java no arranca.
jdk() {
    mkdir -p "$1/bin"
    printf 'JAVA_VERSION="%s"\n' "$2" >"$1/release"
    case "$2" in 1.*) jdk_spec=$2 ;; *) jdk_spec=${2%%.*} ;; esac
    if [ "${3:-}" = roto ]; then
        printf '#!/no/existe\n' >"$1/bin/java"
    else
        cat >"$1/bin/java" <<EOF
#!/bin/sh
echo "    java.home = $1" >&2
echo "    java.specification.version = $jdk_spec" >&2
EOF
    fi
    chmod +x "$1/bin/java"
}
jdk "$work/jdk8" 1.8
jdk "$work/jdk11" 11.0.2
jdk "$work/jdk17" 17.0.9
jdk "$work/jdk21" 21.0.1

# El JDK que «descarga» el curl falso, con el mismo nombre que el de verdad.
jdk_name=$(sed -n 's/^ *testigo_jdk=//p' "$source_file")
sha() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }
download() {
    rm -rf "$work/pack"
    mkdir "$work/pack"
    jdk "$work/pack/$jdk_name" 21.0.12 "${1:-}"
    (cd "$work/pack" && tar -czf "$work/jdk.tar.gz" "$jdk_name")
    fragment "$(sha "$work/jdk.tar.gz")"
}
# Con $work/curl.codes, cada descarga termina con el código de la línea que le toca. Sin --speed-time, una red que no responde
# lo dejaría colgado: aquí es un error. El sleep falso evita esperar los reintentos.
cat >"$work/fake/curl" <<EOF
#!/bin/sh
case " \$* " in *" --connect-timeout "*" --speed-time "*) ;; *) echo "curl sin tiempo máximo" >&2; exit 97 ;; esac
while [ \$# -gt 1 ]; do [ "\$1" = -o ] && out=\$2; shift; done
echo "\$1" >>"$work/curl.log"
if [ -f "$work/curl.codes" ]; then
    curl_code=\$(sed -n "\$(awk 'END { print NR }' "$work/curl.log")p" "$work/curl.codes")
    [ "\${curl_code:-0}" = 0 ] || exit "\$curl_code"
fi
cp "$work/jdk.tar.gz" "\$out"
EOF
printf '#!/bin/sh\n' >"$work/fake/sleep"
chmod +x "$work/fake/curl" "$work/fake/sleep"

# El fragmento, con las rutas del sistema dentro de $root y el SHA-256 $1 en lugar de los del JDK de verdad.
fragment() {
    sed -e "s#\"/Applications/#\"$root/Applications/#" -e "s# /opt/# $root/opt/#" -e "s# /usr/local/# $root/usr/local/#" \
        -e "s# /snap/# $root/snap/#" -e "s# /usr/lib/jvm/# $root/usr/lib/jvm/#" -e "s# /etc/# $root/etc/#" \
        -e "s/testigo_sha=[0-9a-f]*/testigo_sha=$1/" "$source_file" >"$work/java-check.sh"
}
fragment 0

# Lo que en bin/testigo pone la plantilla de Gradle, y después, lo que el fragmento decidió.
cat >"$work/run.sh" <<EOF
darwin=\${FAKE_DARWIN:-false}
. "$work/java-check.sh"
echo "LC_ALL=\${LC_ALL:-} OPTS=\$TESTIGO_OPTS"
echo "JAVA=\${JAVA_HOME:-} FOUND=\${TESTIGO_JAVA_FOUND:-} HOME=\${TESTIGO_HOME:-}"
EOF
system=/usr/bin:/bin:/usr/sbin:/sbin
# Un PATH sin Java: el del sistema, menos su java si lo tiene.
mkdir "$work/tools"
for tool in awk cat chmod cp curl cut df dirname env find grep gzip head id ln ls mkdir mktemp mv rm sed sh sha256sum shasum sysctl tar touch tr uname; do
    tool_path=$(PATH=$system command -v "$tool" 2>/dev/null) && ln -s "$tool_path" "$work/tools/$tool"
done

# Corre el fragmento con las variables $1 (VARIABLE=valor …, sin espacios en los valores) y los argumentos que sigan.
check() {
    check_vars=$1
    shift
    code=0
    # shellcheck disable=SC2086 # cada VARIABLE=valor es una palabra
    env -i HOME="$home" PATH="$work/tools" APP_HOME="$work/app" $check_vars sh "$work/run.sh" "$@" >"$work/log" 2>&1 || code=$?
}
expect() {
    [ "$code" = "$2" ] || { cat "$work/log" >&2; fail "$1: terminó con $code y esperaba $2"; }
    grep -qF -- "$3" "$work/log" || { cat "$work/log" >&2; fail "$1: no dice «${3}»"; }
}
silent() { if grep -q "$2" "$work/log"; then cat "$work/log" >&2; fail "$1: no debía decir «${2}»"; fi; }

check "JAVA_HOME=$work/jdk21 PATH=$work/jdk17/bin:$work/tools"
expect "JAVA_HOME sirve" 0 "JAVA=$work/jdk21 FOUND= "
check "PATH=$work/jdk17/bin:$work/tools"
expect "el java del PATH sirve" 0 "JAVA= FOUND= "
ok "usa JAVA_HOME y, sin ella, el java del PATH"

check "JAVA_HOME=$work/jdk11 PATH=$work/jdk21/bin:$work/tools"
expect "JAVA_HOME viejo" 0 "JAVA=$work/jdk21 FOUND=$work/jdk21 "
expect "JAVA_HOME viejo" 0 "Aviso: JAVA_HOME apunta a Java 11 en $work/jdk11"
check "JAVA_HOME=$work/no-existe PATH=$work/jdk17/bin:$work/tools"
expect "JAVA_HOME que no existe" 0 "JAVA=$work/jdk17 FOUND=$work/jdk17 "
ok "con un JAVA_HOME que no sirve, avisa y usa el del PATH"

check "JAVA_HOME=$work/jdk11 PATH=$work/jdk8/bin:$work/tools" list
expect "ninguno, con JAVA_HOME viejo" 2 "Error: testigo necesita Java 17 o más, y JAVA_HOME es Java 11: $work/jdk11"
check "JAVA_HOME=$work/no-existe" list
expect "ninguno, con JAVA_HOME roto" 2 "Error: JAVA_HOME no apunta a un JDK"
check "" setup
expect "ninguno" 2 "no encontré ninguno"
silent "sin terminal" "Descargarlo ahora"
ok "sin ningún Java 17, termina con 2 y dice por qué"

jdk "$root/usr/lib/jvm/java-17" 17.0.9
check "PATH=$work/jdk8/bin:$work/tools"
expect "/usr/lib/jvm" 0 "FOUND=$root/usr/lib/jvm/java-17 "
jdk "$root/Applications/Android Studio.app/Contents/jbr/Contents/Home" 21.0.3
check ""
expect "Android Studio" 0 "FOUND=$root/Applications/Android Studio.app/Contents/jbr/Contents/Home "
jdk "$home/.testigo/jdk/current" 21.0.12
check ""
expect "el de testigo setup" 0 "FOUND=$home/.testigo/jdk/current "
rm -rf "${root:?}/usr" "$root/Applications" "$home/.testigo"
# Donde los dejan Homebrew (que no los registra en macOS), SDKMAN, IntelliJ y Toolbox.
for place in "$root/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" "$root/usr/local/opt/openjdk/libexec/openjdk.jdk/Contents/Home" \
    "$home/.sdkman/candidates/java/current" "$home/.jdks/temurin-21.0.1" "$home/.local/share/JetBrains/Toolbox/apps/android-studio/jbr"; do
    jdk "$place" 21.0.3
    check ""
    expect "$place" 0 "FOUND=$place "
    rm -rf "${root:?}/opt" "${root:?}/usr" "$home/.sdkman" "$home/.jdks" "$home/.local"
done
ok "busca en orden: el de testigo setup, Android Studio y /usr/lib/jvm"

mkdir -p "$work/otra/cli/1.0.0" "$home/.testigo/cli/1.0.0" "$work/suelta/cli/1.0.0"
ln -s 1.0.0 "$work/otra/cli/current"
ln -s 1.0.0 "$home/.testigo/cli/current"
check "JAVA_HOME=$work/jdk21 APP_HOME=$work/otra/cli/1.0.0"
expect "instalado en otra carpeta" 0 "HOME=$work/otra"
check "JAVA_HOME=$work/jdk21 APP_HOME=$work/otra/cli/1.0.0 TESTIGO_HOME=$work/mia"
expect "TESTIGO_HOME definida" 0 "HOME=$work/mia"
# Una TESTIGO_HOME relativa o con ~ es la misma carpeta que entiende install.sh.
# shellcheck disable=SC2088 # la ~ llega sin expandir, a propósito
for given in '~/mia' './mia' mia; do
    (cd "$home" && check "JAVA_HOME=$work/jdk21 TESTIGO_HOME=$given" && expect "TESTIGO_HOME=$given" 0 "HOME=$home/mia") || exit 1
done
# En una carpeta de otra persona, sin permiso de escritura, lo de este usuario va a su ~/.testigo. root escribe en cualquiera.
if [ "$(id -u)" != 0 ]; then
    jdk "$work/otra/jdk/current" 21.0.12
    chmod 555 "$work/otra"
    check "APP_HOME=$work/otra/cli/1.0.0"
    chmod 755 "$work/otra"
    expect "el Java de una instalación compartida" 0 "FOUND=$work/otra/jdk/current "
    grep -q 'HOME=$' "$work/log" || fail "sin permiso de escritura no debía fijar TESTIGO_HOME"
fi
for place in "$home/.testigo" "$work/suelta"; do
    check "JAVA_HOME=$work/jdk21 APP_HOME=$place/cli/1.0.0"
    grep -q 'HOME=$' "$work/log" || fail "no debía fijar TESTIGO_HOME con testigo en $place"
done
rm -rf "$home/.testigo"
ok "recuerda la TESTIGO_HOME con la que se instaló"

# Sin un locale UTF-8 (cron, contenedores, un LANG que no está instalado), la JVM de Linux no lee rutas ni argumentos con
# acentos. Solo se cambia si el juego de caracteres es ASCII: el de quien usa ISO-8859-1 no se toca.
charmap() { printf '#!/bin/sh\necho "%s"\n' "$1" >"$work/tools/locale"; chmod +x "$work/tools/locale"; }
charmap ANSI_X3.4-1968
check "JAVA_HOME=$work/jdk21"
expect "sin locale" 0 "LC_ALL=C.UTF-8 "
check "JAVA_HOME=$work/jdk21 LANG=es_PE.UTF-8 LC_ALL=C"
expect "un locale que no está instalado" 0 "LC_ALL=C.UTF-8 "
check "JAVA_HOME=$work/jdk21 FAKE_DARWIN=true"
expect "macOS" 0 "LC_ALL= "
for map in UTF-8 ISO-8859-1; do
    charmap "$map"
    check "JAVA_HOME=$work/jdk21"
    expect "locale $map" 0 "LC_ALL= "
done
rm "$work/tools/locale"
check "JAVA_HOME=$work/jdk21"
expect "sin el comando locale" 0 "LC_ALL= "
ok "en Linux sin locale UTF-8 usa C.UTF-8, para las rutas con acentos"

# Un usuario sin nombre en el sistema (docker run -u 12345): Java no sabe su carpeta, y la llamaría «?».
check "JAVA_HOME=$work/jdk21"
silent "un usuario con nombre" user.home
rm "$work/tools/id"
printf '#!/bin/sh\necho "id: cannot find name for user ID 12345" >&2\nexit 1\n' >"$work/tools/id"
chmod +x "$work/tools/id"
check "JAVA_HOME=$work/jdk21"
expect "un usuario sin nombre" 0 "\"-Duser.home=$home\""
rm "$work/tools/id"
ok "con un usuario sin nombre, le dice a Java cuál es su carpeta"

# Con una terminal, que da script(1). Las opciones cambian entre macOS y Linux.
if ! command -v script >/dev/null 2>&1; then
    printf '%s\n' "--   sin script(1): no se probó la oferta de descargar el JDK"
    exit 0
fi
# Como `check ""`, dentro de una terminal y con $1 como respuesta. La respuesta espera a la pregunta: antes, la terminal
# podría descartarla.
terminal() {
    answer=$1
    shift
    rm -f "$work/curl.log" "$work/done"
    : >"$work/log"
    {
        printf 'env -i HOME="%s" PATH="%s" APP_HOME="%s" sh "%s"' "$home" "$work/fake:$work/tools" "$work/app" "$work/run.sh"
        printf ' "%s"' "$@"
        printf '\n: >"%s"\n' "$work/done"
    } >"$work/in-terminal.sh"
    { wait_for 's/N'; printf '%s\n' "$answer"; wait_for 'solo el final'; } |
        if script --version >/dev/null 2>&1; then script -qec "sh $work/in-terminal.sh" /dev/null; else script -q /dev/null sh "$work/in-terminal.sh"; fi >"$work/log" 2>&1 || true
    [ -e "$work/done" ] || { cat "$work/log" >&2; fail "la terminal no terminó: $*"; }
}
# Espera a que la terminal termine o diga $1, hasta 20 segundos.
wait_for() {
    left=100
    until [ -e "$work/done" ] || grep -q "$1" "$work/log" || [ "$left" = 0 ]; do
        sleep 0.2
        left=$((left - 1))
    done
}
entries() { for entry in "$home/.testigo/jdk"/* "$home/.testigo/jdk"/.[!.]*; do if [ -e "$entry" ] || [ -L "$entry" ]; then printf '%s ' "${entry##*/}"; fi; done; }
said() { grep -qF -- "$2" "$work/log" || { cat "$work/log" >&2; fail "$1: no dice «${2}»"; }; }

download
for option in --check --print-env --help; do
    terminal s setup "$option"
    silent "setup $option" "Descargarlo ahora"
    [ ! -e "$work/curl.log" ] || fail "setup $option descargó algo"
done
terminal n setup
said "responder que no" "No descargué nada"
[ ! -e "$home/.testigo" ] || fail "sin confirmar, creó $home/.testigo"
ok "solo ofrece el JDK con setup, y no descarga nada sin un sí"

terminal s setup
said "descargar" "FOUND=$home/.testigo/jdk/current"
[ "$(entries)" = "current $jdk_name " ] || fail "en jdk/ quedó «$(entries)»"
rm -rf "$home/.testigo"
download roto
terminal s setup
said "JDK que no arranca" "no arranca en este sistema"
[ -z "$(entries)" ] || fail "dejó un JDK que no arranca"
fragment 0
terminal s setup
said "SHA-256 distinto" "no coincide"
[ -z "$(entries)" ] || fail "dejó un JDK con otro SHA-256"
mkdir -p "$root/etc"
: >"$root/etc/alpine-release"
terminal s setup
said "Alpine" "apk add openjdk17"
[ ! -e "$work/curl.log" ] || fail "en Alpine descargó algo"
rm "$root/etc/alpine-release"
ok "deja el JDK si arranca; si no, o si el SHA-256 no coincide, lo borra"

# --yes es el sí, también sin una terminal (un script, un CI).
download
check "PATH=$work/fake:$work/tools" setup --yes
expect "setup --yes sin terminal" 0 "FOUND=$home/.testigo/jdk/current "
silent "setup --yes" "Descargarlo ahora"
rm -rf "$home/.testigo"
check "PATH=$work/fake:$work/tools" setup --yes --check
expect "setup --yes --check" 2 "no encontré ninguno"
[ ! -e "$home/.testigo" ] || fail "setup --check descargó algo"
ok "con setup --yes descarga el JDK sin preguntar, también sin una terminal"

# Un corte se reintenta. Sin espacio o con un certificado que no se puede comprobar, no sirve de nada: se dice el motivo.
# Corre setup --yes con un curl que termina con los códigos $2, uno por descarga, y espera $1 descargas.
failing() {
    rm -f "$work/curl.log"
    printf '%s\n' "$2" | tr ' ' '\n' >"$work/curl.codes"
    check "PATH=$work/fake:$work/tools" setup --yes
    tries=$(awk 'END { print NR }' "$work/curl.log")
    [ "$tries" = "$1" ] || { cat "$work/log" >&2; fail "con curl ${2}: $tries descargas, y esperaba $1"; }
}
failing 3 "18 28 0"
expect "dos cortes" 0 "FOUND=$home/.testigo/jdk/current "
rm -rf "$home/.testigo"
failing 3 "28 28 28 28"
expect "una red que no responde" 2 "la red dejó de responder"
failing 1 23
expect "sin espacio" 2 "queda espacio"
failing 1 60
expect "un certificado desconocido" 2 "CURL_CA_BUNDLE"
[ -z "$(entries)" ] || fail "una descarga que falló dejó «$(entries)»"
rm -f "$work/curl.codes"
printf '#!/bin/sh\nprintf "Filesystem 1024-blocks Used Available Capacity Mounted on\\n/dev/x 9 9 1000 99%%%% /\\n"\n' >"$work/fake/df"
chmod +x "$work/fake/df"
rm -f "$work/curl.log"
check "PATH=$work/fake:$work/tools" setup --yes
expect "un disco casi lleno" 2 "hacen falta unos 600 MB"
[ ! -e "$work/curl.log" ] || fail "sin espacio, descargó igual"
rm "$work/fake/df"
ok "reintenta un corte, y si no puede descargar dice por qué"
