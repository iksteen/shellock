#!/bin/sh
# Builds the release APK and signs it.
#   tools/release.sh new-key    create the signing key, once
#   tools/release.sh            build and sign
#   tools/release.sh sign UNSIGNED SIGNED    only sign an APK
# The private key stays in .signing/, which git ignores. Its certificate, the public half, is committed.
# SHELLOCK_SIGNING_KEY_FILE names a private key elsewhere, for automated builds.
set -eu
cd "$(dirname "$0")/.."
key=${SHELLOCK_SIGNING_KEY_FILE:-.signing/shellock-private.pem}
certificate=keys/release-certificate.pem

if [ "${1:-}" = new-key ]; then
    for file in "$key" "$certificate"; do
        [ ! -e "$file" ] || { echo "$file already exists. Nothing changed." >&2; exit 1; }
    done
    mkdir -p "$(dirname "$certificate")"
    umask 077
    mkdir -p "$(dirname "$key")"
    openssl genpkey -quiet -algorithm RSA -pkeyopt rsa_keygen_bits:4096 -out "$key"
    openssl req -x509 -new -key "$key" -sha256 -days 18250 -subj "/CN=Shellock" -out "$certificate"
    chmod 644 "$certificate"
    echo "Created $key and $certificate."
    echo "Back up the private key. Without it, installed copies cannot be updated."
    exit
fi

[ -f "$key" ] || { echo "No signing key at $key." >&2; exit 1; }
[ "$(openssl pkey -in "$key" -pubout)" = "$(openssl x509 -in "$certificate" -noout -pubkey)" ] ||
    { echo "$key does not belong to $certificate." >&2; exit 1; }
sdk=${ANDROID_HOME:-$(sed -n 's/^sdk\.dir=//p' local.properties)}
tools=$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 | sort -V | tail -1)
if [ "${1:-}" = sign ]; then
    unsigned=$2
    signed=$3
else
    unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
    signed=app/build/outputs/apk/release/shellock.apk
    ./gradlew -q :app:assembleRelease
fi
rm -f "$signed"
"$tools/zipalign" -c -P 16 4 "$unsigned"
temporary=$(mktemp -d)
trap 'rm -rf "$temporary"' EXIT
openssl pkcs8 -topk8 -nocrypt -in "$key" -outform DER -out "$temporary/key"
"$tools/apksigner" sign --key "$temporary/key" --cert "$certificate" --v4-signing-enabled false \
    --out "$signed" "$unsigned"
"$tools/apksigner" verify "$signed"
echo "Signed $signed"
