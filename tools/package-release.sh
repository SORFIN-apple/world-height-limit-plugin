#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VERSION="2.0.2"
MOD_VERSION="2.0.0"
INCLUDE_MODS="${INCLUDE_MODS:-0}"
if [[ "${1:-}" == "--include-mods" ]]; then
  INCLUDE_MODS="1"
fi
BSTATS_ID="${BSTATS_PLUGIN_ID:-34825}"
OUT_DIR="${REPO_ROOT}/release-v${VERSION}"

rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}"

echo "=== Building & testing universal server plugin (1.17-26.3) ==="
(cd "${REPO_ROOT}" && chmod +x gradlew && ./gradlew test build --no-daemon "-PbstatsPluginId=${BSTATS_ID}")
cp "${REPO_ROOT}/build/libs/WorldHeightLimit-v${VERSION}-Server-1.17-26.3.jar" "${OUT_DIR}/"

if [[ "${INCLUDE_MODS}" == "1" ]]; then
  MOD_DIRS=(
    "fabric"
    "fabric-1.20.5-1.20.6"
    "fabric-1.20.0-1.20.4"
    "fabric-1.19.x"
    "neoforge"
    "neoforge-1.20.5-1.20.6"
    "neoforge-1.20.2-1.20.4"
  )

  for dir in "${MOD_DIRS[@]}"; do
    echo "=== Building ${dir} ==="
    (cd "${REPO_ROOT}/${dir}" && chmod +x gradlew && ./gradlew build --no-daemon)
    for jar in "${REPO_ROOT}/${dir}"/build/libs/WorldHeightLimit-v"${MOD_VERSION}"-*.jar; do
      [[ "${jar}" == *-sources.jar ]] && continue
      cp "${jar}" "${OUT_DIR}/"
    done
  done
fi

echo "=== Generating SHA-256 checksums ==="
(cd "${OUT_DIR}" && sha256sum *.jar > SHA256SUMS.txt)
ls -lh "${OUT_DIR}"
