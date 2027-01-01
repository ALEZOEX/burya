#!/usr/bin/env bash
# Sign the book-free release. No credentials or Gradle secrets in the source tree.
set -eu -o pipefail
cd "$(dirname "$0")/.."

code=${1:?Pass the positive integer Android versionCode}
[[ "$code" =~ ^[1-9][0-9]{0,9}$ ]] && (( code <= 2100000000 )) || exit 2
key=${BURYA_KEYSTORE:-"$HOME/.local/share/burya/signing/release.p12"}
password=${BURYA_PASSWORD_FILE:-"$HOME/.config/burya/release.pass"}
test -r "$key" && test -r "$password" || {
    echo "Задайте пути BURYA_KEYSTORE и BURYA_PASSWORD_FILE к ключу и паролю." >&2
    exit 2
}
apk=app/build/outputs/apk/release/app-release-unsigned.apk
out="out/burya-$code.apk"
mkdir -p out
temp="$(mktemp -d out/.sign-XXXXXXXX)"
trap 'rm -f -- "$temp"/signed.apk "$temp"/contents "$temp"/manifest; rmdir -- "$temp"' EXIT

aapt dump badging "$apk" > "$temp/manifest"
grep -Fq "package: name='dev.alezoex.burya' versionCode='$code' " "$temp/manifest"
if grep -q '^application-debuggable' "$temp/manifest"; then
    echo "Отладочную сборку нельзя выпустить." >&2
    exit 1
fi
unzip -Z1 "$apk" > "$temp/contents"
if grep -E '^assets/' "$temp/contents" | grep -Ev '^assets/dexopt/baseline\.profm?$'; then
    echo "Проверьте дополнительные материалы в APK." >&2
    exit 1
fi
if grep -Ei '(^|/)(book\.json|[0-9]{3}\.txt)$|\.(wav|ogg|mp3|m4a|flac|pem|jks|p12|key|gguf)$' "$temp/contents"; then
    echo "В APK обнаружены файлы книги или закрытые данные." >&2
    exit 1
fi
zipalign -c -P 16 4 "$apk"
apksigner sign --ks "$key" --ks-key-alias "${BURYA_KEY_ALIAS:-burya}" \
    --ks-pass "file:$password" --v4-signing-enabled false --out "$temp/signed.apk" "$apk"
apksigner verify --verbose --print-certs "$temp/signed.apk"
zipalign -c -P 16 4 "$temp/signed.apk"
mv -- "$temp/signed.apk" "$out"
sha256sum "$out"
