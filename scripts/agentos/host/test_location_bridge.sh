#!/bin/bash
# Exercise real guest command generation without hardware, Android or real fixes.
set -eu
bridge=$(cd "$(dirname "$0")/../../.." && pwd)/app/src/main/assets/guest-location.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export TRACE=$tmp/trace
export PATH=$tmp:$PATH
cat > "$tmp/cmd" <<'EOF'
#!/bin/sh
echo "$*" >> "$TRACE"
case "$*" in
  "location is-location-enabled --user 0") echo "${ENABLED:-true}" ;;
  "appops get 0 android:mock_location") echo "${PREVIOUS:-No operations.}" ;;
  "location providers set-test-provider-location gps "*) exit "${FAIL:-0}" ;;
esac
EOF
chmod +x "$tmp/cmd"
sh "$bridge" start -12.34,56.78 8.5 | grep -qx LOCATION_OK
for provider in gps network fused; do
    grep -q "add-test-provider $provider " "$TRACE"
    grep -q "set-test-provider-enabled $provider true" "$TRACE"
    grep -q "set-test-provider-location $provider --location -12.34,56.78 --accuracy 8.5" "$TRACE"
done
tail -1 "$TRACE" | grep -qx "appops set 0 android:mock_location default"
: > "$TRACE"
if ENABLED=false sh "$bridge" update 0,0 5; then exit 1; fi
test "$(wc -l < "$TRACE")" -eq 1
if PREVIOUS="Uid mode: MOCK_LOCATION: ignore" FAIL=1 sh "$bridge" update 0,0 5; then exit 1; fi
tail -1 "$TRACE" | grep -qx "appops set 0 android:mock_location ignore"
: > "$TRACE"
PREVIOUS="Uid mode: MOCK_LOCATION: allow" sh "$bridge" stop
test "$(grep -c remove-test-provider "$TRACE")" -eq 3
! grep -q "appops set" "$TRACE"
echo 'Location bridge command tests passed'
