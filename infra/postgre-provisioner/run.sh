#!/usr/bin/env bash

set -euo pipefail

# ==========================================================
# Configuration
# ==========================================================

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

ENV_FILE="${SCRIPT_DIR}/../.env"
PLAYBOOK_DIR="${SCRIPT_DIR}/playbooks"
DATABASE_DIR="${SCRIPT_DIR}/databases"

# ==========================================================
# Logging
# ==========================================================

log_info() {
    printf '\033[1;34m[INFO]\033[0m %s\n' "$1"
}

log_error() {
    printf '\033[1;31m[ERROR]\033[0m %s\n' "$1" >&2
}

log_success() {
    printf '\033[1;32m[SUCCESS]\033[0m %s\n' "$1"
}

# ==========================================================
# Help
# ==========================================================

show_help() {
    cat <<'EOF'

PostgreSQL Infrastructure Provisioner

Usage:
    ./run.sh <command> [service] [options]

Commands:

    snapshot
        Generate a graphical PostgreSQL infrastructure snapshot.

    provision <service>
        Harden and provision a service database, schema,
        roles and permissions.

        Supports both microservices and Keycloak.

    verify <service>
        Verify service database configuration, permissions,
        operations and isolation.

        Supports both microservices and Keycloak.

    fresh-provision <service>
        Test provisioning against a temporary PostgreSQL instance.
        Verify fresh provisioning, repeated provisioning,
        data preservation and database permissions.
        Automatically clean up temporary containers and volumes.

        Supported for microservices only.

    help
        Display this help message.

Examples:

    ./run.sh snapshot

    ./run.sh provision automotive-product

    ./run.sh verify automotive-product

    ./run.sh fresh-provision automotive-product

    ./run.sh provision identity-access

    ./run.sh verify identity-access

    ./run.sh fresh-provision identity-access

    ./run.sh provision keycloak

    ./run.sh verify keycloak

Additional Ansible options:

    ./run.sh provision automotive-product --syntax-check

    ./run.sh verify automotive-product --list-tasks

    ./run.sh provision keycloak --syntax-check

    ./run.sh verify keycloak --list-tasks

    ./run.sh snapshot -v

Note:

    fresh-provision does not accept additional Ansible options
    to prevent overriding temporary database connection settings.

    fresh-provision is not supported for Keycloak.

EOF
}

# ==========================================================
# Environment Initialization
# ==========================================================

initialize_environment() {

    if [[ ! -f "$ENV_FILE" ]]; then
        log_error "Environment file not found: $ENV_FILE"
        exit 1
    fi

    if ! command -v ansible-playbook >/dev/null 2>&1; then
        log_error "ansible-playbook is not installed or available."
        log_info "Activate the virtual environment first:"
        echo "    source .venv/bin/activate"
        exit 1
    fi

    set -a
    source "$ENV_FILE"
    set +a

    cd "$SCRIPT_DIR"
}

# ==========================================================
# Service Validation
# ==========================================================

validate_service() {

    local service="${1:-}"

    if [[ -z "$service" ]]; then
        log_error "A service name is required."
        exit 1
    fi

    if [[ ! "$service" =~ ^[a-z][a-z0-9-]*$ ]]; then
        log_error "Invalid service name: $service"
        exit 1
    fi

    if [[ ! -f "${DATABASE_DIR}/${service}.yml" ]]; then

        log_error "Service configuration not found:"
        echo "    ${DATABASE_DIR}/${service}.yml"

        echo
        log_info "Available service configurations:"

        for config in "${DATABASE_DIR}"/*.yml; do
            [[ -f "$config" ]] || continue
            basename "$config" .yml
        done

        exit 1
    fi
}

# ==========================================================
# Ansible Execution
# ==========================================================

run_playbook() {

    local playbook="$1"
    shift

    local playbook_path="${PLAYBOOK_DIR}/${playbook}"
    local exit_code

    if [[ ! -f "$playbook_path" ]]; then
        log_error "Playbook not found: $playbook_path"
        return 1
    fi

    log_info "Executing playbook: $playbook"
    echo

    if ansible-playbook "$playbook_path" "$@"; then

        echo
        log_success "Playbook completed: $playbook"

        return 0

    else

        exit_code=$?

        echo
        log_error "Playbook failed: $playbook"
        log_error "Exit code: $exit_code"

        return "$exit_code"

    fi
}

# ==========================================================
# Snapshot Command
# ==========================================================

snapshot() {

    log_info "Capturing PostgreSQL infrastructure snapshot."

    run_playbook "snapshot.yml" "$@"
}

# ==========================================================
# Provision Command
# ==========================================================

provision() {

    local service="${1:-}"

    validate_service "$service"

    shift

    log_info "Provisioning service: $service"

    if [[ "$service" == "keycloak" ]]; then

        run_playbook \
            "keycloak/provision-keycloak.yml" \
            "$@"

    else

        run_playbook \
            "provision.yml" \
            -e "service=${service}" \
            "$@"

    fi
}

# ==========================================================
# Verify Command
# ==========================================================

verify() {

    local service="${1:-}"

    validate_service "$service"

    shift

    log_info "Verifying service: $service"

    if [[ "$service" == "keycloak" ]]; then

        run_playbook \
            "keycloak/verify-keycloak.yml" \
            "$@"

    else

        run_playbook \
            "verify.yml" \
            -e "service=${service}" \
            "$@"

    fi
}

# ==========================================================
# Fresh Provision Command
# ==========================================================

fresh_provision() {

    local service="${1:-}"

    validate_service "$service"

    shift

    if [[ "$service" == "keycloak" ]]; then

        log_error "Fresh provisioning is not supported for Keycloak."
        log_info "Use the following commands instead:"

        echo "    ./run.sh provision keycloak"
        echo "    ./run.sh verify keycloak"

        return 1

    fi

    if [[ $# -ne 0 ]]; then
        log_error "fresh-provision does not accept additional Ansible options."
        return 1
    fi

    log_info "Testing fresh provisioning for service: $service"

    run_playbook \
        "fresh-provision.yml" \
        -e "service=${service}"
}

# ==========================================================
# Command Router
# ==========================================================

main() {

    local command="${1:-help}"

    if [[ $# -gt 0 ]]; then
        shift
    fi

    case "$command" in

        help|-h|--help)
            show_help
            ;;

        snapshot)
            initialize_environment
            snapshot "$@"
            ;;

        provision)
            initialize_environment
            provision "$@"
            ;;

        verify)
            initialize_environment
            verify "$@"
            ;;

        fresh-provision)
            initialize_environment
            fresh_provision "$@"
            ;;

        *)
            log_error "Unknown command: $command"
            show_help
            exit 1
            ;;

    esac
}

main "$@"