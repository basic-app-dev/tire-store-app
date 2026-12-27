#!/bin/sh

validate_ca() {
    ca_file="$CA_SOURCE"

    if [ ! -f "$ca_file" ]; then
        echo "ERROR: CA certificate not found: $ca_file" >&2
        return 1
    fi

    if ! command -v openssl >/dev/null 2>&1; then
        echo "ERROR: OpenSSL is required." >&2
        return 1
    fi

    echo "Validating CA certificate..."

    if ! openssl x509 -in "$ca_file" -noout >/dev/null 2>&1; then
        echo "ERROR: Invalid X.509 certificate." >&2
        return 1
    fi

    if ! openssl x509 -in "$ca_file" -checkend 0 -noout >/dev/null 2>&1; then
        echo "ERROR: CA certificate has expired." >&2
        return 1
    fi

    if ! openssl x509 -in "$ca_file" -noout -ext basicConstraints 2>/dev/null |
        grep -q 'CA:TRUE'; then
        echo "ERROR: Certificate is not a CA certificate." >&2
        return 1
    fi

    if ! openssl verify -CAfile "$ca_file" "$ca_file" >/dev/null 2>&1; then
        echo "ERROR: CA self-verification failed." >&2
        return 1
    fi

    echo "CA certificate validation successful."

    openssl x509 -in "$ca_file" -noout \
        -subject \
        -issuer \
        -dates

    return 0
}