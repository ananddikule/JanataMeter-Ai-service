#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/environment.sh"
: "${IMAGE:?IMAGE is required}"
[[ "$IMAGE" =~ ^[a-zA-Z0-9][a-zA-Z0-9./:@_-]+$ ]] || { echo 'Invalid image reference.' >&2; exit 1; }
if command -v sha256sum >/dev/null; then
  CONFIG_HASH="$(sha256sum "$MANIFEST_DIR/configmap.yaml" | cut -d ' ' -f 1)"
else
  CONFIG_HASH="$(shasum -a 256 "$MANIFEST_DIR/configmap.yaml" | cut -d ' ' -f 1)"
fi
for resource in configmap deployment service pod-disruption-budget hpa; do
  [[ -f "$MANIFEST_DIR/$resource.yaml" ]] || continue
  printf '%s\n' '---'
  sed -e '/^---$/d' -e "s|^\([[:space:]]*image: \).*|\1$IMAGE|" \
    -e "s/CONFIG_HASH/$CONFIG_HASH/g" "$MANIFEST_DIR/$resource.yaml"
done
