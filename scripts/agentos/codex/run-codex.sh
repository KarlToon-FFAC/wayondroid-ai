#!/system/bin/sh
set -eu
umask 077

base=/data/local/tmp/agentos
export HOME="$base/home"
export CODEX_HOME="$base/codex-home"
export TMPDIR="$base/tmp"
export SHELL=/system/bin/sh
export PATH="/system/bin:/system/xbin:/vendor/bin${PATH:+:$PATH}"
export LD_LIBRARY_PATH=/apex/com.android.i18n/lib64:/apex/com.android.art/lib64:/apex/com.android.runtime/lib64:/system/lib64
export SSL_CERT_DIR=/system/etc/security/cacerts
export SSL_CERT_FILE="$base/ca.pem"
if [ ! -s "$SSL_CERT_FILE" ]; then
    cat "$SSL_CERT_DIR"/* > "$SSL_CERT_FILE.tmp"
    mv "$SSL_CERT_FILE.tmp" "$SSL_CERT_FILE"
fi
cd "$base"

mkdir -p "$HOME" "$CODEX_HOME" "$TMPDIR"
chmod 700 "$HOME" "$CODEX_HOME" "$TMPDIR"
if [ ! -f "$CODEX_HOME/config.toml" ]; then
    config=$(mktemp "$CODEX_HOME/config.toml.XXXXXX")
    trap 'rm -f "$config"' EXIT
    cat "$base/config.toml" > "$config"
    if ! ln "$config" "$CODEX_HOME/config.toml" 2>/dev/null; then
        [ -f "$CODEX_HOME/config.toml" ]
    fi
    rm -f "$config"
    trap - EXIT
fi

exec "$base/codex" "$@"
