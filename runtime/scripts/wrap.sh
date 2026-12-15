#!/system/bin/sh
DIR=/data/local/tmp/scrcpy-plugin
export LD_LIBRARY_PATH="$DIR"
export LD_PRELOAD="$DIR/libagent.so"
exec "$@"
