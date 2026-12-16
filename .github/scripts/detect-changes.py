
import json
import os
import re
import subprocess
from pathlib import Path

import yaml


ROOT = Path(__file__).resolve().parents[2]

PROVISIONER = ROOT / "infra/postgre-provisioner"

DATABASE_CONFIGS = PROVISIONER / "databases"

ENABLED_SERVICES_FILE = (
    PROVISIONER / "test-enabled-services.yml"
)

BACKEND = ROOT / "backend/services"


def discover_enabled_services():
    if not ENABLED_SERVICES_FILE.is_file():
        raise RuntimeError(
            "Missing test-enabled-services.yml"
        )

    with ENABLED_SERVICES_FILE.open(encoding="utf-8") as file:
        config = yaml.safe_load(file)

    if not isinstance(config, dict):
        raise RuntimeError(
            "Invalid test-enabled-services.yml"
        )

    services = config.get("services")

    if not isinstance(services, list) or not services:
        raise RuntimeError(
            "No services enabled for database integration testing"
        )

    enabled = set()

    for service in services:
        if (
            not isinstance(service, str)
            or not re.fullmatch(r"[a-z][a-z0-9-]*", service)
        ):
            raise RuntimeError(
                f"Invalid service name: {service}"
            )

        if service in enabled:
            raise RuntimeError(
                f"Duplicate enabled service: {service}"
            )

        database_config = DATABASE_CONFIGS / f"{service}.yml"

        if not database_config.is_file():
            raise RuntimeError(
                f"Missing database configuration: {service}"
            )

        gradle_wrapper = BACKEND / service / "gradlew"

        if not gradle_wrapper.is_file():
            raise RuntimeError(
                f"Missing Gradle wrapper for enabled service: {service}"
            )

        enabled.add(service)

    return enabled


def changed_files():
    event = os.getenv("GITHUB_EVENT_NAME", "")

    if event in {
        "workflow_dispatch",
        "schedule",
        "merge_group",
    }:
        return None

    base = os.getenv("BASE_SHA", "")
    head = os.getenv("HEAD_SHA", "")

    if not base or not head or set(base) == {"0"}:
        return None

    try:
        if event == "pull_request":
            base = subprocess.check_output(
                ["git", "merge-base", base, head],
                cwd=ROOT,
                text=True,
            ).strip()

        result = subprocess.check_output(
            [
                "git",
                "diff",
                "--name-only",
                "--no-renames",
                "-z",
                base,
                head,
            ],
            cwd=ROOT,
        )

        return [
            os.fsdecode(path)
            for path in result.split(b"\0")
            if path
        ]

    except subprocess.CalledProcessError:
        return None


def write_output(name, value):
    encoded = json.dumps(
        value,
        separators=(",", ":"),
    )

    print(f"{name}={encoded}")

    output_file = os.getenv("GITHUB_OUTPUT")

    if output_file:
        with open(
            output_file,
            "a",
            encoding="utf-8",
        ) as file:
            file.write(f"{name}={encoded}\n")


def main():
    enabled_services = discover_enabled_services()

    database_services = set()
    backend_services = set()

    files = changed_files()

    if files is None:
        database_services.update(enabled_services)
        backend_services.update(enabled_services)

    else:
        for path in files:

            # CI infrastructure changes
            if path.startswith(".github/"):
                database_services.update(enabled_services)
                backend_services.update(enabled_services)

            # Service-specific database configuration
            elif path.startswith(
                "infra/postgre-provisioner/databases/"
            ):
                service = Path(path).stem

                if service in enabled_services:
                    database_services.add(service)
                    backend_services.add(service)

            # Shared provisioning infrastructure
            elif path.startswith(
                "infra/postgre-provisioner/"
            ) or path.startswith(
                "infra/containers/"
            ):
                database_services.update(enabled_services)
                backend_services.update(enabled_services)

            # Service-specific backend changes
            elif path.startswith("backend/services/"):
                parts = path.split("/")

                if len(parts) >= 3:
                    service = parts[2]

                    if service in enabled_services:
                        backend_services.add(service)

            # Shared backend infrastructure
            elif path.startswith("backend/"):
                database_services.update(enabled_services)
                backend_services.update(enabled_services)

            # Unrelated changes
            elif path.endswith(".md") or path.startswith(
                (
                    "docs/",
                    "frontend/",
                    "apps/web/",
                    "apps/mobile/",
                )
            ):
                continue

            # Conservative fallback
            else:
                database_services.update(enabled_services)
                backend_services.update(enabled_services)

    write_output(
        "database_services",
        sorted(database_services),
    )

    write_output(
        "backend_services",
        sorted(backend_services),
    )

    write_output(
        "has_database_changes",
        bool(database_services),
    )

    write_output(
        "has_backend_changes",
        bool(backend_services),
    )


if __name__ == "__main__":
    main()
