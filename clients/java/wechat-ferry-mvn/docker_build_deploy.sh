#!/usr/bin/env bash

set -Eeuo pipefail

# ==========================================
# Global Config
# ==========================================

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

APP_NAME="wechat-ferry-proxy"
DOCKER_IMAGE_NAME="${APP_NAME}"
IMAGE_TAG="${WCF_DEPLOY_IMAGE_TAG:-latest}"
ROLLBACK_IMAGE="${DOCKER_IMAGE_NAME}:rollback"
DOCKER_IMAGE_FILE_NAME="${APP_NAME}.img"

DOCKER_IMAGE_PATH_LOCAL="${WCF_DEPLOY_IMAGE_DIR:-/d/docker/images}"
DEFAULT_PROFILE="TEST"
RESUME_DIR="${WCF_DEPLOY_RESUME_DIR:-/tmp}"
DEPLOY_PROXY="${WCF_DEPLOY_PROXY-http://127.0.0.1:10809}"

PROFILE="$DEFAULT_PROFILE"
RESUME_FROM=""
CLEAN_RESUME=false
RESUME_FILE=""
CURRENT_STEP=0
CURRENT_STEP_NAME="initialization"
REMOTE_SERVER=""
REMOTE_IMAGE_PATH=""
COMPOSE_FILE=""
DOCKER_SERVICE_NAME=""

# ==========================================
# Usage
# ==========================================

usage() {
    local exit_code="${1:-1}"
    cat <<EOF
Usage:
  $0 [-p PROFILE] [-r STEP] [-c] [-h]

Options:
  -p, --profile PROFILE   Deployment profile: TEST|PROD (default: TEST)
  -r, --resume STEP       Resume from a specific step (1-7)
  -c, --clean             Clean saved resume state for the selected profile
  -h, --help              Show this help

Profiles:
  TEST  Currently uses the same target and parameters as PROD
  PROD  Production deployment target

Steps:
  1. Maven clean package
  2. Build Docker image
  3. Save Docker image locally
  4. Upload Docker image to the remote server
  5. Load image remotely and preserve the previous image for rollback
  6. Stop the old service
  7. Start the new service and verify that it is running

Environment overrides:
  WCF_DEPLOY_REMOTE_SERVER       Remote SSH target, e.g. root@example.com
  WCF_DEPLOY_REMOTE_IMAGE_PATH   Remote image directory
  WCF_DEPLOY_COMPOSE_FILE        Remote docker-compose.yml path
  WCF_DEPLOY_SERVICE_NAME        Compose service name
  WCF_DEPLOY_IMAGE_DIR           Local image output directory
  WCF_DEPLOY_RESUME_DIR          Directory used for resume state
  WCF_DEPLOY_IMAGE_TAG           Docker image tag (default: latest)
  WCF_DEPLOY_PROXY               HTTPS proxy URL; set to an empty value to disable

Examples:
  $0 -p PROD
  $0 -p TEST
  $0 -p PROD -r 5
  $0 -p TEST -c
EOF
    exit "$exit_code"
}

# ==========================================
# Error Handling And Resume Helpers
# ==========================================

save_resume_step() {
    local step="$1"
    local temp_file="${RESUME_FILE}.tmp.$$"
    mkdir -p "$(dirname -- "$RESUME_FILE")"
    printf '%s\n' "$step" > "$temp_file"
    mv -f "$temp_file" "$RESUME_FILE"
}

read_resume_step() {
    if [[ ! -f "$RESUME_FILE" ]]; then
        echo "1"
        return
    fi

    local saved_step
    saved_step="$(tr -d '[:space:]' < "$RESUME_FILE")"
    if [[ ! "$saved_step" =~ ^[1-7]$ ]]; then
        echo "Warning: Ignoring invalid resume state '$saved_step' in $RESUME_FILE" >&2
        rm -f "$RESUME_FILE"
        echo "1"
        return
    fi
    echo "$saved_step"
}

clean_resume() {
    if [[ -n "$RESUME_FILE" && -f "$RESUME_FILE" ]]; then
        rm -f "$RESUME_FILE"
        echo "Resume state cleaned: $RESUME_FILE"
    fi
}

on_error() {
    local exit_code=$?
    local line_number="${BASH_LINENO[0]}"

    echo "" >&2
    echo "========================================" >&2
    echo "Deployment failed." >&2
    echo "Profile           : $PROFILE" >&2
    echo "Step              : $CURRENT_STEP - $CURRENT_STEP_NAME" >&2
    echo "Line              : $line_number" >&2
    echo "Exit code         : $exit_code" >&2
    if [[ -n "$RESUME_FILE" ]]; then
        echo "Resume state file : $RESUME_FILE" >&2
    fi
    echo "Fix the error, then run:" >&2
    echo "  $0 -p $PROFILE" >&2
    echo "or retry from step $CURRENT_STEP:" >&2
    echo "  $0 -p $PROFILE -r $CURRENT_STEP" >&2
    echo "========================================" >&2
    exit "$exit_code"
}

# ==========================================
# Parse Arguments
# ==========================================

while [[ $# -gt 0 ]]; do
    case "$1" in
        -p|--profile)
            [[ $# -ge 2 ]] || { echo "Error: Missing value for $1" >&2; usage 1; }
            PROFILE="$2"
            shift 2
            ;;
        -r|--resume)
            [[ $# -ge 2 ]] || { echo "Error: Missing value for $1" >&2; usage 1; }
            if [[ ! "$2" =~ ^[1-7]$ ]]; then
                echo "Error: Resume step must be between 1 and 7." >&2
                exit 1
            fi
            RESUME_FROM="$2"
            shift 2
            ;;
        -c|--clean)
            CLEAN_RESUME=true
            shift
            ;;
        -h|--help)
            usage 0
            ;;
        *)
            echo "Error: Unknown option '$1'." >&2
            usage 1
            ;;
    esac
done

# ==========================================
# Profile Config
# ==========================================

case "${PROFILE^^}" in
    # TEST intentionally mirrors PROD for now. Update only this block when the
    # dedicated test environment is ready.
    TEST)
        PROFILE_REMOTE_SERVER="root@aiserver.weizhukeji.net"
        PROFILE_REMOTE_IMAGE_PATH="/home/docker/images"
        PROFILE_COMPOSE_FILE="/home/test/wcf_test/docker-compose.yml"
        PROFILE_SERVICE_NAME="wechat_ferry_proxy"
        ;;
    PROD)
        PROFILE_REMOTE_SERVER="root@aiserver.weizhukeji.net"
        PROFILE_REMOTE_IMAGE_PATH="/home/docker/images"
        PROFILE_COMPOSE_FILE="/home/wcf/docker-compose.yml"
        PROFILE_SERVICE_NAME="wechat_ferry_proxy"
        ;;
    *)
        echo "Error: Unknown profile '$PROFILE'. Supported profiles: TEST|PROD" >&2
        exit 1
        ;;
esac

PROFILE="${PROFILE^^}"
REMOTE_SERVER="${WCF_DEPLOY_REMOTE_SERVER:-${PROFILE_REMOTE_SERVER}}"
REMOTE_IMAGE_PATH="${WCF_DEPLOY_REMOTE_IMAGE_PATH:-${PROFILE_REMOTE_IMAGE_PATH}}"
COMPOSE_FILE="${WCF_DEPLOY_COMPOSE_FILE:-${PROFILE_COMPOSE_FILE}}"
DOCKER_SERVICE_NAME="${WCF_DEPLOY_SERVICE_NAME:-${PROFILE_SERVICE_NAME}}"

RESUME_FILE="${RESUME_DIR%/}/deploy_${DOCKER_IMAGE_NAME}_${PROFILE}_resume.txt"

if [[ "$CLEAN_RESUME" == true ]]; then
    clean_resume
fi

if [[ -z "$RESUME_FROM" ]]; then
    RESUME_FROM="$(read_resume_step)"
fi

if [[ -n "$DEPLOY_PROXY" ]]; then
    export https_proxy="$DEPLOY_PROXY"
fi

LOCAL_IMAGE_FILE="${DOCKER_IMAGE_PATH_LOCAL%/}/${DOCKER_IMAGE_FILE_NAME}"
REMOTE_IMAGE_FILE="${REMOTE_IMAGE_PATH%/}/${DOCKER_IMAGE_FILE_NAME}"
REMOTE_UPLOAD_FILE="${REMOTE_IMAGE_FILE}.uploading"

trap on_error ERR

# ==========================================
# Remote Operations
# ==========================================

show_config() {
    echo ""
    echo "========================================"
    echo "APP_NAME               = $APP_NAME"
    echo "PROFILE                = $PROFILE"
    echo "REMOTE_SERVER          = $REMOTE_SERVER"
    echo "REMOTE_IMAGE_PATH      = $REMOTE_IMAGE_PATH"
    echo "COMPOSE_FILE           = $COMPOSE_FILE"
    echo "DOCKER_SERVICE_NAME    = $DOCKER_SERVICE_NAME"
    echo "LOCAL_IMAGE_FILE       = $LOCAL_IMAGE_FILE"
    echo "RESUME_FROM            = $RESUME_FROM"
    echo "RESUME_FILE            = $RESUME_FILE"
    echo "PROXY                  = ${DEPLOY_PROXY:-disabled}"
    echo "========================================"
    echo ""
}

check_required_commands() {
    local required_commands=(mvn docker scp ssh)
    local command_name
    for command_name in "${required_commands[@]}"; do
        if ! command -v "$command_name" >/dev/null 2>&1; then
            echo "Error: Required command '$command_name' was not found in PATH." >&2
            exit 1
        fi
    done
}

upload_image() {
    ssh "$REMOTE_SERVER" "mkdir -p -- '$REMOTE_IMAGE_PATH'"
    scp "$LOCAL_IMAGE_FILE" "${REMOTE_SERVER}:${REMOTE_UPLOAD_FILE}"

    ssh "$REMOTE_SERVER" bash -s -- "$REMOTE_UPLOAD_FILE" "$REMOTE_IMAGE_FILE" <<'REMOTE'
set -euo pipefail
upload_file="$1"
image_file="$2"
mv -f -- "$upload_file" "$image_file"
REMOTE
}

load_image_with_rollback_backup() {
    ssh "$REMOTE_SERVER" bash -s -- \
        "$DOCKER_IMAGE_NAME" "$IMAGE_TAG" "$ROLLBACK_IMAGE" "$REMOTE_IMAGE_FILE" <<'REMOTE'
set -euo pipefail
image_name="$1"
image_tag="$2"
rollback_image="$3"
image_file="$4"
current_image="${image_name}:${image_tag}"

if docker image inspect "$current_image" >/dev/null 2>&1; then
    docker image tag "$current_image" "$rollback_image"
    echo "Previous image preserved as $rollback_image"
fi

docker load -i "$image_file"
docker image inspect "$current_image" >/dev/null
REMOTE
}

stop_remote_service() {
    ssh "$REMOTE_SERVER" bash -s -- "$COMPOSE_FILE" "$DOCKER_SERVICE_NAME" <<'REMOTE'
set -euo pipefail
compose_file="$1"
service_name="$2"

if [[ ! -f "$compose_file" ]]; then
    echo "Error: Compose file not found: $compose_file" >&2
    exit 1
fi

docker compose -f "$compose_file" down "$service_name"
REMOTE
}

wait_for_running_service() {
    local compose_file="$1"
    local service_name="$2"

    ssh "$REMOTE_SERVER" bash -s -- "$compose_file" "$service_name" <<'REMOTE'
set -euo pipefail
compose_file="$1"
service_name="$2"
attempt=1
max_attempts=6

while (( attempt <= max_attempts )); do
    container_id="$(docker compose -f "$compose_file" ps -q "$service_name" | head -n 1 || true)"
    if [[ -n "$container_id" ]]; then
        running="$(docker inspect -f '{{.State.Running}}' "$container_id" 2>/dev/null || true)"
        if [[ "$running" == "true" ]]; then
            docker compose -f "$compose_file" ps "$service_name"
            exit 0
        fi
    fi

    if (( attempt < max_attempts )); then
        sleep 2
    fi
    attempt=$((attempt + 1))
done

echo "Error: Service '$service_name' did not enter the running state." >&2
docker compose -f "$compose_file" ps -a "$service_name" >&2 || true
exit 1
REMOTE
}

start_remote_service() {
    ssh "$REMOTE_SERVER" bash -s -- "$COMPOSE_FILE" "$DOCKER_SERVICE_NAME" <<'REMOTE' || return 1
set -euo pipefail
compose_file="$1"
service_name="$2"

docker compose -f "$compose_file" up -d "$service_name"
REMOTE

    wait_for_running_service "$COMPOSE_FILE" "$DOCKER_SERVICE_NAME"
}

rollback_remote_service() {
    ssh "$REMOTE_SERVER" bash -s -- \
        "$DOCKER_IMAGE_NAME" "$IMAGE_TAG" "$ROLLBACK_IMAGE" "$COMPOSE_FILE" "$DOCKER_SERVICE_NAME" <<'REMOTE'
set -euo pipefail
image_name="$1"
image_tag="$2"
rollback_image="$3"
compose_file="$4"
service_name="$5"
current_image="${image_name}:${image_tag}"

if ! docker image inspect "$rollback_image" >/dev/null 2>&1; then
    echo "Error: Rollback image does not exist: $rollback_image" >&2
    exit 1
fi

echo "Rolling back to $rollback_image..."
docker image tag "$rollback_image" "$current_image"
docker compose -f "$compose_file" up -d "$service_name"

attempt=1
max_attempts=6
while (( attempt <= max_attempts )); do
    container_id="$(docker compose -f "$compose_file" ps -q "$service_name" | head -n 1 || true)"
    if [[ -n "$container_id" ]]; then
        running="$(docker inspect -f '{{.State.Running}}' "$container_id" 2>/dev/null || true)"
        if [[ "$running" == "true" ]]; then
            docker compose -f "$compose_file" ps "$service_name"
            exit 0
        fi
    fi

    if (( attempt < max_attempts )); then
        sleep 2
    fi
    attempt=$((attempt + 1))
done

echo "Error: Rollback service did not enter the running state." >&2
docker compose -f "$compose_file" ps -a "$service_name" >&2 || true
exit 1
REMOTE
}

# ==========================================
# Deploy
# ==========================================

show_config
check_required_commands
mkdir -p "$DOCKER_IMAGE_PATH_LOCAL" "$RESUME_DIR"

# Step 1: Maven build
if (( RESUME_FROM <= 1 )); then
    CURRENT_STEP=1
    CURRENT_STEP_NAME="Maven clean package"
    save_resume_step 1
    echo "========== Step 1: Maven clean package =========="
    mvn -B clean package -DskipTests

    built_jar="$(find target -maxdepth 1 -type f -name 'wechat-ferry-mvn-*.jar' | head -n 1 || true)"
    if [[ -z "$built_jar" ]]; then
        echo "Error: No packaged wechat-ferry-mvn jar was found in target/." >&2
        exit 1
    fi
    echo "Built artifact: $built_jar"
    save_resume_step 2
fi

# Step 2: Docker build
if (( RESUME_FROM <= 2 )); then
    CURRENT_STEP=2
    CURRENT_STEP_NAME="Docker build"
    save_resume_step 2
    echo "========== Step 2: Docker build =========="
    docker build -t "${DOCKER_IMAGE_NAME}:${IMAGE_TAG}" .
    save_resume_step 3
fi

# Step 3: Save Docker image
if (( RESUME_FROM <= 3 )); then
    CURRENT_STEP=3
    CURRENT_STEP_NAME="Save Docker image locally"
    save_resume_step 3
    echo "========== Step 3: Save Docker image locally =========="
    temp_image_file="${LOCAL_IMAGE_FILE}.tmp"
    rm -f "$temp_image_file"
    docker save -o "$temp_image_file" "${DOCKER_IMAGE_NAME}:${IMAGE_TAG}"
    mv -f "$temp_image_file" "$LOCAL_IMAGE_FILE"
    ls -lh "$LOCAL_IMAGE_FILE"
    save_resume_step 4
fi

# Step 4: Upload Docker image
if (( RESUME_FROM <= 4 )); then
    CURRENT_STEP=4
    CURRENT_STEP_NAME="Upload Docker image"
    save_resume_step 4
    echo "========== Step 4: Upload Docker image =========="
    upload_image
    save_resume_step 5
fi

# Step 5: Load Docker image remotely
if (( RESUME_FROM <= 5 )); then
    CURRENT_STEP=5
    CURRENT_STEP_NAME="Load Docker image remotely"
    save_resume_step 5
    echo "========== Step 5: Load Docker image remotely =========="
    load_image_with_rollback_backup
    save_resume_step 6
fi

# Step 6: Stop old service
if (( RESUME_FROM <= 6 )); then
    CURRENT_STEP=6
    CURRENT_STEP_NAME="Stop old service"
    save_resume_step 6
    echo "========== Step 6: Stop old service =========="
    stop_remote_service
    save_resume_step 7
fi

# Step 7: Start new service and verify
if (( RESUME_FROM <= 7 )); then
    CURRENT_STEP=7
    CURRENT_STEP_NAME="Start new service and verify"
    save_resume_step 7
    echo "========== Step 7: Start new service and verify =========="

    if ! start_remote_service; then
        echo "Error: The new service failed to start or did not become healthy." >&2
        if rollback_remote_service; then
            echo "Rollback completed successfully. The previous image is running again." >&2
            clean_resume
        else
            echo "Rollback failed. Resume state remains at step 7: $RESUME_FILE" >&2
        fi
        exit 1
    fi

    clean_resume
fi

echo ""
echo "========================================"
echo "Deployment completed successfully!"
echo "Profile : $PROFILE"
echo "Service : $DOCKER_SERVICE_NAME"
echo "Target  : $REMOTE_SERVER:$COMPOSE_FILE"
echo "========================================"
echo ""

