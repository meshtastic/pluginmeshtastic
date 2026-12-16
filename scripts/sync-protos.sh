#!/usr/bin/env bash
# Sync the Meshtastic protobufs this plugin compiles from a meshtastic/protobufs checkout.
# Usage: scripts/sync-protos.sh /path/to/protobufs
#
# Only the protos the plugin needs are copied (the rest are firmware-only or pull in nanopb).
# java_package is rewritten to com.geeksville.mesh so existing Kotlin/Java references resolve.
set -euo pipefail

SRC="${1:?usage: $0 /path/to/protobufs}"
DST="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/proto/meshtastic"

PROTOS=(admin atak channel config connection_status device_ui localonly
        mesh module_config portnums telemetry xmodem)

# field_metadata.proto only declares presentation options (custom FieldOptions extensions).
# protobuf-javalite has no DescriptorProtos, so it cannot be compiled; it lives in
# proto-include/ (with a vendored google/protobuf/descriptor.proto) where protoc can
# resolve the import without generating Java for it.
INC="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/proto-include/meshtastic"
cp "$SRC/meshtastic/field_metadata.proto" "$INC/field_metadata.proto"

for p in "${PROTOS[@]}"; do
  sed 's/^option java_package = "org\.meshtastic\.proto";/option java_package = "com.geeksville.mesh";/' \
    "$SRC/meshtastic/$p.proto" > "$DST/$p.proto"
done

echo "Synced ${#PROTOS[@]} protos from $(git -C "$SRC" describe --tags --always 2>/dev/null || echo "$SRC")"
