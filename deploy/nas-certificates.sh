#!/bin/sh
# Dedicated to the reviewed DS220 Plus addresses. Never installs client trust.
set -eu
umask 077
test "$#" = 2
root=$1
mode=$2
test -d "$root"
test ! -L "$root"
case "$mode" in init|renew) ;; *) exit 1 ;; esac
work=$(mktemp -d "$root/.cert-XXXXXX")
trap 'rm -rf "$work"' EXIT
trap 'exit 130' HUP INT TERM
# DSM OpenSSL 1.1.1 adds duplicate CA extensions from its default config.
cat > "$work/openssl.cnf" <<'CONFIG'
[req]
distinguished_name=dn
prompt=no
[dn]
CN=Pimg
CONFIG
if test "$mode" = init; then
  # Refuse any partial/existing installation instead of replacing its CA.
  for path in ca tls public; do test ! -e "$root/$path"; test ! -L "$root/$path"; done
  mkdir "$root/ca" "$root/tls" "$root/public"
  openssl req -config "$work/openssl.cnf" -x509 -newkey rsa:3072 -nodes -sha256 -days 365 \
    -subj '/CN=Pimg DS220 Plus Trial CA' \
    -addext 'basicConstraints=critical,CA:TRUE,pathlen:0' \
    -addext 'keyUsage=critical,keyCertSign,cRLSign' \
    -addext 'subjectKeyIdentifier=hash' \
    -keyout "$root/ca/ca.key" -out "$root/ca/ca.crt"
else
  for path in ca tls public; do test -d "$root/$path"; test ! -L "$root/$path"; done
  for path in ca/ca.key ca/ca.crt tls/server.key tls/server.crt public/pimg-ca.crt; do
    test -f "$root/$path"; test ! -L "$root/$path"
  done
  # A new root requires explicit client trust again; do not silently replace it.
  openssl x509 -in "$root/ca/ca.crt" -checkend 7776000 -noout
fi
openssl req -config "$work/openssl.cnf" -new -newkey rsa:2048 -nodes -sha256 -subj '/CN=Pimg DS220 Plus' \
  -keyout "$work/server.key" -out "$work/server.csr"
cat > "$work/extensions" <<'EXT'
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectKeyIdentifier=hash
authorityKeyIdentifier=keyid,issuer
subjectAltName=DNS:localhost,IP:127.0.0.1,IP:192.168.1.4,IP:100.64.0.2
EXT
serial=$(openssl rand -hex 16)
openssl x509 -req -in "$work/server.csr" -CA "$root/ca/ca.crt" -CAkey "$root/ca/ca.key" \
  -set_serial "0x$serial" -days 90 -sha256 -extfile "$work/extensions" -out "$work/server.crt"
for address in 127.0.0.1 192.168.1.4 100.64.0.2; do
  openssl verify -CAfile "$root/ca/ca.crt" -purpose sslserver -verify_ip "$address" "$work/server.crt"
done
openssl verify -CAfile "$root/ca/ca.crt" -purpose sslserver -verify_hostname localhost "$work/server.crt"
# Caller stops the proxy before renewal; the CA remains unchanged.
mv "$work/server.key" "$root/tls/server.key"
mv "$work/server.crt" "$root/tls/server.crt"
cp "$root/ca/ca.crt" "$root/public/pimg-ca.crt"
openssl x509 -in "$root/ca/ca.crt" -noout -sha256 -fingerprint > "$root/public/ca-fingerprint.txt"
openssl x509 -in "$root/tls/server.crt" -noout -dates > "$root/public/server-validity.txt"
chmod 700 "$root/ca" "$root/tls" "$root/public"
chmod 600 "$root/ca/ca.key" "$root/tls/server.key"
