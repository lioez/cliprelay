#!/bin/sh
set -eu
# pack.sh manifest.json private-key.pem output.crp
sig=$(openssl dgst -sha256 -sign "$2" "$1" | openssl base64 -A)
test -n "$sig"
printf '%s\n' "$sig" > "$3"
cat "$1" >> "$3"
