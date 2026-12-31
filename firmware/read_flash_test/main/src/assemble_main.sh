#!/bin/sh
# Reconstruct main.c from shards (agent push size limits on single-file content).
set -e
DIR="$(dirname "$0")"
OUT="$DIR/main.c"
cat "$DIR/main.c.shard0" "$DIR/main.c.shard1" "$DIR/main.c.shard2" "$DIR/main.c.shard3" > "$OUT"
echo "Assembled $OUT ($(wc -c < "$OUT") bytes)"
