# Runs only in the selected Android guest. Input values are positional arguments.
set -e
export LD_LIBRARY_PATH=/apex/com.android.i18n/lib64:/apex/com.android.art/lib64:/apex/com.android.runtime/lib64:/system/lib64
if [ "$1" != stop ]; then
    enabled=$(cmd location is-location-enabled --user 0)
    if [ "$enabled" != true ]; then echo LOCATION_OFF; exit 2; fi
fi

# cmd location executes as the guest helper's root UID. Limit the app-op
# to this batch and never grant it to maps or to a host application.
previous=$(cmd appops get 0 android:mock_location)
case "$previous" in
    *"No operations."*) mode=default ;;
    *"MOCK_LOCATION: allow"*) mode=allow ;;
    *"MOCK_LOCATION: ignore"*) mode=ignore ;;
    *"MOCK_LOCATION: deny"*) mode=deny ;;
    *"MOCK_LOCATION: foreground"*) mode=foreground ;;
    *"MOCK_LOCATION: default"*) mode=default ;;
    *) exit 3 ;;
esac
if [ "$mode" != allow ]; then
    trap 'cmd appops set 0 android:mock_location "$mode"' EXIT
    cmd appops set 0 android:mock_location allow
fi
provider() { cmd location providers "$@"; }
for name in gps network fused; do
    if [ "$1" = stop ]; then
        provider remove-test-provider "$name" || continue
        continue
    fi
    if [ "$1" = start ]; then
        case "$name" in
            gps) provider add-test-provider gps --requiresSatellite --accuracy 1 ;;
            network) provider add-test-provider network --requiresNetwork --accuracy 2 ;;
            fused) provider add-test-provider fused --accuracy 1 ;;
        esac
        provider set-test-provider-enabled "$name" true
    fi
    provider set-test-provider-location "$name" --location "$2" --accuracy "$3"
done
echo LOCATION_OK
