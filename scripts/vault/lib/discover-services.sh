#!/bin/sh

discover_services() {
    backend_dir="$PROJECT_ROOT/backend/services"
    kubernetes_dir="$PROJECT_ROOT/infra/kubernetes/base/services"

    if [ ! -d "$backend_dir" ]; then
        echo "ERROR: Backend services directory not found." >&2
        return 1
    fi

    if [ ! -d "$kubernetes_dir" ]; then
        echo "ERROR: Kubernetes services directory not found." >&2
        return 1
    fi

    found=0

    for service_dir in "$backend_dir"/*; do
        [ -d "$service_dir" ] || continue

        service_name=$(basename "$service_dir")
        deployment="$kubernetes_dir/$service_name/deployment.yaml"

        if [ ! -f "$deployment" ]; then
            echo "WARNING: Missing deployment for $service_name" >&2
            continue
        fi

        printf '%s\n' "$service_name"
        found=1
    done

    if [ "$found" -eq 0 ]; then
        echo "ERROR: No deployable backend services found." >&2
        return 1
    fi

    return 0
}