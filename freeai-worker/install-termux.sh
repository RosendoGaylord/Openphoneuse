#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

# Non-destructive installer for the optional Luimas FreeAi background worker.
# Preserves your existing ~/yiaho-cli directory, scripts, models.json, and chrome-profile!

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
TARGET_DIR="${HOME}/luimas-freeai-worker"
ORIG_DIR="${HOME}/yiaho-cli"

echo "=== Luimas FreeAi Worker Installer (non-destructive) ==="
mkdir -p "${TARGET_DIR}/lib"

cp "${SCRIPT_DIR}/freeai-worker.js" "${TARGET_DIR}/freeai-worker.js"
cp "${SCRIPT_DIR}/lib/yiaho-core.js" "${TARGET_DIR}/lib/yiaho-core.js"
cp "${SCRIPT_DIR}/package.json" "${TARGET_DIR}/package.json"
cp "${SCRIPT_DIR}/package-lock.json" "${TARGET_DIR}/package-lock.json"

if [ -f "${ORIG_DIR}/models.json" ]; then
  echo "Copying models.json from existing ${ORIG_DIR} (original untouched)..."
  cp "${ORIG_DIR}/models.json" "${TARGET_DIR}/models.json"
else
  cp "${SCRIPT_DIR}/models.json" "${TARGET_DIR}/models.json"
fi

if [ -d "${ORIG_DIR}/node_modules" ] && [ ! -d "${TARGET_DIR}/node_modules" ]; then
  echo "Reusing installed node_modules via symlink from ${ORIG_DIR}..."
  ln -s "${ORIG_DIR}/node_modules" "${TARGET_DIR}/node_modules"
elif [ ! -d "${TARGET_DIR}/node_modules" ]; then
  echo "Installing puppeteer-core dependencies..."
  cd "${TARGET_DIR}" && npm ci --omit=dev
fi

echo ""
echo "Installed cleanly to: ${TARGET_DIR}"
echo "Your original CLI at ${ORIG_DIR} (and its chrome-profile) was NOT modified."
echo ""
echo "To start the background worker:"
echo "  cd ${TARGET_DIR} && node freeai-worker.js"
echo ""
echo "To read your generated Bearer token (paste into Luimas FreeAi Settings):"
echo "  cat ${TARGET_DIR}/.freeai-token"
