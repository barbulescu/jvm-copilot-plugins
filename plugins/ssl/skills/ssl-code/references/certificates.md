# Certificates for development and tests

Make a CA of your own for the tests, and sign the server and client certificates with it: then the tests run real TLS,
with the host name check and mutual TLS, and nothing trusts all certificates. Production certificates come from your
CA or from cert-manager; never commit their keys.

## Make them with keytool

`keytool` comes with every JDK, so this works on every machine and in CI. Run it in `src/test/resources/certs`, and
commit the result for the tests: the keys are for tests only. The script makes a CA, a server certificate for
`localhost` and `127.0.0.1`, a client certificate for mutual TLS, and a truststore with the CA, all in PKCS12, and the
CA as PEM:

```bash
# ssl: certificates
set -e
pass=changeit

keytool -genkeypair -alias ca -keyalg EC -groupname secp256r1 -dname "CN=Test CA" \
  -ext bc:c -validity 3650 -keystore ca.p12 -storepass "$pass"
keytool -exportcert -alias ca -keystore ca.p12 -storepass "$pass" -rfc -file ca.pem

# issue NAME SUBJECT EXTENSION...: a key in NAME.p12, signed by the CA, with the chain
issue() {
  name=$1 subject=$2
  shift 2
  keytool -genkeypair -alias "$name" -keyalg EC -groupname secp256r1 -dname "$subject" \
    -keystore "$name.p12" -storepass "$pass"
  keytool -certreq -alias "$name" -keystore "$name.p12" -storepass "$pass" \
    | keytool -gencert -alias ca -keystore ca.p12 -storepass "$pass" -rfc -validity 825 "$@" > "$name.pem"
  cat "$name.pem" ca.pem > "$name-chain.pem"
  keytool -importcert -alias "$name" -file "$name-chain.pem" -keystore "$name.p12" -storepass "$pass" -noprompt
}

issue server "CN=localhost" -ext SAN=dns:localhost,ip:127.0.0.1 -ext EKU=serverAuth
issue client "CN=orders-service" -ext EKU=clientAuth

keytool -importcert -alias ca -file ca.pem -keystore truststore.p12 -storepass "$pass" -noprompt
```

- **The SAN** holds every name and address that clients call.
- **`EKU=serverAuth` and `EKU=clientAuth`** keep a client certificate from serving as a server certificate: see the row
  of `pitfalls.md`.
- **`-validity 825`** days. The JDK makes certificates for 90 days when `-validity` is missing.
- **The chain** goes into the keystore with the reply that contains the certificate and the CA: clients that know only
  the CA can then check it.

## Convert to PEM

Spring Boot reads PKCS12 and PEM alike. For a PEM bundle, such as the files of a Kubernetes secret, convert with OpenSSL
3:

```bash
# ssl: pem
openssl pkcs12 -in client.p12 -passin pass:changeit -nokeys -out client.crt
openssl pkcs12 -in client.p12 -passin pass:changeit -nocerts -noenc -out client.key
```

`client.key` has no password. To keep one, leave out `-noenc`, and set `private-key-password` in the bundle.

## Inspect

```bash
# ssl: inspect
keytool -list -v -keystore server.p12 -storepass changeit | grep -E "Alias name|Owner|Issuer|Valid|DNSName|IPAddress"
openssl x509 -in server.pem -noout -subject -issuer -enddate -ext subjectAltName
```

To see what a running server sends: `keytool -printcert -sslserver localhost:8443`.
