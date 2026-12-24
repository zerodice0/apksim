#!/bin/bash
# Checks the default trust manager of --play-services real (dev.apksim.RealGmsTrustCheck): a certificate for another
# name is refused under SunJSSE and Conscrypt, and an ECDSA one passes for authType "RSA". Its certificates are made here.
# Needs work/apksim.jar (scripts/build.sh).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/jdk.sh"
DIR="$(mktemp -d)"
trap 'rm -rf "$DIR"' EXIT
kt() { "$JDK/bin/keytool" "$@" -storetype PKCS12 -storepass changeit 2>/dev/null; }
EC=(-keyalg EC -groupname secp256r1 -validity 2)
kt -genkeypair "${EC[@]}" -keystore "$DIR/ca.p12" -alias ca -dname CN=apksim-check-ca -ext bc:critical=ca:true
kt -exportcert -rfc -keystore "$DIR/ca.p12" -alias ca -file "$DIR/ca.pem"
kt -importcert -noprompt -keystore "$DIR/roots.p12" -alias ca -file "$DIR/ca.pem"
for leaf in localhost:localhost wrong:wrong.example; do
  store="$DIR/${leaf%%:*}.p12" name="${leaf#*:}"
  kt -genkeypair "${EC[@]}" -keystore "$store" -alias server -dname "CN=$name"
  kt -certreq -keystore "$store" -alias server -file "$DIR/server.csr"
  kt -gencert -rfc -keystore "$DIR/ca.p12" -alias ca -infile "$DIR/server.csr" -outfile "$DIR/server.pem" -validity 2 \
    -ext "san=dns:$name" -ext ku:critical=digitalSignature -ext eku=serverAuth
  cat "$DIR/server.pem" "$DIR/ca.pem" > "$DIR/chain.pem"
  kt -importcert -noprompt -keystore "$store" -alias server -file "$DIR/chain.pem"
done
# Conscrypt alone beside apksim.jar: with Android's jars on the class path it takes this JVM for a device.
"$JDK/bin/java" --enable-native-access=ALL-UNNAMED -cp "$ROOT/work/apksim.jar:$(ls "$ROOT"/work/runtime/lib/conscrypt-openjdk*.jar)" \
  dev.apksim.RealGmsTrustCheck "$DIR"
